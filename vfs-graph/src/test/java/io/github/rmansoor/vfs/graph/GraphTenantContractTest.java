package io.github.rmansoor.vfs.graph;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.rmansoor.vfs.Page;
import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsEntry;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsPath;
import io.github.rmansoor.vfs.VfsProvider;
import io.github.rmansoor.vfs.testkit.TestRoot;
import io.github.rmansoor.vfs.testkit.VfsProviderContract;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;

/**
 * The contract kit against a real Microsoft 365 tenant. Skipped unless these environment variables are set (see the
 * README, "Checking against a real tenant"):
 * {@code VFS_GRAPH_TENANT}, {@code VFS_GRAPH_CLIENT_ID}, {@code VFS_GRAPH_DRIVE}, and {@code VFS_GRAPH_CLIENT_SECRET} or
 * {@code VFS_GRAPH_CERTIFICATE_FILE}; {@code VFS_GRAPH_CLOUD} is optional. Each test works in a new folder
 * {@code vfs-kit/<uuid>} of the drive and deletes it afterwards (into the site's recycle bin).
 */
class GraphTenantContractTest extends VfsProviderContract {

  private final GraphProvider provider = new GraphProvider();

  private static String env(String name) {
    String v = System.getenv(name);
    return v == null || v.isBlank() ? null : v.strip();
  }

  private static boolean configured() {
    return env("VFS_GRAPH_TENANT") != null && env("VFS_GRAPH_CLIENT_ID") != null && env("VFS_GRAPH_DRIVE") != null
        && (env("VFS_GRAPH_CLIENT_SECRET") != null || env("VFS_GRAPH_CERTIFICATE_FILE") != null);
  }

  @Override
  @BeforeEach
  protected void openRoot() throws Exception {
    assumeTrue(configured(), "no test tenant configured (VFS_GRAPH_* environment variables)");
    super.openRoot();
  }

  @Override
  protected VfsProvider provider() {
    return provider;
  }

  private static Map<String, String> secrets() throws Exception {
    if (env("VFS_GRAPH_CERTIFICATE_FILE") != null) {
      return Map.of("certificate", java.nio.file.Files.readString(java.nio.file.Path.of(env("VFS_GRAPH_CERTIFICATE_FILE"))));
    }
    return Map.of("clientSecret", env("VFS_GRAPH_CLIENT_SECRET"));
  }

  private static VfsConnection connection(VfsPath prefix) {
    Map<String, String> settings = new HashMap<>();
    settings.put("tenant", env("VFS_GRAPH_TENANT"));
    settings.put("clientId", env("VFS_GRAPH_CLIENT_ID"));
    if (env("VFS_GRAPH_CLOUD") != null) {
      settings.put("cloud", env("VFS_GRAPH_CLOUD"));
    }
    String method = env("VFS_GRAPH_CERTIFICATE_FILE") != null ? GraphProvider.AUTH_CERTIFICATE : GraphProvider.AUTH_SECRET;
    return new VfsConnection(GraphProvider.TYPE, "tenant-kit", env("VFS_GRAPH_DRIVE"), prefix, method, settings);
  }

  @Override
  protected TestRoot newRoot() throws Exception {
    VfsPath folder = VfsPath.of("vfs-kit/" + UUID.randomUUID());
    Map<String, String> secrets = secrets();
    try (VfsClient c = provider.open(connection(VfsPath.ROOT), secrets)) {
      c.mkdir(folder);
    }
    return new TestRoot(connection(folder), secrets, () -> {
      try (VfsClient c = provider.open(connection(VfsPath.ROOT), secrets)) {
        deleteTree(c, folder);
      }
    });
  }

  private static void deleteTree(VfsClient c, VfsPath folder) throws VfsException {
    String token = null;
    do {
      Page page;
      try {
        page = c.list(folder, null, 0, token);
      } catch (VfsException.NotFound e) {
        return;
      }
      for (VfsEntry e : page.entries()) {
        if (e.isFolder()) {
          deleteTree(c, e.path());
        } else {
          c.delete(e.path());
        }
      }
      token = page.nextToken();
    } while (token != null);
    c.delete(folder);
  }

  @Override
  protected Optional<Map<String, String>> wrongSecrets(TestRoot good) {
    return env("VFS_GRAPH_CLIENT_SECRET") != null && env("VFS_GRAPH_CERTIFICATE_FILE") == null
        ? Optional.of(Map.of("clientSecret", "not-the-client-secret-at-all-0123")) : Optional.empty();
  }

  @Override
  protected int pagingEntries() {
    return 1001;                                           // one upload each: keep the paging test short
  }
}
