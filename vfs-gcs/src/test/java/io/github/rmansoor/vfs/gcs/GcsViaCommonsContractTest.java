package io.github.rmansoor.vfs.gcs;

import io.github.rmansoor.vfs.VfsProvider;
import io.github.rmansoor.vfs.commons.CommonsBridgeProvider;

/** The contract kit against fake-gcs-server, <em>through</em> the commons-vfs2 adapter. */
class GcsViaCommonsContractTest extends GcsContractTest {

  private final VfsProvider bridge = new CommonsBridgeProvider(super.provider());

  @Override
  protected VfsProvider provider() {
    return bridge;
  }
}
