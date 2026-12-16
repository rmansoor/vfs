package io.github.rmansoor.vfs.azure;

import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsPath;
import io.github.rmansoor.vfs.VfsProvider;
import io.github.rmansoor.vfs.testkit.TestRoot;
import io.github.rmansoor.vfs.testkit.VfsProviderContract;
import java.util.Map;
import java.util.Optional;

/** The contract kit against Azurite with the account key: the Azure provider, directly. */
class AzureContractTest extends VfsProviderContract {

  private final AzureProvider provider = new AzureProvider();

  @Override
  protected VfsProvider provider() {
    return provider;
  }

  @Override
  protected TestRoot newRoot() throws Exception {
    String endpoint = AzuriteEmulator.endpoint();
    String prefix = AzuriteEmulator.uniquePrefix("kit");
    VfsConnection c = new VfsConnection(AzureProvider.TYPE, "kit", AzuriteEmulator.CONTAINER, VfsPath.of(prefix),
        AzureProvider.AUTH_SHARED_KEY, Map.of("accountName", AzuriteEmulator.ACCOUNT, "endpoint", endpoint));
    return new TestRoot(c, Map.of("sharedKey", AzuriteEmulator.KEY), () -> AzuriteEmulator.deleteAll(prefix));
  }

  @Override
  protected Optional<Map<String, String>> wrongSecrets(TestRoot good) {
    // another base64 key: well formed, so the store (not the client) refuses the signature
    return Optional.of(Map.of("sharedKey", "ZGVmaW5pdGVseS1ub3QtdGhlLWFjY291bnQta2V5LWF0LWFsbC0wMTIzNDU2Nzg5"));
  }

  @Override
  protected Optional<VfsClient> openWithQuirk(TestRoot root, StoreQuirk quirk, String failureText) throws Exception {
    Optional<java.util.List<com.azure.core.http.policy.HttpPipelinePolicy>> policies = AzureQuirks.policies(quirk, failureText);
    if (policies.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(provider.open(root.connection(), root.secrets(), AzureProvider.MAX_BLOCKS * AzureProvider.MAX_BLOCK_SIZE, policies.get()));
  }
}
