package io.github.rmansoor.vfs.sftp;

import io.github.rmansoor.vfs.VfsProvider;
import io.github.rmansoor.vfs.commons.CommonsBridgeProvider;

/** The contract kit against an SFTP server, <em>through</em> the commons-vfs2 adapter. */
class SftpViaCommonsContractTest extends SftpContractTest {

  private final VfsProvider bridge = new CommonsBridgeProvider(super.provider());

  @Override
  protected VfsProvider provider() {
    return bridge;
  }
}
