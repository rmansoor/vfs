package io.github.rmansoor.vfs.sftp;

import io.github.rmansoor.vfs.Capability;
import io.github.rmansoor.vfs.Scrubber;
import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsField;
import io.github.rmansoor.vfs.VfsProvider;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.PublicKey;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.sshd.client.ClientBuilder;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.config.hosts.HostConfigEntryResolver;
import org.apache.sshd.client.keyverifier.ServerKeyVerifier;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.NamedResource;
import org.apache.sshd.common.config.keys.AuthorizedKeyEntry;
import org.apache.sshd.common.config.keys.FilePasswordProvider;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.config.keys.PublicKeyEntryResolver;
import org.apache.sshd.common.keyprovider.KeyIdentityProvider;
import org.apache.sshd.common.util.security.SecurityUtils;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.SftpClientFactory;

/**
 * SFTP (CWBA-1081): a folder on an SSH server, over Apache MINA SSHD's client.
 *
 * <p>The container is the absolute path of a folder on the server, such as {@code /home/sales/exports}; the prefix a
 * folder inside it. Settings: {@code host}, {@code port} (22), {@code username} and {@code hostKey}, which pins the
 * server's key: its fingerprint as {@code ssh-keygen -lf} prints it ({@code SHA256:...}), or the key itself as a
 * {@code known_hosts} or {@code ssh-keyscan} line. Several, separated by commas, for a server with more than one key.
 * There is no "trust any host": a connection without a pin is invalid, and a server whose key doesn't match is refused
 * ({@link VfsException.AccessDenied}) before any password or key is sent.</p>
 *
 * <p>Sign in with a {@code password}, or with a {@code key}: {@code privateKey} (PEM or OpenSSH, RSA or ECDSA) and an
 * optional {@code passphrase}. All three are secrets.</p>
 *
 * <p>Folders are the server's own ({@link Capability#NATIVE_FOLDERS}). A write goes to a hidden temporary file
 * ({@value SftpVfsClient#TEMP_PREFIX}...) in the same folder, then is published in one step: OpenSSH's
 * {@code posix-rename@openssh.com} to replace, and the protocol's own rename to create, which the server refuses when
 * the name is taken, so of two creators exactly one wins ({@link Capability#CONDITIONAL_CREATE}). A server without
 * {@code posix-rename} can't replace atomically: the old file is removed first.</p>
 */
public final class SftpProvider implements VfsProvider {

  public static final String TYPE = "sftp";
  public static final String AUTH_PASSWORD = "password";
  public static final String AUTH_KEY = "key";
  static final int DEFAULT_PORT = 22;
  /** How long connecting, the key exchange and signing in may take. */
  static final Duration TIMEOUT = Duration.ofSeconds(20);

  private static final List<VfsField> FIELDS = List.of(
      VfsField.string("host", "Host").asRequired().withHelp("The SSH server's name or address."),
      VfsField.string("port", "Port").ofType(VfsField.Type.NUMBER).withDefault(Integer.toString(DEFAULT_PORT)),
      VfsField.string("username", "User name").asRequired(),
      VfsField.string("hostKey", "Host key").asRequired().withHelp("The server's key, so that no other server is "
          + "trusted: its fingerprint (SHA256:..., as ssh-keygen -lf prints it) or its ssh-keyscan line. Several, "
          + "separated by commas."),
      VfsField.secret("password", "Password").forAuth(AUTH_PASSWORD).asRequired(),
      VfsField.secret("privateKey", "Private key").forAuth(AUTH_KEY).asRequired().ofType(VfsField.Type.TEXT)
          .withHelp("The private key file's content (PEM or OpenSSH; RSA or ECDSA)."),
      VfsField.secret("passphrase", "Passphrase").forAuth(AUTH_KEY));

  @Override
  public String type() {
    return TYPE;
  }

  @Override
  public String label() {
    return "SFTP";
  }

  @Override
  public List<VfsField> fields() {
    return FIELDS;
  }

  @Override
  public List<String> authMethods() {
    return List.of(AUTH_PASSWORD, AUTH_KEY);
  }

  @Override
  public Set<Capability> capabilities() {
    return Set.of(Capability.NATIVE_FOLDERS, Capability.CONDITIONAL_CREATE);
  }

