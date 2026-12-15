package io.github.rmansoor.vfs.azure;

import io.github.rmansoor.vfs.VfsProvider;
import io.github.rmansoor.vfs.commons.CommonsBridgeProvider;

/** The contract kit against Azurite, <em>through</em> the commons-vfs2 adapter. */
class AzureViaCommonsContractTest extends AzureContractTest {

  private final VfsProvider bridge = new CommonsBridgeProvider(super.provider());

  @Override
  protected VfsProvider provider() {
    return bridge;
  }
}
