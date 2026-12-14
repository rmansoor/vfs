package io.github.rmansoor.vfs.s3;

import io.github.rmansoor.vfs.VfsProvider;
import io.github.rmansoor.vfs.commons.CommonsBridgeProvider;

/** The contract kit against MinIO, <em>through</em> the commons-vfs2 adapter. */
class S3ViaCommonsContractTest extends S3ContractTest {

  private final VfsProvider bridge = new CommonsBridgeProvider(super.provider());

  @Override
  protected VfsProvider provider() {
    return bridge;
  }
}
