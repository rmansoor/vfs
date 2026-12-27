package io.github.rmansoor.vfs.sftp;

import io.github.rmansoor.vfs.NameFilter;
import io.github.rmansoor.vfs.Page;
import io.github.rmansoor.vfs.Scrubber;
import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsEntry;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsPath;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Deque;
import java.util.List;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.extensions.openssh.OpenSSHPosixRenameExtension;
import org.apache.sshd.sftp.common.SftpConstants;
import org.apache.sshd.sftp.common.SftpException;

/**
 * One SFTP session on one connection's folder. Every path's links are resolved here, one name at a time (a
 * symbolic link on the server can't lead out of the folder), and the calls use the resolved path, and every message goes through the
 * connection's {@link Scrubber}. Not for concurrent use from many threads at once beyond what the SFTP channel allows.
 */
final class SftpVfsClient implements VfsClient {

  /** Names of temporary files of writes start with this; they are never listed. */
  static final String TEMP_PREFIX = ".vfs-upload-";
  private static final String TOKEN = "sf1:";
  /** How many links one path may go through, as Linux allows. */
  private static final int MAX_LINKS = 40;

  private final SshClient ssh;
  private final ClientSession session;
  private final SftpClient sftp;
  /** The connection's folder on the server: the container and the prefix. */
  private final String root;
  /** The container: it must exist (the prefix's folders are made when written into). */
  private final String container;
  /** The connection's prefix: a path joined to it must stay within {@link VfsPath#MAX_LENGTH}. */
  private final VfsPath prefix;
  private final Scrubber scrubber;
  private final AtomicBoolean closed = new AtomicBoolean();
  private final boolean posixRename;
  private volatile String rootReal;

  SftpVfsClient(SshClient ssh, ClientSession session, SftpClient sftp, String container, VfsPath prefix, Scrubber scrubber) {
    this.ssh = ssh;
    this.session = session;
    this.sftp = sftp;
    String base = container.endsWith("/") && container.length() > 1 ? container.substring(0, container.length() - 1) : container;
    this.container = base;
    this.prefix = prefix == null ? VfsPath.ROOT : prefix;
    this.root = prefix == null || prefix.isRoot() ? base : join(base, prefix.toString());
    this.scrubber = scrubber;
    this.posixRename = sftp.getExtension(OpenSSHPosixRenameExtension.class).isSupported();
  }

  private static String join(String folder, String rest) {
    return folder.equals("/") ? "/" + rest : folder + "/" + rest;
  }

  private void check() {
    if (closed.get()) {
      throw new IllegalStateException("The client is closed.");
    }
  }

  /** The server path of {@code p}, every link in it resolved, checked to stay inside the connection's folder. */
  private String at(VfsPath p) throws VfsException {
    return at(p, true);
  }

  /**
   * The server path of {@code p} with its links resolved (the last name's only when {@code followLast}), checked to stay
   * inside the connection's folder; the calls then use that path, so the server follows no link of its own.
   */
  private String at(VfsPath p, boolean followLast) throws VfsException {
    check();
    prefix.resolve(p); // too long together with the prefix: InvalidPath, before anything is sent
    String inside = rootReal();
    if (p.isRoot()) {
      return inside;
    }
    String real = resolve(inside, p.toString(), followLast);
    if (!within(real, inside)) {
      throw new VfsException.AccessDenied("The path leads outside the connection's folder.");
    }
    return real;
  }

  private static boolean within(String path, String folder) {
    return path.equals(folder) || path.startsWith(folder.endsWith("/") ? folder : folder + "/");
  }

  /**
   * The connection's folder with its links resolved. The container must exist and be a folder; the prefix's folders
   * may not exist yet (they are made when written into).
   */
  String rootReal() throws VfsException {
    String r = rootReal;
    if (r != null) {
      return r;
    }
    String containerReal = resolve("/", container, true);
    SftpClient.Attributes a = statOrNull(containerReal);
    if (a == null) {
      throw new VfsException.NotFound("The connection's folder does not exist.", VfsException.NotFound.Missing.CONTAINER);
    }
    if (!a.isDirectory()) {
      throw new VfsException.NotFound("The connection's folder is not a folder.", VfsException.NotFound.Missing.CONTAINER);
    }
    r = root.equals(container) ? containerReal : resolve(containerReal, prefix.toString(), true);
    if (!within(r, containerReal)) {
      throw new VfsException.AccessDenied("The connection's prefix leads outside its container.");
    }
    rootReal = r;
    return r;
  }

