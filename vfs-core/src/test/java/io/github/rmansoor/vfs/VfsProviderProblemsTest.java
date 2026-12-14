package io.github.rmansoor.vfs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.rmansoor.vfs.testing.TestProviders;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** {@link VfsProvider#problems}: what a host learns about a connection before it opens it. */
class VfsProviderProblemsTest {

  private final VfsProvider fake = new TestProviders.Fake();

  private static VfsConnection conn(String auth, Map<String, String> settings) {
    return new VfsConnection("fake", "c1", "bucket", VfsPath.ROOT, auth, settings);
  }

  @Test
  void aCompleteConnectionHasNoProblems() {
    assertEquals(List.of(), fake.problems(conn(null, Map.of("region", "eu", "accessKey", "AKIA", "port", "9000", "pathStyle", "true", "mode", "safe")),
      Map.of("secretKey", "s3cr3t-value")));
  }

  @Test
  void theDefaultMethodIsTheFirstAndItsFieldsAreRequired() {
    List<String> p = fake.problems(conn(null, Map.of("region", "eu")), Map.of());
    assertEquals(List.of("'accessKey' is required for keys.", "'secretKey' is required for keys."), p);
  }

  @Test
  void fieldsOfAnotherMethodDoNotApply() {
    assertEquals(List.of(), fake.problems(conn("iam", Map.of("region", "eu")), Map.of()));
    assertEquals(List.of("'region' is required."), fake.problems(conn("iam", Map.of()), Map.of()));
  }

  @Test
  void anUnknownMethodIsReported() {
    List<String> p = fake.problems(conn("magic", Map.of("region", "eu")), Map.of());
    assertTrue(p.get(0).contains("'magic' is not an authentication method") && p.get(0).contains("[keys, iam]"), p.toString());
  }

  @Test
  void valuesAreCheckedAgainstTheirType() {
    List<String> p = fake.problems(conn("iam", Map.of("region", "eu", "port", "ninety", "pathStyle", "yes", "mode", "turbo")), Map.of());
    assertEquals(List.of("'port' must be a whole number.", "'pathStyle' must be true or false.", "'mode' must be one of [fast, safe]."), p.stream().sorted(
      java.util.Comparator.comparing(s -> List.of("port", "pathStyle", "mode").indexOf(s.split("'")[1]))).toList());
  }

  @Test
  void unknownKeysAreReportedAndSecretsMustNotBeKeptWithTheSettings() {
    List<String> p = fake.problems(conn("iam", Map.of("region", "eu", "bogus", "x", "secretKey", "hunter2-hunter2")), Map.of("region", "zz", "bogus2", "y"));
    assertTrue(p.contains("'bogus' is not a setting of Fake storage."), p.toString());
    assertTrue(p.contains("'secretKey' is a secret and must not be kept with the settings."), p.toString());
    assertTrue(p.contains("'region' is not a secret, so it belongs with the settings."), p.toString());
    assertTrue(p.contains("'bogus2' is not a secret of Fake storage."), p.toString());
  }

  @Test
  void aProblemNeverContainsAValue() {
    List<String> p = fake.problems(conn("iam", Map.of("region", "eu", "port", "SECRET-PORT-VALUE", "secretKey", "SECRET-IN-SETTINGS", "mode", "SECRET-MODE")),
      Map.of("region", "SECRET-REGION", "accessKey", "SECRET-ACCESS"));
    assertFalse(p.isEmpty());
    for (String s : p) {
      assertFalse(s.contains("SECRET"), s);
    }
  }

  @Test
  void aConnectionOfAnotherTypeIsReported() {
    VfsConnection other = new VfsConnection("s3", "c1", "b", VfsPath.ROOT, null, Map.of());
    assertEquals(List.of("The connection is of type 's3', not 'fake'."), fake.problems(other, Map.of()));
  }
}
