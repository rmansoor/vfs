package io.github.rmansoor.vfs.s3;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.rmansoor.vfs.Capability;
import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsField;
import io.github.rmansoor.vfs.VfsPath;
import io.github.rmansoor.vfs.VfsPreset;
import io.github.rmansoor.vfs.VfsProviders;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** What the provider says about itself and how it checks a connection. Needs no Docker. */
class S3ProviderTest {

  private final S3Provider provider = new S3Provider();

  private static VfsConnection connection(String auth, Map<String, String> settings) {
    return new VfsConnection("s3", "test", "a-bucket", VfsPath.ROOT, auth, settings);
  }

  @Test
  void itDescribesTheDataAccessConnectionTypeExactly() {
    assertEquals("s3", provider.type());
    assertEquals(List.of("keys", "iam"), provider.authMethods(), "keys first: it is the default");
    assertEquals(Set.of(Capability.CONDITIONAL_CREATE), provider.capabilities());
    assertEquals(5L << 30, provider.maxObjectSize().getAsLong());
    Map<String, VfsField> byName = provider.fields().stream().collect(Collectors.toMap(VfsField::name, f -> f));
    assertEquals(Set.of("accessKey", "secretKey", "sessionToken", "region", "endpoint", "pathStyleAccess"), byName.keySet());
    assertFalse(byName.get("accessKey").secret());
    assertTrue(byName.get("secretKey").secret());
    assertTrue(byName.get("sessionToken").secret());
    assertTrue(byName.get("secretKey").required());
    assertFalse(byName.get("sessionToken").required());
    for (String name : List.of("accessKey", "secretKey", "sessionToken")) {
      assertEquals(Set.of("keys"), byName.get(name).authMethods(), name + " belongs to the keys method only");
    }
    assertEquals(List.of("true", "false"), byName.get("pathStyleAccess").choices());
  }

  @Test
  void thePresetsAreTheSixStoresOfTheCloudConnections() {
    Map<String, VfsPreset> byKey = provider.presets().stream().collect(Collectors.toMap(VfsPreset::key, p -> p));
    assertEquals(Set.of("minio", "wasabi", "r2", "b2", "ibm", "oci"), byKey.keySet());
    assertEquals("http://{host}:9000", byKey.get("minio").settings().get("endpoint"));
    assertEquals("true", byKey.get("minio").settings().get("pathStyleAccess"));
    assertEquals("https://s3.{region}.wasabisys.com", byKey.get("wasabi").settings().get("endpoint"));
    assertEquals("false", byKey.get("wasabi").settings().get("pathStyleAccess"));
    assertEquals("https://{account}.r2.cloudflarestorage.com", byKey.get("r2").settings().get("endpoint"));
    assertEquals("auto", byKey.get("r2").settings().get("region"));
    assertEquals("https://s3.{region}.backblazeb2.com", byKey.get("b2").settings().get("endpoint"));
    assertEquals("us-west-004", byKey.get("b2").settings().get("region"));
    assertEquals("https://s3.{region}.cloud-object-storage.appdomain.cloud", byKey.get("ibm").settings().get("endpoint"));
    assertEquals("us-south", byKey.get("ibm").settings().get("region"));
    assertEquals("https://{namespace}.compat.objectstorage.{region}.oraclecloud.com", byKey.get("oci").settings().get("endpoint"));
    assertEquals("true", byKey.get("oci").settings().get("pathStyleAccess"));
    Set<String> fieldNames = provider.fields().stream().map(VfsField::name).collect(Collectors.toSet());
    for (VfsPreset p : provider.presets()) {
      assertTrue(fieldNames.containsAll(p.settings().keySet()), p.key() + " fills fields that exist");
    }
  }

  @Test
  void aPresetEndpointStillHoldingAPlaceholderIsAProblemUntilItIsFilledIn() {
    Map<String, String> settings = new HashMap<>(provider.presets().get(0).settings());
    settings.put("accessKey", "AKIAEXAMPLE");
    List<String> problems = provider.problems(connection("keys", settings), Map.of("secretKey", "a-secret-key-value"));
    assertEquals(1, problems.size(), problems.toString());
    assertTrue(problems.get(0).contains("placeholder"), problems.get(0));
    settings.put("endpoint", "http://minio.internal:9000");
    assertEquals(List.of(), provider.problems(connection("keys", settings), Map.of("secretKey", "a-secret-key-value")));
  }

