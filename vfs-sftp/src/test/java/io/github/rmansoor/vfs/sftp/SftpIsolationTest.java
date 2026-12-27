package io.github.rmansoor.vfs.sftp;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * A connection uses only its own settings and secrets: not the ~/.ssh/config, the keys in ~/.ssh nor the SSH agent of
 * the process that runs it (a server, a worker). The tests' home folder (set in the pom) holds a key the server accepts
 * and a config with a host alias; neither may help.
 */
class SftpIsolationTest {

  private static SftpTestServer server;

  @BeforeAll
  static void start() throws Exception {
    Path home = Path.of(System.getProperty("user.home"));
    assumeTrue(home.endsWith("test-home"), "runs only with the tests' own home folder (see the pom)");
    server = SftpTestServer.start();
    Files.createDirectories(server.folder.resolve("c"));
    Path ssh = Files.createDirectories(home.resolve(".ssh"));
    Files.writeString(ssh.resolve("id_ecdsa"), SftpTestServer.clientPrivateKey(null));
    Files.writeString(ssh.resolve("config"), "Host kit-alias\n  HostName 127.0.0.1\n  Port " + server.port() + "\n"
        + "  User " + SftpTestServer.USER + "\n  IdentityFile " + ssh.resolve("id_ecdsa") + "\n");
  }

  @AfterAll
  static void stop() throws Exception {
    if (server != null) {
      server.close();
    }
  }

  private static VfsConnection connection(Map<String, String> overrides) {
    Map<String, String> s = new HashMap<>(server.settings());
    s.putAll(overrides);
    return new VfsConnection(SftpProvider.TYPE, "t", "/c", null, SftpProvider.AUTH_PASSWORD, s);
  }

  @Test
  void theKeysInTheProcesssHomeAreNotOffered() {
    // with the home's key offered, the server would let this in despite the wrong password
    assertThrows(VfsException.AccessDenied.class, () -> new SftpProvider().open(connection(Map.of()),
        Map.of("password", "not-the-password-at-all-0123")));
  }

  @Test
  void theProcesssSshConfigIsNotRead() {
    // with the config read, the alias would lead to the server
    assertThrows(VfsException.Unavailable.class, () -> new SftpProvider().open(connection(Map.of("host", "kit-alias")),
        Map.of("password", SftpTestServer.PASSWORD)));
  }
}
