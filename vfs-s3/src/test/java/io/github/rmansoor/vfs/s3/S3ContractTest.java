package io.github.rmansoor.vfs.s3;

import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsPath;
import io.github.rmansoor.vfs.VfsProvider;
import io.github.rmansoor.vfs.testkit.TestRoot;
import io.github.rmansoor.vfs.testkit.VfsProviderContract;
import java.util.Map;
import java.util.Optional;

/** The contract kit against MinIO: the S3 provider, directly. */
class S3ContractTest extends VfsProviderContract {

  private final S3Provider provider = new S3Provider();

  @Override
  protected VfsProvider provider() {
    return provider;
  }

  @Override
  protected TestRoot newRoot() throws Exception {
    String endpoint = MinioEmulator.endpoint();
    String prefix = MinioEmulator.uniquePrefix("kit");
    VfsConnection c = new VfsConnection(S3Provider.TYPE, "kit", MinioEmulator.BUCKET, VfsPath.of(prefix), S3Provider.AUTH_KEYS,
        Map.of("accessKey", MinioEmulator.ACCESS_KEY, "endpoint", endpoint));
    return new TestRoot(c, Map.of("secretKey", MinioEmulator.SECRET_KEY), () -> MinioEmulator.deleteAll(prefix));
  }

  @Override
  protected Optional<Map<String, String>> wrongSecrets(TestRoot good) {
    return Optional.of(Map.of("secretKey", "definitely-not-the-secret-key"));
  }

  @Override
  protected Optional<VfsClient> openWithQuirk(TestRoot root, StoreQuirk quirk, String failureText) throws Exception {
    return Optional.of(provider.open(root.connection(), root.secrets(), S3Provider.MAX_OBJECT_SIZE, real -> S3Quirks.wrap(real, quirk, failureText)));
  }
}
