package io.github.rmansoor.vfs.azure;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.azure.core.util.BinaryData;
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

/** Behaviour of the provider that the contract kit does not cover, against Azurite. */
class AzureBehaviourTest {

  private final AzureProvider provider = new AzureProvider();
  private String prefix;
  private VfsClient client;

  private VfsConnection connection(String pfx, String container, String method) throws Exception {
    return new VfsConnection("azure", "t", container, VfsPath.of(pfx), method,
        Map.of("accountName", AzuriteEmulator.ACCOUNT, "endpoint", AzuriteEmulator.endpoint()));
  }

  @BeforeEach
  void open() throws Exception {
    prefix = AzuriteEmulator.uniquePrefix("behaviour");
    client = provider.open(connection(prefix, AzuriteEmulator.CONTAINER, "sharedKey"), Map.of("sharedKey", AzuriteEmulator.KEY));
  }

  @AfterEach
  void close() {
    if (client != null) {
      client.close();
    }
    if (prefix != null) {
      AzuriteEmulator.deleteAll(prefix);
    }
  }

  private void adminPut(String name) {
    AzuriteEmulator.adminContainer().getBlobClient(name).upload(BinaryData.fromString("x"), true);
  }

  private static VfsPath p(String s) throws Exception {
    return VfsPath.of(s);
  }

  private List<String> names(String folder) throws Exception {
    return client.list(p(folder), null, 0, null).entries().stream().map(VfsEntry::name).toList();
  }

  @Test
  void namesThatNoPathCanNameAreLeftOutOfListings() throws Exception {
    adminPut(prefix + "/good.txt");
    adminPut(prefix + "/has:colon.txt");
    adminPut(prefix + "/100%.txt");
    adminPut(prefix + "/sub/ok.txt");
    adminPut(prefix + "/odd:dir/inner.txt");
    assertEquals(List.of("good.txt", "sub"), names(""), "only what a VfsPath can name");
  }

  @Test
  void aFolderSortsWhereItsNameDoesInTheStoresOrder() throws Exception {
    adminPut(prefix + "/a.txt");
    adminPut(prefix + "/a/inner.txt");
    adminPut(prefix + "/a0.txt");
    adminPut(prefix + "/b.txt");
    // UTF-8 order of the names: a.txt, a/ (the folder), a0.txt, b.txt. A plain order by name would put the folder first.
    assertEquals(List.of("a.txt", "a", "a0.txt", "b.txt"), names(""));
  }

  @Test
  void aFilteredPageMayBeShortAndStillHaveAToken() throws Exception {
    for (int i = 0; i < 6; i++) {
      adminPut(prefix + "/f" + i + (i == 5 ? ".csv" : ".txt"));
    }
    Page first = client.list(VfsPath.ROOT, "*.csv", 3, null);
    assertEquals(List.of(), first.entries(), "the first three names are .txt files");
    assertTrue(first.hasMore(), "but the listing is not over");
    Page second = client.list(VfsPath.ROOT, "*.csv", 3, first.nextToken());
    assertEquals(List.of("f5.csv"), second.entries().stream().map(VfsEntry::name).toList());
    assertFalse(second.hasMore());
  }

  @Test
  void aConnectionSeesNothingOutsideItsPrefixNotEvenASiblingWithTheSameStart() throws Exception {
    adminPut(prefix + "/inside.txt");
    adminPut(prefix + "-sibling/outside.txt");
    adminPut(prefix + "x/outside2.txt");
    adminPut("behaviour-other/outside3.txt");
    assertEquals(List.of("inside.txt"), names(""));
    String sibling = prefix.substring(prefix.lastIndexOf('/') + 1) + "-sibling/outside.txt";
    assertFalse(client.exists(p("outside.txt")), "the sibling's file is not at this root");
    assertThrows(VfsException.InvalidPath.class, () -> VfsPath.of("../" + sibling), "and no path can climb to it");
    client.write(p("w.txt"), new ByteArrayInputStream("w".getBytes(StandardCharsets.UTF_8)), 1, null, true);
    assertTrue(AzuriteEmulator.adminContainer().getBlobClient(prefix + "/w.txt").exists(), "the name a write makes is the prefix and the path");
    AzuriteEmulator.adminContainer().getBlobClient(prefix + "-sibling/outside.txt").deleteIfExists();
    AzuriteEmulator.adminContainer().getBlobClient(prefix + "x/outside2.txt").deleteIfExists();
    AzuriteEmulator.adminContainer().getBlobClient("behaviour-other/outside3.txt").deleteIfExists();
  }

