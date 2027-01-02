package io.github.rmansoor.vfs.graph;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The certificate credential of an app registration: a PEM text with the RSA private key (PKCS #8, not encrypted) and
 * its certificate, and the client assertion made from them (RFC 7523: a JWT signed with RS256 whose {@code x5t} header
 * is the certificate's SHA-1 thumbprint, as Microsoft Entra asks). Error texts never hold any part of the PEM.
 */
final class Certificates {

  private static final Pattern BLOCK = Pattern.compile("-----BEGIN ([A-Z0-9 ]+)-----(.*?)-----END \\1-----", Pattern.DOTALL);
  /** How long a client assertion is valid. */
  static final long ASSERTION_SECONDS = 600;

  /**
   * A key and the certificate it belongs to.
   *
   * @param key         the private key
   * @param certificate the certificate
   */
  record KeyAndCertificate(PrivateKey key, X509Certificate certificate) {
  }

  private Certificates() {
  }

  /**
   * Reads the PEM text.
   *
   * @param pem the text
   * @return the key and the first certificate
   * @throws IllegalArgumentException with a text that says what is wrong and repeats nothing of the PEM
   */
  static KeyAndCertificate parse(String pem) {
    PrivateKey key = null;
    X509Certificate cert = null;
    Matcher m = BLOCK.matcher(pem == null ? "" : pem);
    while (m.find()) {
      String type = m.group(1);
      byte[] der;
      try {
        der = Base64.getMimeDecoder().decode(m.group(2).strip());
      } catch (IllegalArgumentException e) {
        throw new IllegalArgumentException("has a PEM block that isn't Base64.");
      }
      switch (type) {
        case "PRIVATE KEY" -> {
          if (key != null) {
            throw new IllegalArgumentException("has more than one private key.");
          }
          try {
            key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
          } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException("has a private key that isn't an RSA key (Microsoft Entra takes RSA certificates).");
          }
        }
        case "RSA PRIVATE KEY" -> throw new IllegalArgumentException("has the key in PKCS #1 form: convert it to PKCS #8 "
            + "(openssl pkcs8 -topk8 -nocrypt -in key.pem).");
        case "ENCRYPTED PRIVATE KEY" -> throw new IllegalArgumentException("has an encrypted key: give it without a "
            + "password (the host keeps the secret encrypted).");
        case "CERTIFICATE" -> {
          if (cert == null) {
            try {
              cert = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(der));
            } catch (GeneralSecurityException | ClassCastException e) {
              throw new IllegalArgumentException("has a certificate that can't be read.");
            }
          }
        }
        default -> {
          // other blocks (parameters) are ignored
        }
      }
    }
    if (key == null) {
      throw new IllegalArgumentException("must hold the private key (-----BEGIN PRIVATE KEY-----).");
    }
    if (cert == null) {
      throw new IllegalArgumentException("must hold the certificate (-----BEGIN CERTIFICATE-----) as well as the key.");
    }
    if (!(key instanceof RSAPrivateKey) || !matches(key, cert)) {
      throw new IllegalArgumentException("has a private key that doesn't belong to its certificate.");
    }
    return new KeyAndCertificate(key, cert);
  }

  private static boolean matches(PrivateKey key, X509Certificate cert) {
    try {
      byte[] probe = "vfs-graph key check".getBytes(StandardCharsets.US_ASCII);
      Signature s = Signature.getInstance("SHA256withRSA");
      s.initSign(key);
      s.update(probe);
      byte[] sig = s.sign();
      Signature v = Signature.getInstance("SHA256withRSA");
      v.initVerify(cert.getPublicKey());
      v.update(probe);
      return v.verify(sig);
    } catch (GeneralSecurityException e) {
      return false;
    }
  }

  /**
   * The certificate's SHA-1 thumbprint, Base64url without padding: the {@code x5t} of the assertion.
   *
   * @param cert the certificate
   * @return the thumbprint
   */
  static String x5t(X509Certificate cert) {
    try {
      return b64(MessageDigest.getInstance("SHA-1").digest(cert.getEncoded()));
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("SHA-1 is missing from the JDK", e);
    }
  }

  private static String b64(byte[] b) {
    return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
  }

  /**
   * A client assertion for the token endpoint.
   *
   * @param kc       the key and certificate
   * @param clientId the app's client id (issuer and subject)
   * @param audience the token endpoint's URL
   * @param now      the time
   * @return the signed JWT
   */
  static String assertion(KeyAndCertificate kc, String clientId, String audience, Instant now) {
    String header = "{\"alg\":\"RS256\",\"typ\":\"JWT\",\"x5t\":" + Json.quote(x5t(kc.certificate())) + "}";
    long t = now.getEpochSecond();
    String claims = "{\"aud\":" + Json.quote(audience) + ",\"iss\":" + Json.quote(clientId) + ",\"sub\":" + Json.quote(clientId)
        + ",\"jti\":" + Json.quote(UUID.randomUUID().toString()) + ",\"nbf\":" + t + ",\"iat\":" + t + ",\"exp\":"
        + (t + ASSERTION_SECONDS) + "}";
    String signing = b64(header.getBytes(StandardCharsets.UTF_8)) + "." + b64(claims.getBytes(StandardCharsets.UTF_8));
    try {
      Signature s = Signature.getInstance("SHA256withRSA");
      s.initSign(kc.key());
      s.update(signing.getBytes(StandardCharsets.US_ASCII));
      return signing + "." + b64(s.sign());
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("The key can't sign.", e);
    }
  }
}
