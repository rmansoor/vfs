package io.github.rmansoor.vfs.graph;

import io.github.rmansoor.vfs.NameFilter;
import io.github.rmansoor.vfs.Page;
import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsEntry;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsPath;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One connection to one drive (a SharePoint document library or a OneDrive) through Microsoft Graph. Paths are joined to
 * the connection's prefix and sent with Graph's path addressing ({@code root:/a/b:}), each name percent-encoded; lists,
 * reads and deletes then use the item's id. Every message goes through the connection's scrubber, which also knows the
 * access token and every pre-authenticated URL.
 */
final class GraphVfsClient implements VfsClient {

  /** Upload session chunks are multiples of this (320 KiB), as Graph requires. */
  static final int CHUNK_MULTIPLE = 320 * 1024;
  /** The largest simple upload (one PUT); anything larger goes through an upload session. */
  static final int SIMPLE_MAX = 4 * 1024 * 1024;
  private static final String TOKEN = "gr1:";
  private static final String SELECT = "id,name,size,folder,file,lastModifiedDateTime,eTag";
  /** Consecutive empty pages with a next link after which a listing gives up. */
  private static final int MAX_EMPTY_PAGES = 20;
  private static final int MAX_PAGES = 10_000;

  /** Maps an answer that is not a success; may contact Graph to tell a missing drive from a missing path. */
  @FunctionalInterface
  interface Failures {
    VfsException of(GraphHttp.Reply r) throws VfsException;
  }

  /** What Graph says of a driveItem. */
  private record Item(String id, String name, boolean folder, boolean file, long size, Instant modified, String etag,
                      long childCount) {
  }

  private final GraphHttp http;
  private final String drive;
  private final VfsPath prefix;
  private final long maxObjectSize;
  private final AtomicBoolean closed = new AtomicBoolean();
  private final AtomicBoolean driveSeen = new AtomicBoolean();

  GraphVfsClient(GraphHttp http, String drive, VfsPath prefix, long maxObjectSize) {
    this.http = http;
    this.drive = drive;
    this.prefix = prefix == null ? VfsPath.ROOT : prefix;
    this.maxObjectSize = maxObjectSize;
  }

  private void check() {
    if (closed.get()) {
      throw new IllegalStateException("The client is closed.");
    }
  }

  /** The drive-relative path of {@code p}; too long together with the prefix is InvalidPath, and nothing is sent. */
  private VfsPath full(VfsPath p) throws VfsException {
    check();
    return prefix.resolve(p);
  }

  private String driveBase() {
    return "/drives/" + GraphHttp.encodeSegment(drive);
  }

  /** Graph's address of a drive-relative path: {@code /drives/d/root} or {@code /drives/d/root:/a/b:}. */
  private String itemPath(VfsPath full) {
    if (full.isRoot()) {
      return driveBase() + "/root";
    }
    StringBuilder b = new StringBuilder(driveBase()).append("/root:");
    for (String s : full.segments()) {
      b.append('/').append(GraphHttp.encodeSegment(s));
    }
    return b.append(':').toString();
  }

  private String byId(String id) {
    return driveBase() + "/items/" + GraphHttp.encodeSegment(id);
  }

  // ------------------------------------------------------------------------------------------------ errors

  /** Graph's code and message, scrubbed and short. */
  private String detail(GraphHttp.Reply r) {
    String code = r.errorCode();
    String message = r.errorMessage().replaceAll("\\s+", " ");
    if (message.length() > 200) {
      message = message.substring(0, 200) + "...";
    }
    String s = "status " + r.status() + (code.isEmpty() ? "" : ", " + code) + (message.isEmpty() ? "" : ": " + message);
    return " (" + http.scrubber().scrub(s) + ")";
  }

  /**
   * One kind per status. {@code creating}: a 409 or 412 means the name is taken.
   */
  private VfsException failure(GraphHttp.Reply r, boolean creating) throws VfsException {
    int s = r.status();
    if (s == 401 || s == 403) {
      return new VfsException.AccessDenied("Microsoft Graph refused access" + detail(r) + ".");
    }
    if (s == 404) {
      checkDrive();
      return new VfsException.NotFound("There is nothing at that path.");
    }
    if ((s == 409 || s == 412) && creating) {
      return new VfsException.AlreadyExists("A file or folder is already there.");
    }
    if (s == 400) {
      return new VfsException.InvalidPath("Microsoft Graph refused the request or the name" + detail(r) + ".");
    }
    if (s == 413) {
      return new VfsException.Unsupported("The file is too large for Microsoft Graph" + detail(r) + ".");
    }
    if (s == 423) {
      return new VfsException.Unavailable("The file is locked (checked out or open elsewhere)" + detail(r) + ".");
    }
    if (s == 507) {
      return new VfsException.Unavailable("The drive is out of space" + detail(r) + ".");
    }
    return new VfsException.Unavailable("Microsoft Graph failed" + detail(r) + ".");
  }

