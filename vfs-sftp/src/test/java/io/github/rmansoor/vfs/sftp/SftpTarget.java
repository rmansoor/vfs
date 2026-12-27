package io.github.rmansoor.vfs.sftp;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.SftpClientFactory;

/**
 * The SFTP server the tests run against. By default {@link SftpTestServer}, in this JVM, started once. With the system
 * property {@code vfs.sftp.it.host} set, an outside server instead (such as a throwaway OpenSSH container):
 * {@code vfs.sftp.it.port}, {@code .user}, {@code .hostKey} (its pin) and {@code .base}, a writable folder on it in
 * which each test makes its own; the password in the environment variable {@code VFS_SFTP_IT_PASSWORD}, so that it
 * isn't on a command line.
 */
final class SftpTarget {

  private static SftpTarget instance;

  final Map<String, String> settings;
  final String password;
  /** A writable folder on the server, absolute; each test's container is made inside it. */
  final String base;
  /** The in-process server, or null for an outside one. */
  final SftpTestServer server;

  SftpTarget(Map<String, String> settings, String password, String base, SftpTestServer server) {
    this.settings = settings;
    this.password = password;
    this.base = base;
    this.server = server;
  }

  static synchronized SftpTarget get() throws IOException {
    if (instance == null) {
      String host = System.getProperty("vfs.sftp.it.host");
      if (host == null || host.isBlank()) {
        SftpTestServer s = SftpTestServer.start();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
          try {
            s.close();
          } catch (IOException ignored) {
            // the JVM is ending
          }
        }));
        instance = new SftpTarget(s.settings(), SftpTestServer.PASSWORD, "", s);
      } else {
        instance = new SftpTarget(Map.of("host", host, "port", System.getProperty("vfs.sftp.it.port", "22"),
            "username", System.getProperty("vfs.sftp.it.user"), "hostKey", System.getProperty("vfs.sftp.it.hostKey")),
            System.getenv("VFS_SFTP_IT_PASSWORD"), System.getProperty("vfs.sftp.it.base", ""), null);
      }
    }
    return instance;
  }

  boolean outside() {
    return server == null;
  }

  /** A new, empty folder on the server for one test: its absolute path. */
  String newFolder(String name) throws IOException {
    String folder = base + "/" + name + "-" + UUID.randomUUID();
    try (Raw r = raw()) {
      r.sftp.mkdir(folder);
    }
    return folder;
  }

  /** Removes a folder and everything in it (links are removed, not followed). */
  void deleteTree(String folder) throws IOException {
    try (Raw r = raw()) {
      r.deleteTree(folder);
    }
  }

  /** A plain SFTP session, outside the provider, for setting up and cleaning up. */
  Raw raw() throws IOException {
    SshClient ssh = SshClient.setUpDefaultClient();
    SftpProvider.HostKeys pins = SftpProvider.HostKeys.parse(settings.get("hostKey"));
    ssh.setServerKeyVerifier((session, remote, key) -> pins.matches(key));
    ssh.setKeyIdentityProvider(org.apache.sshd.common.keyprovider.KeyIdentityProvider.EMPTY_KEYS_PROVIDER);
    ssh.start();
    try {
      ClientSession session = ssh.connect(settings.get("username"), settings.get("host"),
          Integer.parseInt(settings.get("port"))).verify(SftpProvider.TIMEOUT).getSession();
      session.addPasswordIdentity(password);
      session.auth().verify(SftpProvider.TIMEOUT);
      return new Raw(ssh, session, SftpClientFactory.instance().createSftpClient(session));
    } catch (IOException | RuntimeException e) {
      ssh.stop();
      throw e;
    }
  }

  static final class Raw implements AutoCloseable {
    private final SshClient ssh;
    private final ClientSession session;
    final SftpClient sftp;

    private Raw(SshClient ssh, ClientSession session, SftpClient sftp) {
      this.ssh = ssh;
      this.session = session;
      this.sftp = sftp;
    }

    void deleteTree(String folder) throws IOException {
      List<SftpClient.DirEntry> entries = new ArrayList<>();
      for (SftpClient.DirEntry e : sftp.readDir(folder)) {
        if (!e.getFilename().equals(".") && !e.getFilename().equals("..")) {
          entries.add(e);
        }
      }
      for (SftpClient.DirEntry e : entries) {
        String path = folder + "/" + e.getFilename();
        if (e.getAttributes().isDirectory()) {
          deleteTree(path);
        } else {
          sftp.remove(path);
        }
      }
      sftp.rmdir(folder);
    }

    @Override
    public void close() throws IOException {
      try {
        sftp.close();
        session.close(true);
      } finally {
        ssh.stop();
      }
    }
  }
}
