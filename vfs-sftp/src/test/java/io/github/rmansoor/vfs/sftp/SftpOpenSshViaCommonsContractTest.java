package io.github.rmansoor.vfs.sftp;

import io.github.rmansoor.vfs.VfsProvider;
import io.github.rmansoor.vfs.commons.CommonsBridgeProvider;

/** The contract kit against OpenSSH, <em>through</em> the commons-vfs2 adapter. */
class SftpOpenSshViaCommonsContractTest extends SftpOpenSshContractTest {

  private final VfsProvider bridge = new CommonsBridgeProvider(super.provider());

  @Override
  protected VfsProvider provider() {
    return bridge;
  }
}