  /** The drive exists (once per client): else the container is missing. */
  void checkDrive() throws VfsException {
    if (driveSeen.get()) {
      return;
    }
    GraphHttp.Reply r = http.graphCall("GET", http.graph(driveBase() + "?$select=id"), null, null, Map.of());
    if (r.ok()) {
      driveSeen.set(true);
      return;
    }
    if (r.status() == 404 || r.status() == 400) {
      throw new VfsException.NotFound("The drive does not exist, or the app can't see it.", VfsException.NotFound.Missing.CONTAINER);
    }
    if (r.status() == 401 || r.status() == 403) {
      throw new VfsException.AccessDenied("Microsoft Graph refused access to the drive" + detail(r) + ".");
    }
    throw new VfsException.Unavailable("Microsoft Graph failed" + detail(r) + ".");
  }

  // ------------------------------------------------------------------------------------------------- items

  private static Item item(Map<String, Object> j) {
    String id = j.get("id") instanceof String s ? s : "";
    String name = j.get("name") instanceof String s ? s : "";
    boolean folder = j.get("folder") instanceof Map;
    boolean file = j.get("file") instanceof Map;
    long size = j.get("size") instanceof Number n ? n.longValue() : 0;
    Instant modified = null;
    if (j.get("lastModifiedDateTime") instanceof String t) {
      try {
        modified = Instant.parse(t);
      } catch (DateTimeParseException ignored) {
        // left unknown
      }
    }
    long children = -1;
    if (folder && ((Map<?, ?>) j.get("folder")).get("childCount") instanceof Number n) {
      children = n.longValue();
    }
    String etag = j.get("eTag") instanceof String e ? e : null;
    return new Item(id, name, folder, file, size, modified, etag, children);
  }

  /** What Graph has at a drive-relative path; null when nothing (or only a notebook or other package) is there. */
  private Item statItem(VfsPath full) throws VfsException {
    GraphHttp.Reply r = http.graphCall("GET", http.graph(itemPath(full) + "?$select=" + SELECT), null, null, Map.of());
    if (r.ok()) {
      Item it = item(r.json());
      return it.folder() || it.file() ? it : null;
    }
    if (r.status() == 404) {
      checkDrive();
      return null;
    }
    throw failure(r, false);
  }

  private static VfsEntry entry(VfsPath path, Item it) {
    return it.folder() ? VfsEntry.folder(path) : VfsEntry.file(path, Math.max(0, it.size()), it.modified());
  }

  private static VfsException rootMissing() {
    return new VfsException.NotFound("The connection's folder does not exist.", VfsException.NotFound.Missing.CONTAINER);
  }

  @Override
  public VfsEntry stat(VfsPath path) throws VfsException {
    VfsPath full = full(path);
    Item it = statItem(full);
    if (it == null) {
      throw path.isRoot() ? rootMissing() : new VfsException.NotFound("There is nothing at that path.");
    }
    if (path.isRoot() && !it.folder()) {
      throw rootMissing();
    }
    return entry(path, it);
  }

