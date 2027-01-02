package io.github.rmansoor.vfs.graph;

import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsPath;
import io.github.rmansoor.vfs.VfsProvider;
import io.github.rmansoor.vfs.testkit.TestRoot;
import io.github.rmansoor.vfs.testkit.VfsProviderContract;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The contract kit against the scripted Graph ({@link GraphStub}), signing in with a client secret; each test in a new
 * folder of the stub's drive. Needs no network and no Microsoft account.
 */
class GraphContractTest extends VfsProviderContract {

  /** One stub for every test of the JVM: its threads are daemons. */
  static final GraphStub STUB = start();

  private static GraphStub start() {
    try {
      return new GraphStub();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private final GraphProvider provider = new GraphProvider(STUB.endpoints(), GraphHttp.Tuning.DEFAULT);

  @Override
  protected VfsProvider provider() {
    return provider;
  }

  /** The settings of a connection to the stub's tenant. */
  static Map<String, String> settings() {
    return Map.of("tenant", GraphStub.TENANT, "clientId", GraphStub.CLIENT_ID);
  }

  /** The authentication method of the test roots. */
  protected String authMethod() {
    return GraphProvider.AUTH_SECRET;
  }

  /** The secrets of the test roots. */
  protected Map<String, String> secrets() {
    return Map.of("clientSecret", GraphStub.CLIENT_SECRET);
  }

  @Override
  protected TestRoot newRoot() throws Exception {
    String folder = "kit/" + UUID.randomUUID();
    STUB.mkdirs(GraphStub.DRIVE, folder);
    VfsConnection c = new VfsConnection(GraphProvider.TYPE, "kit", GraphStub.DRIVE, VfsPath.of(folder), authMethod(), settings());
    return new TestRoot(c, secrets(), () -> STUB.removeTree(GraphStub.DRIVE, folder));
  }

  @Override
  protected Optional<Map<String, String>> wrongSecrets(TestRoot good) {
    return Optional.of(Map.of("clientSecret", "not-the-client-secret-at-all-0123"));
  }

  @Override
  protected Optional<VfsClient> openWithQuirk(TestRoot root, StoreQuirk quirk, String failureText) throws Exception {
    switch (quirk) {
      case EMPTY_FIRST_PAGES -> {
        return Optional.of(new GraphProvider(STUB.quirkEndpoints(), GraphHttp.Tuning.DEFAULT).open(root.connection(), root.secrets()));
      }
      case READ_FAILS_MID_STREAM -> {
        GraphHttp.Tuning failing = GraphHttp.Tuning.DEFAULT.withDownloads(in -> new FilterInputStream(in) {
          private int served;

          @Override
          public int read() throws IOException {
            fail();
            served++;
            return super.read();
          }

          @Override
          public int read(byte[] b, int off, int len) throws IOException {
            fail();
            int n = super.read(b, off, Math.min(len, 8));
            served += Math.max(n, 0);
            return n;
          }

          private void fail() throws IOException {
            if (served >= 16) {
              throw new IOException(failureText);
            }
          }
        });
        return Optional.of(new GraphProvider(STUB.endpoints(), failing).open(root.connection(), root.secrets()));
      }
      default -> {
        return Optional.empty();
      }
    }
  }
}
