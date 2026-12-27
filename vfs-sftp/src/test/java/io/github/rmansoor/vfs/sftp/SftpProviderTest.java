package io.github.rmansoor.vfs.sftp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsEntry;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsPath;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** SFTP only: the host-key pin, key sign-in, the connection's checks, links out of the folder, the temporary files. */
class SftpProviderTest {

  private static final String SECRET = "TOP SECRET: outside the folder";

  private static SftpTestServer server;
  private final SftpProvider provider = new SftpProvider();

  @BeforeAll
  static void start() throws Exception {
    server = SftpTestServer.start();
  }

  @AfterAll
  static void stop() throws Exception {
    server.close();
  }

  private static VfsConnection connection(String container, String auth, Map<String, String> overrides) {
    Map<String, String> s = new HashMap<>(server.settings());
    s.putAll(overrides);
    s.values().removeIf(v -> v == null);
    return new VfsConnection(SftpProvider.TYPE, "t", container, null, auth, s);
  }

  private static Map<String, String> password() {
    return Map.of("password", SftpTestServer.PASSWORD);
  }

  private static String folder(String name) throws Exception {
    Files.createDirectories(server.folder.resolve(name));
    return "/" + name;
  }

  private static String text(VfsClient c, String path) throws Exception {
    try (InputStream in = c.read(VfsPath.of(path))) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  // ------------------------------------------------------------------------------------------------ host key

  @Test
  void aServerWithAnotherKeyIsRefusedBeforeAnyCredentialIsSent() throws Exception {
    String c = folder("pin-wrong");
    int before = SftpTestServer.SIGN_INS.get();
    VfsException.AccessDenied e = assertThrows(VfsException.AccessDenied.class, () -> provider.open(
        connection(c, SftpProvider.AUTH_PASSWORD, Map.of("hostKey", SftpTestServer.otherFingerprint())), password()));
    assertTrue(e.getMessage().contains("host key"), e.getMessage());
    assertFalse(e.getMessage().contains(SftpTestServer.PASSWORD));
    assertEquals(before, SftpTestServer.SIGN_INS.get(), "the password must not reach a server with another key");
  }

  @Test
  void theKeyCanBePinnedByItsKeyscanLineAndAmongSeveral() throws Exception {
    String c = folder("pin-line");
    String pins = SftpTestServer.otherFingerprint() + ", " + SftpTestServer.keyscanLine("127.0.0.1");
    try (VfsClient client = provider.open(connection(c, SftpProvider.AUTH_PASSWORD, Map.of("hostKey", pins)), password())) {
      client.probe();
    }
  }

  @Test
  void aFingerprintWithItsPaddingAlsoMatches() throws Exception {
    String c = folder("pin-padded");
    try (VfsClient client = provider.open(connection(c, SftpProvider.AUTH_PASSWORD,
        Map.of("hostKey", SftpTestServer.fingerprint() + "=")), password())) {
      client.probe();
    }
  }

  // ------------------------------------------------------------------------------------------------ sign in

  @Test
  void signsInWithAKey() throws Exception {
    String c = folder("key-plain");
    try (VfsClient client = provider.open(connection(c, SftpProvider.AUTH_KEY, Map.of()),
        Map.of("privateKey", SftpTestServer.clientPrivateKey(null)))) {
      client.write(VfsPath.of("a.txt"), new ByteArrayInputStream("by key".getBytes(StandardCharsets.UTF_8)), -1, null, false);
      assertEquals("by key", text(client, "a.txt"));
    }
  }

  @Test
  void signsInWithAKeyAndItsPassphrase() throws Exception {
    String c = folder("key-passphrase");
    String passphrase = "the-key-passphrase-42";
    try (VfsClient client = provider.open(connection(c, SftpProvider.AUTH_KEY, Map.of()),
        Map.of("privateKey", SftpTestServer.clientPrivateKey(passphrase), "passphrase", passphrase))) {
      client.probe();
    }
  }

  @Test
  void aWrongPassphraseIsAProblemThatNamesNoSecret() throws Exception {
    String key = SftpTestServer.clientPrivateKey("the-key-passphrase-42");
    List<String> problems = provider.problems(connection("/x", SftpProvider.AUTH_KEY, Map.of()),
        Map.of("privateKey", key, "passphrase", "not-the-passphrase-99"));
    assertEquals(1, problems.size(), problems.toString());
    assertTrue(problems.get(0).contains("privateKey"), problems.get(0));
    assertFalse(problems.get(0).contains("not-the-passphrase-99"));
    assertFalse(problems.get(0).contains("PRIVATE KEY"));
  }

  @Test
  void anUnknownKeyIsRefused() throws Exception {
    String c = folder("key-unknown");
    // a key pair the server doesn't know, in the same form
    java.security.KeyPairGenerator g = java.security.KeyPairGenerator.getInstance("EC");
    g.initialize(256);
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyPairResourceWriter.INSTANCE
        .writePrivateKey(g.generateKeyPair(), "other", null, out);
    assertThrows(VfsException.AccessDenied.class, () -> provider.open(connection(c, SftpProvider.AUTH_KEY, Map.of()),
        Map.of("privateKey", out.toString(StandardCharsets.UTF_8))));
  }

  @Test
  void aServerThatIsNotThereIsUnavailable() throws Exception {
    int port;
    try (java.net.ServerSocket s = new java.net.ServerSocket(0)) {
      port = s.getLocalPort();
    }
    assertThrows(VfsException.Unavailable.class, () -> provider.open(
        connection("/x", SftpProvider.AUTH_PASSWORD, Map.of("port", Integer.toString(port))), password()));
  }

  // ------------------------------------------------------------------------------------------------ checks

  @Test
  void theConnectionsChecks() {
    Map<String, List<String>> cases = Map.of(
        "relative/folder", List.of("absolute path"),
        "/a/../b", List.of("without . or .."),
        "/a/./b", List.of("without . or .."));
    cases.forEach((container, expected) -> {
      List<String> problems = provider.problems(connection(container, SftpProvider.AUTH_PASSWORD, Map.of()), password());
      assertEquals(1, problems.size(), container + ": " + problems);
      assertTrue(problems.get(0).contains(expected.get(0)), problems.get(0));
    });
    assertTrue(provider.problems(connection("/ok", SftpProvider.AUTH_PASSWORD, Map.of()), password()).isEmpty());

    Map<String, String> bad = new HashMap<>();
    bad.put("port", "70000");
    assertTrue(provider.problems(connection("/ok", SftpProvider.AUTH_PASSWORD, bad), password()).toString().contains("'port'"));
    bad.put("port", "ssh");
    assertTrue(provider.problems(connection("/ok", SftpProvider.AUTH_PASSWORD, bad), password()).toString().contains("'port'"));
    assertTrue(provider.problems(connection("/ok", SftpProvider.AUTH_PASSWORD, Map.of("host", "a b; c")), password())
        .toString().contains("'host'"));
    assertTrue(provider.problems(connection("/ok", SftpProvider.AUTH_PASSWORD, Map.of("hostKey", "trust me")), password())
        .toString().contains("'hostKey'"));
  }

  @Test
  void thereIsNoTrustAnyHost() {
    Map<String, String> noPin = new HashMap<>();
    noPin.put("hostKey", null);
    assertFalse(provider.problems(connection("/ok", SftpProvider.AUTH_PASSWORD, noPin), password()).isEmpty());
    assertThrows(IllegalArgumentException.class,
        () -> provider.open(connection("/ok", SftpProvider.AUTH_PASSWORD, noPin), password()));
  }

  // ------------------------------------------------------------------------------------------------ the folder

  @Test
  void aLinkOutOfTheFolderLeadsNowhere() throws Exception {
    Path base = Files.createDirectories(server.folder.resolve("links"));
    Path inside = Files.createDirectories(base.resolve("inside"));
    Path outside = Files.createDirectories(base.resolve("outside"));
    Files.writeString(outside.resolve("secret.txt"), SECRET);
    Files.createSymbolicLink(inside.resolve("dirlink"), Path.of("../outside"));
    Files.createSymbolicLink(inside.resolve("filelink"), Path.of("../outside/secret.txt"));
    Files.createDirectories(inside.resolve("sub"));
    Files.createSymbolicLink(inside.resolve("sub/back"), Path.of(".."));   // a link that stays inside is fine
    Files.writeString(inside.resolve("ok.txt"), "fine");

    try (VfsClient client = provider.open(connection("/links/inside", SftpProvider.AUTH_PASSWORD, Map.of()), password())) {
      assertEquals("fine", text(client, "sub/back/ok.txt"));
      // a listing leaves out the links that lead outside, and shows the one that stays inside as what it leads to
      assertEquals(List.of("ok.txt", "sub"),
          client.list(VfsPath.ROOT, null, 100, null).entries().stream().map(e -> e.path().name()).sorted().toList());
      List<VfsEntry> sub = client.list(VfsPath.of("sub"), null, 100, null).entries();
      assertEquals(List.of("back"), sub.stream().map(e -> e.path().name()).toList());
      assertTrue(sub.get(0).isFolder(), "a link to a folder inside is listed as a folder");
      for (String path : List.of("filelink", "dirlink/secret.txt")) {
        VfsException e = assertThrows(VfsException.AccessDenied.class, () -> text(client, path), path);
        assertFalse(e.getMessage().contains(SECRET));
        assertThrows(VfsException.AccessDenied.class, () -> client.stat(VfsPath.of(path)), path);
      }
      assertThrows(VfsException.AccessDenied.class, () -> client.list(VfsPath.of("dirlink"), null, 100, null));
      assertThrows(VfsException.AccessDenied.class, () -> client.write(VfsPath.of("dirlink/new.txt"),
          new ByteArrayInputStream(new byte[] {1}), 1, null, false));
      assertThrows(VfsException.AccessDenied.class, () -> client.delete(VfsPath.of("dirlink/secret.txt")));
      client.delete(VfsPath.of("filelink"));                // the link itself goes; what it leads to stays
    }
    assertFalse(Files.exists(inside.resolve("filelink"), java.nio.file.LinkOption.NOFOLLOW_LINKS));
    assertEquals(SECRET, Files.readString(outside.resolve("secret.txt")));
    assertFalse(Files.exists(outside.resolve("new.txt")));
  }

  @Test
  void theContainerMustExistWhenOpeningButThePrefixIsMadeWhenWrittenInto() throws Exception {
    String c = folder("prefix-made");
    VfsConnection conn = connection(c, SftpProvider.AUTH_PASSWORD, Map.of()).withPrefix(VfsPath.of("not/yet"));
    try (VfsClient client = provider.open(conn, password())) {
      client.write(VfsPath.of("f.txt"), new ByteArrayInputStream("x".getBytes(StandardCharsets.UTF_8)), 1, null, false);
    }
    assertEquals("x", Files.readString(server.folder.resolve("prefix-made/not/yet/f.txt")));

    VfsException.NotFound e = assertThrows(VfsException.NotFound.class,
        () -> provider.open(connection("/no-such-container", SftpProvider.AUTH_PASSWORD, Map.of()), password()));
    assertEquals(VfsException.NotFound.Missing.CONTAINER, e.missing());
  }

  @Test
  void aReadCutShortFailsWithoutASecretAndIsNeverAShortFile() throws Exception {
    String c = folder("cut-short");
    byte[] big = new byte[8 << 20];
    new java.util.Random(7).nextBytes(big);
    Files.write(server.folder.resolve("cut-short/big.bin"), big);
    try (VfsClient client = provider.open(connection(c, SftpProvider.AUTH_PASSWORD, Map.of()), password())) {
      InputStream in = client.read(VfsPath.of("big.bin"));
      byte[] buf = new byte[64 * 1024];
      assertTrue(in.read(buf) > 0);
      server.dropSessions();
      java.io.IOException e = assertThrows(java.io.IOException.class, () -> {
        long total = 0;
        for (int n; (n = in.read(buf)) >= 0; ) {
          total += n;
        }
        throw new AssertionError("the read ended after " + total + " more bytes, without an error");
      });
      assertFalse(String.valueOf(e.getMessage()).contains(SftpTestServer.PASSWORD));
      try {
        in.close();
      } catch (java.io.IOException closing) {
        assertFalse(String.valueOf(closing.getMessage()).contains(SftpTestServer.PASSWORD));
      }
    }
  }

  @Test
  void writesLeaveNoTemporaryFileAndListingsHideOthers() throws Exception {
    String c = folder("temps");
    Path dir = server.folder.resolve("temps");
    Files.writeString(dir.resolve(SftpVfsClient.TEMP_PREFIX + "left-over"), "crashed upload");
    try (VfsClient client = provider.open(connection(c, SftpProvider.AUTH_PASSWORD, Map.of()), password())) {
      for (int i = 0; i < 3; i++) {
        client.write(VfsPath.of("f.txt"), new ByteArrayInputStream(("v" + i).getBytes(StandardCharsets.UTF_8)), -1, null, true);
      }
      List<VfsEntry> listed = client.list(VfsPath.ROOT, null, 100, null).entries();
      assertEquals(List.of("f.txt"), listed.stream().map(e -> e.path().name()).toList());
    }
    try (Stream<Path> files = Files.list(dir)) {
      assertEquals(List.of(SftpVfsClient.TEMP_PREFIX + "left-over", "f.txt"),
          files.map(f -> f.getFileName().toString()).sorted().toList());
    }
  }
}
