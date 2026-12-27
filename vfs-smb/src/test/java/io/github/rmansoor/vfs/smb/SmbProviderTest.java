package io.github.rmansoor.vfs.smb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.hierynomus.mssmb2.SMB2Dialect;
import com.hierynomus.smbj.SmbConfig;
import io.github.rmansoor.vfs.Scrubber;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsPath;
import java.io.EOFException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.UnknownHostException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** SMB only, without a server: the connection's checks, the share's address, SMB 1, errors, and the prefix check. */
class SmbProviderTest {

  private static final String PASSWORD = "the-share-password-42";
  private final SmbProvider provider = new SmbProvider();

  private static VfsConnection connection(String container, Map<String, String> overrides) {
    Map<String, String> s = new HashMap<>(Map.of("username", "kit"));
    s.putAll(overrides);
    s.values().removeIf(v -> v == null);
    return new VfsConnection(SmbProvider.TYPE, "t", container, null, SmbProvider.AUTH_PASSWORD, s);
  }

  private List<String> problems(String container, Map<String, String> overrides) {
    return provider.problems(connection(container, overrides), Map.of("password", PASSWORD));
  }

  @Test
  void theShareIsParsedFromBothForms() {
    assertEquals(new SmbProvider.ShareAddress("files.example.com", "Sales"), SmbProvider.ShareAddress.parse("\\\\files.example.com\\Sales"));
    assertEquals(new SmbProvider.ShareAddress("10.0.0.5", "exports"), SmbProvider.ShareAddress.parse("//10.0.0.5/exports"));
    assertEquals(new SmbProvider.ShareAddress("srv", "s"), SmbProvider.ShareAddress.parse("\\\\srv\\s\\"));
    for (String bad : List.of("srv\\s", "\\\\srv", "\\\\srv\\", "\\\\\\s", "\\\\srv\\s\\folder", "smb://srv/s", "")) {
      assertNull(SmbProvider.ShareAddress.parse(bad), bad);
    }
    assertNull(SmbProvider.ShareAddress.parse(null));
  }

  @Test
  void theConnectionsChecks() {
    assertTrue(problems("\\\\srv\\share", Map.of()).isEmpty(), problems("\\\\srv\\share", Map.of()).toString());
    assertTrue(problems("//srv/share", Map.of("domain", "SALES", "port", "4445", "encryption", "required")).isEmpty());
    assertTrue(problems("\\\\srv\\share\\folder", Map.of()).toString().contains("folders in it go in the prefix"));
    assertTrue(problems("\\\\bad host\\share", Map.of()).toString().contains("host name or an address"));
    assertTrue(problems("\\\\srv\\sha:re", Map.of()).toString().contains("share name"));
    assertTrue(problems("\\\\srv\\share", Map.of("port", "0")).toString().contains("'port'"));
    assertTrue(problems("\\\\srv\\share", Map.of("port", "smb")).toString().contains("'port'"));
    assertTrue(problems("\\\\srv\\share", Map.of("domain", "SALES\\x")).toString().contains("'domain'"));
    assertTrue(problems("\\\\srv\\share", Map.of("username", "SALES\\kit")).toString().contains("'username'"));
    assertTrue(problems("\\\\srv\\share", Map.of("username", "kit@sales")).toString().contains("'username'"));
    assertTrue(problems("\\\\srv\\share", Map.of("encryption", "always")).toString().contains("'encryption'"));
    for (String p : problems("\\\\srv\\sha:re", Map.of("port", "0"))) {
      assertFalse(p.contains(PASSWORD));
    }
  }

  @Test
  void anInvalidConnectionIsNotOpened() {
    assertThrows(IllegalArgumentException.class, () -> provider.open(connection("srv/share", Map.of()), Map.of("password", PASSWORD)));
  }

