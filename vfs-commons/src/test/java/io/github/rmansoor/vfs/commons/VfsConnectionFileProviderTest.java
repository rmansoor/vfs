package io.github.rmansoor.vfs.commons;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.rmansoor.vfs.VfsPath;
import io.github.rmansoor.vfs.testkit.InMemoryProvider;
import io.github.rmansoor.vfs.testkit.PatternStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.apache.commons.vfs2.FileObject;
import org.apache.commons.vfs2.FileSystemException;
import org.apache.commons.vfs2.FileType;
import org.apache.commons.vfs2.Selectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The adapter through commons-vfs2's own API: what a PDI step or any commons-vfs2 code would do. */
class VfsConnectionFileProviderTest {

  private Host host;

  @BeforeEach
  void setUp() throws Exception {
    host = new Host(new InMemoryProvider());
    host.add("reports");
  }

  @AfterEach
  void tearDown() {
    host.close();
    assertEquals(0, host.store.openClients(), "closing the manager closes every client");
  }

  private FileObject file(String path) throws FileSystemException {
    return host.manager.resolveFile(VfsUris.of("reports", p(path)));
  }

  private static VfsPath p(String s) {
    try {
      return VfsPath.of(s);
    } catch (Exception e) {
      throw new AssertionError(e);
    }
  }

  private void write(String path, String text) throws Exception {
    try (OutputStream out = file(path).getContent().getOutputStream()) {
      out.write(text.getBytes(StandardCharsets.UTF_8));
    }
  }

