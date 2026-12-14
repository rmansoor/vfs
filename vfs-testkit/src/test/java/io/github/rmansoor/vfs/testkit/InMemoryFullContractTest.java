package io.github.rmansoor.vfs.testkit;

/** The contract kit against the in-memory provider: InMemoryFullContractTest. */
class InMemoryFullContractTest extends InMemoryContractBase {
  InMemoryFullContractTest() {
    super(InMemoryProvider.Options.FULL, true);
  }
}