  @Test
  void smb1IsNeverOfferedAndSigningIsRequired() {
    SmbConfig c = SmbProvider.config(false);
    assertFalse(c.getSupportedDialects().contains(SMB2Dialect.UNKNOWN));
    assertTrue(c.getSupportedDialects().contains(SMB2Dialect.SMB_3_1_1));
    assertFalse(c.isUseMultiProtocolNegotiate(), "no SMB 1 negotiate packet");
    assertTrue(c.isSigningRequired());
    assertFalse(c.isDfsEnabled(), "a DFS referral would send the sign-in to another server");
  }

  @Test
  void aServerThatDoesntSpeakSmb2Or3IsUnsupportedSayingSo() {
    VfsException e = SmbProvider.connectFailure(new IOException(new EOFException("the server closed the connection")),
        Scrubber.of(Map.of()));
    assertInstanceOf(VfsException.Unsupported.class, e);
    assertTrue(e.getMessage().contains("SMB 1"), e.getMessage());
  }

  @Test
  void aServerThatAnswersNotLikeSmbIsUnsupported() throws Exception {
    // a server that accepts the connection and closes it at once, as an SMB 1-only server does to an SMB 2 negotiate
    try (ServerSocket s = new ServerSocket(0)) {
      Thread t = new Thread(() -> {
        try (Socket c = s.accept()) {
          c.getInputStream().read(new byte[64]);
        } catch (IOException ignored) {
          // the test is over
        }
      });
      t.setDaemon(true);
      t.start();
      VfsException e = assertThrows(VfsException.class, () -> provider.open(
          connection("\\\\127.0.0.1\\share", Map.of("port", Integer.toString(s.getLocalPort()))), Map.of("password", PASSWORD)));
      assertInstanceOf(VfsException.Unsupported.class, e, e.getMessage());
      assertTrue(e.getMessage().contains("SMB 1"));
      assertFalse(e.getMessage().contains(PASSWORD));
    }
  }

  @Test
  void aServerThatIsNotThereIsUnavailable() throws Exception {
    int port;
    try (ServerSocket s = new ServerSocket(0)) {
      port = s.getLocalPort();
    }
    VfsException e = assertThrows(VfsException.class, () -> provider.open(
        connection("\\\\127.0.0.1\\share", Map.of("port", Integer.toString(port))), Map.of("password", PASSWORD)));
    assertInstanceOf(VfsException.Unavailable.class, e, e.getMessage());
    assertInstanceOf(VfsException.Unavailable.class, SmbProvider.connectFailure(new IOException(new ConnectException("refused")),
        Scrubber.of(Map.of())));
    assertInstanceOf(VfsException.Unavailable.class, SmbProvider.connectFailure(new UnknownHostException("nowhere"),
        Scrubber.of(Map.of())));
  }

  @Test
  void theScrubberHidesThePasswordInConnectFailures() {
    VfsException e = SmbProvider.connectFailure(new IOException(new ConnectException("refused for " + PASSWORD)),
        Scrubber.of(Map.of("password", PASSWORD)));
    assertFalse(e.getMessage().contains(PASSWORD), e.getMessage());
  }

  @Test
  void thePrefixCheckComparesWithoutCaseAndOnWholeNames() {
    SmbVfsClient c = new SmbVfsClient(null, null, null, null, pathOf("Data/Area 51"), Scrubber.of(Map.of()));
    assertTrue(c.inside("\\Data\\Area 51"));
    assertTrue(c.inside("data\\area 51\\x.txt"));
    assertTrue(c.inside("\\DATA\\AREA 51\\sub\\y"));
    assertFalse(c.inside("\\Data\\Area 510\\x.txt"), "a sibling whose name starts the same is outside");
    assertFalse(c.inside("\\Data\\other.txt"));
    assertFalse(c.inside("\\"));
    SmbVfsClient top = new SmbVfsClient(null, null, null, null, VfsPath.ROOT, Scrubber.of(Map.of()));
    assertTrue(top.inside("\\anything\\at\\all"));
  }

  private static VfsPath pathOf(String s) {
    try {
      return VfsPath.of(s);
    } catch (VfsException.InvalidPath e) {
      throw new IllegalStateException(e);
    }
  }
}
