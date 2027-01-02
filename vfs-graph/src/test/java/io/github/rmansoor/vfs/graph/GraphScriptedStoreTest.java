package io.github.rmansoor.vfs.graph;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.rmansoor.vfs.Scrubber;
import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsPath;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * What the contract kit can't provoke: throttling and {@code Retry-After}, upload sessions and their chunks, the
 * conflict behaviour on the wire, where the token goes and where it doesn't, the token's cache, Graph's recursive folder
 * delete, and error bodies that repeat secrets. Against a {@link GraphStub} of its own; no network.
 */
class GraphScriptedStoreTest {

  private static final String ROOT = "scripted";
  private static final byte[] SMALL = "small content".getBytes(java.nio.charset.StandardCharsets.UTF_8);

  private GraphStub stub;
  private final List<Long> sleeps = new CopyOnWriteArrayList<>();
  private GraphHttp.Tuning tuning;

  @TempDir
  Path spool;

  @BeforeEach
  void start() throws Exception {
    stub = new GraphStub();
    stub.mkdirs(GraphStub.DRIVE, ROOT);
    tuning = GraphHttp.Tuning.DEFAULT.withSleeper(sleeps::add).withSpoolDir(spool);
  }

  @AfterEach
  void stop() {
    stub.close();
  }

  private VfsConnection connection(String drive) throws Exception {
    return new VfsConnection(GraphProvider.TYPE, "scripted", drive, VfsPath.of(ROOT), GraphProvider.AUTH_SECRET,
        GraphContractTest.settings());
  }

  private VfsClient client() throws Exception {
    return client(tuning);
  }

  private VfsClient client(GraphHttp.Tuning t) throws Exception {
    return new GraphProvider(stub.endpoints(), t).open(connection(GraphStub.DRIVE), Map.of("clientSecret", GraphStub.CLIENT_SECRET));
  }

  private static VfsPath p(String s) throws Exception {
    return VfsPath.of(s);
  }

  private static void put(VfsClient c, String path, byte[] data, boolean overwrite) throws Exception {
    c.write(p(path), new ByteArrayInputStream(data), data.length, null, overwrite);
  }

  private static byte[] bytes(int n, int seed) {
    byte[] b = new byte[n];
    for (int i = 0; i < n; i++) {
      b[i] = (byte) (i * 31 + seed);
    }
    return b;
  }

  private static byte[] read(VfsClient c, String path) throws Exception {
    try (InputStream in = c.read(p(path))) {
      return in.readAllBytes();
    }
  }

  /** Neither the client secret nor an access token in the message, the causes or the stack trace. */
  private static void assertClean(Throwable t) {
    StringWriter w = new StringWriter();
    t.printStackTrace(new PrintWriter(w));
    String all = w + " " + t.getMessage();
    assertFalse(all.contains(GraphStub.CLIENT_SECRET), all);
    assertFalse(all.contains("stub-access-token-"), all);
    assertFalse(all.contains("tempauth-"), all);
  }

  // --------------------------------------------------------------------------------------------- throttling

  @Test
  void throttlingIsRetriedAfterRetryAfter() throws Exception {
    try (VfsClient c = client()) {
      put(c, "a.txt", SMALL, true);
      stub.retryAfterSeconds = 7;
      stub.throttleNext.set(2);
      assertEquals(SMALL.length, c.stat(p("a.txt")).size());
      assertEquals(List.of(7000L, 7000L), sleeps, "waited as Graph asked, twice");
    }
  }

  @Test
  void throttlingThatDoesNotStopIsUnavailable() throws Exception {
    try (VfsClient c = client()) {
      stub.throttleNext.set(1000);
      int before = stub.log.size();
      VfsException.Unavailable e = assertThrows(VfsException.Unavailable.class, () -> c.stat(p("a.txt")));
      assertTrue(e.getMessage().contains("throttling"), e.getMessage());
      assertEquals(GraphHttp.Tuning.DEFAULT.attempts(), stub.log.size() - before, "five sends (the token is cached)");
      assertEquals(4, sleeps.size());
      assertClean(e);
    }
  }

  @Test
  void aRetryAfterLongerThanTheLimitIsUnavailableAtOnce() throws Exception {
    try (VfsClient c = client()) {
      stub.retryAfterSeconds = 3600;
      stub.throttleNext.set(1);
      VfsException.Unavailable e = assertThrows(VfsException.Unavailable.class, () -> c.stat(p("a.txt")));
      assertTrue(e.getMessage().contains("3600 s"), e.getMessage());
      assertEquals(List.of(), sleeps, "no hour-long wait in a call");
    }
  }