  @Test
  void theConnectionIsCheckedWithoutContactingTheStoreAndWithoutRepeatingValues() {
    Map<String, String> secrets = Map.of("secretKey", "a-secret-key-value");
    Map<String, String> ok = Map.of("accessKey", "AKIAEXAMPLE");
    assertEquals(List.of(), provider.problems(connection("keys", ok), secrets));
    assertEquals(List.of(), provider.problems(connection(null, ok), secrets), "no method: the default, keys");

    assertFalse(provider.problems(connection("keys", ok), Map.of()).isEmpty(), "keys need the secret key");
    assertFalse(provider.problems(connection("keys", Map.of()), secrets).isEmpty(), "keys need the access key");
    assertEquals(List.of(), provider.problems(connection("iam", Map.of()), Map.of()), "iam needs no key at all");
    assertFalse(provider.problems(connection("password", ok), secrets).isEmpty(), "an unknown method");

    for (String bad : List.of("ftp://host/x", "file:///etc/passwd", "host-without-scheme", "http://user:pw-12345678@host:9000", "http://")) {
      Map<String, String> s = new HashMap<>(ok);
      s.put("endpoint", bad);
      List<String> problems = provider.problems(connection("keys", s), secrets);
      assertEquals(1, problems.size(), bad + " -> " + problems);
      assertFalse(problems.get(0).contains("pw-12345678") || problems.get(0).contains(bad), "a message repeats no value: " + problems.get(0));
    }
    for (String good : List.of("https://s3.eu-west-1.amazonaws.com", "http://127.0.0.1:9000", "https://host.example/")) {
      Map<String, String> s = new HashMap<>(ok);
      s.put("endpoint", good);
      assertEquals(List.of(), provider.problems(connection("keys", s), secrets), good);
    }
    Map<String, String> badRegion = new HashMap<>(ok);
    badRegion.put("region", "us east/1");
    assertEquals(1, provider.problems(connection("keys", badRegion), secrets).size());
    Map<String, String> badStyle = new HashMap<>(ok);
    badStyle.put("pathStyleAccess", "yes");
    assertEquals(1, provider.problems(connection("keys", badStyle), secrets).size());

    for (String bucket : List.of("a/b", "..", "a:b")) {
      VfsConnection c = new VfsConnection("s3", "n", bucket, VfsPath.ROOT, "keys", ok);
      assertEquals(1, provider.problems(c, secrets).size(), "bucket " + bucket);
    }
    assertEquals(1, provider.problems(new VfsConnection("s3", "n", " ", VfsPath.ROOT, "keys", ok), secrets).size());
  }

  @Test
  void openDoesNoInputOutputAndRefusesAnInvalidConnection() {
    Map<String, String> settings = Map.of("accessKey", "AKIAEXAMPLE", "endpoint", "http://127.0.0.1:9");   // nothing listens on port 9
    VfsClient client = assertDoesNotThrow(() -> provider.open(connection("keys", settings), Map.of("secretKey", "a-secret-key-value")));
    assertNotNull(client);
    client.close();
    client.close();
    IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
        () -> provider.open(connection("keys", settings), Map.of()));
    assertFalse(e.getMessage().contains("AKIAEXAMPLE"));
    assertThrows(IllegalArgumentException.class, () -> provider.open(VfsConnection.of("azure", "n", "c", Map.of()), Map.of()));
  }

  @Test
  void aClosedClientRefusesEveryCall() throws Exception {
    VfsClient client = provider.open(connection("keys", Map.of("accessKey", "AKIAEXAMPLE", "endpoint", "http://127.0.0.1:9")),
        Map.of("secretKey", "a-secret-key-value"));
    client.close();
    assertThrows(IllegalStateException.class, client::probe);
    assertThrows(IllegalStateException.class, () -> client.list(VfsPath.ROOT, null, 10, null));
  }

  @Test
  void anUnreachableStoreIsUnavailableAndTheMessageHoldsNoSecret() throws Exception {
    String secret = "a-secret-key-value";
    try (VfsClient client = provider.open(connection("keys", Map.of("accessKey", "AKIAEXAMPLE", "endpoint", "http://127.0.0.1:9")),
        Map.of("secretKey", secret))) {
      io.github.rmansoor.vfs.VfsException e = assertThrows(io.github.rmansoor.vfs.VfsException.Unavailable.class, client::probe);
      assertFalse(e.getMessage().contains(secret));
    }
  }

  @Test
  void theServiceLoaderFindsIt() {
    assertTrue(VfsProviders.of("s3").isPresent());
    assertEquals(S3Provider.class, VfsProviders.of("s3").get().getClass());
  }
}
