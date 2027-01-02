package io.github.rmansoor.vfs.graph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.rmansoor.vfs.Capability;
import io.github.rmansoor.vfs.Scrubber;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsField;
import io.github.rmansoor.vfs.VfsPath;
import io.github.rmansoor.vfs.VfsProvider;
import io.github.rmansoor.vfs.VfsProviders;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.Signature;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The provider without Graph: its description, its checks, the clouds, the certificate and its client assertion. */
class GraphProviderTest {

  private final GraphProvider provider = new GraphProvider();

  private static VfsConnection connection(String drive, String method, Map<String, String> settings) throws Exception {
    return new VfsConnection(GraphProvider.TYPE, "t", drive, VfsPath.of("reports"), method, settings);
  }

  private static Map<String, String> settings(String... kv) {
    Map<String, String> m = new HashMap<>(GraphContractTest.settings());
    for (int i = 0; i < kv.length; i += 2) {
      m.put(kv[i], kv[i + 1]);
    }
    return m;
  }

  @Test
  void itIsFoundAndDescribesItself() throws Exception {
    VfsProvider p = VfsProviders.require("graph");
    assertTrue(p instanceof GraphProvider);
    assertEquals(List.of("secret", "certificate"), p.authMethods());
    assertEquals(Set.of(Capability.NATIVE_FOLDERS, Capability.CONDITIONAL_CREATE), p.capabilities());
    assertEquals(250L * 1024 * 1024 * 1024, p.maxObjectSize().getAsLong());
  }

  @Test
  void noSettingNamesAHost() {
    // the token may only go to Microsoft's endpoints of the chosen cloud, never to a host a connection names
    for (VfsField f : provider.fields()) {
      String n = f.name().toLowerCase();
      assertFalse(n.contains("endpoint") || n.contains("url") || n.contains("host") || n.contains("authority"), f.name());
    }
  }

  @Test
  void eachCloudHasMicrosoftsHttpsEndpoints() {
    for (String cloud : GraphProvider.CLOUDS) {
      GraphHttp.Endpoints e = GraphProvider.endpointsFor(cloud);
      assertEquals("https", e.login().getScheme(), cloud);
      assertEquals("https", e.graph().getScheme(), cloud);
      assertTrue(e.graph().getPath().equals("/v1.0"), cloud);
      assertFalse(e.plainHttpAllowed());
    }
    assertEquals(URI.create("https://graph.microsoft.com/v1.0"), GraphProvider.endpointsFor(null).graph());
    assertEquals("https://graph.microsoft.com/.default", GraphProvider.endpointsFor("global").scope());
    assertEquals(URI.create("https://login.microsoftonline.us"), GraphProvider.endpointsFor("usgov").login());
    assertEquals(URI.create("https://dod-graph.microsoft.us/v1.0"), GraphProvider.endpointsFor("usgov-dod").graph());
    assertEquals(URI.create("https://microsoftgraph.chinacloudapi.cn/v1.0"), GraphProvider.endpointsFor("china").graph());
  }

  @Test
  void aGoodConnectionHasNoProblems() throws Exception {
    assertEquals(List.of(), provider.problems(connection(GraphStub.DRIVE, "secret", settings()),
        Map.of("clientSecret", GraphStub.CLIENT_SECRET)));
    assertEquals(List.of(), provider.problems(connection("b!Ab-_09", "secret", settings("tenant", "contoso.onmicrosoft.com",
        "cloud", "usgov")), Map.of("clientSecret", GraphStub.CLIENT_SECRET)));
    assertEquals(List.of(), provider.problems(connection(GraphStub.DRIVE, "certificate", settings()),
        Map.of("certificate", TestCertificates.good().pem())));
  }

  @Test
  void problemsNameTheFieldAndNoValue() throws Exception {
    String secret = "secret-value-never-repeated-0123";
    Map<String, String> s = Map.of("clientSecret", secret);
    for (var bad : List.of(
        Map.entry(connection("a/b", "secret", settings()), "drive id"),
        Map.entry(connection("b!x?y", "secret", settings()), "drive id"),
        Map.entry(connection(GraphStub.DRIVE, "secret", settings("tenant", "common")), "'tenant'"),
        Map.entry(connection(GraphStub.DRIVE, "secret", settings("tenant", "Organizations")), "'tenant'"),
        Map.entry(connection(GraphStub.DRIVE, "secret", settings("tenant", "not a tenant")), "'tenant'"),
        Map.entry(connection(GraphStub.DRIVE, "secret", settings("clientId", "my-app")), "'clientId'"),
        Map.entry(connection(GraphStub.DRIVE, "secret", settings("cloud", "mars")), "'cloud'"))) {
      List<String> problems = provider.problems(bad.getKey(), s);
      assertEquals(1, problems.size(), String.valueOf(problems));
      assertTrue(problems.get(0).contains(bad.getValue()), problems.get(0));
      for (String v : List.of("a/b", "x?y", "not a tenant", "my-app", "mars", secret)) {
        assertFalse(problems.get(0).contains(v), problems.get(0));
      }
    }
    assertFalse(provider.problems(connection(GraphStub.DRIVE, "secret", settings()), Map.of()).isEmpty(), "the secret is required");
    assertFalse(provider.problems(connection(GraphStub.DRIVE, "certificate", settings()), s).isEmpty(),
        "a client secret is not a certificate");
  }

