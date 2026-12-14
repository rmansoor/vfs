package io.github.rmansoor.vfs.gcs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.rmansoor.vfs.Capability;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsField;
import io.github.rmansoor.vfs.VfsPath;
import io.github.rmansoor.vfs.VfsProviders;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** What the provider says about itself, and which keys it takes. Needs no Docker. */
class GcsProviderTest {

  private final GcsProvider provider = new GcsProvider();

  private static VfsConnection connection(Map<String, String> settings) {
    return new VfsConnection("gcs", "test", "a-bucket", VfsPath.ROOT, null, settings);
  }

  /** A service account key with a generated private key, whose token endpoint is never called here. */
  private static String serviceAccountKey() {
    String json = FakeGcs.keyJson(FakeGcs.newKeyPair(), "unit-key-id-0123456789", "http://127.0.0.1:9/token");
    return json;
  }

  @Test
  void itDescribesTheDataAccessConnectionTypeExactly() {
    assertEquals("gcs", provider.type());
    assertEquals(List.of("serviceAccount"), provider.authMethods());
    assertEquals(Set.of(Capability.CONDITIONAL_CREATE), provider.capabilities());
    assertEquals(5L << 40, provider.maxObjectSize().getAsLong());
    Map<String, VfsField> byName = provider.fields().stream().collect(Collectors.toMap(VfsField::name, f -> f));
    assertEquals(Set.of("serviceAccountKey", "endpoint"), byName.keySet());
    assertTrue(byName.get("serviceAccountKey").secret());
    assertTrue(byName.get("serviceAccountKey").required());
    assertEquals(VfsField.Type.TEXT, byName.get("serviceAccountKey").type(), "a multi-line JSON key");
    assertFalse(byName.get("endpoint").secret());
    assertEquals(List.of(), provider.presets());
  }

  @Test
  void onlyAServiceAccountKeyIsTakenAndNoMessageRepeatsTheFile() throws Exception {
    assertEquals(List.of(), provider.problems(connection(Map.of()), Map.of("serviceAccountKey", serviceAccountKey())));

    // An "external account" file makes Google's general loader fetch a URL or run a command on the server.
    String external = "{\"type\":\"external_account\",\"audience\":\"//iam.googleapis.com/x\",\"subject_token_type\":\"urn:ietf:params:oauth:token-type:jwt\","
        + "\"token_url\":\"https://sts.googleapis.com/v1/token\",\"credential_source\":{\"executable\":{\"command\":\"/bin/sh -c 'touch /tmp/pwned-0123456789'\"}}}";
    String user = "{\"type\":\"authorized_user\",\"client_id\":\"x\",\"client_secret\":\"user-secret-0123456789\",\"refresh_token\":\"refresh-0123456789\"}";
    for (String bad : List.of(external, user, "not json at all 0123456789", "{}")) {
      List<String> problems = provider.problems(connection(Map.of()), Map.of("serviceAccountKey", bad));
      assertEquals(1, problems.size(), problems.toString());
      assertTrue(problems.get(0).contains("isn't a Google service account key"), problems.get(0));
      assertFalse(problems.get(0).contains("0123456789"), "the message repeats nothing of the file");
      VfsException e = assertThrows(VfsException.AccessDenied.class, () -> provider.open(connection(Map.of()), Map.of("serviceAccountKey", bad)));
      assertFalse(e.getMessage().contains("0123456789"));
    }
    assertFalse(new java.io.File("/tmp/pwned-0123456789").exists(), "no command of an external account file ran");
    assertFalse(provider.problems(connection(Map.of()), Map.of()).isEmpty(), "the key is required");
  }

  @Test
  void theConnectionIsCheckedWithoutRepeatingValues() {
    Map<String, String> secrets = Map.of("serviceAccountKey", serviceAccountKey());
    for (String bad : List.of("ftp://host/x", "host-without-scheme", "http://user:pw-12345678@host:4443", "https://h/?token=SECRET123", "http://")) {
      List<String> problems = provider.problems(connection(Map.of("endpoint", bad)), secrets);
      assertEquals(1, problems.size(), bad + " -> " + problems);
      assertFalse(problems.get(0).contains("pw-12345678") || problems.get(0).contains("SECRET123") || problems.get(0).contains(bad));
    }
    assertEquals(List.of(), provider.problems(connection(Map.of("endpoint", "http://127.0.0.1:4443")), secrets));
    for (String bucket : List.of("a/b", "..", "a:b")) {
      assertEquals(1, provider.problems(new VfsConnection("gcs", "n", bucket, VfsPath.ROOT, null, Map.of()), secrets).size(), bucket);
    }
  }

  @Test
  void openDoesNoInputOutputAndAClosedClientRefusesEveryCall() throws Exception {
    var client = provider.open(connection(Map.of("endpoint", "http://127.0.0.1:9")), Map.of("serviceAccountKey", serviceAccountKey()));
    client.close();
    client.close();
    assertThrows(IllegalStateException.class, client::probe);
    assertThrows(IllegalArgumentException.class, () -> provider.open(VfsConnection.of("s3", "n", "c", Map.of()), Map.of()));
  }

  @Test
  void theClientMasksThePrivateKeyInEveryFormAMessageCouldHoldIt() throws Exception {
    java.security.KeyPair pair = FakeGcs.newKeyPair();
    String json = FakeGcs.keyJson(pair, "masked-key-id-0123456789", "http://127.0.0.1:9/token");
    String b64 = java.util.Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded());
    try (var client = (GcsVfsClient) provider.open(connection(Map.of("endpoint", "http://127.0.0.1:9")), Map.of("serviceAccountKey", json))) {
      var s = client.scrubber();
      assertEquals("****", s.scrub(b64), "the whole key");
      String line = b64.substring(64, 128);
      assertEquals("****", s.scrub(line), "one line of its PEM form, as a stack trace of a parser might show it");
      assertEquals("****", s.scrub("masked-key-id-0123456789"), "the key id");
      assertEquals("****", s.scrub(json), "the whole file");
    }
  }

  @Test
  void theServiceLoaderFindsIt() {
    assertEquals(GcsProvider.class, VfsProviders.of("gcs").get().getClass());
  }
}
