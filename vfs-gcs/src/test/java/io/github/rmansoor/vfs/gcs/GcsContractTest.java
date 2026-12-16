package io.github.rmansoor.vfs.gcs;

import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsPath;
import io.github.rmansoor.vfs.VfsProvider;
import io.github.rmansoor.vfs.testkit.TestRoot;
import io.github.rmansoor.vfs.testkit.VfsProviderContract;
import java.util.Map;
import java.util.Optional;

/** The contract kit against fake-gcs-server: the GCS provider, directly. */
class GcsContractTest extends VfsProviderContract {

  private final GcsProvider provider = new GcsProvider();

  @Override
  protected VfsProvider provider() {
    return provider;
  }

  @Override
  protected TestRoot newRoot() throws Exception {
    String endpoint = FakeGcs.endpoint();
    String prefix = FakeGcs.uniquePrefix("kit");
    VfsConnection c = new VfsConnection(GcsProvider.TYPE, "kit", FakeGcs.BUCKET, VfsPath.of(prefix), GcsProvider.AUTH_SERVICE_ACCOUNT,
        Map.of("endpoint", endpoint));
    return new TestRoot(c, Map.of("serviceAccountKey", FakeGcs.goodKey()), () -> FakeGcs.deleteAll(prefix));
  }

  @Override
  protected Optional<Map<String, String>> wrongSecrets(TestRoot good) {
    return Optional.of(Map.of("serviceAccountKey", FakeGcs.wrongKey()));
  }

  @Override
  protected Optional<VfsClient> openWithQuirk(TestRoot root, StoreQuirk quirk, String failureText) throws Exception {
    return Optional.of(provider.open(root.connection(), root.secrets(), GcsProvider.MAX_OBJECT_SIZE, real -> GcsQuirks.wrap(real, quirk, failureText)));
  }
}
