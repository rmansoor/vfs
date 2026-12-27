package io.github.rmansoor.vfs.smb;

import com.hierynomus.msdtyp.AccessMask;
import com.hierynomus.mserref.NtStatus;
import com.hierynomus.msfscc.FileAttributes;
import com.hierynomus.msfscc.fileinformation.FileAllInformation;
import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation;
import com.hierynomus.mssmb2.SMB2CreateDisposition;
import com.hierynomus.mssmb2.SMB2CreateOptions;
import com.hierynomus.mssmb2.SMB2ShareAccess;
import com.hierynomus.mssmb2.SMBApiException;
import com.hierynomus.smbj.SMBClient;
import com.hierynomus.smbj.common.SMBRuntimeException;
import com.hierynomus.smbj.connection.Connection;
import com.hierynomus.smbj.session.Session;
import com.hierynomus.smbj.share.Directory;
import com.hierynomus.smbj.share.DiskEntry;
import com.hierynomus.smbj.share.DiskShare;
import com.hierynomus.smbj.share.File;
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
import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One SMB session on one connection's share and prefix. Paths are share-relative, joined with {@code \}. After every
 * open, the server's own name of what was opened must lie inside the prefix: smbj follows a Windows symbolic link
 * itself (within the share), and this check stops a link from leading out of the prefix. Samba follows a Unix link on
 * the server and hides it from every client, so there the share's {@code follow symlinks = no} does the job (README).
 * Every message goes through the connection's {@link Scrubber}.
 */
final class SmbVfsClient implements VfsClient {

  /** Names of temporary files of writes start with this; they are never listed. */
  static final String TEMP_PREFIX = ".vfs-upload-";
  private static final String TOKEN = "sm1:";
  private static final Set<SMB2ShareAccess> SHARE_ALL = SMB2ShareAccess.ALL;

  private final SMBClient client;
  private final Connection connection;
  private final Session session;
  private final DiskShare share;
  /** The prefix: a path joined to it must stay within {@link VfsPath#MAX_LENGTH}. */
  private final VfsPath prefix;
  /** The prefix as the share names it: empty for the share's top, else {@code a\b}. */
  private final String root;
  private final Scrubber scrubber;
  private final AtomicBoolean closed = new AtomicBoolean();

  SmbVfsClient(SMBClient client, Connection connection, Session session, DiskShare share, VfsPath prefix, Scrubber scrubber) {
    this.client = client;
    this.connection = connection;
    this.session = session;
    this.share = share;
    this.prefix = prefix == null ? VfsPath.ROOT : prefix;
    this.root = this.prefix.isRoot() ? "" : this.prefix.toString().replace('/', '\\');
    this.scrubber = scrubber;
  }

  private void check() {
    if (closed.get()) {
      throw new IllegalStateException("The client is closed.");
    }
  }

  /** The share-relative name of {@code p}. */
  private String at(VfsPath p) throws VfsException {
    check();
    VfsPath full = prefix.resolve(p);                 // too long together with the prefix: InvalidPath, nothing sent
    return full.isRoot() ? "" : full.toString().replace('/', '\\');
  }

  private static String join(String folder, String name) {
    return folder.isEmpty() ? name : folder + "\\" + name;
  }

  private static String parentOf(String path) {
    int i = path.lastIndexOf('\\');
    return i < 0 ? "" : path.substring(0, i);
  }

  /** Whether {@code serverName} (as the server reports an opened entry's name) lies inside the prefix. */
  boolean inside(String serverName) {
    String n = serverName == null ? "" : serverName.replace('/', '\\');
    while (n.startsWith("\\")) {
      n = n.substring(1);
    }
    if (root.isEmpty()) {
      return true;
    }
    String a = n.toLowerCase(Locale.ROOT);                // SMB names compare without case
    String r = root.toLowerCase(Locale.ROOT);
    return a.equals(r) || a.startsWith(r + "\\");
  }

  /** Refuses an opened entry that the server places outside the prefix (a link followed by smbj). */
  private FileAllInformation confined(DiskEntry e) throws VfsException {
    FileAllInformation info = e.getFileInformation();
    if (!inside(info.getNameInformation())) {
      throw new VfsException.AccessDenied("The path leads outside the connection's folder.");
    }
    return info;
  }