  @Test
  void unavailableWithoutRetryAfterBacksOff() throws Exception {
    try (VfsClient c = client()) {
      put(c, "a.txt", SMALL, true);
      stub.throttleStatus = 503;
      stub.retryAfterSeconds = -1;
      stub.throttleNext.set(3);
      c.stat(p("a.txt"));
      assertEquals(List.of(1000L, 2000L, 4000L), sleeps);
    }
  }

  @Test
  void aThrottledChunkIsSentAgain() throws Exception {
    try (VfsClient c = client(tuning.withChunkSize(4 * GraphVfsClient.CHUNK_MULTIPLE))) {
      byte[] data = bytes(GraphVfsClient.SIMPLE_MAX + 100_000, 3);
      stub.throttleUploadsNext.set(1);
      put(c, "big.bin", data, true);
      assertArrayEquals(data, read(c, "big.bin"));
      assertEquals(List.of(1000L), sleeps);
      assertEquals(5, stub.requests("PUT /upload/").size(), "four chunks, one of them twice");
    }
  }

  @Test
  void theTokenEndpointBusyIsUnavailable() throws Exception {
    stub.tokenEndpointStatus = 503;
    VfsException.Unavailable e = assertThrows(VfsException.Unavailable.class, this::client, "open signs in");
    assertEquals(4, sleeps.size(), "retried");
    assertClean(e);
  }

  // ------------------------------------------------------------------------------------------------ writes

  @Test
  void aCreateWithoutOverwriteSendsConflictBehaviourFail() throws Exception {
    try (VfsClient c = client()) {
      put(c, "new.txt", SMALL, false);
      put(c, "new.txt", SMALL, true);
      List<String> puts = stub.requests("PUT /v1.0/drives/");
      assertEquals(2, puts.size(), String.valueOf(puts));
      assertTrue(puts.get(0).contains("/root:/scripted/new.txt:/content?@microsoft.graph.conflictBehavior=fail"), puts.get(0));
      assertTrue(puts.get(1).contains("conflictBehavior=replace"), puts.get(1));
    }
  }

  @Test
  void aLargeFileGoesThroughAnUploadSessionInChunksWithoutTheToken() throws Exception {
    try (VfsClient c = client(tuning.withChunkSize(4 * GraphVfsClient.CHUNK_MULTIPLE))) {
      byte[] data = bytes(GraphVfsClient.SIMPLE_MAX + 1, 7);
      put(c, "dir/big.bin", data, false);
      assertArrayEquals(data, read(c, "dir/big.bin"));
      assertEquals(1, stub.requests("POST /v1.0/drives/" + GraphHttp.encodeSegment(GraphStub.DRIVE) + "/root:/scripted/dir/big.bin:/createUploadSession").size());
      List<String> chunks = stub.requests("PUT /upload/");
      assertEquals(4, chunks.size(), "4 MiB and a byte in chunks of 1.25 MiB");
      assertTrue(chunks.stream().noneMatch(l -> l.endsWith("[auth]")), "no token to the upload URL");
      assertTrue(stub.requests("PUT /v1.0/").isEmpty(), "no simple upload");
      assertEquals(List.of(), stub.leakedAuthorization);
      // the session carries the conflict behaviour: a second create is refused, the first content stays
      VfsException.AlreadyExists e = assertThrows(VfsException.AlreadyExists.class, () -> put(c, "dir/big.bin", bytes(SMALL.length, 1), false));
      assertClean(e);
      assertArrayEquals(data, read(c, "dir/big.bin"));
    }
  }

  @Test
  void aSessionThatLosesTheRaceIsAlreadyExists() throws Exception {
    try (VfsClient c = client(tuning.withChunkSize(4 * GraphVfsClient.CHUNK_MULTIPLE))) {
      byte[] data = bytes(GraphVfsClient.SIMPLE_MAX + 10, 1);
      // a file appears after the session was made: the last chunk is refused (conflictBehavior=fail), nothing replaced
      InputStream in = new ByteArrayInputStream(data) {
        private boolean made;

        @Override
        public synchronized int read(byte[] b, int off, int len) {
          if (!made) {
            made = true;
            try (VfsClient other = client()) {
              put(other, "race.bin", SMALL, true);
            } catch (Exception e) {
              throw new IllegalStateException(e);
            }
          }
          return super.read(b, off, len);
        }
      };
      assertThrows(VfsException.AlreadyExists.class, () -> c.write(p("race.bin"), in, data.length, null, false));
      assertArrayEquals(SMALL, read(c, "race.bin"));
    }
  }

