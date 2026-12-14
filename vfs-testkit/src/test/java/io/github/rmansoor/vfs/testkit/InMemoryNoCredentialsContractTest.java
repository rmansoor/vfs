package io.github.rmansoor.vfs.testkit;

/** The contract kit against the in-memory provider: InMemoryNoCredentialsContractTest. */
class InMemoryNoCredentialsContractTest extends InMemoryContractBase {
  InMemoryNoCredentialsContractTest() {
    super(InMemoryProvider.Options.OBJECT_STORE.withMaxObjectSize(2 * 1024 * 1024), false);
  }
}