  private static boolean missing(SMBApiException e) {
    NtStatus s = e.getStatus();
    return s == NtStatus.STATUS_OBJECT_NAME_NOT_FOUND || s == NtStatus.STATUS_OBJECT_PATH_NOT_FOUND
        || s == NtStatus.STATUS_NO_SUCH_FILE || s == NtStatus.STATUS_DELETE_PENDING;
  }

  /** One kind per status; the text never repeats the server's message. */
  private VfsException failure(RuntimeException e) {
    if (e instanceof SMBApiException) {
      SMBApiException a = (SMBApiException) e;
      NtStatus s = a.getStatus();
      if (missing(a)) {
        return new VfsException.NotFound("There is nothing at that path.");
      }
      if (s == NtStatus.STATUS_ACCESS_DENIED) {
        return new VfsException.AccessDenied("The SMB server refused access.");
      }
      if (s == NtStatus.STATUS_OBJECT_NAME_COLLISION) {
        return new VfsException.AlreadyExists("Something is already there.");
      }
      if (s == NtStatus.STATUS_DIRECTORY_NOT_EMPTY) {
        return new VfsException.NotEmpty("The folder is not empty.");
      }
      if (s == NtStatus.STATUS_NOT_A_DIRECTORY) {
        return new VfsException.NotFound("That is not a folder.");
      }
      if (s == NtStatus.STATUS_OBJECT_NAME_INVALID) {
        return new VfsException.InvalidPath("The SMB server refused the name.");
      }
      if (s == NtStatus.STATUS_SHARING_VIOLATION) {
        return new VfsException.Unavailable("The file is in use on the server.");
      }
      return new VfsException.Unavailable("The SMB server failed (status " + s + ").");
    }
    return new VfsException.Unavailable("The SMB session failed: " + scrubber.describe(e));
  }

  /** Opens {@code path} to read its attributes (following links, as smbj does), or null when there is nothing. */
  private FileAllInformation infoOrNull(String path) throws VfsException {
    try (DiskEntry e = share.open(path, EnumSet.of(AccessMask.FILE_READ_ATTRIBUTES), null, SHARE_ALL,
        SMB2CreateDisposition.FILE_OPEN, null)) {
      return confined(e);
    } catch (SMBApiException e) {
      if (missing(e) || e.getStatus() == NtStatus.STATUS_NOT_A_DIRECTORY) {
        return null;
      }
      throw failure(e);
    } catch (SMBRuntimeException e) {
      throw failure(e);
    }
  }

  private static boolean isFolder(FileAllInformation i) {
    return i.getStandardInformation().isDirectory();
  }

  private static VfsEntry entry(VfsPath path, FileAllInformation i) {
    if (isFolder(i)) {
      return VfsEntry.folder(path);
    }
    Instant modified = i.getBasicInformation().getLastWriteTime() == null ? null
        : Instant.ofEpochMilli(i.getBasicInformation().getLastWriteTime().toEpochMillis());
    return VfsEntry.file(path, i.getStandardInformation().getEndOfFile(), modified);
  }

  /** The prefix exists and is a folder, or doesn't exist yet (it is made when written into); nothing else. */
  void probeRoot() throws VfsException {
    if (root.isEmpty()) {
      return;
    }
    FileAllInformation i = infoOrNull(root);
    if (i != null && !isFolder(i)) {
      throw new VfsException.NotFound("The connection's folder is a file.", VfsException.NotFound.Missing.CONTAINER);
    }
  }

  @Override
  public VfsEntry stat(VfsPath path) throws VfsException {
    String p = at(path);
    FileAllInformation i = p.isEmpty() ? shareTop() : infoOrNull(p);
    if (i == null) {
      throw path.isRoot()
          ? new VfsException.NotFound("The connection's folder does not exist.", VfsException.NotFound.Missing.CONTAINER)
          : new VfsException.NotFound("There is nothing at that path.");
    }
    return entry(path, i);
  }

  private FileAllInformation shareTop() throws VfsException {
    try (Directory d = share.openDirectory("", EnumSet.of(AccessMask.FILE_READ_ATTRIBUTES), null, SHARE_ALL,
        SMB2CreateDisposition.FILE_OPEN, null)) {
      return d.getFileInformation();
    } catch (SMBRuntimeException e) {
      throw failure(e);
    }
  }

