package io.github.rmansoor.vfs.commons;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.rmansoor.vfs.Capability;
import io.github.rmansoor.vfs.Page;
import io.github.rmansoor.vfs.Scrubber;
import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsEntry;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsField;
import io.github.rmansoor.vfs.VfsPath;
import io.github.rmansoor.vfs.VfsProvider;
import io.github.rmansoor.vfs.testkit.InMemoryProvider;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.apache.commons.vfs2.FileObject;
import org.apache.commons.vfs2.FileSystem;
import org.apache.commons.vfs2.FileSystemException;
import org.apache.commons.vfs2.FileSystemOptions;
import org.apache.commons.vfs2.FileType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Who opens the client, when, with whose secrets; how it closes; what an error may say. */
class VfsConnectionLifecycleTest {

  private Host host;

  @BeforeEach
  void setUp() throws Exception {
    host = new Host(new InMemoryProvider());
    host.add("reports");
  }

  @AfterEach
  void tearDown() {
    host.close();
  }

  private FileObject file(String path) throws FileSystemException {
    return host.manager.resolveFile("vfsc://reports/" + path);
  }

  private static String stackTraceOf(Throwable t) {
    StringWriter w = new StringWriter();
    t.printStackTrace(new PrintWriter(w));
    return w.toString();
  }

  /** The text of a failure with all its causes and its printed stack trace. */
  private static String everythingAbout(Throwable t) {
    StringBuilder b = new StringBuilder();
    for (Throwable c = t; c != null; c = c.getCause()) {
      b.append(c.getMessage()).append('\n').append(c).append('\n');
    }
    return b.append(stackTraceOf(t)).toString();
  }

  // ---------------------------------------------------------------------------------- opening

  @Test
  void theClientOpensOnFirstUse() throws Exception {
    FileObject f = file("a.txt");
    assertEquals(0, host.resolves.get(), "resolving a name asks nobody");
    assertEquals(0, host.store.openClients());
    assertEquals(FileType.IMAGINARY, f.getType());
    assertEquals(1, host.resolves.get());
    assertEquals(1, host.store.openClients());
    file("b.txt").exists();
    file("").getChildren();
    assertEquals(1, host.resolves.get(), "one file system, one resolve");
  }

