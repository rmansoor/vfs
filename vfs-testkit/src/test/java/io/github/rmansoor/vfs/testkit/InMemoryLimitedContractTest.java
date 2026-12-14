package io.github.rmansoor.vfs.testkit;

/** The contract kit against the in-memory provider: InMemoryLimitedContractTest. */
class InMemoryLimitedContractTest extends InMemoryContractBase {
  InMemoryLimitedContractTest() {
    super(InMemoryProvider.Options.FULL.withMaxObjectSize(1024 * 1024), true);
  }
}
