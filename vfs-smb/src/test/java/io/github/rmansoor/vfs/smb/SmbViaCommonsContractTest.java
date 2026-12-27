package io.github.rmansoor.vfs.smb;

import io.github.rmansoor.vfs.VfsProvider;
import io.github.rmansoor.vfs.commons.CommonsBridgeProvider;

/** The contract kit against Samba, <em>through</em> the commons-vfs2 adapter. */
class SmbViaCommonsContractTest extends SmbContractTest {

  private final VfsProvider bridge = new CommonsBridgeProvider(super.provider());

  @Override
  protected VfsProvider provider() {
    return bridge;
  }
}
