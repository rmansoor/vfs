package io.github.rmansoor.vfs.azure;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** A stub store whose errors repeat what it was sent: nothing of that may reach an exception. Needs no Docker. */
class AzureStubServerTest {

  /** A base64 value, as an account key is. */
  private static final String KEY = "c3R1Yi1hY2NvdW50LWtleS0wMTIzNDU2Nzg5LXN0dWI=";
  private static final String SAS = "sv=2024-11-04&ss=b&sig=stubSignature0123456789%2BXYZ%3D&se=2030-01-01T00%3A00%3A00Z";

  private HttpServer server;

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", x -> {
      x.getRequestBody().readAllBytes();
      String text = "<Error><Code>AuthenticationFailed</Code><Message>Server failed to authenticate the request. "
          + "The key " + KEY + " and the signature stubSignature0123456789+XYZ= and the query " + SAS.replace("&", "&amp;") + " were refused.</Message></Error>";
      byte[] b = text.getBytes(StandardCharsets.UTF_8);
      x.getResponseHeaders().add("Content-Type", "application/xml");
      x.getResponseHeaders().add("x-ms-error-code", "AuthenticationFailed");
      boolean head = x.getRequestMethod().equals("HEAD");
      x.sendResponseHeaders(403, head ? -1 : b.length);
      if (!head) {
        x.getResponseBody().write(b);
      }
      x.close();
    });
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private VfsClient client(String method, Map<String, String> secrets) throws VfsException {
    VfsConnection c = new VfsConnection("azure", "stub", "box", VfsPath.ROOT, method,
        Map.of("accountName", "stubaccount", "endpoint", "http://127.0.0.1:" + server.getAddress().getPort() + "/stubaccount"));
    return new AzureProvider().open(c, secrets);
  }

  @FunctionalInterface
  private interface ThrowingCall {
    void run() throws Exception;
  }

  private void checkEveryCall(VfsClient c, List<String> secrets) {
    List<ThrowingCall> calls = List.of(
        c::probe,
        () -> c.list(VfsPath.ROOT, null, 10, null),
        () -> c.stat(VfsPath.of("x.txt")),
        () -> c.read(VfsPath.of("x.txt")).close(),
        () -> c.write(VfsPath.of("x.txt"), new ByteArrayInputStream(new byte[] {1}), 1, null, true),
        () -> c.mkdir(VfsPath.of("d")),
        () -> c.delete(VfsPath.of("x.txt")));
    boolean first = true;
    for (ThrowingCall call : calls) {
      VfsException e = assertThrows(VfsException.class, call::run);
      assertTrue(e instanceof VfsException.AccessDenied, e.getClass().getSimpleName() + ": " + e.getMessage());
      StringWriter w = new StringWriter();
      e.printStackTrace(new PrintWriter(w));
      String all = e + "\n" + w;
      for (String secret : secrets) {
        assertFalse(all.contains(secret), "a secret is in: " + all);
      }
      assertEquals(null, e.getCause(), "no raw SDK exception in the cause chain");
      if (first) {
        assertTrue(all.contains("****"), "the store's echo reached the message and was masked, not simply absent: " + all);
        first = false;
      }
    }
  }

  @Test
  void aSharedKeyEchoedByTheStoreNeverReachesAnException() throws Exception {
    try (VfsClient c = client("sharedKey", Map.of("sharedKey", KEY))) {
      checkEveryCall(c, List.of(KEY));
    }
  }

  @Test
  void aSasSignatureEchoedByTheStoreNeverReachesAnException() throws Exception {
    try (VfsClient c = client("sas", Map.of("sasToken", "?" + SAS))) {
      checkEveryCall(c, List.of("stubSignature0123456789%2BXYZ%3D", "stubSignature0123456789+XYZ=", SAS));
    }
  }
}