  @Override
  public List<String> problems(VfsConnection connection, Map<String, String> secrets) {
    List<String> out = new ArrayList<>(VfsProvider.super.problems(connection, secrets));
    if (!TYPE.equals(connection.type())) {
      return out;
    }
    String container = connection.container();
    if (container == null || !container.startsWith("/")) {
      out.add("The container must be the absolute path of a folder on the server, such as /home/sales/exports.");
    } else if (container.contains("\\") || container.contains("\0") || container.matches(".*(^|/)\\.\\.?(/|$).*")) {
      out.add("The container must be a plain absolute path, without . or .. folders.");
    }
    String host = connection.setting("host");
    if (host != null && !host.isBlank() && !host.strip().matches("[A-Za-z0-9._:\\[\\]-]+")) {
      out.add("'host' must be a host name or an address.");
    }
    String port = connection.setting("port");
    if (port != null && !port.isBlank()) {
      try {
        int p = Integer.parseInt(port.strip());
        if (p < 1 || p > 65535) {
          out.add("'port' must be between 1 and 65535.");
        }
      } catch (NumberFormatException e) {
        out.add("'port' must be a number.");
      }
    }
    String pins = connection.setting("hostKey");
    if (pins != null && !pins.isBlank()) {
      try {
        HostKeys.parse(pins);
      } catch (IllegalArgumentException e) {
        out.add("'hostKey' " + e.getMessage());
      }
    }
    String method = connection.authMethod() == null ? AUTH_PASSWORD : connection.authMethod();
    String key = secrets.get("privateKey");
    if (AUTH_KEY.equals(method) && key != null && !key.isBlank()) {
      try {
        keyPairs(key, secrets.get("passphrase"));
      } catch (VfsException.InvalidPath e) {
        out.add(e.getMessage());
      }
    }
    return out;
  }

  @Override
  public VfsClient open(VfsConnection connection, Map<String, String> secrets) throws VfsException {
    if (!TYPE.equals(connection.type())) {
      throw new IllegalArgumentException("not a connection of type " + TYPE);
    }
    List<String> problems = problems(connection, secrets);
    if (!problems.isEmpty()) {
      throw new IllegalArgumentException("The connection is not valid: " + String.join(" ", problems));
    }
    Scrubber scrubber = Scrubber.of(secrets);
    String host = connection.setting("host").strip();
    String portText = connection.setting("port");
    int port = portText == null || portText.isBlank() ? DEFAULT_PORT : Integer.parseInt(portText.strip());
    String user = connection.setting("username").strip();
    HostKeys pins = HostKeys.parse(connection.setting("hostKey"));
    String method = connection.authMethod() == null ? AUTH_PASSWORD : connection.authMethod();

    AtomicBoolean keyRefused = new AtomicBoolean();
    // only the connection's own settings and credentials: never this process's ~/.ssh/config, its keys in ~/.ssh,
    // nor an SSH agent's
    SshClient ssh = ClientBuilder.builder().hostConfigEntryResolver(HostConfigEntryResolver.EMPTY).build();
    ssh.setKeyIdentityProvider(KeyIdentityProvider.EMPTY_KEYS_PROVIDER);
    ssh.setAgentFactory(null);
    ssh.setServerKeyVerifier(new ServerKeyVerifier() {
      @Override
      public boolean verifyServerKey(ClientSession session, SocketAddress remote, PublicKey key) {
        boolean ok = pins.matches(key);
        keyRefused.set(!ok);
        return ok;
      }
    });
    ssh.start();
    ClientSession session = null;
    SftpClient sftp;
    boolean signingIn = false;
    try {
      session = ssh.connect(user, host, port).verify(TIMEOUT).getSession();
      signingIn = true; // the key exchange (and the host key check) finishes while signing in
      if (AUTH_KEY.equals(method)) {
        for (KeyPair kp : keyPairs(secrets.get("privateKey"), secrets.get("passphrase"))) {
          session.addPublicKeyIdentity(kp);
        }
      } else {
        session.addPasswordIdentity(secrets.get("password"));
      }
      session.auth().verify(TIMEOUT);
      sftp = SftpClientFactory.instance().createSftpClient(session);
    } catch (IOException | RuntimeException e) {
      close(session, ssh);
      if (keyRefused.get()) {
        throw new VfsException.AccessDenied("The server's host key doesn't match the connection's: it may not be the "
            + "server you meant. Nothing was sent to it.");
      }
      if (signingIn && !(e instanceof java.net.SocketTimeoutException) && isAuthFailure(e)) {
        throw new VfsException.AccessDenied("The server refused the user name or the credentials.");
      }
      throw new VfsException.Unavailable("The SFTP server can't be reached: " + scrubber.describe(e));
    }
    SftpVfsClient client = new SftpVfsClient(ssh, session, sftp, connection.container(), connection.prefix(), scrubber);
    try {
      client.rootReal(); // a missing container is known when opening, as NotFound of the container
    } catch (VfsException | RuntimeException e) {
      client.close();
      throw e;
    }
    return client;
  }

