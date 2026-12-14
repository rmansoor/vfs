package io.github.rmansoor.vfs.commons;

import io.github.rmansoor.vfs.testkit.InMemoryProvider;

/** The contract kit through commons-vfs2, over a store with native folders. */
class AdapterFullContractTest extends AdapterContractBase {
  AdapterFullContractTest() {
    super(InMemoryProvider.Options.FULL, true);
  }
}
