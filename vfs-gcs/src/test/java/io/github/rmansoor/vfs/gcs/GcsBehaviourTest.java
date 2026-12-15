package io.github.rmansoor.vfs.gcs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.rmansoor.vfs.Page;
import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsEntry;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsPath;
import java.io.ByteArrayInputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Behaviour of the provider that the contract kit does not cover, against fake-gcs-server. */
class GcsBehaviourTest {

  private final GcsProvider provider = new GcsProvider();
  private String prefix;
  private VfsClient client;

  private VfsConnection connection(String pfx, String bucket) throws Exception {
    return new VfsConnection("gcs", "t", bucket, VfsPath.of(pfx), null, Map.of("endpoint", FakeGcs.endpoint()));
  }

  @BeforeEach
  void open() throws Exception {
    prefix = FakeGcs.uniquePrefix("behaviour");
    client = provider.open(connection(prefix, FakeGcs.BUCKET), Map.of("serviceAccountKey", FakeGcs.goodKey()));
  }

  @AfterEach
  void close() {
    if (client != null) {
      client.close();
    }
    if (prefix != null) {
      FakeGcs.deleteAll(prefix);
    }
  }

  /** Puts an object directly through the emulator's upload API, as another tool would. */
  private void adminPut(String name) throws Exception {
    FakeGcs.send("POST", FakeGcs.endpoint() + "/upload/storage/v1/b/" + FakeGcs.BUCKET + "/o?uploadType=media&name="
        + URLEncoder.encode(name, StandardCharsets.UTF_8), "x");
  }

  private static VfsPath p(String s) throws Exception {
    return VfsPath.of(s);
  }

  private List<String> names(String folder) throws Exception {
    return client.list(p(folder), null, 0, null).entries().stream().map(VfsEntry::name).toList();
  }

  @Test
  void aFolderMarkerObjectIsAFolderNotAFile() throws Exception {
    adminPut(prefix + "/marked/");                      // what the Cloud Console makes for "create folder"
    assertEquals(List.of("marked"), names(""));
    assertEquals(VfsEntry.Kind.FOLDER, client.stat(p("marked")).kind());
    assertEquals(List.of(), names("marked"), "an empty folder lists nothing, and is not a missing folder");
    client.write(p("marked/f.txt"), new ByteArrayInputStream(new byte[] {1}), 1, null, true);
    assertEquals(List.of("f.txt"), names("marked"), "the marker itself is not listed as a file");
    assertThrows(VfsException.NotEmpty.class, () -> client.delete(p("marked")));
    client.delete(p("marked/f.txt"));
    client.delete(p("marked"));
    assertFalse(client.exists(p("marked")));
  }

  @Test
  void namesThatNoPathCanNameAreLeftOutOfListings() throws Exception {
    adminPut(prefix + "/good.txt");
    adminPut(prefix + "/has:colon.txt");
    adminPut(prefix + "/100%.txt");
    adminPut(prefix + "/sub/ok.txt");
    adminPut(prefix + "/odd:dir/inner.txt");
    assertEquals(List.of("good.txt", "sub"), names(""));
  }

  @Test
  void aFolderSortsWhereItsNameDoesInTheStoresOrder() throws Exception {
    adminPut(prefix + "/a.txt");
    adminPut(prefix + "/a/inner.txt");
    adminPut(prefix + "/a0.txt");
    adminPut(prefix + "/b.txt");
    assertEquals(List.of("a.txt", "a", "a0.txt", "b.txt"), names(""));
  }

  @Test
  void aFilteredPageMayBeShortAndStillHaveAToken() throws Exception {
    for (int i = 0; i < 6; i++) {
      adminPut(prefix + "/f" + i + (i == 5 ? ".csv" : ".txt"));
    }
    Page first = client.list(VfsPath.ROOT, "*.csv", 3, null);
    assertEquals(List.of(), first.entries());
    assertTrue(first.hasMore());
    Page second = client.list(VfsPath.ROOT, "*.csv", 3, first.nextToken());
    assertEquals(List.of("f5.csv"), second.entries().stream().map(VfsEntry::name).toList());
    assertFalse(second.hasMore());
  }

