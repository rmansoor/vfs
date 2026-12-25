package io.github.rmansoor.vfs.testkit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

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
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The contract every {@link VfsProvider} passes. A provider's test extends this class and supplies a provider and an
 * empty root; JUnit then runs every test below against it:
 *
 * <pre>{@code
 * class MyProviderTest extends VfsProviderContract {
 *   private final MyProvider provider = new MyProvider();
 *   protected VfsProvider provider() { return provider; }
 *   protected TestRoot newRoot() { ... a fresh, empty root ... }
 * }
 * }</pre>
 *
 * <p>The tests read the provider's declared {@linkplain VfsProvider#capabilities() capabilities} and test what they
 * promise: an atomic create is raced by several threads only when {@link Capability#CONDITIONAL_CREATE} is declared;
 * an empty folder must persist only with {@link Capability#NATIVE_FOLDERS}; {@code copy} must work with
 * {@link Capability#SERVER_COPY} and throw {@link VfsException.Unsupported} without it.</p>
 *
 * <p><strong>Secrets.</strong> Every exception that a test provokes is checked: its message, its causes and its stack
 * trace must not contain a secret (any of the forms that {@link Scrubber} masks). Give the kit secrets of at least
 * {@value TestRoot#MIN_SECRET_LENGTH} characters.</p>
 *
 * <p><strong>The 100 MB test</strong> is tagged {@code slow} and a normal build leaves it out. Run it with
 * {@code mvn verify -Dvfs.excluded.groups=none} (the property feeds Surefire's {@code excludedGroups}), or select the
 * tag in your IDE.</p>
 *
 * <p>Each test gets a new root and a new client. The tests are independent and may run in any order.</p>
 */
public abstract class VfsProviderContract {

  /** The tag of the tests that take long (the 100 MB file); a normal build excludes it. */
  public static final String SLOW = "slow";

  private static final String BINARY = "application/octet-stream";

  /** For subclasses. */
  protected VfsProviderContract() {
  }

  /** The root of the running test. */
  protected TestRoot root;

  /** The client of the running test, open on {@link #root}. */
  protected VfsClient client;

  /** Recognises the secrets of the running test in text. */
  private Scrubber scrubber = Scrubber.NONE;

  /** A way the store behind a provider can misbehave that the kit cannot cause through the client alone. */
  public enum StoreQuirk {
    /**
     * The store answers the first page of every listing with no entries and a continuation token that leads to the real
     * first page, as object stores may when a page holds only what they filtered out.
     */
    EMPTY_FIRST_PAGES,
    /**
     * Reading a file fails after it has started, with a store error whose message is the given text. The file is
     * {@link #midStreamReadSize()} bytes long.
     */
    READ_FAILS_MID_STREAM
  }

  /**
   * A second client on {@code root} whose store has {@code quirk}. A provider's test makes one by wrapping its SDK
   * client (or a stub of the store). Empty means the test cannot, and the rules that need the quirk are skipped: the
   * provider must then prove them in tests of its own.
   *
   * @param root        the root of the running test, with the data the main client wrote
   * @param quirk       the misbehaviour
   * @param failureText for {@link StoreQuirk#READ_FAILS_MID_STREAM}: the message of the store's error
   * @return the client, which the kit closes
   * @throws Exception when it cannot be opened
   */
  protected Optional<VfsClient> openWithQuirk(TestRoot root, StoreQuirk quirk, String failureText) throws Exception {
    return Optional.empty();
  }

  /**
   * The provider under test. Return the same instance every time: a provider that holds state (such as an in-memory
   * store) must give the same state to {@link #newRoot()} and to the clients the kit opens.
   *
   * @return the provider
   */
  protected abstract VfsProvider provider();

  /**
   * A new root for one test: empty, unique to the test, and open with the secrets given.
   *
   * @return the root
   * @throws Exception when the root cannot be made
   */
  protected abstract TestRoot newRoot() throws Exception;

  /**
   * Secrets that the store must refuse, for a provider that has credentials. The tests that follow open the same root
   * with them and expect {@link VfsException.AccessDenied} with no secret in the text.
   *
   * @param good the root with the right secrets
   * @return the wrong secrets (same field names, other values), or empty for a provider without credentials, which
   *         skips those tests
   */
  protected Optional<Map<String, String>> wrongSecrets(TestRoot good) {
    return Optional.empty();
  }

  /**
   * The good root's connection with a bucket or container that does not exist, for
   * {@code listing_aMissingContainerIsNotFoundOfTheContainer}. By default the container's name with a suffix and the
   * same secrets.
   *
   * @param good the root with the right secrets
   * @return the connection, or empty when the secrets can't tell (such as a token limited to the one container, which
   *         the store refuses on any other), which skips that test
   */
  protected Optional<VfsConnection> missingContainer(TestRoot good) {
    VfsConnection c = good.connection();
    String missing = c.container() + "-gone" + Long.toString(System.nanoTime() % 1_000_000L, 36);
    return Optional.of(new VfsConnection(c.type(), c.name(), missing, c.prefix(), c.authMethod(), c.settings()));
  }

  /**
   * How many files the paging test creates. It must be more than {@link Page#MAX_LIMIT}. A slow store may lower it to
   * {@code 1001}.
   *
   * @return the number of files
   */
  protected int pagingEntries() {
    return Page.MAX_LIMIT + 100;
  }

  /**
   * The size of the large file test, 100 MB and one byte (the byte makes it a size no buffer divides evenly).
   *
   * @return the size in bytes
   */
  protected long largeObjectSize() {
    return 100L * 1024 * 1024 + 1;
  }

  /**
   * The size of the file that {@code quirk_aReadThatFailsMidStreamShowsNoSecret} reads, 64 bytes. A provider whose
   * client fetches a first part of the file when the read is opened (Azure fetches 4 MiB) returns more than that part,
   * so that the read can fail after it started.
   *
   * @return the size in bytes
   */
  protected int midStreamReadSize() {
    return 64;
  }

  // ---------------------------------------------------------------------------------------------------- set-up

  /**
   * Makes the root and opens the client.
   *
   * @throws Exception when it fails
   *
   * @throws Exception when the provider does not keep the contract
   */
  @BeforeEach
  protected void openRoot() throws Exception {
    root = newRoot();
    for (var e : root.secrets().entrySet()) {
      assertTrue(e.getValue().length() >= TestRoot.MIN_SECRET_LENGTH,
          "The test secret '" + e.getKey() + "' is too short: use at least " + TestRoot.MIN_SECRET_LENGTH + " characters, or the kit cannot look for it in messages.");
    }
    scrubber = Scrubber.of(root.secrets());
    client = provider().open(root.connection(), root.secrets());
  }

  /**
   * Closes the client and removes the root.
   *
   * @throws Exception when the cleanup fails
   *
   * @throws Exception when the provider does not keep the contract
   */
  @AfterEach
  protected void closeRoot() throws Exception {
    try {
      if (client != null) {
        client.close();
      }
    } finally {
      if (root != null && root.cleanup() != null) {
        root.cleanup().close();
      }
    }
  }

  // ------------------------------------------------------------------------------------------------ helpers

  /** Something that may throw. */
  @FunctionalInterface
  protected interface Call {
    /**
     * Runs.
     *
     * @throws Exception whatever it throws
     */
    void run() throws Exception;
  }

  /**
   * Expects an exception of a type, and checks that it carries no secret.
   *
   * @param <T>  the exception type
   * @param type the type
   * @param call the call
   * @return the exception
   */
  protected <T extends Throwable> T thrown(Class<T> type, Call call) {
    T t = assertThrows(type, call::run);
    assertNoSecrets(t);
    return t;
  }

  /**
   * Fails when an exception, its causes or its stack trace contain a secret.
   *
   * @param t the exception
   */
  protected void assertNoSecrets(Throwable t) {
    assertNoSecrets(t, scrubber);
  }

  private static void assertNoSecrets(Throwable t, Scrubber s) {
    if (s.isEmpty()) {
      return;
    }
    Set<Throwable> seen = new HashSet<>();
    for (Throwable c = t; c != null && seen.add(c); c = c.getCause()) {
      for (String text : new String[] {String.valueOf(c.getMessage()), c.toString()}) {
        assertEquals(s.scrub(text), text, "A secret is in an exception message: " + s.scrub(text));
      }
    }
    StringWriter w = new StringWriter();
    t.printStackTrace(new PrintWriter(w));
    String trace = w.toString();
    assertEquals(s.scrub(trace), trace, "A secret is in the printed stack trace: " + s.scrub(trace).lines().limit(3).toList());
    if (t instanceof VfsException) {
      assertNotNull(t.getMessage(), "An error must say what went wrong.");
      assertFalse(t.getMessage().isBlank(), "An error must say what went wrong.");
    }
  }

  /**
   * A path from text.
   *
   * @param text a valid path
   * @return the path
   */
  protected static VfsPath p(String text) {
    try {
      return VfsPath.of(text);
    } catch (VfsException.InvalidPath e) {
      throw new AssertionError("The test path is not valid: " + text, e);
    }
  }

  private VfsEntry put(String path, byte[] data) throws Exception {
    return client.write(p(path), new ByteArrayInputStream(data), data.length, BINARY, true);
  }

  private VfsEntry put(String path, String text) throws Exception {
    return put(path, text.getBytes(StandardCharsets.UTF_8));
  }

  private byte[] get(String path) throws Exception {
    try (InputStream in = client.read(p(path))) {
      return in.readAllBytes();
    }
  }

  private String text(String path) throws Exception {
    return new String(get(path), StandardCharsets.UTF_8);
  }

  private boolean has(Capability c) {
    return provider().capabilities().contains(c);
  }

  /** Every entry of a folder, following the page tokens. */
  private List<VfsEntry> listAll(String folder, String glob, int limit) throws Exception {
    List<VfsEntry> out = new ArrayList<>();
    String token = null;
    for (int pages = 0; pages < 100_000; pages++) {
      Page page = client.list(p(folder), glob, limit, token);
      assertNotNull(page, "list must return a page");
      assertTrue(page.entries().size() <= Page.limit(limit), "a page has at most " + Page.limit(limit) + " entries, not " + page.entries().size());
      out.addAll(page.entries());
      token = page.nextToken();
      if (token == null) {
        return out;
      }
    }
    return fail("The listing never ended.");
  }

  private static List<String> names(List<VfsEntry> entries) {
    return entries.stream().map(VfsEntry::name).toList();
  }

  private <T> List<T> inParallel(int threads, List<Callable<T>> tasks) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      List<Future<T>> futures = new ArrayList<>();
      for (Callable<T> task : tasks) {
        futures.add(pool.submit(task));
      }
      List<T> out = new ArrayList<>();
      for (Future<T> f : futures) {
        out.add(f.get(10, TimeUnit.MINUTES));
      }
      return out;
    } finally {
      pool.shutdownNow();
    }
  }

  // --------------------------------------------------------------------------------------------- the provider

  /** The provider describes itself completely and consistently. */
  @Test
  protected void provider_describesItself() {
    VfsProvider p = provider();
    assertTrue(p.type().matches(VfsConnection.TYPE_PATTERN), "type must match " + VfsConnection.TYPE_PATTERN);
    assertFalse(p.label().isBlank(), "label");
    assertFalse(p.authMethods().isEmpty(), "authMethods: the first is the default");
    assertEquals(p.authMethods().size(), Set.copyOf(p.authMethods()).size(), "authMethods are unique");
    assertNotNull(p.capabilities(), "capabilities");
    Set<String> names = new HashSet<>();
    for (VfsField f : p.fields()) {
      assertTrue(names.add(f.name()), "field names are unique: " + f.name());
      for (String m : f.authMethods()) {
        assertTrue(p.authMethods().contains(m), "field " + f.name() + " names an unknown authentication method");
      }
    }
    assertEquals(p.type(), root.connection().type(), "the test root must be a connection of this provider");
    p.maxObjectSize().ifPresent(m -> assertTrue(m > 0, "maxObjectSize"));
  }

  /** The connection of the test root passes the provider's own check, and a foreign connection does not. */
  @Test
  protected void provider_problemsFindsMistakesAndNamesNoValue() {
    assertEquals(List.of(), provider().problems(root.connection(), root.secrets()), "the test root must have no problems");
    VfsConnection foreign = VfsConnection.of("zz-other", "n", "c", Map.of());
    assertFalse(provider().problems(foreign, Map.of()).isEmpty(), "a connection of another type is a problem");
    // A secret field's value kept among the settings is a mistake, and the message must not repeat the value.
    for (VfsField f : provider().fields()) {
      if (f.secret()) {
        String sentinel = "sentinel-value-0123456789";
        Map<String, String> settings = new HashMap<>(root.connection().settings());
        settings.put(f.name(), sentinel);
        VfsConnection bad = new VfsConnection(root.connection().type(), root.connection().name(), root.connection().container(),
            root.connection().prefix(), root.connection().authMethod(), settings);
        List<String> problems = provider().problems(bad, root.secrets());
        assertFalse(problems.isEmpty(), "a secret among the settings is a problem");
        assertFalse(String.join("|", problems).contains(sentinel), "problems must not repeat a value");
        break;
      }
    }
  }

  /** A connection of another type is a programming error. */
  @Test
  protected void provider_refusesAConnectionOfAnotherType() {
    VfsConnection foreign = VfsConnection.of("zz-other", "n", "c", Map.of());
    assertThrows(IllegalArgumentException.class, () -> provider().open(foreign, Map.of()));
  }

  /**
   * The test root can be probed.
   *
   * @throws Exception when the provider does not keep the contract
   */
  @Test
  protected void probe_succeedsOnTheEmptyRoot() throws Exception {
    client.probe();
  }

  // --------------------------------------------------------------------------------------------------- paths

  /** A refused path is refused at {@link VfsPath#of}, so no client ever sees it. */
  @Test
  protected void paths_refusedTextNeverBecomesAPath() {
    for (String bad : PathCorpus.REFUSED) {
      VfsException.InvalidPath e = assertThrows(VfsException.InvalidPath.class, () -> VfsPath.of(bad), "not refused: " + escape(bad));
      assertNotNull(e.getMessage());
    }
  }

  private static String escape(String s) {
    StringBuilder b = new StringBuilder();
    for (char c : s.length() > 40 ? s.substring(0, 40).toCharArray() : s.toCharArray()) {
      b.append(c < 0x20 || c > 0x7e ? String.format("\\u%04x", (int) c) : String.valueOf(c));
    }
    return b.toString();
  }

  /**
   * The connection's prefix and a client's path are each valid, but together they may be too long. The provider must
   * answer {@link VfsException.InvalidPath} for every operation, and not send the key to the store.
   *
   * @throws Exception when the provider does not keep the contract
   */
  @Test
  protected void paths_aPrefixAndAPathTooLongTogetherAreInvalid() throws Exception {
    String segment = "p".repeat(200);
    String prefixText = segment + "/" + segment + "/" + segment;
    put(prefixText + "/marker.txt", "x");
    VfsConnection deep = root.connection().withPrefix(root.connection().prefix().resolve(p(prefixText)));
    VfsPath tooLong = p(segment + "/" + segment + "/" + segment);
    try (VfsClient c = provider().open(deep, root.secrets())) {
      assertEquals("marker.txt", c.stat(p("marker.txt")).name(), "the deep prefix itself works");
      thrown(VfsException.InvalidPath.class, () -> c.stat(tooLong));
      thrown(VfsException.InvalidPath.class, () -> c.exists(tooLong));
      thrown(VfsException.InvalidPath.class, () -> c.read(tooLong).close());
      thrown(VfsException.InvalidPath.class, () -> c.write(tooLong, new ByteArrayInputStream(new byte[1]), 1, null, true));
      thrown(VfsException.InvalidPath.class, () -> c.mkdir(tooLong));
      thrown(VfsException.InvalidPath.class, () -> c.delete(tooLong));
      thrown(VfsException.InvalidPath.class, () -> c.list(tooLong, null, 10, null));
    }
  }

  /**
   * Dots inside a name, and names that look like options or hidden files, are ordinary names.
   *
   * @throws Exception when the provider does not keep the contract
   */
  @Test
  protected void paths_namesWithDotsAndDashesAreOrdinary() throws Exception {
    for (String n : List.of("a.b.c", ".hidden", "-dash", "...", "a..", "..a")) {
      put("odd/" + n, "content of " + n);
    }
    for (String n : List.of("a.b.c", ".hidden", "-dash", "...", "a..", "..a")) {
      assertEquals("content of " + n, text("odd/" + n));
    }
    assertEquals(Set.of("a.b.c", ".hidden", "-dash", "...", "a..", "..a"), Set.copyOf(names(listAll("odd", null, 0))));
  }

  // ----------------------------------------------------------------------------------- reading and writing

  /**
   * What goes in comes out.
   *
   * @throws Exception when the provider does not keep the contract
   */
  @Test
  protected void roundTrip_smallFile() throws Exception {
    VfsEntry written = put("hello.txt", "Hello, world");
    assertEquals(p("hello.txt"), written.path());
    assertTrue(written.isFile());
    assertEquals(12, written.size());
    assertEquals("Hello, world", text("hello.txt"));
    VfsEntry stat = client.stat(p("hello.txt"));
    assertTrue(stat.isFile());
    assertEquals(12, stat.size());
  }

  /**
   * An empty file exists, has size zero, reads as no bytes and is listed.
   *
   * @throws Exception when the provider does not keep the contract
   */
  @Test
  protected void roundTrip_emptyFile() throws Exception {
    VfsEntry written = put("empty.bin", new byte[0]);
    assertEquals(0, written.size());
    assertEquals(0, get("empty.bin").length);
    assertEquals(0, client.stat(p("empty.bin")).size());
    assertTrue(client.exists(p("empty.bin")));
    List<VfsEntry> listed = listAll("", null, 0);
    assertEquals(List.of("empty.bin"), names(listed));
    assertEquals(0, listed.get(0).size());
  }

  /**
   * Every byte value survives, and a replaced file is exactly the new content (not a mix with the old).
   *
   * @throws Exception when the provider does not keep the contract
   */
  @Test
  protected void roundTrip_allByteValuesAndShrinkingOverwrite() throws Exception {
    byte[] all = new byte[256 * 4];
    for (int i = 0; i < all.length; i++) {
      all[i] = (byte) i;
    }
    put("bytes.bin", all);
    assertArrayEquals(all, get("bytes.bin"));
    put("bytes.bin", "short");
    assertEquals("short", text("bytes.bin"));
    assertEquals(5, client.stat(p("bytes.bin")).size());
  }

  /**
   * A few megabytes, with the length given and without it.
   *
   * @throws Exception when the provider does not keep the contract
   */
  @Test
  protected void roundTrip_multiMegabyteWithAndWithoutLength() throws Exception {
    long limit = provider().maxObjectSize().orElse(Long.MAX_VALUE);
    long size = Math.min(5L * 1024 * 1024 + 123, limit);
    client.write(p("big/known.bin"), new PatternStream(size, 1), size, BINARY, true);
    client.write(p("big/unknown.bin"), new PatternStream(size, 2), -1, BINARY, true);
    for (var e : Map.of("big/known.bin", 1L, "big/unknown.bin", 2L).entrySet()) {
      assertEquals(size, client.stat(p(e.getKey())).size(), e.getKey());
      try (InputStream in = client.read(p(e.getKey()))) {
        assertNull(PatternStream.verify(in, size, e.getValue()), e.getKey());
      }
    }
  }

  /**
   * The media type is optional.
   *
   * @throws Exception when the provider does not keep the contract
   */
  @Test
  protected void write_acceptsAMediaTypeOrNone() throws Exception {
    client.write(p("a.csv"), new ByteArrayInputStream("1,2".getBytes(StandardCharsets.UTF_8)), 3, "text/csv", true);
    client.write(p("b.bin"), new ByteArrayInputStream(new byte[] {1}), 1, null, true);
    assertEquals("1,2", text("a.csv"));
    assertEquals(1, get("b.bin").length);
  }

  /**
   * The caller owns the input stream: a write reads it to the end and does not close it.
   *
   * @throws Exception when the provider does not keep the contract
   */
  @Test
  protected void write_readsTheStreamToTheEndAndDoesNotCloseIt() throws Exception {
    AtomicBoolean closed = new AtomicBoolean();
    InputStream in = new ByteArrayInputStream("content".getBytes(StandardCharsets.UTF_8)) {
      @Override
      public void close() throws IOException {
        closed.set(true);
        super.close();
      }
    };
    client.write(p("owned.txt"), in, 7, null, true);
    assertFalse(closed.get(), "write must not close the caller's stream");
    assertEquals(-1, in.read(), "write must read the stream to its end");
    assertEquals("content", text("owned.txt"));
  }

  /** A stream that fails is an {@link VfsException.Unavailable}, and the failure leaves no secret. */
  @Test
  protected void write_aFailingInputIsUnavailable() {
    InputStream failing = new InputStream() {
      private int n;

      @Override
      public int read() throws IOException {
        if (n++ > 10) {
          throw new IOException("the source broke");
        }
        return 'x';
      }
    };
    thrown(VfsException.Unavailable.class, () -> client.write(p("broken.txt"), failing, -1, null, true));
  }

  /**
   * Missing folders above a file are created.
   *
   * @throws Exception when the provider does not keep the contract
   */
  @Test
  protected void write_createsTheFoldersAboveTheFile() throws Exception {
    put("p/q/r.txt", "deep");
    assertEquals(VfsEntry.Kind.FOLDER, client.stat(p("p")).kind());
    assertEquals(VfsEntry.Kind.FOLDER, client.stat(p("p/q")).kind());
    assertEquals(List.of("q"), names(listAll("p", null, 0)));
    assertEquals(List.of("r.txt"), names(listAll("p/q", null, 0)));
  }

  /** The root is not a file. */
  @Test
  protected void root_isNotAFile() {
    thrown(VfsException.InvalidPath.class, () -> client.write(VfsPath.ROOT, new ByteArrayInputStream(new byte[0]), 0, null, true));
    thrown(VfsException.InvalidPath.class, () -> client.read(VfsPath.ROOT).close());
    thrown(VfsException.InvalidPath.class, () -> client.delete(VfsPath.ROOT));
  }

  /**
   * The root is a folder, whether or not it has entries.
   *
   * @throws Exception when the provider does not keep the contract
   */
  @Test
  protected void root_statIsAFolder() throws Exception {
    VfsEntry e = client.stat(VfsPath.ROOT);
    assertTrue(e.isFolder());
    assertTrue(e.path().isRoot());
    assertTrue(client.exists(VfsPath.ROOT));
  }

  /**
   * What is not there is {@link VfsException.NotFound}, and a folder is not a file.
   *
   * @throws Exception when the provider does not keep the contract
   */
  @Test
  protected void read_missingAndFolders() throws Exception {
    thrown(VfsException.NotFound.class, () -> client.read(p("nope.txt")).close());
    thrown(VfsException.NotFound.class, () -> client.stat(p("nope.txt")));
    put("dir/file.txt", "x");
    thrown(VfsException.NotFound.class, () -> client.read(p("dir")).close());
  }

  /**
   * {@code stat} reports a plausible modification time for a file.
   *
   * @throws Exception when the provider does not keep the contract
   */
  @Test
  protected void stat_fileHasSizeAndModifiedTime() throws Exception {
    put("t.txt", "12345");
    VfsEntry e = client.stat(p("t.txt"));
    assertEquals(5, e.size());
    assertNotNull(e.modified(), "a file has a modification time");
    assertTrue(e.modified().isAfter(Instant.parse("2020-01-01T00:00:00Z")), "modified: " + e.modified());
    assertTrue(e.modified().isBefore(Instant.now().plus(1, ChronoUnit.DAYS)), "modified is in the future: " + e.modified());
  }

  /**
   * {@code exists} is true for files and folders, false for nothing.
   *
   * @throws Exception when the provider does not keep the contract
   */
  @Test
  protected void exists_filesFoldersAndNothing() throws Exception {
    put("d/f.txt", "x");
    assertTrue(client.exists(p("d/f.txt")));
    assertTrue(client.exists(p("d")));
    assertFalse(client.exists(p("d/g.txt")));
    assertFalse(client.exists(p("zzz")));
  }

  // --------------------------------------------------------------------------------- conditional create

  /**
   * Without {@code overwrite}, a file that exists is never replaced, whatever the provider declares.
   *
   * @throws Exception when the provider does not keep the contract
   */
  @Test
  protected void write_refusesToReplaceWithoutOverwrite() throws Exception {
    put("keep.txt", "original");
    VfsException.AlreadyExists e = thrown(VfsException.AlreadyExists.class,
        () -> client.write(p("keep.txt"), new ByteArrayInputStream("changed".getBytes(StandardCharsets.UTF_8)), 7, null, false));
    assertNotNull(e);
    assertEquals("original", text("keep.txt"));
    // A new file is created, and overwrite = true replaces.
    client.write(p("fresh.txt"), new ByteArrayInputStream("new".getBytes(StandardCharsets.UTF_8)), 3, null, false);
    assertEquals("new", text("fresh.txt"));
    put("keep.txt", "replaced");
    assertEquals("replaced", text("keep.txt"));
  }

  /**
   * A folder at the path is {@link VfsException.AlreadyExists}, with or without {@code overwrite}.
   *
   * @throws Exception when the provider does not keep the contract
   */
  @Test
  protected void write_overAFolderIsAlreadyExists() throws Exception {
    put("folder/inner.txt", "x");
    thrown(VfsException.AlreadyExists.class, () -> client.write(p("folder"), new ByteArrayInputStream(new byte[1]), 1, null, true));
    thrown(VfsException.AlreadyExists.class, () -> client.write(p("folder"), new ByteArrayInputStream(new byte[1]), 1, null, false));
    assertEquals("x", text("folder/inner.txt"));
  }

  /**
   * With {@link Capability#CONDITIONAL_CREATE} the check is atomic: of several writers that race to create the same
   * file, exactly one wins, and the file holds the winner's content. A provider without the capability skips this.
   *
   * @throws Exception when the provider does not keep the contract
   */
  @Test
  protected void conditionalCreate_isAtomicWhenDeclared() throws Exception {
    assumeTrue(has(Capability.CONDITIONAL_CREATE), "CONDITIONAL_CREATE is not declared");
    int writers = 8;
    for (int round = 0; round < 5; round++) {
      String path = "race/file-" + round + ".txt";
      CyclicBarrier start = new CyclicBarrier(writers);
      List<Callable<String>> tasks = new ArrayList<>();
      for (int w = 0; w < writers; w++) {
        String mine = "writer-" + w;
        tasks.add(() -> {
          start.await(30, TimeUnit.SECONDS);
          try {
            client.write(p(path), new ByteArrayInputStream(mine.getBytes(StandardCharsets.UTF_8)), mine.length(), null, false);
            return mine;
          } catch (VfsException.AlreadyExists e) {
            assertNoSecrets(e);
            return null;
          }
        });
      }
      List<String> winners = inParallel(writers, tasks).stream().filter(java.util.Objects::nonNull).toList();
      assertEquals(1, winners.size(), "exactly one writer may create " + path + ", but these did: " + winners);
      assertEquals(winners.get(0), text(path), "the file must hold the winner's content");
    }
  }

  // ------------------------------------------------------------------------------------------ folders

  /**
   * With native folders an empty folder is an object: it persists, and a new client sees it.
   *
   * @throws Exception when the provider does not keep the contract
   */
  @Test
  protected void folders_nativeFoldersPersistWhenEmpty() throws Exception {
    assumeTrue(has(Capability.NATIVE_FOLDERS), "NATIVE_FOLDERS is not declared");
    client.mkdir(p("a/b/c"));
    for (String f : List.of("a", "a/b", "a/b/c")) {
      assertEquals(VfsEntry.Kind.FOLDER, client.stat(p(f)).kind(), f);
    }
    assertEquals(List.of("b"), names(listAll("a", null, 0)));
    assertEquals(List.of(), listAll("a/b/c", null, 0));
    try (VfsClient other = provider().open(root.connection(), root.secrets())) {
      assertEquals(VfsEntry.Kind.FOLDER, other.stat(p("a/b/c")).kind(), "a second client sees the empty folder");
    }
    put("a/b/f.txt", "x");
    client.delete(p("a/b/f.txt"));
    assertEquals(VfsEntry.Kind.FOLDER, client.stat(p("a/b")).kind(), "an emptied folder persists");
  }

  /**
   * Without native folders (an object store) a folder exists exactly while something is under it. {@code mkdir} may do
   * nothing, but never fails.
   *
   * @throws Exception when the provider does not keep the contract
   */
  @Test
  protected void folders_prefixFoldersExistWhileTheyHaveEntries() throws Exception {
    assumeTrue(!has(Capability.NATIVE_FOLDERS), "NATIVE_FOLDERS is declared");
    client.mkdir(p("empty/dir"));
    put("a/b/c.txt", "x");
    assertEquals(VfsEntry.Kind.FOLDER, client.stat(p("a")).kind());
    assertEquals(VfsEntry.Kind.FOLDER, client.stat(p("a/b")).kind());
    client.delete(p("a/b/c.txt"));
    assertFalse(client.exists(p("a/b")), "a folder with nothing under it does not exist");
    assertFalse(client.exists(p("a")));
    thrown(VfsException.NotFound.class, () -> client.list(p("a"), null, 10, null));
  }

  /**
   * {@code mkdir} of a folder that exists is not an error; over a file it is {@link VfsException.AlreadyExists}.
   *
   * @throws Exception when the provider does not keep the contract
   */
  @Test
  protected void folders_mkdirIsIdempotentAndRefusesAFile() throws Exception {
    client.mkdir(p("m/n"));
    client.mkdir(p("m/n"));
    put("m/n/f.txt", "x");
    client.mkdir(p("m/n"));
    client.mkdir(p("m"));
    client.mkdir(VfsPath.ROOT);
    put("file.txt", "x");
    thrown(VfsException.AlreadyExists.class, () -> client.mkdir(p("file.txt")));
    assertEquals("x", text("file.txt"));
  }

  // ------------------------------------------------------------------------------------------------ delete

  /**
   * A file can be deleted, and then it is gone.
   *
   * @throws Exception when the provider does not keep the contract
   */
  @Test
  protected void delete_removesAFile() throws Exception {
    put("gone.txt", "x");
    client.delete(p("gone.txt"));
    assertFalse(client.exists(p("gone.txt")));
    thrown(VfsException.NotFound.class, () -> client.read(p("gone.txt")).close());
  }

  /** Deleting what does not exist is {@link VfsException.NotFound}. */
  @Test
  protected void delete_missingIsNotFound() {
    thrown(VfsException.NotFound.class, () -> client.delete(p("never/was.txt")));
    thrown(VfsException.NotFound.class, () -> client.delete(p("never")));
  }

  /**
   * Delete is not recursive: a folder with entries is {@link VfsException.NotEmpty} and nothing is lost.
   *
   * @throws Exception when the provider does not keep the contract
   */
  @Test
  protected void delete_aFolderWithEntriesIsNotEmpty() throws Exception {
    put("full/inner/deep.txt", "x");
    put("full/top.txt", "y");
    thrown(VfsException.NotEmpty.class, () -> client.delete(p("full")));
    thrown(VfsException.NotEmpty.class, () -> client.delete(p("full/inner")));
    assertEquals("x", text("full/inner/deep.txt"));
    assertEquals("y", text("full/top.txt"));
    client.delete(p("full/inner/deep.txt"));
    client.delete(p("full/top.txt"));
    if (has(Capability.NATIVE_FOLDERS)) {
      client.delete(p("full/inner"));
      client.delete(p("full"));
      assertFalse(client.exists(p("full")));
    }
  }

  // ---------------------------------------------------------------------------------------------- listing

  /**
   * A listing shows files and folders directly inside the folder, each once, ordered by name.
   *
   * @throws Exception when the provider does not keep the contract
   */
  @Test
  protected void listing_showsDirectChildrenInOrder() throws Exception {
    assertEquals(List.of(), listAll("", null, 0), "an empty root lists nothing");
    put("b.txt", "1");
    put("a.csv", "22");
    put("c.CSV", "333");
    put("sub/x.txt", "4444");
    put("sub/deeper/y.txt", "5");
    List<VfsEntry> root = listAll("", null, 0);
    assertEquals(List.of("a.csv", "b.txt", "c.CSV", "sub"), names(root));
    assertEquals(List.of(VfsEntry.Kind.FILE, VfsEntry.Kind.FILE, VfsEntry.Kind.FILE, VfsEntry.Kind.FOLDER),
        root.stream().map(VfsEntry::kind).toList());
    assertEquals(List.of(2L, 1L, 3L, -1L), root.stream().map(VfsEntry::size).toList());
    assertEquals(p("a.csv"), root.get(0).path(), "entries have their path from the root");
    assertEquals(p("sub/x.txt"), listAll("sub", null, 0).get(1).path());
    assertEquals(List.of("deeper", "x.txt"), names(listAll("sub", null, 0)));
  }

  /**
   * The glob filters files, case-insensitively, and never hides folders.
   *
   * @throws Exception when the provider does not keep the contract
   */
  @Test
  protected void listing_globFiltersFilesAndKeepsFolders() throws Exception {
    put("a.csv", "x");
    put("b.txt", "x");
    put("c.CSV", "x");
    put("d.md", "x");
    put("e1.txt", "x");
    put("sub/z.bin", "x");
    assertEquals(List.of("a.csv", "c.CSV", "sub"), names(listAll("", "*.csv", 0)));
    assertEquals(List.of("a.csv", "b.txt", "c.CSV", "e1.txt", "sub"), names(listAll("", "*.csv;*.txt", 0)));
    assertEquals(List.of("e1.txt", "sub"), names(listAll("", "e?.txt", 0)));
    assertEquals(List.of("sub"), names(listAll("", "*.none", 0)));
    assertEquals(6, listAll("", "", 0).size(), "a blank glob lists everything");
    assertEquals(6, listAll("", null, 0).size());
    assertThrows(IllegalArgumentException.class, () -> client.list(VfsPath.ROOT, "*".repeat(300), 10, null));
  }

  /**
   * More than 1,000 entries come in pages that together hold each entry once, in order.
   *
   * @throws Exception when the provider does not keep the contract
   */
  @Test
  protected void listing_pagesPastOneThousandEntries() throws Exception {
    int count = pagingEntries();
    assertTrue(count > Page.MAX_LIMIT, "pagingEntries() must be more than " + Page.MAX_LIMIT);
    List<Callable<Void>> tasks = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      String path = String.format("many/f%05d.txt", i);
      tasks.add(() -> {
        put(path, "x");
        return null;
      });
    }
    inParallel(8, tasks);
    List<String> expected = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      expected.add(String.format("f%05d.txt", i));
    }

    // Default and oversized limits: at most 1,000 entries, and a token for the rest.
    for (int limit : new int[] {0, -5, Page.MAX_LIMIT, 5000}) {
      Page first = client.list(p("many"), null, limit, null);
      assertEquals(Page.MAX_LIMIT, first.entries().size(), "limit " + limit + " gives one full page of " + Page.MAX_LIMIT);
      assertNotNull(first.nextToken(), "limit " + limit + " has more");
      assertTrue(first.hasMore());
      Page second = client.list(p("many"), null, limit, first.nextToken());
      assertEquals(count - Page.MAX_LIMIT, second.entries().size());
      assertNull(second.nextToken(), "the last page has no token");
    }
    // Other page sizes: each entry exactly once, in order.
    for (int limit : new int[] {1, 7, 333, 999}) {
      if (limit == 1 && count > 2000) {
        continue; // one entry per page would take too many calls on a slow store
      }
      List<String> got = names(listAll("many", null, limit));
      assertEquals(expected, got, "paging with limit " + limit);
    }
    // A glob together with paging: f01xx is one hundred files.
    assertEquals(expected.stream().filter(n -> n.startsWith("f001")).toList(), names(listAll("many", "f001*", 30)));
  }

  /**
   * A token that this client did not issue is a programming error.
   *
   * @throws Exception when the provider does not keep the contract
   */
  @Test
  protected void listing_aForeignTokenIsRefused() throws Exception {
    put("t.txt", "x");
    assertThrows(IllegalArgumentException.class, () -> client.list(VfsPath.ROOT, null, 10, "not a token of this client"));
    assertThrows(IllegalArgumentException.class, () -> client.list(VfsPath.ROOT, null, 10, "!!"));
  }

  /**
   * A folder that does not exist, or that is a file, is {@link VfsException.NotFound}.
   *
   * @throws Exception when the provider does not keep the contract
   */
  @Test
  protected void listing_missingFolderAndFileAreNotFound() throws Exception {
    put("f.txt", "x");
    VfsException.NotFound folder = thrown(VfsException.NotFound.class, () -> client.list(p("missing"), null, 10, null));
    assertEquals(VfsException.NotFound.Missing.PATH, folder.missing(), "a missing folder is a missing path");
    VfsException.NotFound file = thrown(VfsException.NotFound.class, () -> client.list(p("f.txt"), null, 10, null));
    assertEquals(VfsException.NotFound.Missing.PATH, file.missing());
    VfsException.NotFound read = thrown(VfsException.NotFound.class, () -> client.read(p("nothing-here.txt")).close());
    assertEquals(VfsException.NotFound.Missing.PATH, read.missing(), "a missing file is a missing path");
  }

  /**
   * A connection whose bucket or container does not exist is {@link VfsException.NotFound} with
   * {@link VfsException.NotFound.Missing#CONTAINER}, whether opening it or the first call finds that out. Callers tell it
   * from a missing folder by that, never by the message.
   *
   * @throws Exception when the provider does not keep the contract
   */
  @Test
  protected void listing_aMissingContainerIsNotFoundOfTheContainer() throws Exception {
    Optional<VfsConnection> missing = missingContainer(root);
    assumeTrue(missing.isPresent(), "this provider's secrets can't tell a missing container from one they may not use");
    VfsConnection gone = missing.get();
    VfsException.NotFound e = thrown(VfsException.NotFound.class, () -> {
      try (VfsClient other = provider().open(gone, root.secrets())) {
        other.list(VfsPath.ROOT, null, 10, null);
      }
    });
    assertEquals(VfsException.NotFound.Missing.CONTAINER, e.missing(), e.getMessage());
  }

  // ------------------------------------------------------------------------------------------ names

  /**
   * Unicode, spaces and punctuation in names come back exactly, in reads and in listings.
   *
   * @throws Exception when the provider does not keep the contract
   */
  @Test
  protected void names_unicodeSpacesAndPunctuationRoundTrip() throws Exception {
    for (String name : PathCorpus.NAMES) {
      put("names/" + name, "content of " + name);
    }
    for (String name : PathCorpus.NAMES) {
      assertEquals("content of " + name, text("names/" + name), name);
      assertEquals(VfsEntry.Kind.FILE, client.stat(p("names/" + name)).kind(), name);
    }
    Set<String> topLevel = new HashSet<>();
    for (String name : PathCorpus.NAMES) {
      topLevel.add(name.contains("/") ? name.substring(0, name.indexOf('/')) : name);
    }
    assertEquals(topLevel, Set.copyOf(names(listAll("names", null, 0))), "a listing returns the names as written");
    for (String name : PathCorpus.NAMES) {
      client.delete(p("names/" + name));
    }
  }

  // ----------------------------------------------------------------------------------------------- copy

  /**
   * Server-side copy works with {@link Capability#SERVER_COPY} and is {@link VfsException.Unsupported} without it.
   *
   * @throws Exception when the provider does not keep the contract
   */
  @Test
  protected void copy_followsTheDeclaredCapability() throws Exception {
    put("src.txt", "to copy");
    if (!has(Capability.SERVER_COPY)) {
      thrown(VfsException.Unsupported.class, () -> client.copy(p("src.txt"), p("dst.txt"), true));
      assertFalse(client.exists(p("dst.txt")));
      return;
    }
    client.copy(p("src.txt"), p("copies/dst.txt"), false);
    assertEquals("to copy", text("copies/dst.txt"));
    assertEquals("to copy", text("src.txt"));
    thrown(VfsException.AlreadyExists.class, () -> client.copy(p("src.txt"), p("copies/dst.txt"), false));
    put("src.txt", "newer");
    client.copy(p("src.txt"), p("copies/dst.txt"), true);
    assertEquals("newer", text("copies/dst.txt"));
    thrown(VfsException.NotFound.class, () -> client.copy(p("missing.txt"), p("copies/x.txt"), true));
  }

  // -------------------------------------------------------------------------------------- size limit

  /**
   * A file larger than {@link VfsProvider#maxObjectSize()} is {@link VfsException.Unsupported}.
   *
   * @throws Exception when the provider does not keep the contract
   */
  @Test
  protected void write_aFileOverTheMaximumSizeIsUnsupported() throws Exception {
    var max = provider().maxObjectSize();
    assumeTrue(max.isPresent() && max.getAsLong() <= 64L * 1024 * 1024, "no small maximum object size is declared");
    long size = max.getAsLong() + 1;
    thrown(VfsException.Unsupported.class, () -> client.write(p("too-big.bin"), new PatternStream(size, 3), size, BINARY, true));
    thrown(VfsException.Unsupported.class, () -> client.write(p("too-big2.bin"), new PatternStream(size, 3), -1, BINARY, true));
    assertFalse(client.exists(p("too-big.bin")));
    assertFalse(client.exists(p("too-big2.bin")));
  }

  // ------------------------------------------------------------------------------------------ threads

  /**
   * A client is used by several threads at once.
   *
   * @throws Exception when the provider does not keep the contract
   */
  @Test
  protected void threads_oneClientServesManyThreads() throws Exception {
    List<Callable<Void>> tasks = new ArrayList<>();
    for (int i = 0; i < 24; i++) {
      int n = i;
      tasks.add(() -> {
        String path = "threads/t" + n + "/file.txt";
        String content = "thread " + n;
        put(path, content);
        assertEquals(content, text(path));
        assertEquals(content.length(), client.stat(p(path)).size());
        return null;
      });
    }
    inParallel(8, tasks);
    assertEquals(24, listAll("threads", null, 0).size());
  }

  // --------------------------------------------------------------------------------------------- close

  /**
   * After {@code close} every call is an {@link IllegalStateException}, and closing again does nothing.
   *
   * @throws Exception when the provider does not keep the contract
   */
  @Test
  protected void close_endsTheClient() throws Exception {
    put("c.txt", "x");
    client.close();
    client.close();
    assertThrows(IllegalStateException.class, () -> client.list(VfsPath.ROOT, null, 10, null));
    assertThrows(IllegalStateException.class, () -> client.stat(p("c.txt")));
    assertThrows(IllegalStateException.class, () -> client.exists(p("c.txt")));
    assertThrows(IllegalStateException.class, () -> client.read(p("c.txt")));
    assertThrows(IllegalStateException.class, () -> client.write(p("d.txt"), new ByteArrayInputStream(new byte[0]), 0, null, true));
    assertThrows(IllegalStateException.class, () -> client.mkdir(p("d")));
    assertThrows(IllegalStateException.class, () -> client.delete(p("c.txt")));
    assertThrows(IllegalStateException.class, () -> client.probe());
  }

  // -------------------------------------------------------------------------------------- credentials

  /**
   * Wrong credentials are {@link VfsException.AccessDenied}, from {@code open} or from the first call, and neither
   * message, causes nor stack trace holds a secret, the right ones or the wrong ones.
   *
   * @throws Exception when the provider does not keep the contract
   */
  @Test
  protected void credentials_wrongSecretsAreAccessDeniedWithoutLeaking() throws Exception {
    Optional<Map<String, String>> wrong = wrongSecrets(root);
    assumeTrue(wrong.isPresent(), "the provider has no credentials to get wrong");
    Map<String, String> bad = wrong.get();
    assertFalse(bad.equals(root.secrets()), "wrongSecrets must differ from the real ones");
    for (var e : bad.entrySet()) {
      assertTrue(e.getValue().length() >= TestRoot.MIN_SECRET_LENGTH, "the wrong secret '" + e.getKey() + "' is too short for the kit");
    }
    Map<String, String> all = new LinkedHashMap<>(root.secrets());
    int i = 0;
    for (String v : bad.values()) {
      all.put("wrong" + i++, v);
    }
    Scrubber both = Scrubber.of(all);
    put("secret-file.txt", "x");

    VfsClient denied;
    try {
      denied = provider().open(root.connection(), bad);
    } catch (VfsException.AccessDenied e) {
      assertNoSecrets(e, both);
      return;
    }
    try (VfsClient c = denied) {
      List<Call> calls = List.of(
          () -> c.probe(),
          () -> c.list(VfsPath.ROOT, null, 10, null),
          () -> c.stat(p("secret-file.txt")),
          () -> c.read(p("secret-file.txt")).close(),
          () -> c.write(p("intruder.txt"), new ByteArrayInputStream(new byte[1]), 1, null, true),
          () -> c.mkdir(p("intruder")),
          () -> c.delete(p("secret-file.txt")));
      for (Call call : calls) {
        VfsException.AccessDenied e = assertThrows(VfsException.AccessDenied.class, call::run);
        assertNoSecrets(e, both);
      }
    }
    assertEquals("x", text("secret-file.txt"), "nothing may change with wrong credentials");
    assertFalse(client.exists(p("intruder.txt")));
  }

  // --------------------------------------------------------------------------------------- big file

  /**
   * A file of 100 MB and one byte, written and read in constant memory, with the length given. Tagged
   * {@value #SLOW}: run it with {@code -Dvfs.excluded.groups=none}.
   *
   * @throws Exception when the provider does not keep the contract
   */
  @Test
  @Tag(SLOW)
  protected void largeFile_hundredMegabytesRoundTrip() throws Exception {
    long size = largeObjectSize();
    var max = provider().maxObjectSize();
    assumeTrue(max.isEmpty() || max.getAsLong() >= size, "the provider's maximum object size is below " + size);
    VfsEntry written = client.write(p("large/huge.bin"), new PatternStream(size, 42), size, BINARY, true);
    assertEquals(size, written.size());
    assertEquals(size, client.stat(p("large/huge.bin")).size());
    try (InputStream in = client.read(p("large/huge.bin"))) {
      assertNull(PatternStream.verify(in, size, 42));
    }
    client.delete(p("large/huge.bin"));
    assertFalse(client.exists(p("large/huge.bin")));
  }

  /**
   * A write that announces {@code length} bytes but whose stream ends cleanly (EOF) before that many bytes
   * have been read must throw and must not publish a truncated file.
   *
   * @throws Exception when the provider does not keep the contract
   */
  @Test
  protected void write_truncatedStreamIsRejected() throws Exception {
    int announced = 20;
    byte[] actual = new byte[announced - 1];           // one byte fewer than announced
    InputStream short_stream = new InputStream() {
      private int at;

      @Override public int read() { return at < actual.length ? actual[at++] : -1; }

      @Override public int read(byte[] b, int off, int len) {
        if (at >= actual.length) { return -1; }
        int n = Math.min(len, actual.length - at);
        System.arraycopy(actual, at, b, off, n);
        at += n;
        return n;
      }
    };
    assertThrows(VfsException.class, () -> client.write(p("short.bin"), short_stream, announced, null, true),
        "a write whose stream ends before the announced length must throw");
    assertFalse(client.exists(p("short.bin")), "a truncated write must not publish a partial file");
  }

  /**
   * A write whose stream holds more bytes than announced must throw and publish nothing: neither all the bytes nor the
   * first {@code length} of them. Run as a create and as an overwrite, since providers take different paths for each.
   *
   * @throws Exception when the provider does not keep the contract
   */
  @Test
  protected void write_longerStreamIsRejected() throws Exception {
    int announced = 20;
    for (boolean overwrite : new boolean[] {false, true}) {
      String name = overwrite ? "long-overwrite.bin" : "long-create.bin";
      if (overwrite) {
        put(name, "old");
      }
      byte[] actual = new byte[announced + 1];          // one byte more than announced
      assertThrows(VfsException.class, () -> client.write(p(name), new ByteArrayInputStream(actual), announced, null, overwrite),
          "a write whose stream is longer than announced must throw (overwrite=" + overwrite + ")");
      if (overwrite) {
        assertEquals("old", text(name), "the file that was there is unchanged");
      } else {
        assertFalse(client.exists(p(name)), "nothing is published");
      }
    }
  }

  /**
   * A store whose first page of a listing is empty but has a token still shows every entry, and a folder that has
   * entries is still a folder for {@code stat}, {@code exists}, {@code write} and {@code delete}. A folder with nothing in
   * it is still missing.
   *
   * @throws Exception when the provider does not keep the contract
   */
  @Test
  protected void quirk_anEmptyFirstPageWithATokenHidesNothing() throws Exception {
    put("quirk/a.txt", "a");
    put("quirk/sub/b.txt", "b");
    Optional<VfsClient> opened = openWithQuirk(root, StoreQuirk.EMPTY_FIRST_PAGES, null);
    assumeTrue(opened.isPresent(), "this provider's test cannot make a store with empty first pages");
    try (VfsClient q = opened.get()) {
      List<VfsEntry> seen = new ArrayList<>();
      String token = null;
      for (int pages = 0; pages < 1000; pages++) {
        Page page = q.list(p("quirk"), null, 0, token);
        seen.addAll(page.entries());
        token = page.nextToken();
        if (token == null) {
          break;
        }
      }
      assertEquals(List.of("a.txt", "sub"), names(seen), "following the tokens shows every entry");
      assertTrue(q.stat(p("quirk")).isFolder(), "a folder whose entries are behind an empty page is a folder");
      assertTrue(q.exists(p("quirk/sub")));
      assertThrows(VfsException.NotEmpty.class, () -> q.delete(p("quirk")));
      assertThrows(VfsException.AlreadyExists.class,
          () -> q.write(p("quirk"), new ByteArrayInputStream(new byte[] {1}), 1, BINARY, true), "a folder is there");
      assertThrows(VfsException.NotFound.class, () -> q.list(p("nothing-here"), null, 0, null));
    }
  }

  /**
   * When the store fails in the middle of a read, the caller gets an {@link IOException} whose message, causes and
   * stack trace hold none of the connection's secrets.
   *
   * @throws Exception when the provider does not keep the contract
   */
  @Test
  protected void quirk_aReadThatFailsMidStreamShowsNoSecret() throws Exception {
    assumeTrue(!root.secrets().isEmpty(), "the test root has no secrets to look for");
    String secret = root.secrets().values().iterator().next();
    put("quirk.bin", new byte[midStreamReadSize()]);
    Optional<VfsClient> opened = openWithQuirk(root, StoreQuirk.READ_FAILS_MID_STREAM, "the store refused key " + secret);
    assumeTrue(opened.isPresent(), "this provider's test cannot make a store whose reads fail");
    try (VfsClient q = opened.get(); InputStream in = q.read(p("quirk.bin"))) {
      IOException e = assertThrows(IOException.class, in::readAllBytes, "a failed read is an IOException");
      assertNoSecrets(e);
    }
  }
}
