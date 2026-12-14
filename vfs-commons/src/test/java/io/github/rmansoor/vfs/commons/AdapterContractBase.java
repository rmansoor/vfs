package io.github.rmansoor.vfs.commons;

import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsProvider;
import io.github.rmansoor.vfs.testkit.InMemoryProvider;
import io.github.rmansoor.vfs.testkit.TestRoot;
import io.github.rmansoor.vfs.testkit.VfsProviderContract;
import java.util.Map;
import java.util.Optional;

/** The contract kit through the adapter, over the in-memory provider. */
abstract class AdapterContractBase extends VfsProviderContract {

  private static final String RIGHT = "correct-horse-battery";
  private static final String WRONG = "wrong-horse-battery!";

  private final InMemoryProvider store;
  private final VfsProvider bridge;
  private final boolean password;

  AdapterContractBase(InMemoryProvider.Options options, boolean password) {
    this.store = new InMemoryProvider(options);
    this.bridge = new CommonsBridgeProvider(store);
    this.password = password;
  }

  @Override
  protected VfsProvider provider() {
    return bridge;
  }

  @Override
  protected TestRoot newRoot() {
    String container = store.createStore(password ? RIGHT : null);
    VfsConnection c = VfsConnection.of(InMemoryProvider.TYPE, "adapter test", container, Map.of());
    return new TestRoot(c, password ? Map.of(InMemoryProvider.PASSWORD, RIGHT) : Map.of(), () -> {
      org.junit.jupiter.api.Assertions.assertEquals(0, store.openClients(), "the adapter must close every client it opened");
      store.dropStore(container);
    });
  }

  @Override
  protected Optional<Map<String, String>> wrongSecrets(TestRoot good) {
    return password ? Optional.of(Map.of(InMemoryProvider.PASSWORD, WRONG)) : Optional.empty();
  }
}
