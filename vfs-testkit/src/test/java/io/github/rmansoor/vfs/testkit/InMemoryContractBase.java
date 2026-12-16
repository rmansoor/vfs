package io.github.rmansoor.vfs.testkit;

import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsProvider;
import java.util.Map;
import java.util.Optional;

/** Runs the contract kit against {@link InMemoryProvider} with some options. */
abstract class InMemoryContractBase extends VfsProviderContract {

  static final String RIGHT = "correct-horse-battery";
  static final String WRONG = "wrong-horse-battery!";

  private final InMemoryProvider provider;
  private final boolean password;

  InMemoryContractBase(InMemoryProvider.Options options, boolean password) {
    this.provider = new InMemoryProvider(options);
    this.password = password;
  }

  @Override
  protected VfsProvider provider() {
    return provider;
  }

  @Override
  protected TestRoot newRoot() {
    String store = provider.createStore(password ? RIGHT : null);
    VfsConnection c = VfsConnection.of(InMemoryProvider.TYPE, "test", store, Map.of());
    return new TestRoot(c, password ? Map.of(InMemoryProvider.PASSWORD, RIGHT) : Map.of(), () -> provider.dropStore(store));
  }

  @Override
  protected Optional<Map<String, String>> wrongSecrets(TestRoot good) {
    return password ? Optional.of(Map.of(InMemoryProvider.PASSWORD, WRONG)) : Optional.empty();
  }

  @Override
  protected Optional<VfsClient> openWithQuirk(TestRoot root, StoreQuirk quirk, String failureText) throws Exception {
    return Optional.of(provider.openWithQuirk(root.connection(), root.secrets(), quirk, failureText));
  }
}
