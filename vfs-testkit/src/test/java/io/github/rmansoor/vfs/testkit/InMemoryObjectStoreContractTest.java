package io.github.rmansoor.vfs.testkit;

/** The contract kit against the in-memory provider: InMemoryObjectStoreContractTest. */
class InMemoryObjectStoreContractTest extends InMemoryContractBase {
  InMemoryObjectStoreContractTest() {
    super(InMemoryProvider.Options.OBJECT_STORE, true);
  }
}
