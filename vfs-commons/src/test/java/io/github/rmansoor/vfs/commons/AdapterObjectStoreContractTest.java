package io.github.rmansoor.vfs.commons;

import io.github.rmansoor.vfs.testkit.InMemoryProvider;

/** The contract kit through commons-vfs2, over an object store (prefix folders) with a size limit. */
class AdapterObjectStoreContractTest extends AdapterContractBase {
  AdapterObjectStoreContractTest() {
    super(InMemoryProvider.Options.OBJECT_STORE.withMaxObjectSize(2L * 1024 * 1024), true);
  }
}
