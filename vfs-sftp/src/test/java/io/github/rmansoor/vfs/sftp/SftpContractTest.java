package io.github.rmansoor.vfs.sftp;

import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsProvider;
import io.github.rmansoor.vfs.testkit.TestRoot;
import io.github.rmansoor.vfs.testkit.VfsProviderContract;
import java.util.Map;
import java.util.Optional;

/**
 * The contract kit against an SFTP server ({@link SftpTarget}: the in-process one, or an outside one), signing in with
 * the password; each test in a new folder.
 */
class SftpContractTest extends VfsProviderContract {

  private final SftpProvider provider = new SftpProvider();

  @Override
  protected VfsProvider provider() {
    return provider;
  }

  /** The server: the in-process one, or the outside one the system properties name ({@link SftpTarget#get()}). */
  protected SftpTarget target() {
    try {
      return SftpTarget.get();
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  @Override
  protected TestRoot newRoot() throws Exception {
    SftpTarget t = target();
    String folder = t.newFolder("kit");
    VfsConnection c = new VfsConnection(SftpProvider.TYPE, "kit", folder, null, SftpProvider.AUTH_PASSWORD, t.settings);
    return new TestRoot(c, Map.of("password", t.password), () -> t.deleteTree(folder));
  }

  @Override
  protected Optional<Map<String, String>> wrongSecrets(TestRoot good) {
    return Optional.of(Map.of("password", "not-the-password-at-all-0123"));
  }

  @Override
  protected int pagingEntries() {
    return 1001;                                          // one request per file: keep the paging test short
  }
}
