package io.github.rmansoor.vfs.local;

import io.github.rmansoor.vfs.Capability;
import io.github.rmansoor.vfs.NameFilter;
import io.github.rmansoor.vfs.Page;
import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsEntry;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsField;
import io.github.rmansoor.vfs.VfsPath;
import io.github.rmansoor.vfs.VfsProvider;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A provider over a folder of the local file system. The connection's {@linkplain VfsConnection#container() container}
 * is the absolute path of a folder; its prefix is a folder inside it. The root of the connection is the container plus
 * the prefix.
 *
 * <p><strong>It cannot leave its root.</strong> Every path is walked one name at a time. A name that is a symbolic link
 * is resolved with {@link Path#toRealPath}, and the result must lie inside the root, or the call is
 * {@link VfsException.AccessDenied}. A link that points inside the root works. A link that points outside, a link that
 * leads nowhere (a dangling link, a loop) and a link that is replaced by another are all refused, for reading, writing,
 * creating and listing alike; a listing leaves them out. Deleting a link deletes the link, never what it points to.
 * One limit remains: Java has no {@code openat}, so a user who may change the folder's content on the same machine
 * can swap a folder for a link between the check and the use. Put the root where only trusted users can write.</p>
 *
 * <p><strong>Which folders may be used.</strong> A provider made with {@link #LocalProvider(java.util.Collection)} allows
 * connections whose container is inside one of the given folders. The no-argument constructor, which
 * {@code ServiceLoader} uses, takes them from the system property {@value #ROOTS_PROPERTY} (folders separated by the
 * platform's path separator) and allows <em>nothing</em> when it is not set. So a host that finds this module on its
 * class path does not give its users the server's disk by accident; an administrator names the folders.</p>
 *
 * <p><strong>Writing.</strong> A file is written to a hidden temporary file in its folder
 * ({@value #TEMP_PREFIX}...), then published in one step, so a reader sees the old content or the new, never part of it,
 * and a failed write leaves no partial file. With {@code overwrite = false} the publishing is a hard link, which fails
 * if the name exists: atomic on file systems that have hard links, which is {@link Capability#CONDITIONAL_CREATE}. On
 * one that has not, the provider falls back to check-then-move, which is not atomic. Names that start with
 * {@value #TEMP_PREFIX} are reserved for that and never listed.</p>
 *
 * <p><strong>Not reachable.</strong> Files whose names {@link VfsPath} refuses (a {@code :} or {@code %} in the name,
 * trailing spaces, control characters) cannot be named by a client, so they are left out of listings. Devices, pipes and
 * sockets are not files here.</p>
 *
 * <p><strong>Errors</strong> say what happened and never name a path of the server.</p>
 *
 * <p>Instances are thread-safe. The provider has no credentials and no secret fields.</p>
 */
public final class LocalProvider implements VfsProvider {

  /** The provider type, {@value}. */
  public static final String TYPE = "local";

  /** The system property that names the folders a {@code ServiceLoader}-created provider allows, {@value}. */
  public static final String ROOTS_PROPERTY = "vfs.local.roots";

  /** The names of the temporary files of a write start with this, {@value}; such names are not listed. */
  public static final String TEMP_PREFIX = ".vfs-upload-";

  /** The folders a container may be in, as real paths; empty allows nothing. */
  private final List<Path> allowed;
  private final boolean fromProperty;

  /** A provider that allows the folders named in the system property {@value #ROOTS_PROPERTY}, read at each open. */
  public LocalProvider() {
    this.allowed = List.of();
    this.fromProperty = true;
  }

  /**
   * A provider that allows containers inside the given folders.
   *
   * @param allowedRoots folders that exist; a container must be one of them or below one of them
   * @throws IOException when a folder cannot be resolved to a real path
   */
  public LocalProvider(java.util.Collection<Path> allowedRoots) throws IOException {
    List<Path> real = new ArrayList<>();
    for (Path p : allowedRoots) {
      real.add(p.toRealPath());
    }
    this.allowed = List.copyOf(real);
    this.fromProperty = false;
  }

  @Override
  public String type() {
    return TYPE;
  }

  @Override
  public String label() {
    return "Local folder";
  }

  @Override
  public List<VfsField> fields() {
    return List.of();
  }

  @Override
  public List<String> authMethods() {
    return List.of("none");
  }

  @Override
  public Set<Capability> capabilities() {
    return Set.of(Capability.NATIVE_FOLDERS, Capability.CONDITIONAL_CREATE);
  }

  @Override
  public List<String> problems(VfsConnection connection, Map<String, String> secrets) {
    List<String> out = new ArrayList<>(VfsProvider.super.problems(connection, secrets));
    if (type().equals(connection.type())) {
      try {
        if (!Path.of(connection.container()).isAbsolute()) {
          out.add("The container must be the absolute path of a folder.");
        }
      } catch (RuntimeException e) {
        out.add("The container is not a path.");
      }
    }
    return out;
  }

  private List<Path> allowedRoots() throws VfsException {
    if (!fromProperty) {
      return allowed;
    }
    String value = System.getProperty(ROOTS_PROPERTY, "");
    List<Path> out = new ArrayList<>();
    for (String s : value.split(java.io.File.pathSeparator)) {
      if (!s.isBlank()) {
        try {
          out.add(Path.of(s.strip()).toRealPath());
        } catch (IOException | RuntimeException e) {
          // A folder that does not exist allows nothing.
        }
      }
    }
    return out;
  }

  @Override
  public VfsClient open(VfsConnection connection, Map<String, String> secrets) throws VfsException {
    if (!TYPE.equals(connection.type())) {
      throw new IllegalArgumentException("not a local connection");
    }
    Path container;
    try {
      Path given = Path.of(connection.container());
      if (!given.isAbsolute()) {
        throw new VfsException.InvalidPath("The container must be the absolute path of a folder.");
      }
      container = given.toRealPath();
    } catch (java.nio.file.InvalidPathException e) {
      throw new VfsException.InvalidPath("The container is not a path.");
    } catch (NoSuchFileException e) {
      throw new VfsException.NotFound("The folder does not exist.", VfsException.NotFound.Missing.CONTAINER);
    } catch (IOException e) {
      throw failure(e);
    }
    boolean permitted = false;
    for (Path a : allowedRoots()) {
      if (container.startsWith(a)) {
        permitted = true;
        break;
      }
    }
    if (!permitted) {
      throw new VfsException.AccessDenied("This folder is not one that local connections may use. An administrator names them in "
          + ROOTS_PROPERTY + ".");
    }
    if (!Files.isDirectory(container)) {
      throw new VfsException.NotFound("The container is not a folder.", VfsException.NotFound.Missing.CONTAINER);
    }
    Path root = confine(container, container, connection.prefix(), true);
    return new Client(root, connection.prefix());
  }

  /** The names of a path, as a list. */
  private static List<String> segments(VfsPath path) {
    return path.segments();
  }

  /**
   * The real path of {@code path} below {@code start}, which is inside {@code boundary}. Every name that is a link is
   * resolved and checked against the boundary, one name at a time; names that do not exist yet are appended as they are.
   *
   * @param followLast whether a link in the last name is resolved (false for delete: the link itself is the target)
   */
  static Path confine(Path boundary, Path start, VfsPath path, boolean followLast) throws VfsException {
    Path cur = start;
    List<String> names = segments(path);
    for (int i = 0; i < names.size(); i++) {
      Path next = cur.resolve(names.get(i));
      boolean last = i == names.size() - 1;
      if (Files.isSymbolicLink(next)) {
        if (last && !followLast) {
          return next;
        }
        Path real;
        try {
          real = next.toRealPath();
        } catch (IOException e) {
          throw new VfsException.AccessDenied("A link on the path leads nowhere or in a loop.");
        }
        if (!real.startsWith(boundary)) {
          throw new VfsException.AccessDenied("A link on the path leads outside the connection's root.");
        }
        next = real;
      } else if (!Files.exists(next, LinkOption.NOFOLLOW_LINKS)) {
        for (int j = i + 1; j < names.size(); j++) {
          next = next.resolve(names.get(j));
        }
        return next;
      }
      cur = next;
    }
    return cur;
  }

  private static VfsException failure(IOException e) {
    if (e instanceof NoSuchFileException) {
      return new VfsException.NotFound("There is nothing at that path.");
    } else if (e instanceof FileAlreadyExistsException) {
      return new VfsException.AlreadyExists("Something is already there.");
    } else if (e instanceof DirectoryNotEmptyException) {
      return new VfsException.NotEmpty("The folder is not empty.");
    } else if (e instanceof AccessDeniedException) {
      return new VfsException.AccessDenied("The operating system refused access.");
    } else if (e instanceof NotDirectoryException) {
      return new VfsException.NotFound("That is not a folder.");
    }
    // Only the type: the message of an IOException usually holds a path of the server.
    return new VfsException.Unavailable("The local file system failed (" + e.getClass().getSimpleName() + ").");
  }

  private static final class Client implements VfsClient {
    private final Path root;
    private final VfsPath prefix;
    private final AtomicBoolean closed = new AtomicBoolean();

    Client(Path root, VfsPath prefix) {
      this.root = root;
      this.prefix = prefix;
    }

    private void check() {
      if (closed.get()) {
        throw new IllegalStateException("The client is closed.");
      }
    }

    /** Checks the call and the length of the whole path, as the connection's prefix and the path together make it. */
    private void checked(VfsPath p) throws VfsException {
      check();
      prefix.resolve(p);
    }

    private Path at(VfsPath p) throws VfsException {
      checked(p);
      return confine(root, root, p, true);
    }

    private static boolean regular(Path p) {
      return Files.isRegularFile(p);
    }

    private VfsEntry entry(VfsPath path, Path real) throws VfsException {
      try {
        BasicFileAttributes a = Files.readAttributes(real, BasicFileAttributes.class);
        if (a.isDirectory()) {
          return VfsEntry.folder(path);
        }
        if (a.isRegularFile()) {
          return VfsEntry.file(path, a.size(), a.lastModifiedTime().toInstant());
        }
        throw new VfsException.NotFound("There is nothing at that path.");
      } catch (IOException e) {
        throw failure(e);
      }
    }

    @Override
    public VfsEntry stat(VfsPath path) throws VfsException {
      Path real = at(path);
      if (path.isRoot() && !Files.isDirectory(real)) {
        throw new VfsException.NotFound("The root folder does not exist.", VfsException.NotFound.Missing.CONTAINER);
      }
      return entry(path, real);
    }

    private String decode(String token) {
      if (token == null) {
        return null;
      }
      if (!token.startsWith("l1:")) {
        throw new IllegalArgumentException("not a page token of this client");
      }
      try {
        return new String(Base64.getUrlDecoder().decode(token.substring(3)), StandardCharsets.UTF_8);
      } catch (IllegalArgumentException e) {
        throw new IllegalArgumentException("not a page token of this client");
      }
    }

    @Override
    public Page list(VfsPath folder, String glob, int limit, String pageToken) throws VfsException {
      NameFilter filter = NameFilter.of(glob);
      String after = decode(pageToken);
      int max = Page.limit(limit);
      Path dir = at(folder);
      if (!Files.isDirectory(dir)) {
        throw new VfsException.NotFound("There is no such folder.");
      }
      TreeMap<String, VfsEntry> sorted = new TreeMap<>();
      try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
        for (Path child : stream) {
          String name = child.getFileName().toString();
          if (name.startsWith(TEMP_PREFIX) || VfsPath.nameProblem(name) != null) {
            continue;
          }
          Path real = child;
          if (Files.isSymbolicLink(child)) {
            try {
              real = child.toRealPath();
            } catch (IOException e) {
              continue;
            }
            if (!real.startsWith(root)) {
              continue;
            }
          }
          try {
            BasicFileAttributes a = Files.readAttributes(real, BasicFileAttributes.class);
            VfsPath childPath = folder.child(name);
            if (a.isDirectory()) {
              sorted.put(name, VfsEntry.folder(childPath));
            } else if (a.isRegularFile() && filter.test(name)) {
              sorted.put(name, VfsEntry.file(childPath, a.size(), a.lastModifiedTime().toInstant()));
            }
          } catch (IOException e) {
            // Gone while listing, or unreadable: not listed.
          }
        }
      } catch (IOException e) {
        throw failure(e);
      }
      List<VfsEntry> out = new ArrayList<>();
      boolean more = false;
      String last = null;
      for (var e : sorted.tailMap(after == null ? "" : after, false).entrySet()) {
        if (out.size() == max) {
          more = true;
          break;
        }
        out.add(e.getValue());
        last = e.getKey();
      }
      String token = more ? "l1:" + Base64.getUrlEncoder().withoutPadding().encodeToString(last.getBytes(StandardCharsets.UTF_8)) : null;
      return new Page(out, token);
    }

    @Override
    public InputStream read(VfsPath file) throws VfsException {
      if (file.isRoot()) {
        throw new VfsException.InvalidPath("The root is not a file.");
      }
      Path real = at(file);
      if (!regular(real)) {
        throw new VfsException.NotFound("There is no such file.");
      }
      try {
        return Files.newInputStream(real, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
      } catch (IOException e) {
        throw failure(e);
      }
    }

    @Override
    public VfsEntry write(VfsPath file, InputStream in, long length, String contentType, boolean overwrite) throws VfsException {
      if (file.isRoot()) {
        throw new VfsException.InvalidPath("The root is not a file.");
      }
      Path target = at(file);
      if (Files.isDirectory(target)) {
        throw new VfsException.AlreadyExists("A folder is there.");
      }
      if (!overwrite && Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
        throw new VfsException.AlreadyExists("A file is already there.");
      }
      Path parent = target.getParent();
      Path tmp = null;
      try {
        Files.createDirectories(parent);
        tmp = createTemp(parent);
        copy(in, tmp);
        long got = Files.size(tmp);
        if (length > 0 && got < length) {
          // The stream ended early: the temporary file is removed below and nothing is published.
          throw new VfsException.Unavailable("The stream ended after " + got + " bytes but " + length + " were announced.");
        }
        if (length >= 0 && got > length) {
          throw new VfsException.Unavailable("The stream holds more than the " + length + " bytes that were announced.");
        }
        if (overwrite) {
          Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } else {
          publishNew(tmp, target);
        }
        tmp = null;
      } catch (FileAlreadyExistsException e) {
        throw new VfsException.AlreadyExists("A file or folder is already there.");
      } catch (SourceFailure e) {
        throw new VfsException.Unavailable("Could not read the content to write.");
      } catch (IOException e) {
        throw failure(e);
      } finally {
        if (tmp != null) {
          try {
            Files.deleteIfExists(tmp);
          } catch (IOException ignored) {
            // The temporary file stays hidden; nothing more can be done.
          }
        }
      }
      return entry(file, target);
    }

    private static Path createTemp(Path dir) throws IOException {
      FileAttribute<?>[] attrs = {};
      if (dir.getFileSystem().supportedFileAttributeViews().contains("posix")) {
        // Like any new file: the user's umask decides what is left of these.
        attrs = new FileAttribute<?>[] {PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-rw-rw-"))};
      }
      return Files.createTempFile(dir, TEMP_PREFIX, ".tmp", attrs);
    }

    /** Raised when the caller's stream fails, to tell it from a failure of the disk. */
    private static final class SourceFailure extends IOException {
      private static final long serialVersionUID = 1L;
    }

    private static void copy(InputStream in, Path to) throws IOException {
      try (var out = Files.newOutputStream(to, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
        byte[] buf = new byte[64 * 1024];
        while (true) {
          int n;
          try {
            n = in.read(buf);
          } catch (IOException e) {
            throw new SourceFailure();
          }
          if (n < 0) {
            break;
          }
          out.write(buf, 0, n);
        }
      }
    }

    private static void publishNew(Path tmp, Path target) throws IOException {
      try {
        Files.createLink(target, tmp);
        Files.delete(tmp);
      } catch (UnsupportedOperationException | java.nio.file.FileSystemException e) {
        if (e instanceof FileAlreadyExistsException) {
          throw (FileAlreadyExistsException) e;
        }
        // No hard links here: check, then move. Not atomic.
        Files.move(tmp, target);
      }
    }

    @Override
    public void mkdir(VfsPath folder) throws VfsException {
      Path dir = at(folder);
      if (Files.isDirectory(dir)) {
        return;
      }
      if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
        throw new VfsException.AlreadyExists("A file is in the way.");
      }
      try {
        Files.createDirectories(dir);
      } catch (FileAlreadyExistsException e) {
        throw new VfsException.AlreadyExists("A file is in the way.");
      } catch (IOException e) {
        throw failure(e);
      }
    }

    @Override
    public void delete(VfsPath path) throws VfsException {
      if (path.isRoot()) {
        throw new VfsException.InvalidPath("The root cannot be deleted.");
      }
      checked(path);
      Path target = confine(root, root, path, false);
      try {
        Files.delete(target);
      } catch (IOException e) {
        throw failure(e);
      }
    }

    @Override
    public void probe() throws VfsException {
      check();
      if (!Files.isDirectory(root) || !Files.isReadable(root)) {
        throw new VfsException.NotFound("The root folder does not exist.", VfsException.NotFound.Missing.CONTAINER);
      }
      try (DirectoryStream<Path> s = Files.newDirectoryStream(root)) {
        s.iterator().hasNext();
      } catch (IOException e) {
        throw failure(e);
      }
    }

    @Override
    public void close() {
      closed.set(true);
    }
  }
}
