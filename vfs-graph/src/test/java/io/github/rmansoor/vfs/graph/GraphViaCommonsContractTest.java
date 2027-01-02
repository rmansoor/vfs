package io.github.rmansoor.vfs.graph;

import io.github.rmansoor.vfs.VfsProvider;
import io.github.rmansoor.vfs.commons.CommonsBridgeProvider;

/** The contract kit against the scripted Graph, <em>through</em> the commons-vfs2 adapter. */
class GraphViaCommonsContractTest extends GraphContractTest {

  private final VfsProvider bridge = new CommonsBridgeProvider(super.provider());

  @Override
  protected VfsProvider provider() {
    return bridge;
  }
}
