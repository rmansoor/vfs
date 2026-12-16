package io.github.rmansoor.vfs.testkit;

import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsProvider;
import java.util.Map;
import java.util.Optional;

/**
 * The contract kit against a provider with one {@link Fault}. Not a test of its own (its name does not match the
 * Surefire patterns): {@link FaultsAreCaughtTest} runs it with the launcher, one fault and one kit test at a time.
 */
class FaultRun extends VfsProviderContract {

  /** The fault to inject; set by the test that launches this class. */
  static volatile Fault fault = Fault.NONE;

  private static final String RIGHT = "correct-horse-battery";
  private static final String WRONG = "wrong-horse-battery!";

  private final FaultyProvider provider = new FaultyProvider(
      new InMemoryProvider(FaultyProvider.optionsFor(fault)), fault, Map.of(InMemoryProvider.PASSWORD, RIGHT));

  @Override
  protected VfsProvider provider() {
    return provider;
  }

  @Override
  protected TestRoot newRoot() {
    String password = fault == Fault.TEST_SECRET_TOO_SHORT ? "short" : RIGHT;
    String store = provider.inner().createStore(password);
    VfsConnection c = VfsConnection.of(InMemoryProvider.TYPE, "test", store, Map.of());
    return new TestRoot(c, Map.of(InMemoryProvider.PASSWORD, password), () -> provider.inner().dropStore(store));
  }

  @Override
  protected Optional<Map<String, String>> wrongSecrets(TestRoot good) {
    return Optional.of(Map.of(InMemoryProvider.PASSWORD, fault == Fault.WRONG_SECRETS_ARE_THE_RIGHT_ONES ? RIGHT : WRONG));
  }

  @Override
  protected int pagingEntries() {
    return 1010;
  }

  @Override
  protected long largeObjectSize() {
    return 8L * 1024 * 1024 + 1;
  }

  @Override
  protected Optional<VfsClient> openWithQuirk(TestRoot root, StoreQuirk quirk, String failureText) throws Exception {
    return Optional.of(provider.openWithQuirk(root.connection(), root.secrets(), quirk, failureText));
  }
}
