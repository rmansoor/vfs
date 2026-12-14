package io.github.rmansoor.vfs.local;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsEntry;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsPath;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Local provider only: the root cannot be left, by a link or any other means; which folders may be used; the files
 * a write makes; names the OS allows and VfsPath does not.
 */
class LocalConfinementTest {

  private static final String SECRET = "TOP SECRET: outside the root";

  private Path base;
  private Path root;
  private Path outside;
  private LocalProvider provider;
  private VfsClient client;

  @BeforeEach
  void setUp() throws Exception {
    assumeTrue(Files.getFileStore(Path.of(System.getProperty("java.io.tmpdir"))).supportsFileAttributeView("posix"), "needs POSIX links");
    base = Files.createTempDirectory("vfs-local-confine-").toRealPath();
    root = Files.createDirectory(base.resolve("root"));
    outside = Files.createDirectory(base.resolve("outside"));
    Files.writeString(outside.resolve("secret.txt"), SECRET);
    Files.createDirectory(root.resolve("inside"));
    Files.writeString(root.resolve("inside/ok.txt"), "fine");
    provider = new LocalProvider(List.of(base));
    client = provider.open(connection(root, VfsPath.ROOT), Map.of());
  }

  @AfterEach
  void tearDown() {
    if (client != null) {
      client.close();
    }
    TestFiles.deleteTree(base);
  }

  private static VfsConnection connection(Path container, VfsPath prefix) {
    return new VfsConnection(LocalProvider.TYPE, "t", container.toString(), prefix, null, Map.of());
  }

  private static VfsPath p(String s) throws Exception {
    return VfsPath.of(s);
  }

