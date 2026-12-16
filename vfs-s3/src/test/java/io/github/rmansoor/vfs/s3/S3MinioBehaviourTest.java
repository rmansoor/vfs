package io.github.rmansoor.vfs.s3;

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
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;

/** Behaviour of the provider that the contract kit does not cover, against MinIO. */
class S3MinioBehaviourTest {

  private final S3Provider provider = new S3Provider();
  private String prefix;
  private VfsClient client;
  private S3Client admin;

  private VfsConnection connection(String pfx) throws Exception {
    return new VfsConnection("s3", "t", MinioEmulator.BUCKET, VfsPath.of(pfx), "keys",
        Map.of("accessKey", MinioEmulator.ACCESS_KEY, "endpoint", MinioEmulator.endpoint()));
  }

  @BeforeEach
  void open() throws Exception {
    prefix = MinioEmulator.uniquePrefix("behaviour");
    client = provider.open(connection(prefix), Map.of("secretKey", MinioEmulator.SECRET_KEY));
    admin = MinioEmulator.admin();
  }

  @AfterEach
  void close() {
    if (client != null) {
      client.close();
    }
    if (admin != null) {
      admin.close();
      MinioEmulator.deleteAll(prefix);
    }
  }

  private void adminPut(String key) {
    admin.putObject(b -> b.bucket(MinioEmulator.BUCKET).key(key), RequestBody.fromString("x"));
  }

  private static VfsPath p(String s) throws Exception {
    return VfsPath.of(s);
  }

  private List<String> names(String folder) throws Exception {
    return client.list(p(folder), null, 0, null).entries().stream().map(VfsEntry::name).toList();
  }

  @Test
  void aFolderMarkerObjectIsAFolderNotAFile() throws Exception {
    adminPut(prefix + "/marked/");                      // what some consoles make for "new folder"
    assertEquals(List.of("marked"), names(""));
    assertEquals(VfsEntry.Kind.FOLDER, client.stat(p("marked")).kind());
    assertEquals(List.of(), names("marked"), "an empty folder lists nothing, and is not a missing folder");
    client.write(p("marked/f.txt"), new ByteArrayInputStream(new byte[] {1}), 1, null, true);
    assertEquals(List.of("f.txt"), names("marked"), "the marker itself is not listed as a file");
    assertThrows(VfsException.NotEmpty.class, () -> client.delete(p("marked")));
    client.delete(p("marked/f.txt"));
    client.delete(p("marked"));                         // now empty: the marker goes
    assertFalse(client.exists(p("marked")));
  }

  @Test
  void keysThatNoPathCanNameAreLeftOutOfListings() throws Exception {
    adminPut(prefix + "/good.txt");
    adminPut(prefix + "/has:colon.txt");
    adminPut(prefix + "/100%.txt");
    adminPut(prefix + "/trailing .txt ");
    adminPut(prefix + "/sub/ok.txt");
    adminPut(prefix + "/odd:dir/inner.txt");
    assertEquals(List.of("good.txt", "sub"), names(""), "only what a VfsPath can name");
  }

  @Test
  void aFolderSortsWhereItsKeyDoesInTheStoresOrder() throws Exception {
    adminPut(prefix + "/a.txt");
    adminPut(prefix + "/a/inner.txt");
    adminPut(prefix + "/a0.txt");
    adminPut(prefix + "/b.txt");
    // Keys in UTF-8 order: a.txt, a/ (the folder), a0.txt, b.txt. A plain order by name would put the folder first.
    assertEquals(List.of("a.txt", "a", "a0.txt", "b.txt"), names(""));
  }

  @Test
  void aFilteredPageMayBeShortAndStillHaveAToken() throws Exception {
    for (int i = 0; i < 6; i++) {
      adminPut(prefix + "/f" + i + (i == 5 ? ".csv" : ".txt"));
    }
    Page first = client.list(VfsPath.ROOT, "*.csv", 3, null);
    assertEquals(List.of(), first.entries(), "the first three keys are .txt files");
    assertTrue(first.hasMore(), "but the listing is not over");
    Page second = client.list(VfsPath.ROOT, "*.csv", 3, first.nextToken());
    assertEquals(List.of("f5.csv"), second.entries().stream().map(VfsEntry::name).toList());
    assertFalse(second.hasMore());
  }

