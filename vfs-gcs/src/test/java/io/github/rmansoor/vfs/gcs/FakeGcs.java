package io.github.rmansoor.vfs.gcs;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.Signature;
import java.time.Duration;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

/**
 * One fake-gcs-server container for the whole test run, started on first use, and a token endpoint of our own.
 *
 * <p>fake-gcs-server does not check credentials. So that a wrong key is refused somewhere, the service account keys of
 * the tests name a local token endpoint ({@code token_uri}), which accepts a token request only when its JWT is signed
 * by the test's own key: the SDK's real sign-in path, with a refusal where Google's would be. The keys are generated
 * for each run and are worthless outside it.</p>
 *
 * <p>Without Docker the tests that need it are skipped, unless {@code -Dvfs.emulators.required=true} is given (CI does),
 * and then they fail.</p>
 */
final class FakeGcs {
  static final String IMAGE = "fsouza/fake-gcs-server:1.56.1";
  static final String BUCKET = "vfs-kit";
  static final String PROJECT = "vfs-test";

  private static GenericContainer<?> container;
  private static String failure;
  private static HttpServer tokens;
  private static KeyPair good;
  static final AtomicInteger TOKENS_ISSUED = new AtomicInteger();
  static final AtomicInteger TOKENS_REFUSED = new AtomicInteger();

  private FakeGcs() {
  }

  /** The emulator's address; skips the test (or fails it, when emulators are required) without Docker. */
  static synchronized String endpoint() {
    if (container == null && failure == null) {
      try {
        boolean docker = DockerClientFactory.instance().isDockerAvailable();
        if (!docker && Boolean.getBoolean("vfs.emulators.required")) {
          throw new IllegalStateException("Docker is required (vfs.emulators.required=true) and is not available.");
        }
        assumeTrue(docker, "Docker is not available: the GCS tests are skipped.");
        GenericContainer<?> c = new GenericContainer<>(DockerImageName.parse(IMAGE))
            .withCommand("-scheme", "http", "-port", "4443", "-backend", "memory", "-log-level", "warn")
            .withExposedPorts(4443)
            .waitingFor(Wait.forHttp("/storage/v1/b").forPort(4443).withStartupTimeout(Duration.ofMinutes(3)));
        c.start();
        container = c;
        String base = base();
        // the address that the emulator writes into the upload URLs it hands out
        send("PUT", base + "/_internal/config", "{\"externalUrl\":\"" + base + "\"}");
        send("POST", base + "/storage/v1/b?project=" + PROJECT, "{\"name\":\"" + BUCKET + "\"}");
        startTokens();
      } catch (RuntimeException | Error | IOException | InterruptedException e) {
        failure = "fake-gcs-server could not be started: " + e;
        if (Boolean.getBoolean("vfs.emulators.required")) {
          throw new IllegalStateException(failure, e);
        }
      }
    }
    assumeTrue(container != null, failure);
    return base();
  }

  private static String base() {
    return "http://" + container.getHost() + ":" + container.getMappedPort(4443);
  }

  static String send(String method, String url, String json) throws IOException, InterruptedException {
    HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "application/json");
    b.method(method, json == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json));
    HttpResponse<String> r = HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString());
    if (r.statusCode() >= 300 && r.statusCode() != 409) {
      throw new IOException(method + " " + url + " answered " + r.statusCode() + ": " + r.body());
    }
    return r.body();
  }

  // --------------------------------------------------------------------------------------- keys and tokens

  static KeyPair newKeyPair() {
    try {
      KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
      g.initialize(2048);
      return g.generateKeyPair();
    } catch (java.security.GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }

  private static void startTokens() throws IOException {
    good = newKeyPair();
    tokens = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    tokens.createContext("/token", x -> {
      String form = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
      String assertion = null;
      for (String pair : form.split("&")) {
        if (pair.startsWith("assertion=")) {
          assertion = URLDecoder.decode(pair.substring(10), StandardCharsets.UTF_8);
        }
      }
      boolean ok = assertion != null && verify(assertion, good.getPublic());
      String body = ok
          ? "{\"access_token\":\"fake-access-token-" + UUID.randomUUID() + "\",\"expires_in\":3600,\"token_type\":\"Bearer\"}"
          : "{\"error\":\"invalid_grant\",\"error_description\":\"Invalid JWT Signature.\"}";
      (ok ? TOKENS_ISSUED : TOKENS_REFUSED).incrementAndGet();
      byte[] b = body.getBytes(StandardCharsets.UTF_8);
      x.getResponseHeaders().add("Content-Type", "application/json");
      x.sendResponseHeaders(ok ? 200 : 400, b.length);
      x.getResponseBody().write(b);
      x.close();
    });
    tokens.start();
  }

  private static boolean verify(String jwt, PublicKey key) {
    String[] parts = jwt.split("\\.");
    if (parts.length != 3) {
      return false;
    }
    try {
      Signature s = Signature.getInstance("SHA256withRSA");
      s.initVerify(key);
      s.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
      return s.verify(Base64.getUrlDecoder().decode(parts[2]));
    } catch (java.security.GeneralSecurityException | IllegalArgumentException e) {
      return false;
    }
  }

  /** The service account key that the token endpoint accepts. */
  static String goodKey() {
    endpoint();
    return keyJson(good, "good-key-id-0123456789");
  }

  /** A well-formed service account key that the token endpoint refuses: another private key. */
  static String wrongKey() {
    endpoint();
    return keyJson(newKeyPair(), "wrong-key-id-9876543210");
  }

  static String keyJson(KeyPair pair, String keyId) {
    return keyJson(pair, keyId, "http://127.0.0.1:" + tokens.getAddress().getPort() + "/token");
  }

  static String keyJson(KeyPair pair, String keyId, String tokenUri) {
    String pem = "-----BEGIN PRIVATE KEY-----\n"
        + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(pair.getPrivate().getEncoded())
        + "\n-----END PRIVATE KEY-----\n";
    return "{\"type\":\"service_account\",\"project_id\":\"" + PROJECT + "\",\"private_key_id\":\"" + keyId + "\","
        + "\"private_key\":" + jsonString(pem) + ",\"client_email\":\"kit@" + PROJECT + ".iam.gserviceaccount.com\","
        + "\"client_id\":\"100000000000000000001\",\"token_uri\":\"" + tokenUri + "\"}";
  }

  private static String jsonString(String s) {
    return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
  }

  static String uniquePrefix(String base) {
    return base + "/" + UUID.randomUUID();
  }

  /** Deletes every object under a prefix. */
  static void deleteAll(String prefix) {
    try {
      String token = null;
      do {
        String url = base() + "/storage/v1/b/" + BUCKET + "/o?prefix=" + URLEncoder.encode(prefix + "/", StandardCharsets.UTF_8)
            + (token == null ? "" : "&pageToken=" + URLEncoder.encode(token, StandardCharsets.UTF_8));
        String body = send("GET", url, null);
        Matcher m = Pattern.compile("\"name\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(body);
        while (m.find()) {
          String name = m.group(1).replace("\\u0026", "&").replace("\\\"", "\"").replace("\\\\", "\\");
          if (name.equals(BUCKET)) {
            continue;
          }
          HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(base() + "/storage/v1/b/" + BUCKET + "/o/"
              + URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20"))).DELETE().build(), HttpResponse.BodyHandlers.discarding());
        }
        Matcher t = Pattern.compile("\"nextPageToken\"\\s*:\\s*\"([^\"]*)\"").matcher(body);
        token = t.find() ? t.group(1) : null;
      } while (token != null);
    } catch (IOException | InterruptedException e) {
      throw new IllegalStateException(e);
    }
  }
}
