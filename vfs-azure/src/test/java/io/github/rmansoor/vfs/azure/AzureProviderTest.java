package io.github.rmansoor.vfs.azure;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.rmansoor.vfs.Capability;
import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsField;
import io.github.rmansoor.vfs.VfsPath;
import io.github.rmansoor.vfs.VfsProviders;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** What the provider says about itself and how it checks a connection. Needs no Docker. */
class AzureProviderTest {

  private final AzureProvider provider = new AzureProvider();
  private static final String KEY = "c29tZS1hY2NvdW50LWtleS12YWx1ZS0wMTIzNDU2Nzg5";

  private static VfsConnection connection(String auth, Map<String, String> settings) {
    return new VfsConnection("azure", "test", "a-container", VfsPath.ROOT, auth, settings);
  }

  @Test
  void itDescribesTheDataAccessConnectionTypeExactly() {
    assertEquals("azure", provider.type());
    assertEquals(List.of("sharedKey", "sas", "servicePrincipal"), provider.authMethods(), "sharedKey first: it is the default");
    assertEquals(Set.of(Capability.CONDITIONAL_CREATE), provider.capabilities());
    assertEquals(50_000L * (100L << 20), provider.maxObjectSize().getAsLong());
    Map<String, VfsField> byName = provider.fields().stream().collect(Collectors.toMap(VfsField::name, f -> f));
    assertEquals(Set.of("accountName", "sharedKey", "sasToken", "tenantId", "clientId", "clientSecret", "endpoint"), byName.keySet());
    for (String secret : List.of("sharedKey", "sasToken", "clientSecret")) {
      assertTrue(byName.get(secret).secret(), secret);
      assertTrue(byName.get(secret).required(), secret);
    }
    for (String setting : List.of("accountName", "tenantId", "clientId", "endpoint")) {
      assertFalse(byName.get(setting).secret(), setting);
    }
    assertEquals(Set.of("sharedKey"), byName.get("sharedKey").authMethods());
    assertEquals(Set.of("sas"), byName.get("sasToken").authMethods());
    assertEquals(Set.of("servicePrincipal"), byName.get("tenantId").authMethods());
    assertEquals(Set.of("servicePrincipal"), byName.get("clientId").authMethods());
    assertEquals(Set.of("servicePrincipal"), byName.get("clientSecret").authMethods());
    assertEquals(Set.of(), byName.get("accountName").authMethods(), "the account belongs to every method");
    assertTrue(byName.get("accountName").required());
    assertFalse(byName.get("endpoint").required());
    assertEquals(List.of(), provider.presets());
  }

  @Test
  void eachMethodNeedsItsOwnSecretAndSettings() {
    Map<String, String> account = Map.of("accountName", "myaccount");
    assertEquals(List.of(), provider.problems(connection("sharedKey", account), Map.of("sharedKey", KEY)));
    assertEquals(List.of(), provider.problems(connection(null, account), Map.of("sharedKey", KEY)), "no method: the default");
    assertFalse(provider.problems(connection("sharedKey", account), Map.of()).isEmpty());
    assertFalse(provider.problems(connection("sharedKey", Map.of()), Map.of("sharedKey", KEY)).isEmpty(), "the account name is required");

    assertEquals(List.of(), provider.problems(connection("sas", account), Map.of("sasToken", "sv=2024-11-04&sig=abc%2Bdef")));
    assertFalse(provider.problems(connection("sas", account), Map.of("sharedKey", KEY)).isEmpty(), "a sas connection needs a token, not a key");

    Map<String, String> sp = Map.of("accountName", "myaccount", "tenantId", "11111111-2222-3333-4444-555555555555",
        "clientId", "66666666-7777-8888-9999-000000000000");
    assertEquals(List.of(), provider.problems(connection("servicePrincipal", sp), Map.of("clientSecret", "a-client-secret-value")));
    assertFalse(provider.problems(connection("servicePrincipal", account), Map.of("clientSecret", "a-client-secret-value")).isEmpty(),
        "tenant and client id are required");
    assertFalse(provider.problems(connection("servicePrincipal", sp), Map.of()).isEmpty(), "the client secret is required");
    assertFalse(provider.problems(connection("password", account), Map.of("sharedKey", KEY)).isEmpty(), "an unknown method");
  }