  @Test
  void aStreamShorterOrLongerThanAnnouncedOnASessionPublishesNothing() throws Exception {
    try (VfsClient c = client(tuning.withChunkSize(4 * GraphVfsClient.CHUNK_MULTIPLE))) {
      int announced = GraphVfsClient.SIMPLE_MAX + 1000;
      assertThrows(VfsException.Unavailable.class,
          () -> c.write(p("short.bin"), new ByteArrayInputStream(bytes(announced - 1, 1)), announced, null, true));
      assertThrows(VfsException.Unavailable.class,
          () -> c.write(p("long.bin"), new ByteArrayInputStream(bytes(announced + 1, 1)), announced, null, true));
      assertFalse(c.exists(p("short.bin")));
      assertFalse(c.exists(p("long.bin")));
      assertEquals(2, stub.requests("DELETE /upload/").size(), "both sessions cancelled");
    }
  }

  @Test
  void anUnknownLengthOverFourMegabytesIsSpooledAndTheSpoolIsRemoved() throws Exception {
    try (VfsClient c = client(tuning.withChunkSize(8 * GraphVfsClient.CHUNK_MULTIPLE))) {
      byte[] data = bytes(GraphVfsClient.SIMPLE_MAX * 2 + 5, 9);
      c.write(p("unknown.bin"), new ByteArrayInputStream(data), -1, null, true);
      assertArrayEquals(data, read(c, "unknown.bin"));
      assertEquals(1, stub.requests("POST /v1.0/drives/" + GraphHttp.encodeSegment(GraphStub.DRIVE) + "/root:/scripted/unknown.bin:/createUploadSession").size());
      try (Stream<Path> left = Files.list(spool)) {
        assertEquals(0, left.count(), "the spooled copy is deleted");
      }
      byte[] small = bytes(GraphVfsClient.SIMPLE_MAX, 2);
      c.write(p("unknown-small.bin"), new ByteArrayInputStream(small), -1, null, true);
      assertArrayEquals(small, read(c, "unknown-small.bin"));
    }
  }

  @Test
  void anUploadUrlThatIsNotHttpsIsNotUsed() throws Exception {
    stub.uploadHost = "ftp://127.0.0.1:1";
    try (VfsClient c = client()) {
      VfsException.Unavailable e = assertThrows(VfsException.Unavailable.class,
          () -> put(c, "big.bin", bytes(GraphVfsClient.SIMPLE_MAX + 1, 1), true));
      assertTrue(e.getMessage().contains("isn't https"), e.getMessage());
      assertClean(e);
    }
  }

  // ----------------------------------------------------------------------------------------------- reading

  @Test
  void aDownloadFollowsTheRedirectWithoutTheToken() throws Exception {
    try (VfsClient c = client()) {
      put(c, "r.txt", SMALL, true);
      assertArrayEquals(SMALL, read(c, "r.txt"));
      List<String> downloads = stub.requests("GET /download/");
      assertEquals(1, downloads.size());
      assertFalse(downloads.get(0).endsWith("[auth]"));
      assertEquals(List.of(), stub.leakedAuthorization);
    }
  }

  // ---------------------------------------------------------------------------------------------- listing

  @Test
  void aNextLinkToAnotherHostIsNotFollowed() throws Exception {
    try (VfsClient c = client(tuning.withListPageSize(2))) {
      for (String n : List.of("a", "b", "c")) {
        put(c, "l/" + n, SMALL, true);
      }
      assertEquals(3, c.list(p("l"), null, 0, null).entries().size(), "pages of two are followed");
      stub.foreignNextLink = true;
      VfsException.Unavailable e = assertThrows(VfsException.Unavailable.class, () -> c.list(p("l"), null, 0, null));
      assertTrue(e.getMessage().contains("next-page link"), e.getMessage());
    }
  }

  // -------------------------------------------------------------------------------------------- the token

  @Test
  void theTokenIsCachedAndRenewedWhenRefused() throws Exception {
    try (VfsClient c = client()) {
      for (int i = 0; i < 5; i++) {
        put(c, "t" + i + ".txt", SMALL, true);
      }
      assertEquals(1, stub.tokensIssued(), "one token for many calls");
      stub.revokeIssuedTokensOnce = true;
      assertEquals(SMALL.length, c.stat(p("t0.txt")).size(), "a refused token is renewed once");
      assertEquals(2, stub.tokensIssued());
    }
  }

  @Test
  void aTokenAboutToEndIsRenewed() throws Exception {
    stub.tokenLifetime = 60;                               // less than the five minutes kept in hand
    try (VfsClient c = client()) {
      long before = stub.tokensIssued();
      c.mkdir(p("x"));
      assertTrue(stub.tokensIssued() > before, "not taken from the cache");
    }
  }