  // ----------------------------------------------------------------------------------------------- listing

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
    check();
    NameFilter filter = NameFilter.of(glob);
    String after = decode(pageToken);
    int max = Page.limit(limit);
    VfsPath full = full(folder);
    Item dir = statItem(full);
    if (dir == null || !dir.folder()) {
      throw folder.isRoot() ? rootMissing() : new VfsException.NotFound("There is no such folder.");
    }
    TreeMap<String, VfsEntry> sorted = new TreeMap<>();
    URI next = http.graph(byId(dir.id()) + "/children?$select=" + SELECT + "&$top=" + http.tuning().listPageSize());
    int empty = 0;
    for (int pages = 0; next != null; pages++) {
      if (pages == MAX_PAGES) {
        throw new VfsException.Unavailable("The folder has too many entries to list.");
      }
      GraphHttp.Reply r = http.graphCall("GET", next, null, null, Map.of());
      if (!r.ok()) {
        if (r.status() == 404) {
          throw new VfsException.NotFound("The folder is gone.");
        }
        throw failure(r, false);
      }
      Map<String, Object> j = r.json();
      List<?> value = j.get("value") instanceof List<?> l ? l : List.of();
      for (Object o : value) {
        if (!(o instanceof Map<?, ?>)) {
          continue;
        }
        @SuppressWarnings("unchecked")
        Item it = item((Map<String, Object>) o);
        String name = it.name();
        if (VfsPath.nameProblem(name) != null || !(it.folder() || it.file())) {
          continue;                                         // a name VfsPath refuses, or a notebook
        }
        VfsPath child = folder.child(name);
        if (it.folder()) {
          sorted.put(name, VfsEntry.folder(child));
        } else if (filter.test(name)) {
          sorted.put(name, entry(child, it));
        }
      }
      empty = value.isEmpty() ? empty + 1 : 0;
      next = j.get("@odata.nextLink") instanceof String link ? http.nextLink(link) : null;
      if (next != null && empty >= MAX_EMPTY_PAGES) {
        throw new VfsException.Unavailable("Microsoft Graph kept giving empty pages; the listing was stopped.");
      }
    }
    List<VfsEntry> out = new ArrayList<>();
    boolean more = false;
    String last = null;
    for (var e : sorted.tailMap(after == null ? "" : after, after == null).entrySet()) {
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

  // ------------------------------------------------------------------------------------------------- read

  @Override
  public InputStream read(VfsPath file) throws VfsException {
    check();
    if (file.isRoot()) {
      throw new VfsException.InvalidPath("The root is not a file.");
    }
    Item it = statItem(full(file));
    if (it == null || it.folder()) {
      throw new VfsException.NotFound("There is no such file.");
    }
    InputStream in = http.download(http.graph(byId(it.id()) + "/content"), r -> r.status() == 404
        ? new VfsException.NotFound("There is no such file.") : failure(r, false));
    return new Scrubbing(in);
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
        throw new IOException(http.scrubber().describe(e));
      }
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      try {
        return super.read(b, off, len);
      } catch (IOException | RuntimeException e) {
        throw new IOException(http.scrubber().describe(e));
      }
    }