  private String read(String path) throws Exception {
    try (InputStream in = file(path).getContent().getInputStream()) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  // ------------------------------------------------------------------------------------------ names

  @Test
  void theRootIsAFolderWithTheExpectedUri() throws Exception {
    FileObject root = host.manager.resolveFile("vfsc://reports");
    assertEquals(FileType.FOLDER, root.getType());
    assertEquals("vfsc://reports/", root.getName().getURI());
    assertEquals("vfsc://reports/", host.manager.resolveFile("vfsc://reports/").getName().getURI());
    assertEquals(FileType.FOLDER, root.getName().getType());
  }

  @Test
  void aWrittenFileIsFoundUnderItsUriAndReadsBack() throws Exception {
    write("year/q1.csv", "a,b\n1,2\n");
    assertEquals("a,b\n1,2\n", read("year/q1.csv"));
    FileObject f = host.manager.resolveFile("vfsc://reports/year/q1.csv");
    assertEquals(FileType.FILE, f.getType());
    assertEquals(8, f.getContent().getSize());
    assertTrue(f.getContent().getLastModifiedTime() > 1_500_000_000_000L);
    assertEquals("vfsc://reports/year/q1.csv", f.getName().getURI());
    assertEquals("q1.csv", f.getName().getBaseName());
    assertEquals(FileType.FOLDER, f.getParent().getType(), "the folder above was created");
  }

  @Test
  void connectionNamesWithSpacesUnicodeAndReservedCharactersRoundTrip() throws Exception {
    for (String name : List.of("my reports", "Größe 日本", "a@b", "x:y", "q?z#w", "100%", "back\\slash", "slash/inside", "UPPER")) {
      host.add(name);
      String root = VfsUris.root(name);
      FileObject f = host.manager.resolveFile(root + "dir/file.txt");
      try (OutputStream out = f.getContent().getOutputStream()) {
        out.write(name.getBytes(StandardCharsets.UTF_8));
      }
      FileObject again = host.manager.resolveFile(VfsUris.of(name, p("dir/file.txt")));
      try (InputStream in = again.getContent().getInputStream()) {
        assertEquals(name, new String(in.readAllBytes(), StandardCharsets.UTF_8), name);
      }
    }
    assertTrue(host.actingUsers.size() >= 9);
  }

  @Test
  void aConnectionNameWithAControlCharacterIsRefused() {
    assertThrows(FileSystemException.class, () -> host.manager.resolveFile("vfsc://bad%0aname/x"));
    assertThrows(FileSystemException.class, () -> host.manager.resolveFile("vfsc:///x"));
  }

  @Test
  void namesWithSpacesAndUnicodeWorkAsUrisAndAsRelativeNames() throws Exception {
    write("dir with space/größe 日本.txt", "x");
    FileObject folder = file("dir with space");
    FileObject[] children = folder.getChildren();
    assertEquals(1, children.length);
    assertEquals("größe 日本.txt", children[0].getName().getBaseName());
    assertEquals("x", new String(children[0].getContent().getInputStream().readAllBytes(), StandardCharsets.UTF_8));
    assertEquals("vfsc://reports/dir%20with%20space/größe%20日本.txt", children[0].getName().getURI());
    // The same file, found by a percent-encoded URI.
    assertEquals(FileType.FILE, host.manager.resolveFile("vfsc://reports/dir%20with%20space/gr%C3%B6%C3%9Fe%20%E6%97%A5%E6%9C%AC.txt").getType());
  }

  @Test
  void utf8PercentEscapesInAUriMeanTheCharactersTheyEncode() throws Exception {
    write("dir/größe 日本.txt", "x");
    FileObject f = host.manager.resolveFile("vfsc://reports/dir/gr%C3%B6%C3%9Fe%20%E6%97%A5%E6%9C%AC.txt");
    assertEquals(FileType.FILE, f.getType());
    assertEquals("größe 日本.txt", f.getName().getBaseName());
    host.add("Größe 100%");
    assertEquals(FileType.FOLDER, host.manager.resolveFile("vfsc://Gr%C3%B6%C3%9Fe%20100%25/").getType());
    // Bytes that are not UTF-8 are refused, rather than turned into other characters.
    for (String bad : List.of("vfsc://reports/a%E6%97b", "vfsc://reports/a%B6b", "vfsc://reports/a%C3", "vfsc://reports/a%zz", "vfsc://reports/a%2", "vfsc://Gr%E6%97/x", "vfsc://rep%/x", "vfsc://rep%zz/x")) {
      assertThrows(FileSystemException.class, () -> host.manager.resolveFile(bad), bad);
    }
  }

  @Test
  void decodeEscapesDecodesUtf8AndLeavesAsciiEscapesToCommons() {
    assertEquals("a%20b", VfsFileNameParser.decodeEscapes("a%20b", false));
    assertEquals("a b", VfsFileNameParser.decodeEscapes("a%20b", true));
    assertEquals("ö", VfsFileNameParser.decodeEscapes("%C3%B6", false));
    assertEquals("ö%2e", VfsFileNameParser.decodeEscapes("%C3%B6%2e", false));
    assertEquals("日本", VfsFileNameParser.decodeEscapes("%E6%97%A5%E6%9C%AC", false));
    assertEquals("a😀b", VfsFileNameParser.decodeEscapes("a%F0%9F%98%80b", false));
    assertEquals("%25C3", VfsFileNameParser.decodeEscapes("%25C3", false), "an escaped percent sign is not the start of another escape");
    assertEquals(null, VfsFileNameParser.decodeEscapes("%E6%97", false));
    assertEquals(null, VfsFileNameParser.decodeEscapes("%C0%AF", false), "overlong encodings are refused");
    assertEquals(null, VfsFileNameParser.decodeEscapes("100%", true));
    assertEquals("100%", VfsFileNameParser.decodeEscapes("100%", false), "commons-vfs2 refuses the lone percent sign later");
  }

  // ------------------------------------------------------------------------------------ confinement

  /** URIs that must never reach the store. Each is refused, or (for dot segments) resolved to a path inside the root. */
  private static final List<String> HOSTILE = List.of(
      "../x", "a/../../x", "..", "%2e%2e/x", "%2e%2e%2fx", "a/%2e%2e/%2e%2e/x", "%252e%252e/x", "a%252fb", "100%25",
      "${HOME}/x", "%24%7BHOME%7D", "a\\b", "a%5cb", "..%5cx", "~", "~root/x", "a/~b", "a%00b", "a%0ab", "a%0db", "a%7fb",
      "a%3fb", "a%23b", "a%2ab", "a%3cb", "a%7cb", "a%22b", "a%40b", "a%3ab", "%20lead", "trail%20", "a/%20b", "a%e2%80%aeb",
      "a%e2%80%8bb", "x".repeat(1025));

  @Test
  void hostileUrisAreRefusedBeforeAnythingReachesTheStore() throws Exception {
    for (String hostile : HOSTILE) {
      // Under a folder, ".." stays inside the root and is just normalised: only the plain form can escape.
      List<String> uris = hostile.contains("..") || hostile.toLowerCase().contains("%2e") ? List.of("vfsc://reports/" + hostile) : List.of("vfsc://reports/" + hostile, "vfsc://reports/ok/" + hostile);
      for (String uri : uris) {
        Throwable t = assertThrows(FileSystemException.class, () -> host.manager.resolveFile(uri), "not refused: " + abbreviate(uri));
        assertNotNull(t.getMessage());
        if (hostile.length() > 20) {
          assertFalse(t.getMessage().contains(hostile), "the message repeats the path");
        }
      }
    }
    assertEquals(0, host.resolves.get(), "a refused URI must not even reach the resolver");
    assertEquals(0, host.store.openClients());
  }

  private static String abbreviate(String s) {
    return s.length() > 60 ? s.substring(0, 60) + "..." : s;
  }

  @Test
  void relativeNamesThatBypassTheUriParserAreRefusedWhenAFileObjectIsMade() throws Exception {
    FileObject folder = file("dir");
    for (String hostile : List.of("100%25", "a%5cb", "${x}", "a?b", "a:b", "a\u0000b", "a\u202eb", "~x")) {
      FileSystemException e = assertThrows(FileSystemException.class, () -> folder.resolveFile(hostile), "not refused: " + abbreviate(hostile));
      VfsFileSystemException v = VfsFileSystemException.find(e);
      assertNotNull(v, "refused for another reason: " + e.getMessage());
      assertEquals(VfsFileSystemException.Kind.INVALID_PATH, v.kind());
    }
    // A backslash is turned into a slash by commons-vfs2 itself, and then ".." is stopped at the root.
    assertThrows(FileSystemException.class, () -> folder.resolveFile("..\\..\\x"));
    assertThrows(FileSystemException.class, () -> folder.resolveFile("../../x"));
    assertThrows(FileSystemException.class, () -> folder.resolveFile("%2e%2e/%2e%2e/x"));
  }

  @Test
  void dotSegmentsInsideTheRootAreNormalisedAndStayInside() throws Exception {
    write("a/b.txt", "inside");
    assertEquals("inside", read("a/b.txt"));
    assertEquals("inside", new String(host.manager.resolveFile("vfsc://reports/a/./c/../b.txt").getContent().getInputStream().readAllBytes(), StandardCharsets.UTF_8));
    assertEquals("vfsc://reports/a/b.txt", host.manager.resolveFile("vfsc://reports/a/./c/../b.txt").getName().getURI());
    assertEquals("vfsc://reports/", host.manager.resolveFile("vfsc://reports/a/..").getName().getURI());
  }

  @Test
  void theParserRefusesWhatVfsPathRefusesOnItsOwn() throws Exception {
    VfsConnectionFileProvider provider = new VfsConnectionFileProvider((n, o) -> null);
    DefaultFileSystemManagerHolder.with(provider, manager -> {
      for (String hostile : List.of("100%25", "${x}", "a\\b", "a%00b", "~", "a%3fb", "a%e2%80%aeb", "a%252fb")) {
        FileSystemException e = assertThrows(FileSystemException.class, () -> provider.parseUri(null, "vfsc://c/" + hostile), hostile);
        VfsFileSystemException v = VfsFileSystemException.find(e);
        assertNotNull(v, "refused for another reason: " + e.getMessage());
        assertEquals(VfsFileSystemException.Kind.INVALID_PATH, v.kind(), hostile);
      }
      assertEquals("/a b", provider.parseUri(null, "vfsc://c/a%20b").getPath());
      assertEquals("/", provider.parseUri(null, "vfsc://c").getPath());
    });
  }

  @Test
  void aUriWithUserInfoAPortOrAQueryIsRefusedAndNeverEchoed() throws Exception {
    for (String uri : List.of("vfsc://alice:hunter2hunter2@reports/x", "vfsc://reports:8080/x", "vfsc://alice@reports/x",
        "vfsc://reports?password=hunter2hunter2/x", "vfsc://rep#orts/x")) {
      FileSystemException e = assertThrows(FileSystemException.class, () -> host.manager.resolveFile(uri), uri);
      for (Throwable t = e; t != null; t = t.getCause()) {
        assertFalse(String.valueOf(t.getMessage()).contains("hunter2hunter2"), "the message repeats the URI: " + t.getMessage());
      }
    }
  }

  @Test
  void aWrongSchemeOrShapeIsRefused() {
    assertThrows(FileSystemException.class, () -> host.manager.resolveFile("vfsx://reports/x"));
    assertThrows(FileSystemException.class, () -> host.manager.resolveFile("vfsc:reports/x"));
  }

  // --------------------------------------------------------------------------- operations (commons API)

  @Test
  void foldersCanBeCreatedListedAndDeleted() throws Exception {
    FileObject dir = file("data/2026");
    assertEquals(FileType.IMAGINARY, dir.getType());
    dir.createFolder();
    assertEquals(FileType.FOLDER, dir.getType());
    write("data/2026/b.txt", "bb");
    write("data/2026/a.txt", "a");
    write("data/2026/sub/c.txt", "c");
    FileObject[] children = dir.getChildren();
    assertEquals(List.of("a.txt", "b.txt", "sub"), Arrays.stream(children).map(c -> c.getName().getBaseName()).sorted().toList());
    for (FileObject c : children) {
      assertEquals(c.getName().getBaseName().equals("sub") ? FileType.FOLDER : FileType.FILE, c.getType());
    }
    assertEquals(2, dir.getChild("b.txt").getContent().getSize());
    assertNull(dir.getChild("none"));
    assertTrue(dir.delete(Selectors.SELECT_ALL) >= 3, "at least the three files go");
    assertEquals(FileType.IMAGINARY, file("data/2026/a.txt").getType());
  }

  private void objectStore() throws FileSystemException {
    host.close();
    host = new Host(new InMemoryProvider(InMemoryProvider.Options.OBJECT_STORE));
    host.add("reports");
  }

  /**
   * CWBA-395: in an object store a folder exists only while something is under it. A folder made through the file
   * system still reads as an empty folder, also from a new file object (callers close the one they made it with), so
   * a caller can make a folder and then write into it, as PDI's file steps do. Once something is written under it, the
   * store has it and it is no longer remembered; the store's own rule holds again.
   */
  @Test
  void anEmptyFolderMadeInAnObjectStoreStaysAFolderUntilWrittenIntoOrDeleted() throws Exception {
    objectStore();
    FileObject made = file("out/2026");
    assertEquals(FileType.IMAGINARY, made.getType());
    made.createFolder();
    made.close();
    assertEquals(FileType.FOLDER, file("out/2026").getType(), "a new file object for the empty folder");
    assertEquals(FileType.FOLDER, file("out").getType(), "and the folder above it");
    assertEquals(0, file("out/2026").getChildren().length, "empty");
    assertTrue(file("out/2026/a.csv").getParent().exists(), "the parent a writer checks");

    write("out/2026/a.csv", "x");
    assertEquals("x", read("out/2026/a.csv"));
    assertEquals(0, fs().rememberedFolders(), "written under: the store has the folders now");
    assertTrue(file("out/2026/a.csv").delete());
    assertEquals(FileType.IMAGINARY, file("out/2026").getType(), "emptied in the store: gone, as the store says");

    file("tmp/x").createFolder();
    assertTrue(file("tmp").delete(Selectors.SELECT_ALL) >= 1, "an empty made folder can be deleted");
    assertEquals(FileType.IMAGINARY, file("tmp/x").getType(), "deleted: forgotten");
    assertEquals(FileType.IMAGINARY, file("never/made").getType(), "only folders made here");
  }

  @Test
  void theRememberedFoldersAreCapped() throws Exception {
    objectStore();
    for (int i = 0; i < VfsFileSystem.MAX_REMEMBERED_FOLDERS + 5; i++) {
      file("many/f" + i).createFolder();
    }
    assertEquals(VfsFileSystem.MAX_REMEMBERED_FOLDERS, fs().rememberedFolders());
    assertEquals(FileType.FOLDER, file("many/f" + ( VfsFileSystem.MAX_REMEMBERED_FOLDERS + 4 )).getType(), "the newest kept");
  }

  private VfsFileSystem fs() throws FileSystemException {
    return (VfsFileSystem) file("any").getFileSystem();
  }

  @Test
  void deleteOfAFolderWithEntriesDoesNothingAndLosesNothing() throws Exception {
    write("full/x.txt", "x");
    assertFalse(file("full").delete(), "commons-vfs2 does not delete a folder that has children, and says so with false");
    assertEquals(FileType.FOLDER, file("full").getType());
    assertEquals("x", read("full/x.txt"));
    assertTrue(file("full/x.txt").delete());
    assertFalse(file("full/x.txt").delete(), "deleting what is not there returns false");
  }

  @Test
  void aFileIsReplacedNotAppendedTo() throws Exception {
    write("r.txt", "a long first content");
    write("r.txt", "short");
    assertEquals("short", read("r.txt"));
    // The same file object, which has cached its size, sees the new size after it is written through.
    FileObject f = file("size.txt");
    try (OutputStream out = f.getContent().getOutputStream()) {
      out.write(new byte[5]);
    }
    assertEquals(5, f.getContent().getSize());
    try (OutputStream out = f.getContent().getOutputStream()) {
      out.write(new byte[12]);
    }
    assertEquals(12, f.getContent().getSize(), "the size cached before the write must not outlive it");
    // commons-vfs2 itself refuses: the file system does not declare APPEND_CONTENT.
    assertThrows(FileSystemException.class, () -> file("r.txt").getContent().getOutputStream(true));
    assertEquals("short", read("r.txt"));
  }

  @Test
  void reading_aMissingFileAndAFolderFail() throws Exception {
    write("dir/f.txt", "x");
    assertThrows(FileSystemException.class, () -> file("nope.txt").getContent().getInputStream());
    assertThrows(FileSystemException.class, () -> file("dir").getContent().getInputStream());
    assertEquals(FileType.IMAGINARY, file("nope.txt").getType());
    assertFalse(file("nope.txt").exists());
  }

  @Test
  void copyFromAnotherFileSystemAndRenameBehaveAsDocumented() throws Exception {
    write("src.txt", "copy me");
    file("dst/copy.txt").copyFrom(file("src.txt"), Selectors.SELECT_SELF);
    assertEquals("copy me", read("dst/copy.txt"));
    assertEquals("copy me", read("src.txt"));
    assertThrows(FileSystemException.class, () -> file("src.txt").moveTo(file("moved.txt")), "rename is not offered");
    assertEquals("copy me", read("src.txt"));
    assertEquals(FileType.IMAGINARY, file("moved.txt").getType());
  }

  @Test
  void aFileLargerThanTheMemoryBufferIsWrittenThroughATemporaryFile() throws Exception {
    long size = 3L * 1024 * 1024 + 17;
    try (OutputStream out = file("big.bin").getContent().getOutputStream()) {
      new PatternStream(size, 9).transferTo(out);
    }
    assertEquals(size, file("big.bin").getContent().getSize());
    try (InputStream in = file("big.bin").getContent().getInputStream()) {
      assertNull(PatternStream.verify(in, size, 9));
    }
  }

  @Test
  void aStreamThatIsNeverClosedWritesNothing() throws Exception {
    OutputStream out = file("never.txt").getContent().getOutputStream();
    out.write("half".getBytes(StandardCharsets.UTF_8));
    assertEquals(FileType.IMAGINARY, host.manager.resolveFile("vfsc://reports/never.txt").getType());
  }

  @Test
  void listingFollowsEveryPage() throws Exception {
    try (var client = host.provider.open(host.connections.get("reports").connection(), host.connections.get("reports").secrets())) {
      for (int i = 0; i < 1203; i++) {
        client.write(p(String.format("many/f%04d", i)), new java.io.ByteArrayInputStream(new byte[0]), 0, null, true);
      }
    }
    assertEquals(1203, file("many").getChildren().length);
    assertEquals(1203, Arrays.stream(file("many").getChildren()).map(c -> c.getName().getBaseName()).collect(Collectors.toSet()).size());
  }

  @Test
  void resolvedChildrenKnowTheirTypeAndSizeWithoutAnotherStat() throws Exception {
    write("sized/a.txt", "12345");
    FileObject[] children = file("sized").getChildren();
    assertEquals(1, children.length);
    assertEquals(5, children[0].getContent().getSize());
    assertEquals(FileType.FILE, children[0].getType());
  }

  // -------------------------------------------------------------------------------------------- misc

  @Test
  void theFileSystemCanBeProbed() throws Exception {
    VfsFileSystem fs = (VfsFileSystem) file("x").getFileSystem();
    assertFalse(fs.hasOpenClient(), "nothing is opened before the first use");
    fs.probe();
    assertTrue(fs.hasOpenClient());
  }

  @Test
  void anUnknownConnectionIsNotFound() {
    FileSystemException e = assertThrows(FileSystemException.class, () -> host.manager.resolveFile("vfsc://nobody/x").getType());
    assertEquals(VfsFileSystemException.Kind.NOT_FOUND, VfsFileSystemException.find(e).kind());
  }

  @Test
  void theSchemeAndCapabilitiesAreAsDocumented() throws Exception {
    assertTrue(Set.of(host.manager.getSchemes()).contains("vfsc"));
    var fs = file("x").getFileSystem();
    for (var c : List.of(org.apache.commons.vfs2.Capability.READ_CONTENT, org.apache.commons.vfs2.Capability.WRITE_CONTENT,
        org.apache.commons.vfs2.Capability.CREATE, org.apache.commons.vfs2.Capability.DELETE, org.apache.commons.vfs2.Capability.LIST_CHILDREN)) {
      assertTrue(fs.hasCapability(c), c.toString());
    }
    assertFalse(fs.hasCapability(org.apache.commons.vfs2.Capability.RENAME));
    assertFalse(fs.hasCapability(org.apache.commons.vfs2.Capability.APPEND_CONTENT));
    assertFalse(fs.hasCapability(org.apache.commons.vfs2.Capability.RANDOM_ACCESS_READ));
  }

  /** Runs code with a provider that is registered in a manager (so that it has a context). */
  private static final class DefaultFileSystemManagerHolder {
    interface Body {
      void run(org.apache.commons.vfs2.impl.DefaultFileSystemManager manager) throws Exception;
    }

    static void with(VfsConnectionFileProvider provider, Body body) throws Exception {
      org.apache.commons.vfs2.impl.DefaultFileSystemManager m = new org.apache.commons.vfs2.impl.DefaultFileSystemManager();
      m.addProvider(VfsUris.SCHEME, provider);
      m.init();
      try {
        body.run(m);
      } finally {
        m.close();
      }
    }
  }
}