  @Test
  void theTokenEndpointsRefusalNamesTheCauseAndNoSecret() throws Exception {
    stub.echoSecrets = true;
    VfsConnection wrongTenant = new VfsConnection(GraphProvider.TYPE, "x", GraphStub.DRIVE, VfsPath.of(ROOT),
        GraphProvider.AUTH_SECRET, Map.of("tenant", "contoso.onmicrosoft.com", "clientId", GraphStub.CLIENT_ID));
    GraphProvider provider = new GraphProvider(stub.endpoints(), tuning);
    VfsException.AccessDenied e = assertThrows(VfsException.AccessDenied.class,
        () -> provider.open(wrongTenant, Map.of("clientSecret", GraphStub.CLIENT_SECRET)));
    assertTrue(e.getMessage().contains("AADSTS90002") && e.getMessage().contains("tenant doesn't exist"), e.getMessage());
    assertClean(e);
    VfsException.AccessDenied wrong = assertThrows(VfsException.AccessDenied.class,
        () -> provider.open(connection(GraphStub.DRIVE), Map.of("clientSecret", "a-wrong-secret-that-is-long")));
    assertTrue(wrong.getMessage().contains("client secret is wrong"), wrong.getMessage());
    assertFalse(wrong.getMessage().contains("a-wrong-secret-that-is-long"), wrong.getMessage());
  }

  @Test
  void errorBodiesThatRepeatTheTokenAreScrubbed() throws Exception {
    try (VfsClient c = client()) {
      put(c, "e.txt", SMALL, true);
      stub.echoSecrets = true;
      stub.throttleStatus = 500;                           // not retried: the message of Graph reaches the exception
      stub.throttleNext.set(1);
      VfsException e = assertThrows(VfsException.class, () -> c.stat(p("e.txt")));
      assertTrue(e.getMessage().contains(Scrubber.MASK), e.getMessage());
      assertClean(e);
      assertNull(e.getCause(), "no raw cause");
    }
  }

  // ------------------------------------------------------------------------------------------------ delete

  @Test
  void aFolderWithEntriesIsNotDeletedAndNoDeleteIsSent() throws Exception {
    try (VfsClient c = client()) {
      put(c, "full/f.txt", SMALL, true);
      assertThrows(VfsException.NotEmpty.class, () -> c.delete(p("full")));
      assertTrue(stub.requests("DELETE /v1.0/").isEmpty(), "Graph would have deleted it with everything in it");
    }
  }

  @Test
  void aFolderThatGetsAnEntryBeforeTheDeleteIsKept() throws Exception {
    try (VfsClient c = client()) {
      c.mkdir(p("empty"));
      // an entry arrives between the provider's check and its DELETE: the folder's eTag no longer matches (If-Match)
      stub.beforeDelete = () -> stub.mkdirs(GraphStub.DRIVE, ROOT + "/empty/arrived");
      assertThrows(VfsException.NotEmpty.class, () -> c.delete(p("empty")));
      assertTrue(c.exists(p("empty/arrived")), "nothing was deleted");
      assertEquals(1, stub.requests("DELETE /v1.0/").size());
    }
  }

  @Test
  void aMissingDriveIsNotFoundOfTheContainerFromOpen() throws Exception {
    VfsException.NotFound e = assertThrows(VfsException.NotFound.class, () -> new GraphProvider(stub.endpoints(), tuning)
        .open(connection("b!no-such-drive"), Map.of("clientSecret", GraphStub.CLIENT_SECRET)));
    assertEquals(VfsException.NotFound.Missing.CONTAINER, e.missing());
  }

  @Test
  void aDriveThatGoesAwayIsNotFoundOfTheContainer() throws Exception {
    stub.addDrive("b!short-lived");
    try (VfsClient c = new GraphProvider(stub.endpoints(), tuning).open(connection("b!short-lived"),
        Map.of("clientSecret", GraphStub.CLIENT_SECRET))) {
      stub.removeDrive("b!short-lived");
      assertEquals(VfsException.NotFound.Missing.CONTAINER, assertThrows(VfsException.NotFound.class, c::probe).missing());
    }
  }

  @Test
  void aMissingPrefixIsNotFoundOfTheContainerAndAWriteMakesIt() throws Exception {
    VfsConnection fresh = new VfsConnection(GraphProvider.TYPE, "x", GraphStub.DRIVE, VfsPath.of("not/yet"),
        GraphProvider.AUTH_SECRET, GraphContractTest.settings());
    try (VfsClient c = new GraphProvider(stub.endpoints(), tuning).open(fresh, Map.of("clientSecret", GraphStub.CLIENT_SECRET))) {
      assertEquals(VfsException.NotFound.Missing.CONTAINER, assertThrows(VfsException.NotFound.class, c::probe).missing());
      put(c, "f.txt", SMALL, true);
      c.probe();
      assertTrue(c.stat(VfsPath.ROOT).isFolder());
    }
  }
}