  private static String decode(String token) {
    if (token == null) {
      return null;
    }
    if (!token.startsWith(TOKEN) || token.length() == TOKEN.length()) {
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
    TreeMap<String, VfsEntry> sorted = new TreeMap<>();
    try (Directory d = share.openDirectory(dir, EnumSet.of(AccessMask.FILE_LIST_DIRECTORY, AccessMask.FILE_READ_ATTRIBUTES),
        null, SHARE_ALL, SMB2CreateDisposition.FILE_OPEN, null)) {
      confined(d);
      for (FileIdBothDirectoryInformation f : d.list()) {
        String name = f.getFileName();
        if (name.equals(".") || name.equals("..") || name.startsWith(TEMP_PREFIX) || VfsPath.nameProblem(name) != null) {
          continue;
        }
        VfsPath childPath = folder.child(name);
        long attrs = f.getFileAttributes();
        if ((attrs & FileAttributes.FILE_ATTRIBUTE_REPARSE_POINT.getValue()) != 0) {
          // a link: listed only when it leads inside the folder, as what it leads to
          FileAllInformation i;
          try {
            i = infoOrNull(join(dir, name));
          } catch (VfsException.AccessDenied e) {
            continue;
          }
          if (i == null) {
            continue;                                     // dangling
          }
          if (isFolder(i)) {
            sorted.put(name, VfsEntry.folder(childPath));
          } else if (filter.test(name)) {
            sorted.put(name, entry(childPath, i));
          }
          continue;
        }
        if ((attrs & FileAttributes.FILE_ATTRIBUTE_DIRECTORY.getValue()) != 0) {
          sorted.put(name, VfsEntry.folder(childPath));
        } else if (filter.test(name)) {
          Instant modified = f.getLastWriteTime() == null ? null : Instant.ofEpochMilli(f.getLastWriteTime().toEpochMillis());
          sorted.put(name, VfsEntry.file(childPath, f.getEndOfFile(), modified));
        }
      }
    } catch (SMBApiException e) {
      if (missing(e) || e.getStatus() == NtStatus.STATUS_NOT_A_DIRECTORY) {
        throw folder.isRoot()
            ? new VfsException.NotFound("The connection's folder does not exist.", VfsException.NotFound.Missing.CONTAINER)
            : new VfsException.NotFound("There is no such folder.");
      }
      throw failure(e);
    } catch (SMBRuntimeException e) {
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
    String p = at(file);
    File f;
    try {
      f = share.openFile(p, EnumSet.of(AccessMask.GENERIC_READ), null, EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ),
          SMB2CreateDisposition.FILE_OPEN, EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE));
    } catch (SMBApiException e) {
      if (missing(e) || e.getStatus() == NtStatus.STATUS_FILE_IS_A_DIRECTORY || e.getStatus() == NtStatus.STATUS_NOT_A_DIRECTORY) {
        throw new VfsException.NotFound("There is no such file.");
      }
      throw failure(e);
    } catch (SMBRuntimeException e) {
      throw failure(e);
    }
    try {
      confined(f);
      return new Scrubbing(f.getInputStream(), f);
    } catch (VfsException e) {
      SmbProvider.closeQuietly(f);
      throw e;
    } catch (SMBRuntimeException e) {
      SmbProvider.closeQuietly(f);
      throw failure(e);
    }
  }

  /** Makes every failure of a read an IOException whose message holds no secret; closing closes the file. */
  private final class Scrubbing extends FilterInputStream {
    private final File file;

