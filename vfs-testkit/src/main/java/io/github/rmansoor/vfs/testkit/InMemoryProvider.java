package io.github.rmansoor.vfs.testkit;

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
import io.github.rmansoor.vfs.NameFilter;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A provider that keeps files in memory. It is the smallest complete provider, and it passes the contract kit
 * ({@link VfsProviderContract}) in every combination of its options.
 *
 * <p>It exists for three uses: the kit tests itself against it, the commons-vfs2 adapter is tested over it, and a host
 * can use it in its own tests, with no disk or emulator. It is <strong>not</strong> registered with
 * {@code ServiceLoader}, so a host that scans for providers never finds it by accident.</p>
 *
 * <p>A <em>store</em> is a container: {@link #createStore} makes one with a name, and a connection names it as its
 * container. A store may need a password. A client opened with another password is refused with
 * {@link VfsException.AccessDenied}, and the message goes through {@link Scrubber#sanitize} the way a real provider
 * treats the text of a vendor SDK, so the kit can check that no secret escapes.</p>
 *
 * <p>Instances are thread-safe.</p>
 */
public final class InMemoryProvider implements VfsProvider {

  /** The provider type, {@value}. */
  public static final String TYPE = "memory";

  /** The name of the one secret, {@value}. */
  public static final String PASSWORD = "password";

  /** What a store does. */
  private final Options options;
  private final Map<String, Store> stores = new ConcurrentHashMap<>();

  /**
   * How an in-memory provider behaves.
   *
   * @param nativeFolders     whether folders are objects: an empty folder persists ({@link Capability#NATIVE_FOLDERS})
   * @param conditionalCreate whether it declares {@link Capability#CONDITIONAL_CREATE}
   * @param serverCopy        whether it declares and implements {@link Capability#SERVER_COPY}
   * @param maxObjectSize     the largest file in bytes, or a negative number for no limit
   */
  public record Options(boolean nativeFolders, boolean conditionalCreate, boolean serverCopy, long maxObjectSize) {
    /** A store with native folders, atomic conditional create and server-side copy, and no size limit. */
    public static final Options FULL = new Options(true, true, true, -1);
    /** An object store: prefix folders, best-effort conditional create, no server-side copy, no size limit. */
    public static final Options OBJECT_STORE = new Options(false, false, false, -1);

    /**
     * Returns these options with another size limit.
     *
     * @param bytes the largest file, or a negative number for none
     * @return the changed options
     */
    public Options withMaxObjectSize(long bytes) {
      return new Options(nativeFolders, conditionalCreate, serverCopy, bytes);
    }
  }

  /** A provider with {@link Options#FULL}. */
  public InMemoryProvider() {
    this(Options.FULL);
  }

  /**
   * A provider with the given options.
   *
   * @param options how it behaves
   */
  public InMemoryProvider(Options options) {
    this.options = options;
  }

  /**
   * Makes a new empty store with a unique name.
   *
   * @param password the password a client must give, or {@code null} for none
   * @return the name of the store, for {@link VfsConnection#container()}
   */
  public String createStore(String password) {
    String name = "store-" + UUID.randomUUID();
    stores.put(name, new Store(password));
    return name;
  }

  /**
   * Removes a store and its files.
   *
   * @param name the name from {@link #createStore}
   */
  public void dropStore(String name) {
    stores.remove(name);
  }

  /**
   * How many clients are open: a client counts from {@link #open} until it is closed. A test uses it to see that a
   * host closes what it opens.
   *
   * @return the number of open clients
   */
  public int openClients() {
    return stores.values().stream().mapToInt(s -> s.open.get()).sum();
  }

  @Override
  public String type() {
    return TYPE;
  }

  @Override
  public String label() {
    return "In-memory store";
  }

  @Override
  public List<VfsField> fields() {
    return List.of(VfsField.secret(PASSWORD, "Password"));
  }

  @Override
  public List<String> authMethods() {
    return List.of("password");
  }

  @Override
  public Set<Capability> capabilities() {
    Set<Capability> out = EnumSet.noneOf(Capability.class);
    if (options.nativeFolders()) {
      out.add(Capability.NATIVE_FOLDERS);
    }
    if (options.conditionalCreate()) {
      out.add(Capability.CONDITIONAL_CREATE);
    }
    if (options.serverCopy()) {
      out.add(Capability.SERVER_COPY);
    }
    return out;
  }

  @Override
  public OptionalLong maxObjectSize() {
    return options.maxObjectSize() < 0 ? OptionalLong.empty() : OptionalLong.of(options.maxObjectSize());
  }

  @Override
  public VfsClient open(VfsConnection connection, Map<String, String> secrets) throws VfsException {
    if (!TYPE.equals(connection.type())) {
      throw new IllegalArgumentException("not a memory connection");
    }
    Store store = stores.get(connection.container());
    if (store == null) {
      throw new VfsException.NotFound("There is no in-memory store with that name.", VfsException.NotFound.Missing.CONTAINER);
    }
    return new Client(store, connection, secrets.get(PASSWORD));
  }

  /**
   * A client like {@link #open}'s whose store has a quirk, for {@link VfsProviderContract#openWithQuirk}.
   *
   * @param connection  the connection
   * @param secrets     its secrets
   * @param quirk       how the store misbehaves
   * @param failureText the message of the store's error for {@link VfsProviderContract.StoreQuirk#READ_FAILS_MID_STREAM}
   * @return the client
   * @throws VfsException as {@link #open} does
   */
  public VfsClient openWithQuirk(VfsConnection connection, Map<String, String> secrets, VfsProviderContract.StoreQuirk quirk,
                                 String failureText) throws VfsException {
    Client c = (Client) open(connection, secrets);
    c.quirk = quirk;
    c.failureText = failureText;
    return c;
  }

  /** One file. */
  private record Obj(byte[] data, Instant modified) {
  }

  /** The content of one container. All access is under the monitor of the store. */
  private static final class Store {
    final String password;
    final TreeMap<String, Obj> files = new TreeMap<>();
    final TreeSet<String> folders = new TreeSet<>();
    final java.util.concurrent.atomic.AtomicInteger open = new java.util.concurrent.atomic.AtomicInteger();

    Store(String password) {
      this.password = password;
    }
  }

  private final class Client implements VfsClient {
    private final Store store;
    private final VfsConnection connection;
    private final String given;
    private final Scrubber scrubber;
    private volatile boolean closed;
    private volatile VfsProviderContract.StoreQuirk quirk;
    private volatile String failureText;

    Client(Store store, VfsConnection connection, String given) {
      this.store = store;
      this.connection = connection;
      this.given = given;
      this.scrubber = Scrubber.of(given == null ? List.of() : List.of(given));
      store.open.incrementAndGet();
    }

    private void check() throws VfsException {
      if (closed) {
        throw new IllegalStateException("The client is closed.");
      }
      if (store.password != null && !store.password.equals(given)) {
        // Like a vendor SDK, the "server" echoes the credentials it was given.
        RuntimeException sdk = new RuntimeException("403 Forbidden for password '" + given + "'", new RuntimeException("password=" + given));
        throw scrubber.sanitize(VfsException.AccessDenied::new, sdk);
      }
    }

    private String key(VfsPath path) throws VfsException.InvalidPath {
      return connection.prefix().resolve(path).toString();
    }

    private boolean folderExists(String key) {
      if (key.isEmpty()) {
        return true;
      }
      if (options.nativeFolders()) {
        return store.folders.contains(key);
      }
      String below = key + "/";
      var tail = store.files.ceilingKey(below);
      return tail != null && tail.startsWith(below);
    }

    @Override
    public Page list(VfsPath folder, String glob, int limit, String pageToken) throws VfsException {
      NameFilter filter = NameFilter.of(glob);
      String after = decode(pageToken);
      int max = Page.limit(limit);
      String base = key(folder);
      synchronized (store) {
        check();
        if (!folder.isRoot() && !folderExists(base)) {
          throw new VfsException.NotFound("There is no such folder.");
        }
        if (quirk == VfsProviderContract.StoreQuirk.EMPTY_FIRST_PAGES && pageToken == null) {
          return new Page(List.of(), encode(""));         // nothing on this page, the real first page after it
        }
        String dir = base.isEmpty() ? "" : base + "/";
        TreeMap<String, VfsEntry> byName = new TreeMap<>();
        for (var e : store.files.subMap(dir, true, dir + '\uffff', false).entrySet()) {
          String rest = e.getKey().substring(dir.length());
          int slash = rest.indexOf('/');
          if (slash >= 0) {
            String name = rest.substring(0, slash);
            byName.put(name, VfsEntry.folder(folder.child(name)));
          } else if (filter.test(rest)) {
            byName.put(rest, VfsEntry.file(folder.child(rest), e.getValue().data().length, e.getValue().modified()));
          }
        }
        if (options.nativeFolders()) {
          for (String f : store.folders.subSet(dir, true, dir + '\uffff', false)) {
            String rest = f.substring(dir.length());
            int slash = rest.indexOf('/');
            String name = slash >= 0 ? rest.substring(0, slash) : rest;
            if (!name.isEmpty()) {
              byName.put(name, VfsEntry.folder(folder.child(name)));
            }
          }
        }
        List<VfsEntry> out = new ArrayList<>();
        String last = null;
        boolean more = false;
        for (var e : byName.tailMap(after == null ? "" : after, false).entrySet()) {
          if (out.size() == max) {
            more = true;
            break;
          }
          out.add(e.getValue());
          last = e.getKey();
        }
        return new Page(out, more ? encode(last) : null);
      }
    }

    private String encode(String name) {
      return "m1:" + Base64.getUrlEncoder().withoutPadding().encodeToString(name.getBytes(StandardCharsets.UTF_8));
    }

    private String decode(String token) {
      if (token == null) {
        return null;
      }
      if (!token.startsWith("m1:")) {
        throw new IllegalArgumentException("not a page token of this client");
      }
      try {
        return new String(Base64.getUrlDecoder().decode(token.substring(3)), StandardCharsets.UTF_8);
      } catch (IllegalArgumentException e) {
        throw new IllegalArgumentException("not a page token of this client");
      }
    }

    @Override
    public VfsEntry stat(VfsPath path) throws VfsException {
      String key = key(path);
      synchronized (store) {
        check();
        if (path.isRoot()) {
          return VfsEntry.folder(path);
        }
        Obj o = store.files.get(key);
        if (o != null) {
          return VfsEntry.file(path, o.data().length, o.modified());
        }
        if (folderExists(key)) {
          return VfsEntry.folder(path);
        }
        throw new VfsException.NotFound("There is nothing at that path.");
      }
    }

    @Override
    public InputStream read(VfsPath file) throws VfsException {
      if (file.isRoot()) {
        throw new VfsException.InvalidPath("The root is not a file.");
      }
      String key = key(file);
      synchronized (store) {
        check();
        Obj o = store.files.get(key);
        if (o == null) {
          throw new VfsException.NotFound("There is no such file.");
        }
        if (quirk == VfsProviderContract.StoreQuirk.READ_FAILS_MID_STREAM) {
          return failingAfterOneByte(o.data());
        }
        return new ByteArrayInputStream(o.data());
      }
    }

    /** A stream that gives one byte and then fails as the store would, its message scrubbed as a provider must. */
    private InputStream failingAfterOneByte(byte[] data) {
      String text = failureText;
      return new InputStream() {
        private boolean gaveOne;

        @Override
        public int read() throws IOException {
          if (!gaveOne && data.length > 0) {
            gaveOne = true;
            return data[0] & 0xff;
          }
          throw new IOException(scrubber.describe(new IllegalStateException(text)));
        }
      };
    }

    @Override
    public VfsEntry write(VfsPath file, InputStream in, long length, String contentType, boolean overwrite) throws VfsException {
      if (file.isRoot()) {
        throw new VfsException.InvalidPath("The root is not a file.");
      }
      String key = key(file);
      long max = options.maxObjectSize();
      if (max >= 0 && length > max) {
        throw new VfsException.Unsupported("The file is larger than the store allows.");
      }
      synchronized (store) {
        check();
      }
      byte[] data = readAll(in, max, length);
      synchronized (store) {
        check();
        if (!overwrite && options.conditionalCreate() == false) {
          // Best effort, like a store without conditional writes: check, then write, with a gap between them.
          boolean exists = store.files.containsKey(key) || folderExists(key);
          Thread.yield();
          if (exists) {
            throw new VfsException.AlreadyExists("A file or folder is already there.");
          }
        }
        if (folderExists(key) && !store.files.containsKey(key)) {
          throw new VfsException.AlreadyExists("A folder is there.");
        }
        if (!overwrite && store.files.containsKey(key)) {
          throw new VfsException.AlreadyExists("A file is already there.");
        }
        for (int i = 0; i < key.length(); i++) {
          if (key.charAt(i) == '/' && store.files.containsKey(key.substring(0, i))) {
            throw new VfsException.AlreadyExists("A file is where a folder is needed.");
          }
        }
        addFolders(key, false);
        Obj o = new Obj(data, Instant.now());
        store.files.put(key, o);
        return VfsEntry.file(file, data.length, o.modified());
      }
    }

    private byte[] readAll(InputStream in, long max) throws VfsException {
      return readAll(in, max, -1);
    }

    private byte[] readAll(InputStream in, long max, long announced) throws VfsException {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buf = new byte[64 * 1024];
      try {
        int n;
        while ((n = in.read(buf)) >= 0) {
          out.write(buf, 0, n);
          if (max >= 0 && out.size() > max) {
            throw new VfsException.Unsupported("The file is larger than the store allows.");
          }
        }
      } catch (IOException e) {
        throw new VfsException.Unavailable("Could not read the content to write.");
      }
      if (announced > 0 && out.size() < announced) {
        throw new VfsException.Unavailable("The stream ended after " + out.size() + " bytes but " + announced + " were announced.");
      }
      if (announced >= 0 && out.size() > announced) {
        throw new VfsException.Unavailable("The stream holds more than the " + announced + " bytes that were announced.");
      }
      return out.toByteArray();
    }
    private void addFolders(String key, boolean includeSelf) {
      if (!options.nativeFolders()) {
        return;
      }
      for (int i = 0; i < key.length(); i++) {
        if (key.charAt(i) == '/') {
          store.folders.add(key.substring(0, i));
        }
      }
      if (includeSelf) {
        store.folders.add(key);
      }
    }

    @Override
    public void mkdir(VfsPath folder) throws VfsException {
      String key = key(folder);
      synchronized (store) {
        check();
        if (key.isEmpty()) {
          return;
        }
        for (int i = 0; i <= key.length(); i++) {
          if ((i == key.length() || key.charAt(i) == '/') && store.files.containsKey(key.substring(0, i))) {
            throw new VfsException.AlreadyExists("A file is in the way.");
          }
        }
        addFolders(key, true);
      }
    }

    @Override
    public void delete(VfsPath path) throws VfsException {
      if (path.isRoot()) {
        throw new VfsException.InvalidPath("The root cannot be deleted.");
      }
      String key = key(path);
      synchronized (store) {
        check();
        if (store.files.remove(key) != null) {
          return;
        }
        if (!folderExists(key)) {
          throw new VfsException.NotFound("There is nothing at that path.");
        }
        String below = key + "/";
        boolean hasFiles = store.files.ceilingKey(below) != null && store.files.ceilingKey(below).startsWith(below);
        boolean hasFolders = options.nativeFolders() && store.folders.ceiling(below) != null && store.folders.ceiling(below).startsWith(below);
        if (hasFiles || hasFolders) {
          throw new VfsException.NotEmpty("The folder is not empty.");
        }
        store.folders.remove(key);
      }
    }

    @Override
    public void copy(VfsPath from, VfsPath to, boolean overwrite) throws VfsException {
      if (!options.serverCopy()) {
        VfsClient.super.copy(from, to, overwrite);
        return;
      }
      byte[] data;
      try (InputStream in = read(from)) {
        data = in.readAllBytes();
      } catch (IOException e) {
        throw new VfsException.Unavailable("Could not copy.");
      }
      write(to, new ByteArrayInputStream(data), data.length, null, overwrite);
    }

    @Override
    public void probe() throws VfsException {
      synchronized (store) {
        check();
      }
    }

    @Override
    public void close() {
      if (!closed) {
        closed = true;
        store.open.decrementAndGet();
      }
    }
  }
}
