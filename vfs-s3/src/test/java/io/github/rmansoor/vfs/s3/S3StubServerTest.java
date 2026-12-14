package io.github.rmansoor.vfs.s3;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsPath;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The provider against a stub that stands in for the stores that Docker cannot give us: one that answers 501 to a
 * conditional create, and one that repeats what it was sent in its error messages. Needs no Docker.
 */
class S3StubServerTest {

  private static final String SECRET = "stub-secret-key-0123456789";
  private static final String SESSION = "stub-session-token-9876543210";

  private HttpServer server;
  private final Map<String, byte[]> objects = new ConcurrentHashMap<>();
  private final List<String> log = new CopyOnWriteArrayList<>();
  private final List<String> sessionTokens = new CopyOnWriteArrayList<>();
  private volatile boolean refuseConditional;
  private volatile boolean echoSecrets;

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", this::handle);
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private void handle(HttpExchange x) throws IOException {
    String method = x.getRequestMethod();
    String path = x.getRequestURI().getPath();          // /bucket/key (path-style)
    String key = path.replaceFirst("^/bucket/?", "");
    byte[] body = x.getRequestBody().readAllBytes();
    String sha = x.getRequestHeaders().getFirst("x-amz-content-sha256");
    if (sha != null && sha.startsWith("STREAMING")) {
      body = unchunk(body);                                 // over plain http the SDK signs each chunk of the body
    }
    log.add(method + " " + key + (x.getRequestHeaders().containsKey("If-none-match") ? " [conditional]" : ""));
    String token = x.getRequestHeaders().getFirst("X-amz-security-token");
    if (token != null) {
      sessionTokens.add(token);
    }
    if (echoSecrets) {
      String echo = "<Error><Code>ExpiredToken</Code><Message>bad request, authorization was "
          + x.getRequestHeaders().getFirst("Authorization") + " token " + SESSION + " key " + SECRET + "</Message></Error>";
      reply(x, 400, echo);
      return;
    }
    switch (method) {
      case "GET" -> {
        if (x.getRequestURI().getQuery() != null && x.getRequestURI().getQuery().contains("list-type=2")) {
          reply(x, 200, "<ListBucketResult xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\"><Name>bucket</Name><KeyCount>0</KeyCount>"
              + "<MaxKeys>1</MaxKeys><IsTruncated>false</IsTruncated></ListBucketResult>");
        } else {
          reply(x, 404, "<Error><Code>NoSuchKey</Code><Message>no</Message></Error>");
        }
      }
      case "HEAD" -> {
        byte[] o = objects.get(key);
        if (o != null) {
          x.getResponseHeaders().add("Last-Modified", "Thu, 01 Jan 2026 00:00:00 GMT");
          x.getResponseHeaders().add("Content-Length", String.valueOf(o.length));
        }
        x.sendResponseHeaders(o == null ? 404 : 200, -1);
        x.close();
      }
      case "PUT" -> {
        if (x.getRequestHeaders().containsKey("If-none-match") && refuseConditional) {
          reply(x, 501, "<Error><Code>NotImplemented</Code><Message>A header you provided implies functionality that is not implemented</Message></Error>");
          return;
        }
        objects.put(key, body);
        x.getResponseHeaders().add("ETag", "\"abc\"");
        x.sendResponseHeaders(200, -1);
        x.close();
      }
      default -> reply(x, 405, "");
    }
  }

  /** The data of an aws-chunked body: size;chunk-signature=...CRLF data CRLF, ending with a chunk of size 0. */
  private static byte[] unchunk(byte[] in) {
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    int i = 0;
    while (i < in.length) {
      int eol = i;
      while (in[eol] != '\r') {
        eol++;
      }
      String header = new String(in, i, eol - i, StandardCharsets.US_ASCII);
      int size = Integer.parseInt(header.substring(0, header.indexOf(';')), 16);
      if (size == 0) {
        break;
      }
      out.write(in, eol + 2, size);
      i = eol + 2 + size + 2;
    }
    return out.toByteArray();
  }

  private static void reply(HttpExchange x, int status, String xml) throws IOException {
    byte[] b = xml.getBytes(StandardCharsets.UTF_8);
    x.getResponseHeaders().add("Content-Type", "application/xml");
    x.sendResponseHeaders(status, b.length == 0 ? -1 : b.length);
    if (b.length > 0) {
      x.getResponseBody().write(b);
    }
    x.close();
  }

  private VfsClient client() throws VfsException {
    VfsConnection c = new VfsConnection("s3", "stub", "bucket", VfsPath.ROOT, "keys",
        Map.of("accessKey", "stubaccesskey", "endpoint", "http://127.0.0.1:" + server.getAddress().getPort()));
    return new S3Provider().open(c, Map.of("secretKey", SECRET, "sessionToken", SESSION));
  }

