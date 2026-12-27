package io.github.rmansoor.vfs.smb;

import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsPath;
import io.github.rmansoor.vfs.VfsProvider;
import io.github.rmansoor.vfs.testkit.TestRoot;
import io.github.rmansoor.vfs.testkit.VfsProviderContract;
import java.util.Map;
import java.util.Optional;

/** The contract kit against Samba ({@link SambaEmulator}), signing in with the password; each test in a new folder. */
class SmbContractTest extends VfsProviderContract {

  private final SmbProvider provider = new SmbProvider();

  @Override
  protected VfsProvider provider() {
    return provider;
  }

  /** The server: the Samba container. */
  protected SmbTarget target() {
    return SambaEmulator.target();
  }

  @Override
  protected TestRoot newRoot() throws Exception {
    SmbTarget t = target();
    String folder = t.newFolder("kit");
    VfsConnection c = t.connection(VfsPath.of(folder));
    return new TestRoot(c, Map.of("password", t.password), () -> t.deleteTree(folder));
  }

  @Override
  protected Optional<Map<String, String>> wrongSecrets(TestRoot good) {
    return Optional.of(Map.of("password", "not-the-password-at-all-0123"));
  }

  @Override
  protected int pagingEntries() {
    return 1001;                                          // several requests per file: keep the paging test short
  }
}