  @Test
  void aCertificateThatCantBeUsedIsAProblemThatRepeatsNothing() throws Exception {
    TestCertificates.KeyAndCertificate good = TestCertificates.good();
    TestCertificates.KeyAndCertificate other = TestCertificates.other();
    String key = TestCertificates.pem("PRIVATE KEY", good.key().getEncoded());
    String cert = TestCertificates.pem("CERTIFICATE", good.certificate().getEncoded());
    String otherCert = TestCertificates.pem("CERTIFICATE", other.certificate().getEncoded());
    Map<String, String> cases = Map.of(
        "not a pem at all, long enough", "must hold the private key",
        key, "must hold the certificate",
        cert, "must hold the private key",
        key + otherCert, "doesn't belong to its certificate",
        key.replace("PRIVATE KEY", "RSA PRIVATE KEY") + cert, "PKCS #1",
        key.replace("PRIVATE KEY", "ENCRYPTED PRIVATE KEY") + cert, "encrypted",
        "-----BEGIN PRIVATE KEY-----\nAAAA\n-----END PRIVATE KEY-----\n" + cert, "isn't an RSA key");
    for (var c : cases.entrySet()) {
      List<String> problems = provider.problems(connection(GraphStub.DRIVE, "certificate", settings()), Map.of("certificate", c.getKey()));
      assertEquals(1, problems.size(), String.valueOf(problems));
      assertTrue(problems.get(0).startsWith("'certificate' ") && problems.get(0).contains(c.getValue()), problems.get(0));
      Scrubber scrubber = Scrubber.of(List.of(c.getKey()));
      assertEquals(scrubber.scrub(problems.get(0)), problems.get(0), "no part of the PEM in the text");
      assertThrows(IllegalArgumentException.class, () -> provider.open(connection(GraphStub.DRIVE, "certificate", settings()),
          Map.of("certificate", c.getKey())));
    }
  }

  @Test
  void openSignsInAndAnUnreachableServiceIsUnavailable() throws Exception {
    GraphHttp.Endpoints nowhere = new GraphHttp.Endpoints(URI.create("http://127.0.0.1:1"), URI.create("http://127.0.0.1:1/v1.0"));
    GraphProvider p = new GraphProvider(nowhere, GraphHttp.Tuning.DEFAULT.withSleeper(ms -> { }));
    VfsException.Unavailable e = assertThrows(VfsException.Unavailable.class,
        () -> p.open(connection(GraphStub.DRIVE, "secret", settings()), Map.of("clientSecret", GraphStub.CLIENT_SECRET)));
    assertFalse(e.getMessage().contains(GraphStub.CLIENT_SECRET));
  }

  @Test
  void theClientAssertionIsWhatEntraAsksFor() throws Exception {
    TestCertificates.KeyAndCertificate tc = TestCertificates.good();
    Certificates.KeyAndCertificate kc = Certificates.parse(tc.pem());
    String audience = "https://login.microsoftonline.com/" + GraphStub.TENANT + "/oauth2/v2.0/token";
    Instant now = Instant.parse("2027-01-01T10:00:00Z");
    String jwt = Certificates.assertion(kc, GraphStub.CLIENT_ID, audience, now);
    String[] parts = jwt.split("\\.");
    assertEquals(3, parts.length);
    Map<String, Object> header = Json.object(new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8));
    Map<String, Object> claims = Json.object(new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8));
    assertEquals("RS256", header.get("alg"));
    assertEquals("JWT", header.get("typ"));
    String x5t = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-1").digest(tc.certificate().getEncoded()));
    assertEquals(x5t, header.get("x5t"));
    assertEquals(audience, claims.get("aud"));
    assertEquals(GraphStub.CLIENT_ID, claims.get("iss"));
    assertEquals(GraphStub.CLIENT_ID, claims.get("sub"));
    assertEquals(now.getEpochSecond(), claims.get("nbf"));
    assertEquals(now.getEpochSecond() + 600, claims.get("exp"));
    assertTrue(claims.get("jti") instanceof String);
    Signature v = Signature.getInstance("SHA256withRSA");
    v.initVerify(tc.certificate().getPublicKey());
    v.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
    assertTrue(v.verify(Base64.getUrlDecoder().decode(parts[2])));
    assertTrue(!jwt.equals(Certificates.assertion(kc, GraphStub.CLIENT_ID, audience, now)), "a new jti each time");
  }

  @Test
  void pathSegmentsAreEncodedForGraph() {
    assertEquals("with%20space.txt", GraphHttp.encodeSegment("with space.txt"));
    assertEquals("plus%2Bname.txt", GraphHttp.encodeSegment("plus+name.txt"));
    assertEquals("amp%26name%3D1.txt", GraphHttp.encodeSegment("amp&name=1.txt"));
    assertEquals("b%21drive", GraphHttp.encodeSegment("b!drive"));
    assertEquals("a%2Fb", GraphHttp.encodeSegment("a/b"));
    assertEquals("%C3%BC", GraphHttp.encodeSegment("ü"));
    assertEquals("star%2A~", GraphHttp.encodeSegment("star*~"));
  }

  @Test
  void jsonReadsWhatGraphSends() {
    Map<String, Object> j = Json.object("{\"a\":[1,2.5,true,false,null],\"b\":{\"c\":\"\\u00fc\\n\\\"x\\\"\"},\"@odata.nextLink\":\"h\"}");
    assertEquals(List.of(1L, 2.5, true, false), ((List<?>) j.get("a")).subList(0, 4));
    assertEquals("ü\n\"x\"", ((Map<?, ?>) j.get("b")).get("c"));
    assertEquals("\"a\\\\b\\u0001\"", Json.quote("a\\b\u0001"));
    for (String bad : List.of("", "{", "{\"a\":}", "[1,]", "{\"a\":1} x", "nul", "\"open", "[".repeat(100) + "]".repeat(100))) {
      assertThrows(IllegalArgumentException.class, () -> Json.parse(bad), bad);
    }
  }
}
