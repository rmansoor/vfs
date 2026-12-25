package io.github.rmansoor.vfs.azure;

import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsPath;
import io.github.rmansoor.vfs.VfsProvider;
import io.github.rmansoor.vfs.testkit.TestRoot;
import io.github.rmansoor.vfs.testkit.VfsProviderContract;
import java.util.Map;
import java.util.Optional;

/** The contract kit against Azurite with a SAS token of the container: the {@code sas} authentication method. */
class AzureSasContractTest extends VfsProviderContract {

  private final AzureProvider provider = new AzureProvider();

  @Override
  protected VfsProvider provider() {
    return provider;
  }

  @Override
  protected TestRoot newRoot() throws Exception {
    String endpoint = AzuriteEmulator.endpoint();
    String prefix = AzuriteEmulator.uniquePrefix("kit-sas");
    VfsConnection c = new VfsConnection(AzureProvider.TYPE, "kit", AzuriteEmulator.CONTAINER, VfsPath.of(prefix),
        AzureProvider.AUTH_SAS, Map.of("accountName", AzuriteEmulator.ACCOUNT, "endpoint", endpoint));
    return new TestRoot(c, Map.of("sasToken", AzuriteEmulator.containerSas("racwdl")), () -> AzuriteEmulator.deleteAll(prefix));
  }

  @Override
  protected Optional<Map<String, String>> wrongSecrets(TestRoot good) {
    // the same token with its signature changed
    String token = good.secrets().get("sasToken");
    String bad = token.replaceAll("sig=[^&]*", "sig=bm90LXRoZS1yaWdodC1zaWduYXR1cmUtYXQtYWxsLTAxMjM0NTY3ODk%3D");
    return Optional.of(Map.of("sasToken", bad));
  }

  @Override
  protected Optional<VfsConnection> missingContainer(TestRoot good) {
    // the token is signed for its own container: the store refuses it (403) on any other, existing or not
    return Optional.empty();
  }

  @Override
  protected Optional<VfsClient> openWithQuirk(TestRoot root, StoreQuirk quirk, String failureText) throws Exception {
    return Optional.of(provider.open(root.connection(), root.secrets(), AzureProvider.MAX_BLOCKS * AzureProvider.MAX_BLOCK_SIZE,
        AzureQuirks.policies(quirk, failureText)));
  }

  @Override
  protected int midStreamReadSize() {
    return (5 << 20) + 17;                               // more than the stream's first 4 MiB chunk
  }
}