  private static ByteArrayInputStream bytes(String s) {
    return new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8));
  }

  @Test
  void theSessionTokenOfTemporaryCredentialsIsSentWithEveryRequest() throws Exception {
    try (VfsClient c = client()) {
      c.probe();
      c.write(VfsPath.of("t.txt"), bytes("t"), 1, null, true);
    }
    assertTrue(log.size() >= 2, log.toString());
    assertEquals(log.size(), sessionTokens.size(), "every request carries X-Amz-Security-Token");
    assertTrue(sessionTokens.stream().allMatch(SESSION::equals));
  }

  @Test
  void aCreateSendsTheConditionalHeaderToAStoreThatHonoursIt() throws Exception {
    try (VfsClient c = client()) {
      c.write(VfsPath.of("a.txt"), bytes("one"), 3, null, false);
    }
    assertTrue(log.contains("PUT a.txt [conditional]"), log.toString());
  }

  @Test
  void aStoreAnswering501FallsBackToCheckThenWriteAndRemembersIt() throws Exception {
    refuseConditional = true;
    try (VfsClient c = client()) {
      c.write(VfsPath.of("a.txt"), bytes("one"), 3, null, false);
      assertEquals("one", new String(objects.get("a.txt"), StandardCharsets.UTF_8), "written by the fallback");
      assertEquals(1, log.stream().filter(l -> l.equals("PUT a.txt [conditional]")).count(), "the conditional put was tried once");
      assertTrue(log.contains("HEAD a.txt"), "then the key was checked: " + log);
      assertTrue(log.contains("PUT a.txt"), "then written without the header: " + log);

      // The second create does not try the header again; it checks first, and refuses an existing file.
      log.clear();
      assertThrows(VfsException.AlreadyExists.class, () -> c.write(VfsPath.of("a.txt"), bytes("two"), 3, null, false));
      assertFalse(log.stream().anyMatch(l -> l.contains("[conditional]")), log.toString());
      assertEquals("one", new String(objects.get("a.txt"), StandardCharsets.UTF_8), "never replaced");
      c.write(VfsPath.of("a.txt"), bytes("two"), 3, null, true);
      assertEquals("two", new String(objects.get("a.txt"), StandardCharsets.UTF_8), "overwrite still replaces");
      c.write(VfsPath.of("b.txt"), bytes("bee"), -1, null, false);
      assertEquals("bee", new String(objects.get("b.txt"), StandardCharsets.UTF_8), "also with a length that is not known");
    }
  }

  @Test
  void theFallbackNeverReplacesAFileThatIsThereWhenThe501Comes() throws Exception {
    refuseConditional = true;
    try (VfsClient c = client()) {
      c.write(VfsPath.of("a.txt"), bytes("one"), 3, null, true);
      log.clear();
      assertThrows(VfsException.AlreadyExists.class, () -> c.write(VfsPath.of("a.txt"), bytes("two"), 3, null, false));
      assertTrue(log.contains("PUT a.txt [conditional]"), "the first create tried the header: " + log);
      assertEquals("one", new String(objects.get("a.txt"), StandardCharsets.UTF_8), "the fallback checked and refused");
    }
  }

  @Test
  void aFallbackThatCannotReplayALargeStreamSaysSoAndTheRetryWorks() throws Exception {
    refuseConditional = true;
    try (VfsClient c = client()) {
      // 9 MiB: more than the client keeps in memory to be able to replay a create, so the data is streamed.
      byte[] big = new byte[9 * 1024 * 1024];
      assertThrows(VfsException.Unavailable.class, () -> c.write(VfsPath.of("big.bin"), new ByteArrayInputStream(big), big.length, null, false));
      assertFalse(objects.containsKey("big.bin"), "it asked for a retry, and nothing was written");
      c.write(VfsPath.of("big.bin"), new ByteArrayInputStream(big), big.length, null, false);
      assertEquals(big.length, objects.get("big.bin").length, "the retry checks first, then writes");
    }
  }

  @Test
  void whatTheStoreEchoesNeverReachesAnExceptionOrItsStackTrace() throws Exception {
    echoSecrets = true;
    try (VfsClient c = client()) {
      List<ThrowingCall> calls = List.of(
          c::probe,
          () -> c.list(VfsPath.ROOT, null, 10, null),
          () -> c.stat(VfsPath.of("x.txt")),
          () -> c.read(VfsPath.of("x.txt")).close(),
          () -> c.write(VfsPath.of("x.txt"), bytes("x"), 1, null, true),
          () -> c.delete(VfsPath.of("x.txt")));
      int n = 0;
      for (ThrowingCall call : calls) {
        VfsException e = assertThrows(VfsException.class, call::run);
        StringWriter w = new StringWriter();
        e.printStackTrace(new PrintWriter(w));
        String all = e + "\n" + w;
        for (String secret : List.of(SECRET, SESSION)) {
          assertFalse(all.contains(secret), "a secret is in: " + all);
        }
        // list, probe and write ask the store for a listing first, and the stub's answer to that carries the secrets
        if (n == 0 || n == 1 || n == 4) {
          assertTrue(e instanceof VfsException.AccessDenied, e.getClass().getSimpleName());
          assertTrue(all.contains("****"), "the secret was masked, not dropped silently: " + all);
        }
        assertEquals(null, e.getCause(), "no raw SDK exception in the cause chain");
        n++;
      }
    }
  }

  @FunctionalInterface
  private interface ThrowingCall {
    void run() throws Exception;
  }
}