  @Test
  void manyThreadsArrivingTogetherOpenOneClient() throws Exception {
    int threads = 16;
    CyclicBarrier start = new CyclicBarrier(threads);
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      List<Future<String>> results = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        int n = i;
        results.add(pool.submit((Callable<String>) () -> {
          start.await(30, TimeUnit.SECONDS);
          FileObject f = file("t" + n + "/file.txt");
          try (OutputStream out = f.getContent().getOutputStream()) {
            out.write(("thread " + n).getBytes(StandardCharsets.UTF_8));
          }
          try (InputStream in = file("t" + n + "/file.txt").getContent().getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
          }
        }));
      }
      for (int i = 0; i < threads; i++) {
        assertEquals("thread " + i, results.get(i).get(60, TimeUnit.SECONDS));
      }
    } finally {
      pool.shutdownNow();
    }
    assertEquals(1, host.resolves.get(), "the client is opened once, under a lock");
    assertEquals(1, host.store.openClients());
  }

  @Test
  void differentOptionsMeanDifferentFileSystemsAndTheResolverSeesTheOptions() throws Exception {
    FileSystemOptions alice = Host.ActingUser.INSTANCE.options("alice");
    FileSystemOptions bob = Host.ActingUser.INSTANCE.options("bob");
    FileObject a1 = host.manager.resolveFile("vfsc://reports/x", alice);
    FileObject a2 = host.manager.resolveFile("vfsc://reports/y", alice);
    FileObject b1 = host.manager.resolveFile("vfsc://reports/x", bob);
    a1.exists();
    a2.exists();
    b1.exists();
    assertSame(a1.getFileSystem(), a2.getFileSystem());
    assertNotSame(a1.getFileSystem(), b1.getFileSystem());
    assertEquals(List.of("alice", "bob"), host.actingUsers.stream().sorted().toList());
    assertEquals(2, host.store.openClients());
  }

  @Test
  void theResolverGetsTheNameDecoded() throws Exception {
    String name = "Größe 100%";
    host.add(name);
    FileObject f = host.manager.resolveFile(VfsUris.of(name, VfsPath.ROOT));
    assertEquals(FileType.FOLDER, f.getType());
    assertEquals(1, host.resolves.get(), "the connection was found under its decoded name");
  }

  // ----------------------------------------------------------------------------------- closing

  @Test
  void closingTheFileSystemClosesTheClientAndTheNextUseResolvesAgain() throws Exception {
    FileObject f = file("c.txt");
    try (OutputStream out = f.getContent().getOutputStream()) {
      out.write(1);
    }
    FileSystem fs = f.getFileSystem();
    assertEquals(1, host.store.openClients());
    host.manager.closeFileSystem(fs);
    assertEquals(0, host.store.openClients(), "the client is closed with its file system");
    assertFalse(((VfsFileSystem) fs).hasOpenClient());
    assertEquals(FileType.FILE, file("c.txt").getType(), "a new file system is made on demand");
    assertEquals(2, host.resolves.get());
    assertEquals(1, host.store.openClients());
  }

  @Test
  void aChangedSecretTakesEffectAfterTheFileSystemIsClosed() throws Exception {
    file("s.txt").exists();
    ResolvedConnection good = host.connections.get("reports");
    host.connections.put("reports", new ResolvedConnection(good.connection(), Map.of(InMemoryProvider.PASSWORD, "rotated-secret-value")));
    assertEquals(FileType.IMAGINARY, file("s.txt").getType(), "the open client keeps working until it is closed");
    host.manager.closeFileSystem(file("s.txt").getFileSystem());
    FileSystemException e = assertThrows(FileSystemException.class, () -> file("s.txt").getType());
    assertEquals(VfsFileSystemException.Kind.ACCESS_DENIED, VfsFileSystemException.find(e).kind());
  }

  @Test
  void closingTheManagerClosesEveryClient() throws Exception {
    host.add("other");
    file("a").exists();
    host.manager.resolveFile("vfsc://other/a").exists();
    assertEquals(2, host.store.openClients());
    host.manager.close();
    assertEquals(0, host.store.openClients());
  }

  @Test
  void afterCloseNoSecretIsHeldByTheFileSystem() throws Exception {
    VfsFileSystem fs = (VfsFileSystem) file("x").getFileSystem();
    fs.probe();
    assertNotEquals(Scrubber.NONE, scrubberOf(fs), "while the client is open the scrubber knows the secrets");
    host.manager.closeFileSystem(fs);
    assertNull(clientOf(fs));
    assertSame(Scrubber.NONE, scrubberOf(fs), "the secrets are dropped with the client");
  }

  private static void assertNotEquals(Object a, Object b, String message) {
    assertFalse(a == b, message);
  }

  private static void assertNull(Object o) {
    org.junit.jupiter.api.Assertions.assertNull(o);
  }

  private static Object scrubberOf(VfsFileSystem fs) throws Exception {
    Field f = VfsFileSystem.class.getDeclaredField("scrubber");
    f.setAccessible(true);
    return f.get(fs);
  }

  private static Object clientOf(VfsFileSystem fs) throws Exception {
    Field f = VfsFileSystem.class.getDeclaredField("client");
    f.setAccessible(true);
    return f.get(fs);
  }

  @Test
  void theFileSystemKeepsNoSecretsMapNorResolvedConnection() {
    // The only fields that can hold a secret are the client and the scrubber; both are dropped on close (above).
    Set<String> fields = new java.util.TreeSet<>();
    for (Field f : VfsFileSystem.class.getDeclaredFields()) {
      if (!f.isSynthetic()) {
        fields.add(f.getName() + ":" + f.getType().getSimpleName());
      }
    }
    assertEquals(Set.of("connectionName:String", "resolver:VfsConnectionResolver", "providers:Function", "lock:Object",
        "client:VfsClient", "scrubber:Scrubber",
        // CWBA-395: empty folders made here, as paths only (no secret), and their cap
        "createdFolders:LinkedHashSet", "MAX_REMEMBERED_FOLDERS:int"), fields, "a new field needs a look at how it holds secrets");
  }

  @Test
  void aResolvedConnectionNeverPrintsItsSecrets() {
    ResolvedConnection rc = host.connections.get("reports");
    String text = rc.toString();
    assertFalse(text.contains(Host.PASSWORD), text);
    assertTrue(text.contains("1 set"), text);
    assertFalse(text.contains(InMemoryProvider.PASSWORD + "="), text);
  }

  // ------------------------------------------------------------------------------------- errors

  @Test
  void resolverErrorsKeepTheirKind() throws Exception {
    host.resolverFails = new VfsException.AccessDenied("You may not use this connection.");
    FileSystemException e = assertThrows(FileSystemException.class, () -> file("a").getType());
    assertEquals(VfsFileSystemException.Kind.ACCESS_DENIED, VfsFileSystemException.find(e).kind());
    assertTrue(VfsFileSystemException.find(e).getMessage().contains("You may not use this connection."));
    host.resolverFails = new VfsException.NotFound("No such connection.");
    e = assertThrows(FileSystemException.class, () -> file("a").getType());
    assertEquals(VfsFileSystemException.Kind.NOT_FOUND, VfsFileSystemException.find(e).kind());
    host.resolverFails = null;
    assertEquals(FileType.IMAGINARY, file("a").getType(), "a failed open is not remembered");
  }

  @Test
  void aBrokenResolverIsReportedByTypeOnly() throws Exception {
    host.resolverBreaks = new IllegalStateException("vault said password hunter2hunter2 for alice");
    FileSystemException e = assertThrows(FileSystemException.class, () -> file("a").getType());
    String all = everythingAbout(e);
    assertFalse(all.contains("hunter2hunter2"), all);
    assertFalse(all.contains("vault said"), all);
    assertTrue(all.contains("IllegalStateException"), all);
    assertEquals(VfsFileSystemException.Kind.UNAVAILABLE, VfsFileSystemException.find(e).kind());
  }

  @Test
  void aConnectionOfAnUnknownTypeIsUnsupported() throws Exception {
    host.connections.put("odd", new ResolvedConnection(VfsConnection.of("zz-gone", "odd", "c", Map.of()), Map.of()));
    FileSystemException e = assertThrows(FileSystemException.class, () -> host.manager.resolveFile("vfsc://odd/a").getType());
    assertEquals(VfsFileSystemException.Kind.UNSUPPORTED, VfsFileSystemException.find(e).kind());
    assertTrue(VfsFileSystemException.find(e).getMessage().contains("zz-gone"));
  }

  @Test
  void aWrongPasswordIsAccessDeniedAndNothingLeaks() throws Exception {
    String wrong = "wrong-horse-battery!";
    ResolvedConnection good = host.connections.get("reports");
    host.connections.put("reports", new ResolvedConnection(good.connection(), Map.of(InMemoryProvider.PASSWORD, wrong)));
    List<Throwable> failures = new ArrayList<>();
    for (var op : List.<org.junit.jupiter.api.function.Executable>of(
        () -> file("a").getType(),
        () -> file("a").getContent().getInputStream(),
        () -> file("a").createFile(),
        () -> file("").getChildren(),
        () -> file("a").delete(),
        () -> file("d").createFolder(),
        () -> ((VfsFileSystem) file("a").getFileSystem()).probe())) {
      failures.add(assertThrows(FileSystemException.class, op));
    }
    for (Throwable t : failures) {
      VfsFileSystemException v = VfsFileSystemException.find(t);
      assertNotNull(v, "no kind in " + t);
      assertEquals(VfsFileSystemException.Kind.ACCESS_DENIED, v.kind());
      String all = everythingAbout(t);
      assertFalse(all.contains(wrong), all);
      assertFalse(all.contains(Host.PASSWORD), all);
      assertEquals(Scrubber.of(List.of(wrong, Host.PASSWORD)).scrub(all), all, "a form of a secret is in the failure");
    }
  }

  /** A provider that leaks the credentials into its errors, as a careless one would. The adapter cleans them once more. */
  private static final class LeakyProvider implements VfsProvider {
    private final boolean runtime;

    LeakyProvider(boolean runtime) {
      this.runtime = runtime;
    }

    @Override
    public String type() {
      return "leaky";
    }

    @Override
    public String label() {
      return "Leaky";
    }

    @Override
    public List<VfsField> fields() {
      return List.of(VfsField.secret("key", "Key"));
    }

    @Override
    public List<String> authMethods() {
      return List.of("key");
    }

    @Override
    public Set<Capability> capabilities() {
      return Set.of();
    }

    @Override
    public VfsClient open(VfsConnection connection, Map<String, String> secrets) throws VfsException {
      String key = secrets.get("key");
      if (secrets.containsKey("failOpen")) {
        throw new VfsException.AccessDenied("open refused, key " + key);
      }
      if (secrets.containsKey("badArgument")) {
        throw new IllegalArgumentException("bad argument, key " + key);
      }
      if (secrets.containsKey("crash")) {
        throw new IllegalStateException("crashed with key " + key);
      }
      return new VfsClient() {
        private void leak() throws VfsException {
          if (runtime) {
            throw new IllegalArgumentException("sdk says key=" + key, new RuntimeException("also " + key));
          }
          throw new VfsException.Unavailable("sdk says key=" + key, new RuntimeException("also " + key));
        }

        @Override
        public Page list(VfsPath folder, String glob, int limit, String pageToken) throws VfsException {
          leak();
          return null;
        }

        @Override
        public VfsEntry stat(VfsPath path) throws VfsException {
          leak();
          return null;
        }

        @Override
        public InputStream read(VfsPath file) throws VfsException {
          leak();
          return null;
        }

        @Override
        public VfsEntry write(VfsPath file, InputStream in, long length, String contentType, boolean overwrite) throws VfsException {
          leak();
          return null;
        }

        @Override
        public void mkdir(VfsPath folder) throws VfsException {
          leak();
        }

        @Override
        public void delete(VfsPath path) throws VfsException {
          leak();
        }

        @Override
        public void probe() throws VfsException {
          leak();
        }

        @Override
        public void close() {
        }
      };
    }
  }

  @Test
  void theAdapterScrubsWhatACarelessProviderLeaks() throws Exception {
    String key = "s3cr3t-key-value-0042";
    for (boolean runtime : new boolean[] {false, true}) {
      try (Host leaky = new Host(new InMemoryProvider(), new LeakyProvider(runtime))) {
        leaky.connections.put("l", new ResolvedConnection(VfsConnection.of("leaky", "l", "c", Map.of()), Map.of("key", key)));
        FileSystemException e = assertThrows(FileSystemException.class, () -> leaky.manager.resolveFile("vfsc://l/a").getType());
        String all = everythingAbout(e);
        assertFalse(all.contains(key), all);
        assertTrue(all.contains("****"), "the secret is masked, not just cut out: " + all);
        FileSystemException w = assertThrows(FileSystemException.class, () -> {
          try (OutputStream out = leaky.manager.resolveFile("vfsc://l/b").getContent().getOutputStream()) {
            out.write(1);
          }
        });
        assertFalse(everythingAbout(w).contains(key), everythingAbout(w));
        FileSystemException p = assertThrows(FileSystemException.class, () -> ((VfsFileSystem) leaky.manager.resolveFile("vfsc://l/").getFileSystem()).probe());
        assertFalse(everythingAbout(p).contains(key), everythingAbout(p));
      }
    }
    try (Host leaky = new Host(new InMemoryProvider(), new LeakyProvider(false))) {
      leaky.connections.put("l", new ResolvedConnection(VfsConnection.of("leaky", "l", "c", Map.of()),
          Map.of("key", key, "failOpen", "yes")));
      FileSystemException e = assertThrows(FileSystemException.class, () -> leaky.manager.resolveFile("vfsc://l/a").getType());
      assertFalse(everythingAbout(e).contains(key), everythingAbout(e));
      assertEquals(VfsFileSystemException.Kind.ACCESS_DENIED, VfsFileSystemException.find(e).kind());
    }
  }

  @Test
  void whatAProviderThrowsWhileOpeningIsScrubbedToo() throws Exception {
    String key = "s3cr3t-key-value-0042";
    for (String how : List.of("failOpen", "badArgument", "crash")) {
      try (Host leaky = new Host(new InMemoryProvider(), new LeakyProvider(false))) {
        leaky.connections.put("l", new ResolvedConnection(VfsConnection.of("leaky", "l", "c", Map.of()), Map.of("key", key, how, "yes")));
        FileSystemException e = assertThrows(FileSystemException.class, () -> leaky.manager.resolveFile("vfsc://l/a").getType());
        String all = everythingAbout(e);
        assertFalse(all.contains(key), how + ": " + all);
        assertNotNull(VfsFileSystemException.find(e), how);
      }
    }
  }

  @Test
  void aSlowResolverIsStillCalledOnceWhenThreadsArriveTogether() throws Exception {
    host.resolveDelayMillis = 100;
    int threads = 8;
    CyclicBarrier start = new CyclicBarrier(threads);
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    // probe() is not inside commons-vfs2's own lock for a file system, which would hide a missing lock of ours
    VfsFileSystem fs = (VfsFileSystem) file("slow.txt").getFileSystem();
    try {
      List<Future<?>> all = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        all.add(pool.submit(() -> {
          start.await(30, TimeUnit.SECONDS);
          fs.probe();
          return null;
        }));
      }
      for (Future<?> f : all) {
        f.get(60, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }
    assertEquals(1, host.resolves.get(), "the lock keeps a second thread from resolving and opening again");
    assertEquals(1, host.store.openClients());
  }

  @Test
  void aListingGivesTheChildrenTheirTypeAndSizeWithoutAStatEach() throws Exception {
    SpyProvider spy = new SpyProvider();
    try (Host h = new Host(spy.inner, spy)) {
      h.add("spy");
      for (int i = 0; i < 5; i++) {
        try (OutputStream out = h.manager.resolveFile("vfsc://spy/d/f" + i + ".txt").getContent().getOutputStream()) {
          out.write(i);
        }
      }
      FileObject dir = h.manager.resolveFile("vfsc://spy/d");
      int before = spy.stats.get();
      FileObject[] children = dir.getChildren();
      long total = 0;
      for (FileObject c : children) {
        assertEquals(FileType.FILE, c.getType());
        total += c.getContent().getSize();
      }
      assertEquals(5, children.length);
      assertEquals(5, total);
      assertTrue(spy.stats.get() - before <= 1, "at most one stat, for the folder itself, and none for its five children: " + (spy.stats.get() - before));
    }
  }

  @Test
  void aRefusedPathNeverReachesTheStore() throws Exception {
    SpyProvider spy = new SpyProvider();
    try (Host h = new Host(spy.inner, spy)) {
      h.add("spy");
      for (String hostile : List.of("../x", "%2e%2e/x", "a/%252e%252e/x", "${HOME}", "a%5cb", "~", "a%00b", "100%25")) {
        assertThrows(FileSystemException.class, () -> h.manager.resolveFile("vfsc://spy/" + hostile).getType(), hostile);
      }
      assertEquals(List.of(), spy.calls, "not one call may have reached the provider");
    }
  }

  // --------------------------------------------------------------------------------- exceptions

  @Test
  void aStoreThatRefusesToDeleteAFolderIsReportedAsNotEmpty() throws Exception {
    SpyProvider spy = new SpyProvider();
    try (Host h = new Host(spy.inner, spy)) {
      h.add("hid");
      try (OutputStream out = h.manager.resolveFile("vfsc://hid/dir/f.txt").getContent().getOutputStream()) {
        out.write(1);
      }
      spy.hideListings = true;
      FileObject dir = h.manager.resolveFile("vfsc://hid/dir");
      assertEquals(0, dir.getChildren().length, "the listing hides the entry, so commons-vfs2 goes ahead and deletes");
      FileSystemException e = assertThrows(FileSystemException.class, dir::delete);
      assertEquals(VfsFileSystemException.Kind.NOT_EMPTY, VfsFileSystemException.find(e).kind());
    }
  }

  @Test
  void everyKindMapsBackToItsVfsException() {
    List<VfsException> all = List.of(new VfsException.NotFound("a"), new VfsException.AlreadyExists("b"), new VfsException.AccessDenied("c"),
        new VfsException.Unsupported("d"), new VfsException.Unavailable("e"), new VfsException.InvalidPath("f"),
        new VfsException.NotEmpty("g"), new VfsException("h"));
    Set<VfsFileSystemException.Kind> kinds = new java.util.HashSet<>();
    for (VfsException e : all) {
      VfsFileSystemException.Kind kind = VfsFileSystemException.kindOf(e);
      kinds.add(kind);
      VfsFileSystemException v = new VfsFileSystemException(kind, e.getMessage());
      assertEquals(e.getClass(), v.asVfsException().getClass(), kind.toString());
      assertEquals(e.getMessage(), v.asVfsException().getMessage());
      assertEquals(e.getMessage(), v.getMessage());
      assertNull(v.getCause());
    }
    assertEquals(VfsFileSystemException.Kind.values().length, kinds.size(), "every kind is reached");
  }

  @Test
  void findLooksThroughCausesAndStopsOnLoops() {
    VfsFileSystemException v = new VfsFileSystemException(VfsFileSystemException.Kind.NOT_FOUND, "x");
    FileSystemException wrapped = new FileSystemException("vfs.provider/read.error", "somewhere", v);
    assertSame(v, VfsFileSystemException.find(new RuntimeException("outer", wrapped)));
    assertNull(VfsFileSystemException.find(new RuntimeException("none")));
    assertNull(VfsFileSystemException.find(null));
  }
}
