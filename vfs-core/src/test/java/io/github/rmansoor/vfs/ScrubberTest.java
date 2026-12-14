package io.github.rmansoor.vfs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Secrets never survive the scrubber, in any of the forms a client library echoes them. */
class ScrubberTest {

  static final String KEY = "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY";

  @Test
  void aSecretIsMasked() {
    Scrubber s = Scrubber.of(Map.of("secretKey", KEY));
    assertEquals("The key **** was refused.", s.scrub("The key " + KEY + " was refused."));
    assertEquals("**** and ****", s.scrub(KEY + " and " + KEY));
    assertEquals("nothing here", s.scrub("nothing here"));
    assertNull(s.scrub(null));
    assertEquals("", s.scrub(""));
  }

  /**
   * A secret whose Base64 text has both '+' and '/' (so the URL-safe form differs from the standard one) and needs
   * padding (so the padded form differs from the bare one). Each form must be masked <em>completely</em>: a leftover
   * "==" would show that the padded form was not known.
   */
  @Test
  void theFormsALibraryEchoesAreMaskedToo() {
    String secret = ">>>???>>>???>";
    byte[] raw = secret.getBytes(StandardCharsets.UTF_8);
    Map<String, String> forms = new LinkedHashMap<>();
    forms.put("raw", secret);
    forms.put("url-encoded", URLEncoder.encode(secret, StandardCharsets.UTF_8));
    forms.put("base64", Base64.getEncoder().encodeToString(raw));
    forms.put("base64 without padding", Base64.getEncoder().withoutPadding().encodeToString(raw));
    forms.put("base64 url", Base64.getUrlEncoder().encodeToString(raw));
    forms.put("base64 url without padding", Base64.getUrlEncoder().withoutPadding().encodeToString(raw));
    assertEquals(6, forms.values().stream().distinct().count(), "the test secret must make every form different: " + forms);
    assertTrue(forms.get("base64").endsWith("=") && forms.get("base64").contains("+") && forms.get("base64").contains("/"));
    Scrubber s = Scrubber.of(List.of(secret));
    for (Map.Entry<String, String> e : forms.entrySet()) {
      assertEquals("GET /x?key=**** failed", s.scrub("GET /x?key=" + e.getValue() + " failed"), e.getKey());
    }
  }

  @Test
  void theSurroundingWhitespaceOfASecretIsMaskedWithIt() {
    assertEquals("x****y", Scrubber.of(List.of(" a b ")).scrub("x a b y"));
  }

  @Test
  void shortLinesOfAMultiLineSecretAreNotMasked() {
    Scrubber s = Scrubber.of(List.of("first-long-line\nab\nsecond-long-line"));
    assertEquals("about a table", s.scrub("about a table"));
    assertEquals("**** and ****", s.scrub("first-long-line and second-long-line"));
  }

  @Test
  void aSpaceInASecretIsMaskedInBothUrlForms() {
    Scrubber s = Scrubber.of(List.of("pass word 123"));
    assertEquals("a=**** b=****", s.scrub("a=pass+word+123 b=pass%20word%20123"));
  }

  @Test
  void aSecretWithSurroundingWhitespaceIsMaskedWithoutIt() {
    Scrubber s = Scrubber.of(List.of("  token-value-1  "));
    assertEquals("Bearer ****", s.scrub("Bearer token-value-1"));
  }

  @Test
  void aJsonEscapedSecretAndItsLinesAreMasked() {
    String pem = "-----BEGIN PRIVATE KEY-----\nMIIEvQIBADANBgkqhkiG9w0BAQEFAASC\nKcwggSjAgEAAoIBAQC7VJTUt9Us8cKj\n-----END PRIVATE KEY-----\n";
    Scrubber s = Scrubber.of(List.of(pem));
    String json = "{\"private_key\":\"" + pem.replace("\n", "\\n") + "\"}";
    assertFalse(s.scrub(json).contains("MIIEvQIBADANBgkqhkiG9w0BAQEFAASC"), s.scrub(json));
    assertFalse(s.scrub("bad line: KcwggSjAgEAAoIBAQC7VJTUt9Us8cKj here").contains("KcwggSjAgEAAoIBAQC7VJTUt9Us8cKj"));
    assertEquals("a \"quote\"", Scrubber.of(List.of("pa\"ss")).scrub("a \"quote\"").replace("pa\\\"ss", "x"));
    assertEquals("x ****", Scrubber.of(List.of("pa\"ss")).scrub("x pa\\\"ss"));
    assertEquals("x ****", Scrubber.of(List.of("pa\\ss")).scrub("x pa\\\\ss"));
  }