  /**
   * {@code path} (relative to {@code from}, or absolute) as the server would resolve it, worked out here one name at a
   * time with lstat and readlink: some servers' realpath (Apache MINA's) doesn't follow links. From the first name that
   * doesn't exist, the rest is appended as it is.
   */
  private String resolve(String from, String path, boolean followLast) throws VfsException {
    List<String> done = new ArrayList<>(path.startsWith("/") ? List.of() : names(from));
    Deque<String> todo = new ArrayDeque<>(names(path));
    boolean absent = false;
    int links = 0;
    while (!todo.isEmpty()) {
      String name = todo.pollFirst();
      if (name.equals(".")) {
        continue;
      }
      if (name.equals("..")) {
        if (!done.isEmpty()) {
          done.remove(done.size() - 1);
        }
        continue;
      }
      if (absent || (todo.isEmpty() && !followLast)) {
        done.add(name);
        continue;
      }
      String next = "/" + String.join("/", done) + (done.isEmpty() ? "" : "/") + name;
      SftpClient.Attributes a;
      try {
        a = sftp.lstat(next);
      } catch (IOException e) {
        if (!missing(e) && !(e instanceof SftpException && ((SftpException) e).getStatus() == SftpConstants.SSH_FX_NOT_A_DIRECTORY)) {
          throw failure(e);
        }
        absent = true;
        done.add(name);
        continue;
      }
      if (!a.isSymbolicLink()) {
        done.add(name);
        continue;
      }
      if (++links > MAX_LINKS) {
        throw new VfsException.AccessDenied("The path goes through too many links.");
      }
      String target;
      try {
        target = sftp.readLink(next);
      } catch (IOException e) {
        throw failure(e);
      }
      if (target.startsWith("/")) {
        done.clear();
      }
      List<String> t = names(target);
      for (int i = t.size() - 1; i >= 0; i--) {
        todo.addFirst(t.get(i));
      }
    }
    return "/" + String.join("/", done);
  }

  private static List<String> names(String path) {
    List<String> out = new ArrayList<>();
    for (String n : path.split("/")) {
      if (!n.isEmpty()) {
        out.add(n);
      }
    }
    return out;
  }

  private static boolean missing(IOException e) {
    return e instanceof SftpException
        && (((SftpException) e).getStatus() == SftpConstants.SSH_FX_NO_SUCH_FILE
        || ((SftpException) e).getStatus() == SftpConstants.SSH_FX_NO_SUCH_PATH);
  }

  /** One kind per SFTP status; the text never repeats the server's message, which may name its paths. */
  private VfsException failure(IOException e) {
    if (e instanceof SftpException) {
      switch (((SftpException) e).getStatus()) {
        case SftpConstants.SSH_FX_NO_SUCH_FILE:
        case SftpConstants.SSH_FX_NO_SUCH_PATH:
          return new VfsException.NotFound("There is nothing at that path.");
        case SftpConstants.SSH_FX_PERMISSION_DENIED:
          return new VfsException.AccessDenied("The SFTP server refused access.");
        case SftpConstants.SSH_FX_FILE_ALREADY_EXISTS:
          return new VfsException.AlreadyExists("Something is already there.");
        case SftpConstants.SSH_FX_DIR_NOT_EMPTY:
          return new VfsException.NotEmpty("The folder is not empty.");
        case SftpConstants.SSH_FX_NOT_A_DIRECTORY:
          return new VfsException.NotFound("That is not a folder.");
        default:
          return new VfsException.Unavailable("The SFTP server failed (status " + ((SftpException) e).getStatus() + ").");
      }
    }
    return new VfsException.Unavailable("The SFTP session failed: " + scrubber.describe(e));
  }

  private SftpClient.Attributes statOrNull(String remote) throws VfsException {
    try {
      return sftp.stat(remote);
    } catch (IOException e) {
      if (missing(e)) {
        return null;
      }
      throw failure(e);
    }
  }

  private static VfsEntry entry(VfsPath path, SftpClient.Attributes a) throws VfsException {
    if (a.isDirectory()) {
      return VfsEntry.folder(path);
    }
    if (a.isRegularFile()) {
      Instant modified = a.getModifyTime() == null ? null : a.getModifyTime().toInstant();
      return VfsEntry.file(path, a.getSize(), modified);
    }
    throw new VfsException.NotFound("There is nothing at that path.");
  }

  @Override
  public VfsEntry stat(VfsPath path) throws VfsException {
    String remote = at(path);
    SftpClient.Attributes a = statOrNull(remote);
    if (a == null) {
      throw path.isRoot()
          ? new VfsException.NotFound("The connection's folder does not exist.", VfsException.NotFound.Missing.CONTAINER)
          : new VfsException.NotFound("There is nothing at that path.");
    }
    return entry(path, a);
  }