  private static boolean isAuthFailure(Throwable e) {
    for (Throwable t = e; t != null; t = t.getCause()) {
      String m = t.getMessage();
      if (m != null && (m.contains("No more authentication methods") || m.contains("No more authentication")
          || m.toLowerCase(java.util.Locale.ROOT).contains("auth"))) {
        return true;
      }
    }
    return false;
  }

  private static void close(ClientSession session, SshClient ssh) {
    try {
      if (session != null) {
        session.close(true);
      }
    } finally {
      ssh.stop();
    }
  }

  /** The key pairs in a private key file; the message names the problem, never the key. */
  static Iterable<KeyPair> keyPairs(String privateKey, String passphrase) throws VfsException.InvalidPath {
    try {
      Iterable<KeyPair> pairs = SecurityUtils.loadKeyPairIdentities(null, NamedResource.ofName("privateKey"),
          new ByteArrayInputStream(privateKey.getBytes(StandardCharsets.UTF_8)),
          passphrase == null || passphrase.isEmpty() ? FilePasswordProvider.EMPTY : FilePasswordProvider.of(passphrase));
      if (pairs == null || !pairs.iterator().hasNext()) {
        throw new VfsException.InvalidPath("'privateKey' holds no private key.");
      }
      return pairs;
    } catch (IOException | GeneralSecurityException | RuntimeException e) {
      throw new VfsException.InvalidPath("'privateKey' can't be read: it must be a PEM or OpenSSH private key (RSA or "
          + "ECDSA), and the passphrase must be its own.");
    }
  }

  /** The pinned host keys: fingerprints, or keys as a known_hosts or ssh-keyscan line gives them. */
  static final class HostKeys {
    private final List<String> fingerprints = new ArrayList<>();
    private final List<PublicKey> keys = new ArrayList<>();

    static HostKeys parse(String text) {
      HostKeys h = new HostKeys();
      if (text == null || text.isBlank()) {
        throw new IllegalArgumentException("is required: the server's key fingerprint or ssh-keyscan line.");
      }
      for (String part : text.split(",")) {
        String p = part.strip();
        if (p.isEmpty()) {
          continue;
        }
        if (p.matches("SHA256:[A-Za-z0-9+/]{43}=?")) {
          h.fingerprints.add(p.endsWith("=") ? p.substring(0, p.length() - 1) : p);
          continue;
        }
        // a known_hosts or ssh-keyscan line: [host] <key type> <base64> [comment]; the key is the type and the base64
        String[] f = p.split("\\s+");
        for (int i = 0; i + 1 < f.length; i++) {
          if (f[i].startsWith("ssh-") || f[i].startsWith("ecdsa-") || f[i].startsWith("sk-")) {
            try {
              List<AuthorizedKeyEntry> entries = AuthorizedKeyEntry.readAuthorizedKeys(
                  new java.io.StringReader(f[i] + " " + f[i + 1]), true);
              for (AuthorizedKeyEntry e : entries) {
                h.keys.add(e.resolvePublicKey(null, PublicKeyEntryResolver.FAILING));
              }
            } catch (IOException | GeneralSecurityException | RuntimeException e) {
              throw new IllegalArgumentException("holds a key that can't be read.");
            }
            p = null;
            break;
          }
        }
        if (p == null) {
          continue;
        }
        throw new IllegalArgumentException("must be a fingerprint such as SHA256:... (ssh-keygen -lf) or an ssh-keyscan "
            + "line; one of the values is neither.");
      }
      if (h.fingerprints.isEmpty() && h.keys.isEmpty()) {
        throw new IllegalArgumentException("is required: the server's key fingerprint or ssh-keyscan line.");
      }
      return h;
    }

    boolean matches(PublicKey key) {
      if (fingerprints.contains(KeyUtils.getFingerPrint(org.apache.sshd.common.digest.BuiltinDigests.sha256, key))) {
        return true;
      }
      return keys.stream().anyMatch(k -> KeyUtils.compareKeys(k, key));
    }
  }
}