  @Test
  void aConnectionSeesNothingOutsideItsPrefixNotEvenASiblingWithTheSameStart() throws Exception {
    adminPut(prefix + "/inside.txt");
    adminPut(prefix + "-sibling/outside.txt");
    adminPut(prefix + "x/outside2.txt");
    try {
      assertEquals(List.of("inside.txt"), names(""));
      assertFalse(client.exists(p("outside.txt")));
      String sibling = prefix.substring(prefix.lastIndexOf('/') + 1) + "-sibling/outside.txt";
      assertThrows(VfsException.InvalidPath.class, () -> VfsPath.of("../" + sibling));
    } finally {
      FakeGcs.deleteAll(prefix + "-sibling");
      FakeGcs.deleteAll(prefix + "x");
    }
  }

  @Test
  void aSemicolonInAFolderNameNeverLeaksTheEntriesOfAnotherPrefix() throws Exception {
    // fake-gcs-server (Go) drops a query parameter that holds a ';', so it lists the bucket's top instead of the folder.
    // Google's service does not. Whatever the server does, the client must never show entries from another prefix.
    adminPut(prefix + "/semi");
    adminPut(prefix + "/semi-other/x.txt");
    adminPut(prefix + "/semi;colon/inner.txt");
    try {
      List<String> listed = names("semi;colon");
      assertEquals(List.of("inner.txt"), listed, "a server that keeps the ';' lists the folder");
    } catch (VfsException.NotFound e) {
      // a server that drops the prefix: the client found nothing of its own, and said so
    }
    client.write(p("semi;new.txt"), new ByteArrayInputStream(new byte[] {1}), 1, null, false);
    assertEquals(1, client.stat(p("semi;new.txt")).size(), "files with a ';' are read and written by name, without a listing");
    assertEquals(List.of("semi", "semi-other", "semi;colon", "semi;new.txt"), names(""));
  }

  @Test
  void aWriteThatReceivesFewerBytesThanAnnouncedIsNotPublished() throws Exception {
    // A stream that returns exactly N-1 bytes cleanly (no IOException), but the write announced N bytes.
    int n = 20;
    byte[] data = new byte[n - 1];
    java.io.InputStream short_stream = new java.io.InputStream() {
      private int at;

      @Override
      public int read() throws java.io.IOException {
        return at < data.length ? data[at++] : -1;
      }

      @Override
      public int read(byte[] b, int off, int len) throws java.io.IOException {
        if (at >= data.length) {
          return -1;
        }
        int count = Math.min(len, data.length - at);
        System.arraycopy(data, at, b, off, count);
        at += count;
        return count;
      }
    };
    assertThrows(VfsException.Unavailable.class, () -> client.write(p("short.bin"), short_stream, n, null, true));
    assertFalse(client.exists(p("short.bin")), "a truncated write must not publish a partial file");
  }

  @Test
  void aFolderWhoseEntriesAreOnASecondPageIsNotReportedMissing() throws Exception {
    // Put a file at the top level that sorts before 'zzz/', and a file inside 'zzz'.
    // When listing root with limit=1, the first page returns 'aaa.txt' and a token; 'zzz/' is on page 2.
    // list("zzz", null, 0, null) must succeed, not throw NotFound.
    adminPut(prefix + "/aaa.txt");
    adminPut(prefix + "/zzz/file.txt");
    // list the root with limit=1: the first page has 'aaa.txt', not 'zzz/'
    Page first = client.list(VfsPath.ROOT, null, 1, null);
    assertEquals(1, first.entries().size());
    assertEquals("aaa.txt", first.entries().get(0).name());
    assertTrue(first.hasMore(), "zzz/ is on a second page");
    // list the zzz folder directly: must work even though the folder only appears on page 2 of the root listing
    java.util.List<VfsEntry> entries = client.list(p("zzz"), null, 0, null).entries();
    assertEquals(List.of("file.txt"), entries.stream().map(VfsEntry::name).toList());
  }