  @Test
  void aConnectionSeesNothingOutsideItsPrefixNotEvenASiblingWithTheSameStart() throws Exception {
    adminPut(prefix + "/inside.txt");
    adminPut(prefix + "-sibling/outside.txt");           // same start, another folder
    adminPut(prefix + "x/outside2.txt");
    adminPut("behaviour-other/outside3.txt");
    assertEquals(List.of("inside.txt"), names(""));
    String sibling = prefix.substring(prefix.lastIndexOf('/') + 1) + "-sibling/outside.txt";
    assertFalse(client.exists(p("outside.txt")), "the sibling's file is not at this root");
    assertThrows(VfsException.InvalidPath.class, () -> VfsPath.of("../" + sibling), "and no path can climb to it");
    // The key a write makes is the prefix and the path, nothing else.
    client.write(p("w.txt"), new ByteArrayInputStream("w".getBytes(StandardCharsets.UTF_8)), 1, null, true);
    assertTrue(admin.listObjectsV2(b -> b.bucket(MinioEmulator.BUCKET).prefix(prefix + "/w.txt")).contents().size() == 1);
  }

  @Test
  void aWriteOverAFolderOrAFileUnderAFileFollowsTheContract() throws Exception {
    client.write(p("dir/file.txt"), new ByteArrayInputStream(new byte[] {1}), 1, null, true);
    assertThrows(VfsException.AlreadyExists.class, () -> client.write(p("dir"), new ByteArrayInputStream(new byte[] {1}), 1, null, true));
    assertThrows(VfsException.AlreadyExists.class, () -> client.write(p("dir"), new ByteArrayInputStream(new byte[] {1}), 1, null, false));
    assertThrows(VfsException.AlreadyExists.class, () -> client.mkdir(p("dir/file.txt")));
  }

  @Test
  void theSizeLimitAppliesWhetherOrNotTheLengthIsKnown() throws Exception {
    try (VfsClient small = provider.open(connection(prefix), Map.of("secretKey", MinioEmulator.SECRET_KEY), 1000)) {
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
  void aMissingBucketIsNotFoundAndAWrongKeyIsAccessDenied() throws Exception {
    VfsConnection nobucket = new VfsConnection("s3", "t", "no-such-bucket-xyz", VfsPath.ROOT, "keys",
        Map.of("accessKey", MinioEmulator.ACCESS_KEY, "endpoint", MinioEmulator.endpoint()));
    try (VfsClient c = provider.open(nobucket, Map.of("secretKey", MinioEmulator.SECRET_KEY))) {
      assertThrows(VfsException.NotFound.class, c::probe);
    }
    VfsConnection wrongKey = new VfsConnection("s3", "t", MinioEmulator.BUCKET, VfsPath.ROOT, "keys",
        Map.of("accessKey", "no-such-access-key", "endpoint", MinioEmulator.endpoint()));
    try (VfsClient c = provider.open(wrongKey, Map.of("secretKey", MinioEmulator.SECRET_KEY))) {
      assertThrows(VfsException.AccessDenied.class, c::probe);
    }
  }

  @Test
  void aStreamThatFailsPublishesNothingWithOrWithoutALength() throws Exception {
    // 9 MiB of data, then the stream fails: announced as 10 MiB, as 20 MiB, and of unknown length
    for (long given : new long[] {10L << 20, 20L << 20, -1}) {
      byte[] data = new byte[9 << 20];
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
      assertThrows(VfsException.Unavailable.class, () -> client.write(p("partial.bin"), failing, given, null, true), "length " + given);
      assertFalse(client.exists(p("partial.bin")), "a failed write leaves no partial file (length " + given + ")");
    }
  }

  @Test
  void aWellFormedTokenWithoutThisProvidersTagIsRefused() throws Exception {
    for (String token : new String[] {"YWJj", "s3:", "az:", "gs:", "eDp5"}) {
      if (token.equals("s3:")) {
        continue;                                      // its own tag alone is the case after the loop
      }
      assertThrows(IllegalArgumentException.class, () -> client.list(VfsPath.ROOT, null, 10, token), token);
    }
    assertThrows(IllegalArgumentException.class, () -> client.list(VfsPath.ROOT, null, 10, "s3:"), "a tag without a token");
  }

  @Test
  void aStreamOfTheWrongLengthIsRefusedAboveTheReplayLimitToo() throws Exception {
    int announced = (int) S3VfsClient.REPLAY_LIMIT + 1;    // above the in-memory create path
    for (boolean overwrite : new boolean[] {false, true}) {
      for (int actual : new int[] {announced - 1, announced + 1}) {
        String name = "len-" + overwrite + "-" + actual + ".bin";
        if (overwrite) {
          client.write(p(name), new ByteArrayInputStream(new byte[] {7}), 1, null, true);
        }
        byte[] data = new byte[actual];
        assertThrows(VfsException.class, () -> client.write(p(name), new ByteArrayInputStream(data), announced, null, overwrite),
            "announced " + announced + ", gave " + actual + ", overwrite=" + overwrite);
        if (overwrite) {
          assertEquals(1, client.stat(p(name)).size(), "the old file is unchanged: " + name);
        } else {
          assertFalse(client.exists(p(name)), "nothing published: " + name);
        }
      }
    }
  }
}
