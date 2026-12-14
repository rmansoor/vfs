package io.github.rmansoor.vfs.local;

import io.github.rmansoor.vfs.VfsProvider;
import io.github.rmansoor.vfs.commons.CommonsBridgeProvider;

/** The contract kit against a local folder, <em>through</em> the commons-vfs2 adapter. */
class LocalViaCommonsContractTest extends LocalContractBase {

  private final VfsProvider bridge;

  LocalViaCommonsContractTest() {
    super("through/commons");
    this.bridge = new CommonsBridgeProvider(underlying());
  }

  @Override
  protected VfsProvider provider() {
    return bridge;
  }
}