  @Test
  void aStreamThatFailsPublishesNothingEvenAfterAWholeChunk() throws Exception {
    byte[] data = new byte[9 << 20];                 // more than one chunk of 8 MiB, so a part has been sent
    java.io.InputStream failing = new java.io.InputStream() {
      private int at;

      @Override
      public int read() throws java.io.IOException {
        if (at >= data.length) {
          throw new java.io.IOException("the source broke");
        }
        return data[at++];
      }

      @Override
      public int read(byte[] b, int off, int len) throws java.io.IOException {
        if (at >= data.length) {
          throw new java.io.IOException("the source broke");
        }
        int n = Math.min(len, data.length - at);
        System.arraycopy(data, at, b, off, n);
        at += n;
        return n;
      }
    };
    assertThrows(VfsException.Unavailable.class, () -> client.write(p("partial.bin"), failing, -1, null, true));
    assertFalse(client.exists(p("partial.bin")), "a failed write leaves no partial file");
  }

  @Test
  void theSizeLimitAppliesWhetherOrNotTheLengthIsKnown() throws Exception {
    try (VfsClient small = provider.open(connection(prefix, FakeGcs.BUCKET), Map.of("serviceAccountKey", FakeGcs.goodKey()), 1000)) {
      byte[] ok = new byte[1000];
      small.write(p("ok.bin"), new ByteArrayInputStream(ok), 1000, null, true);
      small.write(p("ok2.bin"), new ByteArrayInputStream(ok), -1, null, true);
      byte[] big = new byte[1001];
      ByteArrayInputStream announced = new ByteArrayInputStream(big);
      assertThrows(VfsException.Unsupported.class, () -> small.write(p("big.bin"), announced, 1001, null, true));
      assertEquals(1001, announced.available(), "a length over the limit is refused before a byte is read or sent");
      assertThrows(VfsException.Unsupported.class, () -> small.write(p("big2.bin"), new ByteArrayInputStream(big), -1, null, true));
      assertFalse(small.exists(p("big.bin")));
      assertFalse(small.exists(p("big2.bin")));
      assertEquals(1000, small.stat(p("ok2.bin")).size());
    }
  }

  @Test
  void aMissingBucketIsNotFound() throws Exception {
    try (VfsClient c = provider.open(connection(prefix, "no-such-bucket-xyz"), Map.of("serviceAccountKey", FakeGcs.goodKey()))) {
      assertThrows(VfsException.NotFound.class, c::probe);
    }
  }

  @Test
  void theKeyIsReallyUsedToSignInAndAWrongOneIsRefusedByTheTokenEndpoint() throws Exception {
    int issued = FakeGcs.TOKENS_ISSUED.get();
    int refused = FakeGcs.TOKENS_REFUSED.get();
    try (VfsClient c = provider.open(connection(prefix, FakeGcs.BUCKET), Map.of("serviceAccountKey", FakeGcs.goodKey()))) {
      c.probe();
    }
    assertTrue(FakeGcs.TOKENS_ISSUED.get() > issued, "a token was fetched with the key's signature");
    try (VfsClient c = provider.open(connection(prefix, FakeGcs.BUCKET), Map.of("serviceAccountKey", FakeGcs.wrongKey()))) {
      assertThrows(VfsException.AccessDenied.class, c::probe);
    }
    assertTrue(FakeGcs.TOKENS_REFUSED.get() > refused, "the token endpoint refused the other key");
  }

  @Test
  void aWellFormedTokenWithoutThisProvidersTagIsRefused() throws Exception {
    for (String token : new String[] {"YWJj", "s3:", "az:", "gs:", "eDp5"}) {
      if (token.equals("gs:")) {
        continue;                                      // its own tag alone is the case after the loop
      }
      assertThrows(IllegalArgumentException.class, () -> client.list(VfsPath.ROOT, null, 10, token), token);
    }
    assertThrows(IllegalArgumentException.class, () -> client.list(VfsPath.ROOT, null, 10, "gs:"), "a tag without a token");
  }
}