  @Test
  void aShortSecretIsMaskedToo() {
    assertEquals("p=****", Scrubber.of(List.of("pw")).scrub("p=pw"));
    assertEquals("a****b", Scrubber.of(List.of("x")).scrub("axb"));
  }

  @Test
  void aLongerSecretThatContainsAShorterOneLeavesNothingBehind() {
    Scrubber s = Scrubber.of(List.of("hunter2", "hunter2-and-more"));
    assertEquals("x **** y", s.scrub("x hunter2-and-more y"));
    Scrubber reversed = Scrubber.of(List.of("hunter2-and-more", "hunter2"));
    assertEquals("x **** y", reversed.scrub("x hunter2-and-more y"));
  }

  @Test
  void nullAndEmptySecretsAreIgnored() {
    Map<String, String> m = new LinkedHashMap<>();
    m.put("a", null);
    m.put("b", "");
    Scrubber s = Scrubber.of(m);
    assertTrue(s.isEmpty());
    assertEquals("unchanged", s.scrub("unchanged"));
    assertTrue(Scrubber.NONE.isEmpty());
    assertFalse(Scrubber.of(List.of("secret-1")).isEmpty());
  }

  @Test
  void withAddsPartsAndLeavesTheOriginalAlone() {
    Scrubber base = Scrubber.of(List.of("first-secret"));
    Scrubber more = base.with("second-secret", null, "");
    assertEquals("**** ****", more.scrub("first-secret second-secret"));
    assertEquals("**** second-secret", base.scrub("first-secret second-secret"));
  }

  @Test
  void aScrubberShowsNoSecretWhenPrinted() {
    String printed = Scrubber.of(Map.of("k", "super-secret-value")).toString();
    assertFalse(printed.contains("super-secret-value"), printed);
    assertTrue(printed.startsWith("Scrubber["));
  }

  // ---- describe and sanitize

  @Test
  void anErrorChainIsDescribedWithoutSecrets() {
    Scrubber s = Scrubber.of(List.of("tok-123456"));
    Exception e = new RuntimeException("outer failed for tok-123456\n  at line", new IllegalStateException("inner tok-123456", new java.io.IOException(null, null)));
    String d = s.describe(e);
    assertEquals("java.lang.RuntimeException: outer failed for **** at line; caused by java.lang.IllegalStateException: inner ****; caused by java.io.IOException", d);
    assertFalse(d.contains("tok-123456"));
  }

  @Test
  void aLongOrLoopingCauseChainEnds() {
    Throwable t = new RuntimeException("c0");
    for (int i = 1; i < 20; i++) {
      t = new RuntimeException("c" + i, t);
    }
    String d = Scrubber.NONE.describe(t);
    assertTrue(d.endsWith("; ..."), d);
    assertEquals(8, d.split("caused by", -1).length, d);
    RuntimeException a = new RuntimeException("a");
    RuntimeException b = new RuntimeException("b", a);
    a.initCause(b);
    assertEquals("java.lang.RuntimeException: b; caused by java.lang.RuntimeException: a", Scrubber.NONE.describe(b));
  }

  @Test
  void sanitizeBuildsAnExceptionWithoutTheCauseOrTheSecret() {
    Scrubber s = Scrubber.of(Map.of("password", "pa55w0rd!"));
    Exception sdk = new IllegalArgumentException("Login failed for password pa55w0rd!", new java.io.IOException("socket pa55w0rd! closed"));
    VfsException.AccessDenied e = s.sanitize(VfsException.AccessDenied::new, sdk);
    assertFalse(e.getMessage().contains("pa55w0rd!"), e.getMessage());
    assertTrue(e.getMessage().contains("Login failed for password ****"), e.getMessage());
    assertNull(e.getCause(), "the original, with its own message, must not travel along");
    assertTrue(e.getMessage().contains("socket **** closed"));
    assertSame(sdk.getStackTrace()[0], e.getStackTrace()[0]);
    java.io.StringWriter w = new java.io.StringWriter();
    e.printStackTrace(new java.io.PrintWriter(w));
    assertFalse(w.toString().contains("pa55w0rd!"));
  }
}