    @Override
    public void close() throws IOException {
      try {
        super.close();
      } catch (IOException | RuntimeException e) {
        throw new IOException(http.scrubber().describe(e));
      }
    }
  }

  // ------------------------------------------------------------------------------------------------ write

  /** Raised when the caller's stream fails, to tell it from a failure of Graph. */
  private static final class SourceFailure extends Exception {
    private static final long serialVersionUID = 1L;
  }

  /** Reads up to {@code n} bytes; fewer only at the end of the stream. */
  private static int readFully(InputStream in, byte[] buf, int n) throws SourceFailure {
    try {
      return in.readNBytes(buf, 0, n);
    } catch (IOException | RuntimeException e) {
      throw new SourceFailure();
    }
  }

  private static boolean atEnd(InputStream in) throws SourceFailure {
    try {
      return in.read() < 0;
    } catch (IOException | RuntimeException e) {
      throw new SourceFailure();
    }
  }

  private static String conflict(boolean overwrite) {
    return overwrite ? "replace" : "fail";
  }

  @Override
  public VfsEntry write(VfsPath file, InputStream in, long length, String contentType, boolean overwrite) throws VfsException {
    check();
    if (file.isRoot()) {
      throw new VfsException.InvalidPath("The root is not a file.");
    }
    VfsPath full = full(file);
    if (length > maxObjectSize) {
      throw new VfsException.Unsupported("The file is larger than Microsoft Graph takes (" + maxObjectSize + " bytes).");
    }
    Item existing = statItem(full);
    if (existing != null && existing.folder()) {
      throw new VfsException.AlreadyExists("A folder is there.");
    }
    if (existing != null && !overwrite) {
      throw new VfsException.AlreadyExists("A file is already there.");
    }
    if (existing == null) {
      ensureFolders(full.parent().orElse(VfsPath.ROOT));
    }
    String type = contentType == null || contentType.isBlank() ? "application/octet-stream" : contentType;
    try {
      if (length >= 0 && length <= SIMPLE_MAX) {
        byte[] data = new byte[(int) length];
        int got = readFully(in, data, data.length);
        if (got < length) {
          throw new VfsException.Unavailable("The stream ended after " + got + " bytes but " + length + " were announced.");
        }
        if (!atEnd(in)) {
          throw new VfsException.Unavailable("The stream holds more than the " + length + " bytes that were announced.");
        }
        return simplePut(file, full, data, type, overwrite);
      }
      if (length >= 0) {
        return session(file, full, in, length, overwrite);
      }
      byte[] head = new byte[SIMPLE_MAX + 1];
      int got = readFully(in, head, head.length);
      if (got <= SIMPLE_MAX) {
        return simplePut(file, full, Arrays.copyOf(head, got), type, overwrite);
      }
      return spooled(file, full, head, in, overwrite);
    } catch (SourceFailure e) {
      throw new VfsException.Unavailable("Could not read the content to write.");
    }
  }

  private VfsEntry simplePut(VfsPath file, VfsPath full, byte[] data, String type, boolean overwrite) throws VfsException {
    GraphHttp.Reply r = http.graphCall("PUT", http.graph(itemPath(full) + "/content?@microsoft.graph.conflictBehavior="
        + conflict(overwrite)), data, type, Map.of());
    if (!r.ok()) {
      throw failure(r, true);
    }
    return entry(file, item(r.json()));
  }

  /** A write of unknown length over 4 MiB: spooled to a temporary file (owner-only), so its length is known. */
  private VfsEntry spooled(VfsPath file, VfsPath full, byte[] head, InputStream in, boolean overwrite)
      throws VfsException, SourceFailure {
    Path tmp = null;
    try {
      Path dir = http.tuning().spoolDir();
      try {
        tmp = dir == null ? Files.createTempFile("vfs-graph-", ".upload") : Files.createTempFile(dir, "vfs-graph-", ".upload");
        try {
          Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException ignored) {
          // not a POSIX file system: the temporary folder's own rules apply
        }
      } catch (IOException e) {
        throw new VfsException.Unavailable("Could not make a temporary file for the upload.");
      }
      long size = head.length;
      try (OutputStream out = Files.newOutputStream(tmp)) {
        out.write(head);
        byte[] buf = new byte[64 * 1024];
        while (true) {
          int n;
          try {
            n = in.read(buf);
          } catch (IOException | RuntimeException e) {
            throw new SourceFailure();
          }
          if (n < 0) {
            break;
          }
          out.write(buf, 0, n);
          size += n;
          if (size > maxObjectSize) {
            throw new VfsException.Unsupported("The file is larger than Microsoft Graph takes (" + maxObjectSize + " bytes).");
          }
        }
      } catch (IOException e) {
        throw new VfsException.Unavailable("Could not write the temporary file for the upload.");
      }
      try (InputStream f = Files.newInputStream(tmp)) {
        return session(file, full, f, size, overwrite);
      } catch (IOException e) {
        throw new VfsException.Unavailable("Could not read the temporary file for the upload.");
      }
    } finally {
      if (tmp != null) {
        try {
          Files.deleteIfExists(tmp);
        } catch (IOException ignored) {
          // left for the system's cleaner
        }
      }
    }
  }

  /**
   * An upload session: the conflict behaviour goes with the session, the chunks (multiples of 320 KiB) to its
   * pre-authenticated URL without the token. A stream that ends early or holds more than announced is found before the
   * last chunk is sent, so nothing is published; a failed upload cancels its session.
   */
  private VfsEntry session(VfsPath file, VfsPath full, InputStream in, long size, boolean overwrite)
      throws VfsException, SourceFailure {
    String body = "{\"item\":{\"@microsoft.graph.conflictBehavior\":" + Json.quote(conflict(overwrite)) + "}}";
    GraphHttp.Reply r = http.graphCall("POST", http.graph(itemPath(full) + "/createUploadSession"),
        body.getBytes(StandardCharsets.UTF_8), "application/json", Map.of());
    if (!r.ok()) {
      throw failure(r, true);
    }
    URI upload = http.preAuthenticated(r.json().get("uploadUrl") instanceof String u ? u : null, "upload URL");
    boolean done = false;
    try {
      int chunk = http.tuning().chunkSize();
      byte[] buf = new byte[(int) Math.min(chunk, size)];
      long sent = 0;
      while (sent < size) {
        int n = (int) Math.min(chunk, size - sent);
        int got = readFully(in, buf, n);
        if (got < n) {
          throw new VfsException.Unavailable("The stream ended after " + (sent + got) + " bytes but " + size + " were announced.");
        }
        boolean last = sent + n == size;
        if (last && !atEnd(in)) {
          throw new VfsException.Unavailable("The stream holds more than the " + size + " bytes that were announced.");
        }
        byte[] part = n == buf.length ? buf : Arrays.copyOf(buf, n);
        GraphHttp.Reply c = http.plainCall("PUT", upload, part, null,
            Map.of("Content-Range", "bytes " + sent + "-" + (sent + n - 1) + "/" + size));
        if (last) {
          if (!c.ok()) {
            throw failure(c, true);
          }
          done = true;
          return entry(file, item(c.json()));
        }
        if (!c.ok()) {
          throw failure(c, false);
        }
        sent += n;
      }
      throw new VfsException.Unavailable("The upload ended without the last chunk.");
    } finally {
      if (!done) {
        cancel(upload);
      }
    }
  }

  private void cancel(URI upload) {
    try {
      http.plainCall("DELETE", upload, null, null, Map.of());
    } catch (VfsException ignored) {
      // the session expires by itself
    }
  }

  // ----------------------------------------------------------------------------------------------- folders

  /** Makes a drive-relative folder and those above it. */
  private void ensureFolders(VfsPath fullFolder) throws VfsException {
    if (fullFolder.isRoot()) {
      return;
    }
    Item it = statItem(fullFolder);
    if (it != null) {
      if (it.folder()) {
        return;
      }
      throw new VfsException.AlreadyExists("A file is where a folder should be.");
    }
    VfsPath parent = fullFolder.parent().orElse(VfsPath.ROOT);
    ensureFolders(parent);
    String body = "{\"name\":" + Json.quote(fullFolder.name()) + ",\"folder\":{},\"@microsoft.graph.conflictBehavior\":\"fail\"}";
    GraphHttp.Reply r = http.graphCall("POST", http.graph(itemPath(parent) + "/children"),
        body.getBytes(StandardCharsets.UTF_8), "application/json", Map.of());
    if (r.ok()) {
      return;
    }
    if (r.status() == 409) {                                // made meanwhile by another writer: fine if a folder
      Item now = statItem(fullFolder);
      if (now != null && now.folder()) {
        return;
      }
      throw new VfsException.AlreadyExists("A file is where a folder should be.");
    }
    throw failure(r, false);
  }

  @Override
  public void mkdir(VfsPath folder) throws VfsException {
    check();
    VfsPath full = full(folder);
    if (full.isRoot()) {
      checkDrive();
      return;
    }
    Item it = statItem(full);
    if (it != null) {
      if (it.folder()) {
        return;
      }
      throw new VfsException.AlreadyExists("A file is there.");
    }
    ensureFolders(full);
  }

  // ------------------------------------------------------------------------------------------------ delete

  private boolean hasEntries(Item folder) throws VfsException {
    if (folder.childCount() > 0) {
      return true;
    }
    GraphHttp.Reply r = http.graphCall("GET", http.graph(byId(folder.id()) + "/children?$select=id&$top=1"), null, null, Map.of());
    if (!r.ok()) {
      throw failure(r, false);
    }
    Object value = r.json().get("value");
    return value instanceof List<?> l && !l.isEmpty();
  }

  /**
   * Deletes a file, or an empty folder. Graph deletes folders with everything in them, so the folder is checked to be
   * empty first and deleted only if its eTag hasn't changed since ({@code If-Match}); a change is checked again.
   */
  @Override
  public void delete(VfsPath path) throws VfsException {
    check();
    if (path.isRoot()) {
      throw new VfsException.InvalidPath("The root can't be deleted.");
    }
    VfsPath full = full(path);
    for (int round = 0; round < 3; round++) {
      Item it = statItem(full);
      if (it == null) {
        throw new VfsException.NotFound("There is nothing at that path.");
      }
      if (it.folder() && hasEntries(it)) {
        throw new VfsException.NotEmpty("The folder is not empty.");
      }
      Map<String, String> headers = it.folder() && it.etag() != null ? Map.of("If-Match", it.etag()) : Map.of();
      GraphHttp.Reply r = http.graphCall("DELETE", http.graph(byId(it.id())), null, null, headers);
      if (r.ok()) {
        return;
      }
      if (r.status() == 404) {
        throw new VfsException.NotFound("There is nothing at that path.");
      }
      if (r.status() != 412) {
        throw failure(r, false);
      }
    }
    throw new VfsException.Unavailable("The folder kept changing while it was being deleted; nothing was deleted.");
  }

  // ------------------------------------------------------------------------------------------------- probe

  @Override
  public void probe() throws VfsException {
    check();
    driveSeen.set(false);
    checkDrive();
    Item it = statItem(prefix);
    if (it == null || !it.folder()) {
      throw rootMissing();
    }
  }

  @Override
  public void close() {
    if (closed.compareAndSet(false, true)) {
      http.close();
    }
  }
}