  private static String decode(String token) {
    if (token == null) {
      return null;
    }
    if (!token.startsWith(TOKEN)) {
      throw new IllegalArgumentException("not a page token of this client");
    }
    try {
      return new String(Base64.getUrlDecoder().decode(token.substring(TOKEN.length())), StandardCharsets.UTF_8);
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("not a page token of this client");
    }
  }

  @Override
  public Page list(VfsPath folder, String glob, int limit, String pageToken) throws VfsException {
    NameFilter filter = NameFilter.of(glob);
    String after = decode(pageToken);
    int max = Page.limit(limit);
    String dir = at(folder);
    SftpClient.Attributes da = statOrNull(dir);
    if (da == null || !da.isDirectory()) {
      throw new VfsException.NotFound("There is no such folder.");
    }
    String inside = rootReal();
    TreeMap<String, VfsEntry> sorted = new TreeMap<>();
    try {
      for (SftpClient.DirEntry d : sftp.readDir(dir)) {
        String name = d.getFilename();
        if (name.equals(".") || name.equals("..") || name.startsWith(TEMP_PREFIX) || VfsPath.nameProblem(name) != null) {
          continue;
        }
        SftpClient.Attributes a = d.getAttributes();
        String child = join(dir, name);
        if (a.isSymbolicLink()) {
          // a link is listed only when it leads inside the folder, as what it leads to
          String real = resolve(dir, name, true);
          if (!within(real, inside)) {
            continue;
          }
          a = statOrNull(real);
          if (a == null) {
            continue; // dangling
          }
        }
        VfsPath childPath = folder.child(name);
        if (a.isDirectory()) {
          sorted.put(name, VfsEntry.folder(childPath));
        } else if (a.isRegularFile() && filter.test(name)) {
          sorted.put(name, entry(childPath, a));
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
    String token = more ? TOKEN + Base64.getUrlEncoder().withoutPadding().encodeToString(last.getBytes(StandardCharsets.UTF_8)) : null;
    return new Page(out, token);
  }

  @Override
  public InputStream read(VfsPath file) throws VfsException {
    if (file.isRoot()) {
      throw new VfsException.InvalidPath("The root is not a file.");
    }
    String remote = at(file);
    SftpClient.Attributes a = statOrNull(remote);
    if (a == null || !a.isRegularFile()) {
      throw new VfsException.NotFound("There is no such file.");
    }
    try {
      return new Scrubbing(sftp.read(remote));
    } catch (IOException e) {
      throw failure(e);
    }
  }

  /** Makes every failure of a read an IOException whose message holds no secret. */
  private final class Scrubbing extends FilterInputStream {
    Scrubbing(InputStream in) {
      super(in);
    }

    @Override
    public int read() throws IOException {
      try {
        return super.read();
      } catch (IOException | RuntimeException e) {
        throw new IOException(scrubber.describe(e));
      }
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      try {
        return super.read(b, off, len);
      } catch (IOException | RuntimeException e) {
        throw new IOException(scrubber.describe(e));
      }
    }

    @Override
    public void close() throws IOException {
      try {
        super.close();
      } catch (IOException | RuntimeException e) {
        throw new IOException(scrubber.describe(e));
      }
    }
  }

  /** Raised when the caller's stream fails, to tell it from a failure of the server. */
  private static final class SourceFailure extends IOException {
    private static final long serialVersionUID = 1L;
  }

  @Override
  public VfsEntry write(VfsPath file, InputStream in, long length, String contentType, boolean overwrite) throws VfsException {
    if (file.isRoot()) {
      throw new VfsException.InvalidPath("The root is not a file.");
    }
    String target = at(file);
    SftpClient.Attributes existing = statOrNull(target);
    if (existing != null && existing.isDirectory()) {
      throw new VfsException.AlreadyExists("A folder is there.");
    }
    if (!overwrite && existing != null) {
      throw new VfsException.AlreadyExists("A file is already there.");
    }
    String parent = target.substring(0, target.lastIndexOf('/'));
    mkdirs(parent);
    String tmp = join(parent, TEMP_PREFIX + UUID.randomUUID() + ".tmp");
    boolean published = false;
    try {
      long got = copy(in, tmp);
      if (length > 0 && got < length) {
        throw new VfsException.Unavailable("The stream ended after " + got + " bytes but " + length + " were announced.");
      }
      if (length >= 0 && got > length) {
        throw new VfsException.Unavailable("The stream holds more than the " + length + " bytes that were announced.");
      }
      if (overwrite) {
        replace(tmp, target);
      } else {
        try {
          sftp.rename(tmp, target); // refused by the server when the name is taken: of two creators one wins
        } catch (IOException e) {
          if (statOrNull(target) != null) {
            throw new VfsException.AlreadyExists("A file or folder is already there.");
          }
          throw e;
        }
      }
      published = true;
    } catch (SourceFailure e) {
      throw new VfsException.Unavailable("Could not read the content to write.");
    } catch (IOException e) {
      throw failure(e);
    } finally {
      if (!published) {
        try {
          sftp.remove(tmp);
        } catch (IOException ignored) {
          // the temporary file stays hidden; nothing more can be done
        }
      }
    }
    return stat(file);
  }

  private long copy(InputStream in, String tmp) throws IOException {
    long got = 0;
    try (OutputStream out = sftp.write(tmp, SftpClient.OpenMode.Write, SftpClient.OpenMode.Create, SftpClient.OpenMode.Exclusive)) {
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
        got += n;
      }
    }
    return got;
  }

  /** Replaces {@code target} with {@code tmp}: in one step with OpenSSH's posix-rename; otherwise remove, then rename. */
  private void replace(String tmp, String target) throws IOException {
    if (posixRename) {
      sftp.getExtension(OpenSSHPosixRenameExtension.class).posixRename(tmp, target);
      return;
    }
    try {
      sftp.remove(target);
    } catch (IOException e) {
      if (!missing(e)) {
        throw e;
      }
    }
    sftp.rename(tmp, target);
  }

  private void mkdirs(String folder) throws VfsException {
    String inside = rootReal();
    if (folder.length() <= inside.length()) {
      if (statOrNull(inside) == null) {
        mkdirsOutsideCheck(inside);
      }
      return;
    }
    SftpClient.Attributes a = statOrNull(folder);
    if (a != null) {
      if (!a.isDirectory()) {
        throw new VfsException.AlreadyExists("A file is in the way.");
      }
      return;
    }
    mkdirs(folder.substring(0, folder.lastIndexOf('/')));
    try {
      sftp.mkdir(folder);
    } catch (IOException e) {
      SftpClient.Attributes now = statOrNull(folder);
      if (now == null || !now.isDirectory()) {
        throw failure(e);
      }
    }
  }

  /** The prefix's own folders, inside the container (resolved and checked by {@link #rootReal()}). */
  private void mkdirsOutsideCheck(String folder) throws VfsException {
    SftpClient.Attributes a = statOrNull(folder);
    if (a != null) {
      return;
    }
    int slash = folder.lastIndexOf('/');
    if (slash > 0) {
      mkdirsOutsideCheck(folder.substring(0, slash));
    }
    try {
      sftp.mkdir(folder);
    } catch (IOException e) {
      if (statOrNull(folder) == null) {
        throw failure(e);
      }
    }
  }

  @Override
  public void mkdir(VfsPath folder) throws VfsException {
    String dir = at(folder);
    SftpClient.Attributes a = statOrNull(dir);
    if (a != null) {
      if (!a.isDirectory()) {
        throw new VfsException.AlreadyExists("A file is in the way.");
      }
      return;
    }
    mkdirs(dir);
  }

  @Override
  public void delete(VfsPath path) throws VfsException {
    if (path.isRoot()) {
      throw new VfsException.InvalidPath("The root cannot be deleted.");
    }
    String remote = at(path, false); // a link is removed itself, not what it leads to
    try {
      SftpClient.Attributes a = sftp.lstat(remote);
      if (a.isDirectory()) {
        for (SftpClient.DirEntry d : sftp.readDir(remote)) {
          if (!d.getFilename().equals(".") && !d.getFilename().equals("..")) {
            throw new VfsException.NotEmpty("The folder is not empty.");
          }
        }
        sftp.rmdir(remote);
      } else {
        sftp.remove(remote);
      }
    } catch (IOException e) {
      throw failure(e);
    }
  }

  @Override
  public void probe() throws VfsException {
    check();
    String r = rootReal();
    try {
      SftpClient.Attributes a = sftp.stat(r);
      if (!a.isDirectory()) {
        throw new VfsException.NotFound("The connection's folder does not exist.", VfsException.NotFound.Missing.CONTAINER);
      }
      sftp.readDir(r).iterator().hasNext();
    } catch (IOException e) {
      if (missing(e)) {
        throw new VfsException.NotFound("The connection's folder does not exist.", VfsException.NotFound.Missing.CONTAINER);
      }
      throw failure(e);
    }
  }

  @Override
  public void close() {
    if (closed.compareAndSet(false, true)) {
      try {
        sftp.close();
      } catch (IOException ignored) {
        // closing anyway
      }
      try {
        session.close(true);
      } finally {
        ssh.stop();
      }
    }
  }
}