  private String text(VfsClient c, String path) throws Exception {
    try (InputStream in = c.read(p(path))) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private void links() throws IOException {
    Files.createSymbolicLink(root.resolve("dirlink"), outside);
    Files.createSymbolicLink(root.resolve("filelink"), outside.resolve("secret.txt"));
    Files.createSymbolicLink(root.resolve("dangling"), base.resolve("not-there"));
    Files.createSymbolicLink(root.resolve("inlink"), root.resolve("inside"));
    Files.createSymbolicLink(root.resolve("loop-a"), root.resolve("loop-b"));
    Files.createSymbolicLink(root.resolve("loop-b"), root.resolve("loop-a"));
    Files.createSymbolicLink(root.resolve("relative"), Path.of("../outside"));
    Files.createDirectory(root.resolve("sub"));
    Files.createSymbolicLink(root.resolve("sub/up"), Path.of("../../outside"));
  }

  // ------------------------------------------------------------------------------------- links

  @Test
  void aLinkToAFolderOutsideCannotBeReadWrittenCreatedOrListed() throws Exception {
    links();
    for (String link : List.of("dirlink", "relative", "sub/up")) {
      assertThrows(VfsException.AccessDenied.class, () -> client.read(p(link + "/secret.txt")).close(), link);
      assertThrows(VfsException.AccessDenied.class, () -> client.stat(p(link + "/secret.txt")), link);
      assertThrows(VfsException.AccessDenied.class, () -> client.stat(p(link)), link);
      assertThrows(VfsException.AccessDenied.class, () -> client.list(p(link), null, 10, null), link);
      assertThrows(VfsException.AccessDenied.class, () -> client.write(p(link + "/new.txt"), new ByteArrayInputStream(new byte[1]), 1, null, true), link);
      assertThrows(VfsException.AccessDenied.class, () -> client.write(p(link + "/new.txt"), new ByteArrayInputStream(new byte[1]), 1, null, false), link);
      assertThrows(VfsException.AccessDenied.class, () -> client.mkdir(p(link + "/made")), link);
      assertThrows(VfsException.AccessDenied.class, () -> client.delete(p(link + "/secret.txt")), link);
      assertThrows(VfsException.AccessDenied.class, () -> client.exists(p(link + "/secret.txt")), link);
    }
    assertEquals(List.of("secret.txt"), names(outside), "nothing was created or removed outside");
    assertEquals(SECRET, Files.readString(outside.resolve("secret.txt")));
  }

  @Test
  void aLinkToAFileOutsideCannotBeRead() throws Exception {
    links();
    assertThrows(VfsException.AccessDenied.class, () -> client.read(p("filelink")).close());
    assertThrows(VfsException.AccessDenied.class, () -> client.stat(p("filelink")));
    assertThrows(VfsException.AccessDenied.class, () -> client.write(p("filelink"), new ByteArrayInputStream("overwritten".getBytes(StandardCharsets.UTF_8)), 11, null, true));
    assertEquals(SECRET, Files.readString(outside.resolve("secret.txt")), "the file behind the link is untouched");
  }

  @Test
  void danglingLinksAndLoopsAreRefusedAndWritesDoNotFollowThemToCreateFiles() throws Exception {
    links();
    for (String link : List.of("dangling", "loop-a", "loop-b")) {
      assertThrows(VfsException.AccessDenied.class, () -> client.read(p(link)).close(), link);
      assertThrows(VfsException.AccessDenied.class, () -> client.write(p(link), new ByteArrayInputStream(new byte[1]), 1, null, true), link);
      assertThrows(VfsException.AccessDenied.class, () -> client.write(p(link + "/x.txt"), new ByteArrayInputStream(new byte[1]), 1, null, true), link);
      assertThrows(VfsException.AccessDenied.class, () -> client.mkdir(p(link + "/dir")), link);
    }
    assertFalse(Files.exists(base.resolve("not-there")), "a write through a dangling link must not create its target");
  }

  @Test
  void aLinkInsideTheRootWorks() throws Exception {
    links();
    assertEquals("fine", text(client, "inlink/ok.txt"));
    client.write(p("inlink/new.txt"), new ByteArrayInputStream("via link".getBytes(StandardCharsets.UTF_8)), 8, null, true);
    assertEquals("via link", Files.readString(root.resolve("inside/new.txt")));
    assertTrue(client.stat(p("inlink")).isFolder());
  }

  @Test
  void listingLeavesOutLinksThatDoNotStayInside() throws Exception {
    links();
    List<String> listed = client.list(VfsPath.ROOT, null, 100, null).entries().stream().map(VfsEntry::name).toList();
    assertEquals(List.of("inlink", "inside", "sub"), listed);
  }

  @Test
  void deletingALinkDeletesTheLinkNotItsTarget() throws Exception {
    links();
    client.delete(p("dirlink"));
    client.delete(p("filelink"));
    client.delete(p("dangling"));
    client.delete(p("inlink"));
    assertFalse(Files.exists(root.resolve("dirlink"), java.nio.file.LinkOption.NOFOLLOW_LINKS));
    assertFalse(Files.exists(root.resolve("inlink"), java.nio.file.LinkOption.NOFOLLOW_LINKS));
    assertEquals(SECRET, Files.readString(outside.resolve("secret.txt")));
    assertEquals("fine", Files.readString(root.resolve("inside/ok.txt")), "the folder behind the in-root link is untouched");
  }

  @Test
  void aPrefixThatIsALinkOutOfTheContainerIsRefusedAtOpen() throws Exception {
    Files.createSymbolicLink(root.resolve("escape"), outside);
    VfsException.AccessDenied e = assertThrows(VfsException.AccessDenied.class, () -> provider.open(connection(root, p("escape")), Map.of()));
    assertFalse(e.getMessage().contains(base.toString()), "an error must not name a path of the server: " + e.getMessage());
  }

  @Test
  void aLinkInsideThePrefixCannotReachTheRestOfTheContainer() throws Exception {
    Files.createDirectory(root.resolve("area"));
    Files.createSymbolicLink(root.resolve("area/sibling"), root.resolve("inside"));
    try (VfsClient c = provider.open(connection(root, p("area")), Map.of())) {
      assertThrows(VfsException.AccessDenied.class, () -> c.read(p("sibling/ok.txt")).close());
    }
  }

  @Test
  void theContainerItselfMayBeALinkIfItsTargetIsAllowed() throws Exception {
    Path link = base.resolve("container-link");
    Files.createSymbolicLink(link, root);
    try (VfsClient c = provider.open(connection(link, VfsPath.ROOT), Map.of())) {
      assertEquals("fine", text(c, "inside/ok.txt"));
    }
    Path escaping = Files.createTempDirectory("vfs-local-elsewhere-").toRealPath();
    try {
      Path link2 = base.resolve("to-elsewhere");
      Files.createSymbolicLink(link2, escaping);
      assertThrows(VfsException.AccessDenied.class, () -> provider.open(connection(link2, VfsPath.ROOT), Map.of()));
    } finally {
      TestFiles.deleteTree(escaping);
    }
  }

  // ----------------------------------------------------------------------- which folders are allowed

  @Test
  void aContainerOutsideTheAllowedFoldersIsAccessDenied() throws Exception {
    Path elsewhere = Files.createTempDirectory("vfs-local-not-allowed-").toRealPath();
    try {
      VfsException.AccessDenied e = assertThrows(VfsException.AccessDenied.class, () -> provider.open(connection(elsewhere, VfsPath.ROOT), Map.of()));
      assertFalse(e.getMessage().contains(elsewhere.toString()), e.getMessage());
      assertThrows(VfsException.AccessDenied.class, () -> provider.open(connection(base.getParent(), VfsPath.ROOT), Map.of()), "a parent of an allowed folder is not allowed");
    } finally {
      TestFiles.deleteTree(elsewhere);
    }
  }

  @Test
  void aSiblingWithTheSameNamePrefixIsNotInsideTheAllowedFolder() throws Exception {
    Path sibling = Files.createDirectory(base.resolveSibling(base.getFileName() + "-sibling"));
    try {
      assertThrows(VfsException.AccessDenied.class, () -> provider.open(connection(sibling, VfsPath.ROOT), Map.of()));
    } finally {
      TestFiles.deleteTree(sibling);
    }
  }

  @Test
  void theServiceLoaderProviderAllowsNothingUntilTheSystemPropertyIsSet() throws Exception {
    String old = System.getProperty(LocalProvider.ROOTS_PROPERTY);
    try {
      System.clearProperty(LocalProvider.ROOTS_PROPERTY);
      LocalProvider discovered = (LocalProvider) io.github.rmansoor.vfs.VfsProviders.require("local");
      assertThrows(VfsException.AccessDenied.class, () -> discovered.open(connection(root, VfsPath.ROOT), Map.of()));
      System.setProperty(LocalProvider.ROOTS_PROPERTY, "/no/such/folder" + java.io.File.pathSeparator + base);
      try (VfsClient c = discovered.open(connection(root, VfsPath.ROOT), Map.of())) {
        assertEquals("fine", text(c, "inside/ok.txt"));
      }
      System.setProperty(LocalProvider.ROOTS_PROPERTY, "");
      assertThrows(VfsException.AccessDenied.class, () -> discovered.open(connection(root, VfsPath.ROOT), Map.of()));
    } finally {
      if (old == null) {
        System.clearProperty(LocalProvider.ROOTS_PROPERTY);
      } else {
        System.setProperty(LocalProvider.ROOTS_PROPERTY, old);
      }
    }
  }

  @Test
  void relativeAndMissingContainersAreRefused() {
    assertThrows(VfsException.InvalidPath.class, () -> provider.open(new VfsConnection(LocalProvider.TYPE, "t", "relative/folder", VfsPath.ROOT, null, Map.of()), Map.of()));
    assertThrows(VfsException.NotFound.class, () -> provider.open(connection(base.resolve("missing"), VfsPath.ROOT), Map.of()));
    assertFalse(provider.problems(new VfsConnection(LocalProvider.TYPE, "t", "relative/folder", VfsPath.ROOT, null, Map.of()), Map.of()).isEmpty());
    assertTrue(provider.problems(connection(root, VfsPath.ROOT), Map.of()).isEmpty());
  }

  // ------------------------------------------------------------------------------------- writing

  @Test
  void aFailedWriteLeavesNoTemporaryFileAndKeepsTheOldContent() throws Exception {
    client.write(p("keep.txt"), new ByteArrayInputStream("old".getBytes(StandardCharsets.UTF_8)), 3, null, true);
    InputStream failing = new InputStream() {
      private int n;

      @Override
      public int read() throws IOException {
        if (n++ > 100_000) {
          throw new IOException("/very/secret/server/path broke");
        }
        return 'x';
      }
    };
    VfsException e = assertThrows(VfsException.Unavailable.class, () -> client.write(p("keep.txt"), failing, -1, null, true));
    assertFalse(e.getMessage().contains("/very/secret"), "the message must not carry what the source said");
    assertEquals("old", text(client, "keep.txt"));
    assertEquals(Set.of("keep.txt", "inside"), Set.copyOf(names(root)), "no temporary file is left");
  }

  @Test
  void anOverwriteIsAtomicAReaderSeesTheOldContentOrTheNewNeverAMix() throws Exception {
    byte[] a = new byte[2 * 1024 * 1024];
    byte[] b = new byte[2 * 1024 * 1024];
    java.util.Arrays.fill(a, (byte) 'A');
    java.util.Arrays.fill(b, (byte) 'B');
    client.write(p("flip.bin"), new ByteArrayInputStream(a), a.length, null, true);
    AtomicBoolean stop = new AtomicBoolean();
    AtomicBoolean mixed = new AtomicBoolean();
    Thread reader = new Thread(() -> {
      try {
        while (!stop.get()) {
          try (InputStream in = client.read(p("flip.bin"))) {
            byte[] got = in.readAllBytes();
            byte first = got[0];
            if (got.length != a.length) {
              mixed.set(true);
            }
            for (byte x : got) {
              if (x != first) {
                mixed.set(true);
                break;
              }
            }
          }
        }
      } catch (Exception e) {
        mixed.set(true);
      }
    });
    reader.start();
    for (int i = 0; i < 30; i++) {
      byte[] next = i % 2 == 0 ? b : a;
      client.write(p("flip.bin"), new ByteArrayInputStream(next), next.length, null, true);
    }
    stop.set(true);
    reader.join(60_000);
    assertFalse(mixed.get(), "a reader saw a partly written file");
  }

  @Test
  void newFilesFollowTheUmaskAndAreNotWorldWritable() throws Exception {
    client.write(p("perm.txt"), new ByteArrayInputStream(new byte[1]), 1, null, true);
    Set<PosixFilePermission> perms = Files.getPosixFilePermissions(root.resolve("perm.txt"));
    assertTrue(perms.contains(PosixFilePermission.OWNER_READ) && perms.contains(PosixFilePermission.OWNER_WRITE), perms.toString());
    assertFalse(perms.contains(PosixFilePermission.OTHERS_WRITE), "umask must apply: " + perms);
  }

  @Test
  void namesThatTheClientCannotAddressAreNotListed() throws Exception {
    Files.writeString(root.resolve("fine.txt"), "x");
    Files.writeString(root.resolve("has:colon"), "x");
    Files.writeString(root.resolve("100%"), "x");
    Files.writeString(root.resolve("trailing "), "x");
    Files.writeString(root.resolve(LocalProvider.TEMP_PREFIX + "leftover.tmp"), "x");
    assertEquals(List.of("fine.txt", "inside"), client.list(VfsPath.ROOT, null, 100, null).entries().stream().map(VfsEntry::name).toList());
  }

  @Test
  void devicesAndPipesAreNotFiles() throws Exception {
    Process mk = new ProcessBuilder("mkfifo", root.resolve("pipe").toString()).start();
    assumeTrue(mk.waitFor() == 0, "no mkfifo");
    assertThrows(VfsException.NotFound.class, () -> client.stat(p("pipe")));
    assertThrows(VfsException.NotFound.class, () -> client.read(p("pipe")).close());
    assertEquals(List.of("inside"), client.list(VfsPath.ROOT, null, 100, null).entries().stream().map(VfsEntry::name).toList());
  }

  @Test
  void errorsNeverNameAPathOfTheServer() throws Exception {
    List<VfsException> errors = new java.util.ArrayList<>();
    errors.add(assertThrows(VfsException.class, () -> client.read(p("missing.txt")).close()));
    errors.add(assertThrows(VfsException.class, () -> client.delete(p("missing.txt"))));
    errors.add(assertThrows(VfsException.class, () -> client.delete(p("inside"))));
    errors.add(assertThrows(VfsException.class, () -> client.mkdir(p("inside/ok.txt"))));
    errors.add(assertThrows(VfsException.class, () -> client.write(p("inside"), new ByteArrayInputStream(new byte[0]), 0, null, true)));
    errors.add(assertThrows(VfsException.class, () -> client.write(p("inside/ok.txt/under"), new ByteArrayInputStream(new byte[0]), 0, null, true)));
    for (VfsException e : errors) {
      assertFalse(e.getMessage().contains(base.toString()) || e.getMessage().contains(System.getProperty("java.io.tmpdir")), e.getMessage());
      assertTrue(e.getCause() == null, "no cause that holds a path");
    }
  }

  @Test
  void aFailureOfTheFileSystemIsReportedByTypeAndNeverNamesAPath() throws Exception {
    // 300 characters are a valid VfsPath name, and more than a file system takes.
    String tooLong = "n".repeat(300);
    VfsException e = assertThrows(VfsException.Unavailable.class, () -> client.write(p(tooLong), new ByteArrayInputStream(new byte[1]), 1, null, true));
    assertFalse(e.getMessage().contains(base.toString()) || e.getMessage().contains(root.toString()) || e.getMessage().contains("nnnnn"), e.getMessage());
    assertTrue(e.getMessage().contains("FileSystemException"), e.getMessage());
    assertEquals(Set.of("inside"), Set.copyOf(names(root)), "the failed write left nothing behind");
  }

  private static List<String> names(Path dir) throws IOException {
    try (var s = Files.list(dir)) {
      return s.map(x -> x.getFileName().toString()).sorted().toList();
    }
  }
}
