package io.github.rmansoor.vfs.smb;

import com.hierynomus.mserref.NtStatus;
import com.hierynomus.mssmb2.SMB2Dialect;
import com.hierynomus.mssmb2.SMBApiException;
import com.hierynomus.smbj.SMBClient;
import com.hierynomus.smbj.SmbConfig;
import com.hierynomus.smbj.auth.AuthenticationContext;
import com.hierynomus.smbj.connection.Connection;
import com.hierynomus.smbj.session.SMB2GuestSigningRequiredException;
import com.hierynomus.smbj.session.Session;
import com.hierynomus.smbj.share.DiskShare;
import com.hierynomus.smbj.share.Share;
import io.github.rmansoor.vfs.Capability;
import io.github.rmansoor.vfs.Scrubber;
import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsField;
import io.github.rmansoor.vfs.VfsProvider;
import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * SMB (CWBA-1082): a folder on a Windows or Samba share, over smbj, SMB 2 and 3 only.
 *
 * <p>The container is the share, {@code \\server\share} (or {@code //server/share}); the prefix a folder in it.
 * Settings: {@code port} (445), {@code username}, {@code domain} (empty for a local account), and {@code encryption}:
 * {@value #ENCRYPTION_WHEN_AVAILABLE} (the default: SMB 3 encryption when the server offers it) or
 * {@value #ENCRYPTION_REQUIRED} (a session the server doesn't encrypt is refused). The {@code password} is the secret;
 * sign-in is NTLM. Messages are always signed, so a guest session (which can't be signed) is refused.</p>
 *
 * <p>SMB 1 is never offered: a server that speaks only SMB 1 is {@link VfsException.Unsupported}, saying so. DFS
 * referrals are not followed, so the client never signs in to a server the connection doesn't name.</p>
 *
 * <p>Folders are the share's own ({@link Capability#NATIVE_FOLDERS}). A write goes to a hidden temporary file
 * ({@value SmbVfsClient#TEMP_PREFIX}...) in the same folder, opened with FILE_CREATE, then is renamed onto the name in
 * one step: replacing when overwriting, refusing a taken name otherwise, so of two creators exactly one wins
 * ({@link Capability#CONDITIONAL_CREATE}).</p>
 *
 * <p>smbj needs Bouncy Castle (1.79 or later, {@code bcprov-jdk18on} or {@code bcprov-jdk15to18}); the host provides
 * it.</p>
 */
public final class SmbProvider implements VfsProvider {

  public static final String TYPE = "smb";
  public static final String AUTH_PASSWORD = "password";
  public static final String ENCRYPTION_WHEN_AVAILABLE = "when available";
  public static final String ENCRYPTION_REQUIRED = "required";
  static final int DEFAULT_PORT = 445;
  /** How long connecting, signing in and each request may take. */
  static final long TIMEOUT_SECONDS = 20;

  private static final List<VfsField> FIELDS = List.of(
      VfsField.string("port", "Port").ofType(VfsField.Type.NUMBER).withDefault(Integer.toString(DEFAULT_PORT)),
      VfsField.string("username", "User name").asRequired(),
      VfsField.string("domain", "Domain").withHelp("The Windows domain of the account; empty for an account of the "
          + "server itself."),
      VfsField.string("encryption", "Encryption").withDefault(ENCRYPTION_WHEN_AVAILABLE).withHelp("'required' refuses "
          + "a server that doesn't encrypt the session (SMB 3); 'when available' encrypts whenever the server can."),
      VfsField.secret("password", "Password").forAuth(AUTH_PASSWORD).asRequired());

  @Override
  public String type() {
    return TYPE;
  }

  @Override
  public String label() {
    return "SMB (Windows and Samba shares)";
  }

  @Override
  public List<VfsField> fields() {
    return FIELDS;
  }

  @Override
  public List<String> authMethods() {
    return List.of(AUTH_PASSWORD);
  }

  @Override
  public Set<Capability> capabilities() {
    return Set.of(Capability.NATIVE_FOLDERS, Capability.CONDITIONAL_CREATE);
  }

  /** A share's address: the server and the share's name. */
  record ShareAddress(String host, String share) {

    /** Parses {@code \\server\share} or {@code //server/share}; null when it isn't one. */
    static ShareAddress parse(String container) {
      if (container == null) {
        return null;
      }
      String c = container.strip().replace('/', '\\');
      if (!c.startsWith("\\\\")) {
        return null;
      }
      String[] parts = c.substring(2).split("\\\\", -1);
      if (parts.length == 3 && parts[2].isEmpty()) {
        parts = new String[] {parts[0], parts[1]};               // a trailing separator
      }
      if (parts.length != 2 || parts[0].isEmpty() || parts[1].isEmpty()) {
        return null;
      }
      return new ShareAddress(parts[0], parts[1]);
    }
  }

  @Override
  public List<String> problems(VfsConnection connection, Map<String, String> secrets) {
    List<String> out = new ArrayList<>(VfsProvider.super.problems(connection, secrets));
    if (!TYPE.equals(connection.type())) {
      return out;
    }
    ShareAddress a = ShareAddress.parse(connection.container());
    if (a == null) {
      out.add("The container must be a share, such as \\\\server\\share or //server/share; folders in it go in the prefix.");
    } else {
      if (!a.host().matches("[A-Za-z0-9._:\\[\\]-]+")) {
        out.add("The container's server must be a host name or an address.");
      }
      if (a.share().length() > 80 || !a.share().matches("[^\\\\/:*?\"<>|\\x00-\\x1f]+") || a.share().equals(".")
          || a.share().equals("..")) {
        out.add("The container's share name isn't valid: at most 80 characters, without \\ / : * ? \" < > |.");
      }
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
    String domain = connection.setting("domain");
    if (domain != null && !domain.isBlank() && !domain.strip().matches("[A-Za-z0-9._-]+")) {
      out.add("'domain' must be a domain name, such as SALES or sales.example.com.");
    }
    String username = connection.setting("username");
    if (username != null && (username.contains("\\") || username.contains("@"))) {
      out.add("'username' is the account name alone: put the domain in 'domain'.");
    }
    String encryption = connection.setting("encryption");
    if (encryption != null && !encryption.isBlank() && !List.of(ENCRYPTION_WHEN_AVAILABLE, ENCRYPTION_REQUIRED)
        .contains(encryption.strip().toLowerCase(Locale.ROOT))) {
      out.add("'encryption' must be '" + ENCRYPTION_WHEN_AVAILABLE + "' or '" + ENCRYPTION_REQUIRED + "'.");
    }
    return out;
  }

  static SmbConfig config(boolean requireEncryption) {
    return SmbConfig.builder()
        .withDialects(SMB2Dialect.SMB_3_1_1, SMB2Dialect.SMB_3_0_2, SMB2Dialect.SMB_3_0, SMB2Dialect.SMB_2_1,
            SMB2Dialect.SMB_2_0_2)
        .withMultiProtocolNegotiate(false)                  // no SMB 1 negotiate packet, ever
        .withSigningRequired(true)
        .withDfsEnabled(false)                              // a referral would send our sign-in to another server
        .withEncryptData(requireEncryption)
        .withTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .withSoTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build();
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
    ShareAddress address = ShareAddress.parse(connection.container());
    String portText = connection.setting("port");
    int port = portText == null || portText.isBlank() ? DEFAULT_PORT : Integer.parseInt(portText.strip());
    String domain = connection.setting("domain") == null ? "" : connection.setting("domain").strip();
    String encryption = connection.setting("encryption");
    boolean requireEncryption = encryption != null && ENCRYPTION_REQUIRED.equals(encryption.strip().toLowerCase(Locale.ROOT));

    SMBClient client = new SMBClient(config(requireEncryption));
    Connection conn = null;
    Session session = null;
    try {
      try {
        conn = client.connect(address.host(), port);
      } catch (IOException | RuntimeException e) {
        throw connectFailure(e, scrubber);
      }
      try {
        session = conn.authenticate(new AuthenticationContext(connection.setting("username").strip(),
            secrets.get("password").toCharArray(), domain));
      } catch (SMB2GuestSigningRequiredException e) {
        throw new VfsException.AccessDenied("The server signed the account in as a guest, which can't be signed: "
            + "check the user name and domain.");
      } catch (SMBApiException e) {
        throw signInFailure(e, scrubber);
      } catch (RuntimeException e) {
        throw new VfsException.Unavailable("Signing in to the SMB server failed: " + scrubber.describe(e));
      }
      if (requireEncryption && !session.getSessionContext().isEncryptData()) {
        throw new VfsException.Unsupported("The server doesn't encrypt the session (it needs SMB 3 with encryption), "
            + "and the connection requires encryption.");
      }
      Share share;
      try {
        share = session.connectShare(address.share());
      } catch (SMBApiException e) {
        if (e.getStatus() == NtStatus.STATUS_BAD_NETWORK_NAME) {
          throw new VfsException.NotFound("The share does not exist on the server.", VfsException.NotFound.Missing.CONTAINER);
        }
        if (e.getStatus() == NtStatus.STATUS_ACCESS_DENIED) {
          throw new VfsException.AccessDenied("The server refused access to the share.");
        }
        throw new VfsException.Unavailable("The share can't be opened (status " + e.getStatus() + ").");
      }
      if (!(share instanceof DiskShare)) {
        closeQuietly(share);
        throw new VfsException.InvalidPath("The share is not a folder share (it is a printer or a pipe).");
      }
      SmbVfsClient c = new SmbVfsClient(client, conn, session, (DiskShare) share, connection.prefix(), scrubber);
      c.probeRoot();                                      // a missing prefix is fine; anything else is known now
      return c;
    } catch (VfsException | RuntimeException e) {
      closeQuietly(session);
      closeQuietly(conn);
      client.close();
      throw e;
    }
  }

  /** Failures of connecting and negotiating the dialect. */
  static VfsException connectFailure(Throwable e, Scrubber scrubber) {
    for (Throwable t = e; t != null; t = t.getCause()) {
      if (t instanceof UnknownHostException) {
        return new VfsException.Unavailable("The SMB server's name can't be resolved.");
      }
      if (t instanceof ConnectException || t instanceof NoRouteToHostException || t instanceof SocketTimeoutException) {
        return new VfsException.Unavailable("The SMB server can't be reached: " + scrubber.describe(t));
      }
    }
    // the connection was made, but the server answered the SMB 2/3 negotiation with nothing it can use
    return new VfsException.Unsupported("The server doesn't speak SMB 2 or 3. It may offer only SMB 1, which is not "
        + "supported: it is insecure and disabled on current Windows and Samba.");
  }

  /** Failures of signing in. */
  static VfsException signInFailure(SMBApiException e, Scrubber scrubber) {
    NtStatus s = e.getStatus();
    String name = s == null ? "" : s.name();
    if (s == NtStatus.STATUS_LOGON_FAILURE || s == NtStatus.STATUS_ACCESS_DENIED || name.contains("ACCOUNT")
        || name.contains("PASSWORD") || name.contains("LOGON")) {
      return new VfsException.AccessDenied("The server refused the user name, the domain or the password.");
    }
    return new VfsException.Unavailable("Signing in to the SMB server failed (status " + name + ").");
  }

  static void closeQuietly(AutoCloseable c) {
    if (c != null) {
      try {
        c.close();
      } catch (Exception ignored) {
        // closing anyway
      }
    }
  }
}