    Scrubbing(InputStream in, File file) {
      super(in);
      this.file = file;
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
      } finally {
        SmbProvider.closeQuietly(file);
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
    FileAllInformation existing = infoOrNull(target);
    if (existing != null && isFolder(existing)) {
      throw new VfsException.AlreadyExists("A folder is there.");
    }
    if (!overwrite && existing != null) {
      throw new VfsException.AlreadyExists("A file is already there.");
    }
    String parent = parentOf(target);
    mkdirs(parent);
    String tmp = join(parent, TEMP_PREFIX + UUID.randomUUID() + ".tmp");
    File f;
    try {
      f = share.openFile(tmp, EnumSet.of(AccessMask.GENERIC_WRITE, AccessMask.DELETE, AccessMask.FILE_READ_ATTRIBUTES), null, EnumSet.noneOf(SMB2ShareAccess.class),
          SMB2CreateDisposition.FILE_CREATE, EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE));
    } catch (SMBRuntimeException e) {
      throw failure(e);
    }
    boolean published = false;
    try {
      confined(f);
      long got = copy(in, f);
      if (length > 0 && got < length) {
        throw new VfsException.Unavailable("The stream ended after " + got + " bytes but " + length + " were announced.");
      }
      if (length >= 0 && got > length) {
        throw new VfsException.Unavailable("The stream holds more than the " + length + " bytes that were announced.");
      }
      try {
        // one step on the server: replacing when overwriting; otherwise refused when the name is taken (of two
        // creators exactly one wins)
        f.rename(target, overwrite);
      } catch (SMBApiException e) {
        if (e.getStatus() == NtStatus.STATUS_OBJECT_NAME_COLLISION) {
          throw new VfsException.AlreadyExists("A file or folder is already there.");
        }
        throw e;
      }
      published = true;
    } catch (SourceFailure e) {
      throw new VfsException.Unavailable("Could not read the content to write.");
    } catch (IOException e) {
      throw new VfsException.Unavailable("The SMB session failed: " + scrubber.describe(e));
    } catch (SMBRuntimeException e) {
      throw failure(e);
    } finally {
      if (!published) {
        try {
          f.deleteOnClose();
        } catch (RuntimeException ignored) {
          // the temporary file stays hidden; nothing more can be done
        }
      }
      SmbProvider.closeQuietly(f);
    }
    return stat(file);
  }

  private static long copy(InputStream in, File f) throws IOException {
    long got = 0;
    try (OutputStream out = f.getOutputStream()) {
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

  /**
   * Makes {@code folder} and the folders above it, up to the share's top. Each existing parent is opened and confined
   * first, so a folder is never made through a link that leads out of the prefix.
   */
  private void mkdirs(String folder) throws VfsException {
    if (folder.isEmpty()) {
      return;
    }
    FileAllInformation i = infoOrNull(folder);
    if (i != null) {
      if (!isFolder(i)) {
        throw new VfsException.AlreadyExists("A file is in the way.");
      }
      return;
    }
    mkdirs(parentOf(folder));
    try {
      share.mkdir(folder);
    } catch (SMBApiException e) {
      if (e.getStatus() != NtStatus.STATUS_OBJECT_NAME_COLLISION) {
        throw failure(e);
      }
      FileAllInformation now = infoOrNull(folder);
      if (now == null || !isFolder(now)) {
        throw new VfsException.AlreadyExists("A file is in the way.");
      }
    } catch (SMBRuntimeException e) {
      throw failure(e);
    }
  }

  @Override
  public void mkdir(VfsPath folder) throws VfsException {
    String dir = at(folder);
    if (dir.isEmpty()) {
      return;
    }
    FileAllInformation i = infoOrNull(dir);
    if (i != null) {
      if (!isFolder(i)) {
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
    String p = at(path);
    // FILE_OPEN_REPARSE_POINT: a link is deleted itself, never what it leads to (smbj's own rm would follow it)
    try (DiskEntry e = share.open(p, EnumSet.of(AccessMask.DELETE, AccessMask.FILE_READ_ATTRIBUTES, AccessMask.FILE_LIST_DIRECTORY),
        null, SHARE_ALL, SMB2CreateDisposition.FILE_OPEN, EnumSet.of(SMB2CreateOptions.FILE_OPEN_REPARSE_POINT))) {
      FileAllInformation info = confined(e);
      if (isFolder(info) && e instanceof Directory) {
        for (FileIdBothDirectoryInformation f : ((Directory) e).list()) {
          if (!f.getFileName().equals(".") && !f.getFileName().equals("..")) {
            throw new VfsException.NotEmpty("The folder is not empty.");
          }
        }
      }
      e.deleteOnClose();
    } catch (SMBApiException e) {
      throw failure(e);
    } catch (SMBRuntimeException e) {
      throw failure(e);
    }
  }

  @Override
  public void probe() throws VfsException {
    check();
    if (!root.isEmpty()) {
      FileAllInformation i = infoOrNull(root);
      if (i == null || !isFolder(i)) {
        throw new VfsException.NotFound("The connection's folder does not exist.", VfsException.NotFound.Missing.CONTAINER);
      }
    }
    list(VfsPath.ROOT, null, 1, null);
  }

  @Override
  public void close() {
    if (closed.compareAndSet(false, true)) {
      SmbProvider.closeQuietly(share);
      SmbProvider.closeQuietly(session);
      SmbProvider.closeQuietly(connection);
      client.close();
    }
  }
}