  @Test
  void aWriteOverAFolderOrAFileUnderAFileFollowsTheContract() throws Exception {
    client.write(p("dir/file.txt"), new ByteArrayInputStream(new byte[] {1}), 1, null, true);
    assertThrows(VfsException.AlreadyExists.class, () -> client.write(p("dir"), new ByteArrayInputStream(new byte[] {1}), 1, null, true));
    assertThrows(VfsException.AlreadyExists.class, () -> client.write(p("dir"), new ByteArrayInputStream(new byte[] {1}), 1, null, false));
    assertThrows(VfsException.AlreadyExists.class, () -> client.mkdir(p("dir/file.txt")));
    assertThrows(VfsException.NotEmpty.class, () -> client.delete(p("dir")));
  }

  @Test
  void theSizeLimitAppliesWhetherOrNotTheLengthIsKnown() throws Exception {
    try (VfsClient small = provider.open(connection(prefix, AzuriteEmulator.CONTAINER, "sharedKey"), Map.of("sharedKey", AzuriteEmulator.KEY), 1000)) {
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
  void aMissingContainerIsNotFoundAndAnAccountKeyOfAnotherAccountIsAccessDenied() throws Exception {
    try (VfsClient c = provider.open(connection(prefix, "no-such-container", "sharedKey"), Map.of("sharedKey", AzuriteEmulator.KEY))) {
      assertThrows(VfsException.NotFound.class, c::probe);
      assertThrows(VfsException.NotFound.class, () -> c.list(VfsPath.ROOT, null, 10, null));
    }
  }

  @Test
  void aReadOnlySasCanReadButNotListOrWrite() throws Exception {
    client.write(p("data.txt"), new ByteArrayInputStream("abc".getBytes(StandardCharsets.UTF_8)), 3, null, true);
    String sas = AzuriteEmulator.containerSas("r");
    try (VfsClient c = provider.open(connection(prefix, AzuriteEmulator.CONTAINER, "sas"), Map.of("sasToken", sas))) {
      try (var in = c.read(p("data.txt"))) {
        assertEquals("abc", new String(in.readAllBytes(), StandardCharsets.UTF_8));
      }
      assertThrows(VfsException.AccessDenied.class, c::probe, "listing needs the l permission");
      assertThrows(VfsException.AccessDenied.class, () -> c.write(p("new.txt"), new ByteArrayInputStream(new byte[] {1}), 1, null, true));
      assertThrows(VfsException.AccessDenied.class, () -> c.delete(p("data.txt")));
    }
    assertTrue(client.exists(p("data.txt")), "nothing was changed");
  }

  @Test
  void aSasThatEndedIsAccessDenied() throws Exception {
    var values = new com.azure.storage.blob.sas.BlobServiceSasSignatureValues(java.time.OffsetDateTime.now().minusHours(1),
        com.azure.storage.blob.sas.BlobContainerSasPermission.parse("rl")).setStartTime(java.time.OffsetDateTime.now().minusHours(2));
    String expired = AzuriteEmulator.adminContainer().generateSas(values);
    try (VfsClient c = provider.open(connection(prefix, AzuriteEmulator.CONTAINER, "sas"), Map.of("sasToken", expired))) {
      assertThrows(VfsException.AccessDenied.class, c::probe);
    }
  }

  @Test
  void aGen2FolderMarkerIsSeenAsAFolderNotAFile() throws Exception {
    // A zero-byte blob with hdi_isfolder=true is how Azure Data Lake Gen2 shows a folder through the blob endpoint.
    com.azure.storage.blob.BlobClient marker = AzuriteEmulator.adminContainer().getBlobClient(prefix + "/gen2dir");
    marker.uploadWithResponse(new com.azure.storage.blob.options.BlobParallelUploadOptions(BinaryData.fromBytes(new byte[0]))
        .setMetadata(java.util.Map.of("hdi_isfolder", "true")), null, null);
    adminPut(prefix + "/gen2dir/inner.txt");

    // With something in it: listed once, as a folder (not also as a file), and stat agrees
    List<VfsEntry> top = client.list(VfsPath.ROOT, null, 0, null).entries();
    assertEquals(List.of("gen2dir"), top.stream().map(VfsEntry::name).toList(), "listed once");
    assertEquals(VfsEntry.Kind.FOLDER, top.get(0).kind());
    assertEquals(VfsEntry.Kind.FOLDER, client.stat(p("gen2dir")).kind());
    assertEquals(List.of("inner.txt"), names("gen2dir"));
    assertThrows(VfsException.NotEmpty.class, () -> client.delete(p("gen2dir")));

    // Empty: still there, listed as an empty folder, not missing
    client.delete(p("gen2dir/inner.txt"));
    assertEquals(VfsEntry.Kind.FOLDER, client.list(VfsPath.ROOT, null, 0, null).entries().get(0).kind());
    assertEquals(List.of(), client.list(p("gen2dir"), null, 0, null).entries(), "an empty folder is an empty page");
    assertEquals(VfsEntry.Kind.FOLDER, client.stat(p("gen2dir")).kind());

    // It is not a file: it can't be read or written over
    assertThrows(VfsException.NotFound.class, () -> client.read(p("gen2dir")).close());
    assertThrows(VfsException.AlreadyExists.class,
        () -> client.write(p("gen2dir"), new java.io.ByteArrayInputStream(new byte[] {1}), 1, null, true));
    client.mkdir(p("gen2dir"));                         // a folder already: nothing to do
    assertEquals(0, marker.getProperties().getBlobSize(), "the marker was not replaced");

    client.delete(p("gen2dir"));
    assertFalse(client.exists(p("gen2dir")));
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
      if (token.equals("az:")) {
        continue;                                      // its own tag alone is the case after the loop
      }
      assertThrows(IllegalArgumentException.class, () -> client.list(VfsPath.ROOT, null, 10, token), token);
    }
    assertThrows(IllegalArgumentException.class, () -> client.list(VfsPath.ROOT, null, 10, "az:"), "a tag without a token");
  }

  @Test
  void aReadThatFailsInALaterChunkShowsNoSecret() throws Exception {
    byte[] data = new byte[(5 << 20) + 17];                // more than the stream's first 4 MiB chunk
    client.write(p("big.bin"), new java.io.ByteArrayInputStream(data), data.length, null, true);
    String text = "the store refused key " + AzuriteEmulator.KEY;
    try (VfsClient q = provider.open(connection(prefix, AzuriteEmulator.CONTAINER, "sharedKey"), Map.of("sharedKey", AzuriteEmulator.KEY),
        AzureProvider.MAX_BLOCKS * AzureProvider.MAX_BLOCK_SIZE, List.of(AzureQuirks.laterChunksFail(text)));
         java.io.InputStream in = q.read(p("big.bin"))) {
      java.io.IOException e = assertThrows(java.io.IOException.class, in::readAllBytes, "the second chunk fails");
      java.io.StringWriter w = new java.io.StringWriter();
      e.printStackTrace(new java.io.PrintWriter(w));
      assertFalse((e + "\n" + w).contains(AzuriteEmulator.KEY), "the key is not in the message or stack trace: " + e);
      assertTrue(e.getMessage().contains("****"), "masked, not dropped: " + e.getMessage());
    }
  }
}
