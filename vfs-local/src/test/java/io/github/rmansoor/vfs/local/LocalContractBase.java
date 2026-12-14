package io.github.rmansoor.vfs.local;

import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsPath;
import io.github.rmansoor.vfs.VfsProvider;
import io.github.rmansoor.vfs.testkit.TestRoot;
import io.github.rmansoor.vfs.testkit.VfsProviderContract;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** The contract kit against {@link LocalProvider}; the subclasses decide whether a prefix is used. */
abstract class LocalContractBase extends VfsProviderContract {

  private final Path base;
  private final VfsProvider provider;
  private final String prefix;

  LocalContractBase(String prefix) {
    try {
      this.base = Files.createTempDirectory("vfs-local-contract-").toRealPath();
      this.provider = new LocalProvider(List.of(base));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    this.prefix = prefix;
  }

  /** The provider to test; the commons-vfs2 variant wraps it. */
  protected VfsProvider underlying() {
    return provider;
  }

  @Override
  protected VfsProvider provider() {
    return provider;
  }

  @Override
  protected TestRoot newRoot() throws Exception {
    Path container = Files.createTempDirectory(base, "root-");
    VfsPath p = prefix == null ? VfsPath.ROOT : VfsPath.of(prefix);
    Files.createDirectories(container.resolve(p.toString()));
    VfsConnection c = new VfsConnection(LocalProvider.TYPE, "local test", container.toString(), p, null, Map.of());
    return new TestRoot(c, Map.of(), () -> TestFiles.deleteTree(base));
  }

  @Override
  protected int pagingEntries() {
    return 1100;
  }
}
