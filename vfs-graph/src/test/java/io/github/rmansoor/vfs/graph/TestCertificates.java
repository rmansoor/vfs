package io.github.rmansoor.vfs.graph;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Self-signed RSA certificates for the tests, made once per JVM with the JDK's {@code keytool} (the JDK has no public API
 * to make a certificate). Made-up keys that exist only while the tests run.
 */
final class TestCertificates {

  /** A key and its certificate, and both as PEM (PKCS #8 key first). */
  record KeyAndCertificate(PrivateKey key, X509Certificate certificate, String pem) {
  }

  private static KeyAndCertificate good;
  private static KeyAndCertificate other;

  private TestCertificates() {
  }

  static synchronized KeyAndCertificate good() {
    if (good == null) {
      good = make("vfs-graph-test");
    }
    return good;
  }

  static synchronized KeyAndCertificate other() {
    if (other == null) {
      other = make("vfs-graph-other");
    }
    return other;
  }

  /** A PEM block. */
  static String pem(String type, byte[] der) {
    String b64 = Base64.getMimeEncoder(64, "\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).encodeToString(der);
    return "-----BEGIN " + type + "-----\n" + b64 + "\n-----END " + type + "-----\n";
  }

  private static KeyAndCertificate make(String cn) {
    try {
      Path dir = Files.createTempDirectory("vfs-graph-cert");
      Path store = dir.resolve("k.p12");
      String pass = "stub-store-pass-" + cn;
      String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
      Process p = new ProcessBuilder(List.of(keytool, "-genkeypair", "-alias", "k", "-keyalg", "RSA", "-keysize", "2048",
          "-sigalg", "SHA256withRSA", "-dname", "CN=" + cn, "-validity", "2", "-storetype", "PKCS12", "-keystore",
          store.toString(), "-storepass", pass, "-keypass", pass)).redirectErrorStream(true).start();
      String out = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
      if (!p.waitFor(60, TimeUnit.SECONDS) || p.exitValue() != 0) {
        throw new IllegalStateException("keytool failed: " + out);
      }
      KeyStore ks = KeyStore.getInstance("PKCS12");
      try (InputStream in = Files.newInputStream(store)) {
        ks.load(in, pass.toCharArray());
      }
      PrivateKey key = (PrivateKey) ks.getKey("k", pass.toCharArray());
      X509Certificate cert = (X509Certificate) ks.getCertificate("k");
      Files.delete(store);
      Files.delete(dir);
      return new KeyAndCertificate(key, cert, pem("PRIVATE KEY", key.getEncoded()) + pem("CERTIFICATE", cert.getEncoded()));
    } catch (IOException | InterruptedException | java.security.GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }
}