  @Test
  void theConnectionIsCheckedWithoutRepeatingValues() {
    Map<String, String> secrets = Map.of("sharedKey", KEY);
    for (String bad : List.of("ftp://host/x", "file:///etc/passwd", "host-without-scheme", "http://user:pw-12345678@host:10000/acct",
        "https://acct.blob.core.windows.net/?sv=1&sig=SECRETSIG12345", "http://")) {
      Map<String, String> s = new HashMap<>(Map.of("accountName", "myaccount"));
      s.put("endpoint", bad);
      List<String> problems = provider.problems(connection("sharedKey", s), secrets);
      assertEquals(1, problems.size(), bad + " -> " + problems);
      assertFalse(problems.get(0).contains("pw-12345678") || problems.get(0).contains("SECRETSIG") || problems.get(0).contains(bad), problems.get(0));
    }
    for (String good : List.of("https://myaccount.blob.core.windows.net", "http://127.0.0.1:10000/devstoreaccount1", "https://x.blob.core.usgovcloudapi.net")) {
      Map<String, String> s = new HashMap<>(Map.of("accountName", "myaccount"));
      s.put("endpoint", good);
      assertEquals(List.of(), provider.problems(connection("sharedKey", s), secrets), good);
    }
    for (String name : List.of("UPPER", "ab", "has-dash", "x".repeat(25), "with space")) {
      assertEquals(1, provider.problems(connection("sharedKey", Map.of("accountName", name)), secrets).size(), "account " + name);
    }
    for (String container : List.of("a/b", "..", "a:b")) {
      VfsConnection c = new VfsConnection("azure", "n", container, VfsPath.ROOT, "sharedKey", Map.of("accountName", "myaccount"));
      assertEquals(1, provider.problems(c, secrets).size(), "container " + container);
    }
  }

  @Test
  void openDoesNoInputOutputForAnyMethodAndRefusesAnInvalidConnection() {
    Map<String, String> endpoint = Map.of("accountName", "myaccount", "endpoint", "http://127.0.0.1:9");
    VfsClient shared = assertDoesNotThrow(() -> provider.open(connection("sharedKey", endpoint), Map.of("sharedKey", KEY)));
    shared.close();
    VfsClient sas = assertDoesNotThrow(() -> provider.open(connection("sas", endpoint), Map.of("sasToken", "?sv=2024-11-04&sig=abc")));
    sas.close();
    Map<String, String> sp = new HashMap<>(endpoint);
    sp.put("endpoint", "https://127.0.0.1:9");
    sp.put("tenantId", "tenant-1");
    sp.put("clientId", "client-1");
    VfsClient principal = assertDoesNotThrow(() -> provider.open(connection("servicePrincipal", sp), Map.of("clientSecret", "a-client-secret-value")));
    principal.close();
    principal.close();
    IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> provider.open(connection("sharedKey", endpoint), Map.of()));
    assertFalse(e.getMessage().contains(KEY));
    assertThrows(IllegalArgumentException.class, () -> provider.open(VfsConnection.of("s3", "n", "c", Map.of()), Map.of()));
  }

  @Test
  void aServicePrincipalNeverUsesPlainHttp() {
    Map<String, String> sp = Map.of("accountName", "myaccount", "tenantId", "tenant-1", "clientId", "client-1", "endpoint", "http://127.0.0.1:10000/myaccount");
    List<String> problems = provider.problems(connection("servicePrincipal", sp), Map.of("clientSecret", "a-client-secret-value"));
    assertEquals(1, problems.size(), problems.toString());
    assertTrue(problems.get(0).contains("https"), problems.get(0));
    assertEquals(List.of(), provider.problems(connection("sharedKey", Map.of("accountName", "myaccount", "endpoint", "http://127.0.0.1:10000/myaccount")),
        Map.of("sharedKey", KEY)), "a key or a SAS may be used over http (an emulator)");
  }

  @Test
  void aClosedClientRefusesEveryCall() throws Exception {
    VfsClient client = provider.open(connection("sharedKey", Map.of("accountName", "myaccount", "endpoint", "http://127.0.0.1:9")), Map.of("sharedKey", KEY));
    client.close();
    assertThrows(IllegalStateException.class, client::probe);
    assertThrows(IllegalStateException.class, () -> client.list(VfsPath.ROOT, null, 10, null));
  }

  @Test
  void anUnreachableStoreIsUnavailableAndTheMessageHoldsNoSecret() throws Exception {
    try (VfsClient client = provider.open(connection("sharedKey", Map.of("accountName", "myaccount", "endpoint", "http://127.0.0.1:9")),
        Map.of("sharedKey", KEY))) {
      VfsException e = assertThrows(VfsException.Unavailable.class, client::probe);
      assertFalse(e.getMessage().contains(KEY));
    }
  }

  @Test
  void theServiceLoaderFindsIt() {
    assertEquals(AzureProvider.class, VfsProviders.of("azure").get().getClass());
  }
}
