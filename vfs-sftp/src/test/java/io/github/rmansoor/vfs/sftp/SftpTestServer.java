package io.github.rmansoor.vfs.sftp;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.util.List;
import java.util.Map;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyPairResourceWriter;
import org.apache.sshd.common.digest.BuiltinDigests;
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory;
import org.apache.sshd.common.keyprovider.KeyPairProvider;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.sftp.server.SftpSubsystemFactory;

/**
 * Apache MINA SSHD's own SFTP server, in the test's JVM, over a temporary folder: {@code /} on the server is that folder.
 * Signs in user {@value #USER} with {@link #PASSWORD} or with the key pair {@link #CLIENT_KEY}. Its host key is an
 * ECDSA key made for the run; {@link #fingerprint()} pins it.
 */
final class SftpTestServer implements AutoCloseable {

  static final String USER = "kit";
  static final String PASSWORD = "kit-password-0123456789";

  /** How many passwords and keys any server of this class has been offered, so a test can show none was. */
  static final java.util.concurrent.atomic.AtomicInteger SIGN_INS = new java.util.concurrent.atomic.AtomicInteger();

  private static final KeyPair HOST_KEY = ecKey();
  /** The client's key pair for public-key sign-in; the server accepts its public half only. */
  static final KeyPair CLIENT_KEY = ecKey();

  private final SshServer server;
  final Path folder;

  private SftpTestServer(SshServer server, Path folder) {
    this.server = server;
    this.folder = folder;
  }

  static SftpTestServer start() throws IOException {
    Path folder = Files.createTempDirectory("vfs-sftp-server-").toRealPath();
    SshServer s = SshServer.setUpDefaultServer();
    s.setHost("127.0.0.1");
    s.setPort(0);
    s.setKeyPairProvider(KeyPairProvider.wrap(HOST_KEY));
    s.setPasswordAuthenticator((user, password, session) -> {
      SIGN_INS.incrementAndGet();
      return USER.equals(user) && PASSWORD.equals(password);
    });
    s.setPublickeyAuthenticator((user, key, session) -> {
      SIGN_INS.incrementAndGet();
      return USER.equals(user) && KeyUtils.compareKeys(key, CLIENT_KEY.getPublic());
    });
    s.setSubsystemFactories(List.of(new SftpSubsystemFactory()));
    s.setFileSystemFactory(new VirtualFileSystemFactory(folder));
    s.start();
    return new SftpTestServer(s, folder);
  }

  int port() {
    return server.getPort();
  }

  /** Ends every session the server has open, as a server that goes away mid-transfer does. */
  void dropSessions() {
    server.getActiveSessions().forEach(session -> session.close(true));
  }

  /** The host key's fingerprint, as {@code ssh-keygen -lf} prints it. */
  static String fingerprint() {
    return KeyUtils.getFingerPrint(BuiltinDigests.sha256, HOST_KEY.getPublic());
  }

  /** The host key as an ssh-keyscan line. */
  static String keyscanLine(String host) {
    return host + " " + PublicKeyEntry.toString(HOST_KEY.getPublic());
  }

  /** Another key's fingerprint: a pin that matches no key of this server. */
  static String otherFingerprint() {
    return KeyUtils.getFingerPrint(BuiltinDigests.sha256, ecKey().getPublic());
  }

  /** The client's private key in OpenSSH form, encrypted with {@code passphrase} when it isn't null. */
  static String clientPrivateKey(String passphrase) throws Exception {
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    OpenSSHKeyPairResourceWriter.INSTANCE.writePrivateKey(CLIENT_KEY, "kit", passphrase == null ? null
        : new org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyEncryptionContext() {
          {
            setPassword(passphrase);
            setCipherName("AES");
            setCipherMode("CTR");
            setCipherType("256");
          }
        }, out);
    return out.toString(java.nio.charset.StandardCharsets.UTF_8);
  }

  /** The settings of a connection to this server, without its container. */
  Map<String, String> settings() {
    return Map.of("host", "127.0.0.1", "port", Integer.toString(port()), "username", USER, "hostKey", fingerprint());
  }

  @Override
  public void close() throws IOException {
    server.stop(true);
  }

  private static KeyPair ecKey() {
    try {
      KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
      g.initialize(new ECGenParameterSpec("secp256r1"));
      return g.generateKeyPair();
    } catch (java.security.GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }
}
