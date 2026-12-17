package io.github.rmansoor.vfs.gcs;

import com.google.api.gax.paging.Page;
import com.google.cloud.ReadChannel;
import com.google.cloud.WriteChannel;
import com.google.cloud.storage.Blob;
import com.google.cloud.storage.BlobId;
import com.google.cloud.storage.BlobInfo;
import com.google.cloud.storage.Storage;
import com.google.cloud.storage.StorageException;
import io.github.rmansoor.vfs.NameFilter;
import io.github.rmansoor.vfs.Scrubber;
import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsEntry;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsPath;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/** The client of {@link GcsProvider}: one bucket, one prefix in it, one SDK client. */
final class GcsVfsClient implements VfsClient {

  private static final String TOKEN_TAG = "gs:";
  /** The size of the chunks of a resumable upload (a multiple of 256 KiB); a smaller file is one request. */
  private static final int CHUNK = 8 << 20;
  /** How many empty pages are followed to find out whether a folder exists. */
  private static final int MAX_EMPTY_PAGES = 20;

  private final Storage storage;
  private final String bucket;
  private final VfsPath prefix;
  private final Scrubber scrubber;
  private final long maxObjectSize;
  private final AtomicBoolean closed = new AtomicBoolean();

  GcsVfsClient(Storage storage, String bucket, VfsPath prefix, Scrubber scrubber, long maxObjectSize) {
    this.storage = storage;
    this.bucket = bucket;
    this.prefix = prefix;
    this.scrubber = scrubber;
    this.maxObjectSize = maxObjectSize;
  }

  /** The scrubber of this client, for tests. */
  Scrubber scrubber() {
    return scrubber;
  }

  // ------------------------------------------------------------------------------------------------ keys

  private void open() {
    if (closed.get()) {
      throw new IllegalStateException("The client is closed.");
    }
  }

  /** The store's name of a path: the connection's prefix, then the path. Too long together is InvalidPath. */
  private String key(VfsPath path) throws VfsException.InvalidPath {
    return prefix.resolve(path).toString();
  }

  private static String dirPrefix(String key) {
    return key.isEmpty() ? "" : key + "/";
  }

  // ------------------------------------------------------------------------------------------------ list

  @Override
  public io.github.rmansoor.vfs.Page list(VfsPath folder, String glob, int limit, String pageToken) throws VfsException {
    open();
    NameFilter filter = NameFilter.of(glob);
    String after = decode(pageToken);
    int max = io.github.rmansoor.vfs.Page.limit(limit);
    String dir = dirPrefix(key(folder));
    Page<Blob> r = after == null ? firstWithEntries(folder, dir, max) : listing(folder, () -> page(dir, max, after));
    List<Blob> raw = under(dir, r);
    if (after == null && !folder.isRoot() && raw.isEmpty()) {
      throw new VfsException.NotFound("There is no folder " + folder + ".");
    }
    List<Item> items = new ArrayList<>();
    for (Blob b : raw) {
      boolean isFolder = b.isDirectory();
      String name = b.getName().substring(dir.length());
      if (isFolder) {
        name = name.endsWith("/") ? name.substring(0, name.length() - 1) : name;
      }
      if (name.isEmpty() || VfsPath.nameProblem(name) != null) {
        continue;                                       // the folder's own marker, or a name nobody can address
      }
      VfsPath child = child(folder, name);
      if (child == null) {
        continue;
      }
      if (isFolder) {
        items.add(new Item(name + "/", VfsEntry.folder(child)));
      } else if (filter.test(name)) {
        items.add(new Item(name, VfsEntry.file(child, b.getSize() == null ? 0 : b.getSize(), modified(b))));
      }
    }
    items.sort((x, y) -> compareUtf8(x.sortKey, y.sortKey));
    List<VfsEntry> out = new ArrayList<>();
    for (Item i : items) {
      out.add(i.entry);
    }
    String next = r.hasNextPage() && r.getNextPageToken() != null && !r.getNextPageToken().isEmpty() ? encode(r.getNextPageToken()) : null;
    return new io.github.rmansoor.vfs.Page(out, next);
  }

  /**
   * The entries of a page that are really under the prefix. A server that cuts the query at a {@code ;} (as Go's does)
   * would otherwise list a shorter prefix, and its entries would be taken for this folder's.
   */
  private static List<Blob> under(String dir, Page<Blob> page) {
    List<Blob> out = new ArrayList<>();
    for (Blob b : page.getValues()) {
      if (b.getName().startsWith(dir)) {
        out.add(b);
      }
    }
    return out;
  }

  private static boolean hasNext(Page<Blob> r) {
    return r.hasNextPage() && r.getNextPageToken() != null && !r.getNextPageToken().isEmpty();
  }

  private Page<Blob> page(String dir, int max, String after) {
    List<Storage.BlobListOption> o = new ArrayList<>();
    o.add(Storage.BlobListOption.currentDirectory());
    o.add(Storage.BlobListOption.pageSize(max));
    if (!dir.isEmpty()) {
      o.add(Storage.BlobListOption.prefix(dir));
    }
    if (after != null) {
      o.add(Storage.BlobListOption.pageToken(after));
    }
    return storage.list(bucket, o.toArray(new Storage.BlobListOption[0]));
  }

  private static Instant modified(Blob b) {
    return b.getUpdateTimeOffsetDateTime() == null ? null : b.getUpdateTimeOffsetDateTime().toInstant();
  }

  /** An entry with the name it sorts by. */
  private record Item(String sortKey, VfsEntry entry) {
  }

  private static VfsPath child(VfsPath folder, String name) {
    try {
      return folder.child(name);
    } catch (VfsException.InvalidPath e) {
      return null;                                      // too long to address
    }
  }

  /** Compares as UTF-8 bytes do, which is how the store orders names. */
  static int compareUtf8(String a, String b) {
    int i = 0;
    int j = 0;
    while (i < a.length() && j < b.length()) {
      int x = a.codePointAt(i);
      int y = b.codePointAt(j);
      if (x != y) {
        return Integer.compare(x, y);
      }
      i += Character.charCount(x);
      j += Character.charCount(y);
    }
    return Integer.compare(a.length() - i, b.length() - j);
  }

  private static String encode(String storeToken) {
    return TOKEN_TAG + Base64.getUrlEncoder().withoutPadding().encodeToString(storeToken.getBytes(StandardCharsets.UTF_8));
  }

  private static String decode(String token) {
    if (token == null) {
      return null;
    }
    if (!token.startsWith(TOKEN_TAG) || token.length() == TOKEN_TAG.length()) {
      throw new IllegalArgumentException("not a page token of this client");
    }
    try {
      return new String(Base64.getUrlDecoder().decode(token.substring(TOKEN_TAG.length())), StandardCharsets.UTF_8);
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("not a page token of this client");
    }
  }

  // ------------------------------------------------------------------------------------------------ stat, read

  @Override
  public VfsEntry stat(VfsPath path) throws VfsException {
    open();
    if (path.isRoot()) {
      return VfsEntry.folder(VfsPath.ROOT);
    }
    String key = key(path);
    Blob b = blob(path, key);
    if (b != null) {
      return VfsEntry.file(path, b.getSize() == null ? 0 : b.getSize(), modified(b));
    }
    if (isFolder(path, key)) {
      return VfsEntry.folder(path);
    }
    throw new VfsException.NotFound("There is nothing at " + path + ".");
  }

  /** The object, or {@code null} when there is none. */
  private Blob blob(VfsPath path, String key) throws VfsException {
    return call(path, () -> storage.get(BlobId.of(bucket, key)));
  }

  private boolean isFolder(VfsPath path, String key) throws VfsException {
    String dir = dirPrefix(key);
    return !under(dir, firstWithEntries(path, dir, 2)).isEmpty();
  }

  /**
   * The first page of a listing that has something under {@code dir}, or the last page when none has. A store may
   * answer a page with nothing and a token (it skipped what it filtered out); that page says nothing about the folder.
   */
  private Page<Blob> firstWithEntries(VfsPath what, String dir, int max) throws VfsException {
    Page<Blob> r = listing(what, () -> page(dir, max, null));
    for (int pages = 1; under(dir, r).isEmpty() && hasNext(r) && pages < MAX_EMPTY_PAGES; pages++) {
      String token = r.getNextPageToken();
      r = listing(what, () -> page(dir, max, token));
    }
    if (under(dir, r).isEmpty() && hasNext(r)) {
      throw new VfsException.Unavailable("The store kept answering with empty pages; whether " + what + " is a folder is not known. Try again.");
    }
    return r;
  }

  @Override
  public InputStream read(VfsPath file) throws VfsException {
    open();
    if (file.isRoot()) {
      throw new VfsException.InvalidPath("The root is a folder, not a file.");
    }
    String key = key(file);
    Blob b = blob(file, key);
    if (b == null) {
      throw new VfsException.NotFound("There is no file " + file + ".");
    }
    // Read the generation that was found, so that a file replaced while it is read fails instead of mixing two versions.
    ReadChannel channel = call(file, () -> storage.reader(BlobId.of(bucket, key, b.getGeneration())));
    channel.setChunkSize(2 << 20);
    return new Translating(Channels.newInputStream(channel));
  }

  /** Turns the store's failures while reading into IOExceptions without a secret. */
  private final class Translating extends FilterInputStream {
    Translating(InputStream in) {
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
    public long skip(long n) throws IOException {
      try {
        return super.skip(n);
      } catch (IOException | RuntimeException e) {
        throw new IOException(scrubber.describe(e));
      }
    }

    @Override
    public int available() throws IOException {
      try {
        return super.available();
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

  // ------------------------------------------------------------------------------------------------ write

  @Override
  public VfsEntry write(VfsPath file, InputStream in, long length, String contentType, boolean overwrite) throws VfsException {
    open();
    if (file.isRoot()) {
      throw new VfsException.InvalidPath("The root is a folder, not a file.");
    }
    if (length > maxObjectSize) {
      throw tooBig();
    }
    String key = key(file);
    if (isFolder(file, key)) {
      throw new VfsException.AlreadyExists("There is a folder at " + file + ".");
    }
    BlobInfo.Builder info = BlobInfo.newBuilder(bucket, key);
    if (contentType != null) {
      info.setContentType(contentType);
    }
    Tracking source = new Tracking(new LimitedStream(in, maxObjectSize));
    BlobInfo target = info.build();
    try {
      upload(target, source, length, overwrite);
    } catch (TruncatedStream e) {
      throw new VfsException.Unavailable("The stream gave " + (e.received > e.expected ? "more than " + e.expected : e.received + " of " + e.expected)
          + " announced bytes; the file was not published.");
    } catch (TooBig e) {
      throw tooBig();
    } catch (IOException | UncheckedIOException e) {
      if (source.tooBig) {
        throw tooBig();
      }
      throw scrubber.sanitize(VfsException.Unavailable::new, source.failure != null ? source.failure : e);
    } catch (RuntimeException e) {
      if (source.tooBig) {
        throw tooBig();
      }
      if (source.failure != null) {
        throw scrubber.sanitize(VfsException.Unavailable::new, source.failure);
      }
      throw map(file, e, !overwrite);
    }
    Blob written = blob(file, key);
    if (written == null) {
      return VfsEntry.file(file, Math.max(length, 0), Instant.now());
    }
    return VfsEntry.file(file, written.getSize() == null ? 0 : written.getSize(), modified(written));
  }

  /**
   * A resumable upload, published by {@code close()} only after the whole stream was read. When the stream fails the
   * channel is abandoned, not closed, because closing would publish what was sent so far; the store drops an
   * unfinished upload by itself after a week. (The SDK's own {@code createFrom(InputStream)} closes the channel on a
   * failure, and so publishes a partial file.)
   *
   * <p>When {@code length > 0} and the stream ends before that many bytes have been read, the channel is abandoned and
   * {@link VfsException.Unavailable} is thrown: a truncated file is never published as complete.</p>
   */
  private void upload(BlobInfo target, InputStream source, long length, boolean overwrite) throws IOException {
    WriteChannel channel = overwrite ? storage.writer(target) : storage.writer(target, Storage.BlobWriteOption.doesNotExist());
    channel.setChunkSize(CHUNK);
    byte[] buffer = new byte[256 * 1024];
    long written = 0;
    for (int n; (n = source.read(buffer)) >= 0; ) {
      if (length >= 0 && written + n > length) {
        throw new TruncatedStream(written + n, length);       // more than announced: nothing of it is published
      }
      ByteBuffer b = ByteBuffer.wrap(buffer, 0, n);
      while (b.hasRemaining()) {
        channel.write(b);
      }
      written += n;
    }
    if (length > 0 && written < length) {
      // The stream ended before the announced length: abandon the channel (do not close it — GCS drops
      // an unfinished resumable upload after a week) and report the truncation.
      throw new TruncatedStream(written, length);
    }
    channel.close();                                  // publishes the object; a precondition failure shows here
  }

  private VfsException.Unsupported tooBig() {
    return new VfsException.Unsupported("A file this large cannot be written; the most is " + maxObjectSize + " bytes.");
  }

  /** Remembers a failure of the caller's stream: the SDK may wrap it, and it is not the store's fault. */
  private static final class Tracking extends FilterInputStream {
    private volatile IOException failure;
    private volatile boolean tooBig;

    Tracking(InputStream in) {
      super(in);
    }

    @Override
    public int read() throws IOException {
      try {
        return super.read();
      } catch (TooBig e) {
        tooBig = true;
        throw e;
      } catch (IOException e) {
        failure = e;
        throw e;
      }
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      try {
        return super.read(b, off, len);
      } catch (TooBig e) {
        tooBig = true;
        throw e;
      } catch (IOException e) {
        failure = e;
        throw e;
      }
    }

    @Override
    public void close() {
      // the caller owns the stream: a write reads it and never closes it
    }
  }

  /** Stops an upload that passes the limit; the store then never publishes the object. */
  private static final class LimitedStream extends FilterInputStream {
    private long left;

    LimitedStream(InputStream in, long max) {
      super(in);
      this.left = max;
    }

    @Override
    public int read() throws IOException {
      int b = super.read();
      if (b >= 0 && --left < 0) {
        throw new TooBig();
      }
      return b;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      int n = super.read(b, off, len);
      if (n > 0) {
        left -= n;
        if (left < 0) {
          throw new TooBig();
        }
      }
      return n;
    }

    @Override
    public void close() {
      // the caller owns the stream
    }
  }

  /** Thrown inside an upload that passed the size limit. */
  private static final class TooBig extends IOException {
    private static final long serialVersionUID = 1L;

    TooBig() {
      super("too large");
    }
  }

  /** Thrown when the stream ends before the announced length was read. */
  private static final class TruncatedStream extends IOException {
    private static final long serialVersionUID = 1L;
    final long received;
    final long expected;

    TruncatedStream(long received, long expected) {
      super("stream ended after " + received + " of " + expected + " bytes");
      this.received = received;
      this.expected = expected;
    }
  }

  // ------------------------------------------------------------------------------------------------ mkdir, delete

  @Override
  public void mkdir(VfsPath folder) throws VfsException {
    open();
    if (folder.isRoot()) {
      return;
    }
    if (blob(folder, key(folder)) != null) {
      throw new VfsException.AlreadyExists("There is a file at " + folder + ".");
    }
    // A flat namespace has no folders: one exists while something is under it, so there is nothing to create.
  }

  @Override
  public void delete(VfsPath path) throws VfsException {
    open();
    if (path.isRoot()) {
      throw new VfsException.InvalidPath("The root cannot be deleted.");
    }
    String key = key(path);
    Blob b = blob(path, key);
    if (b != null) {
      boolean gone = call(path, () -> storage.delete(BlobId.of(bucket, key, b.getGeneration())));
      if (!gone) {
        throw new VfsException.NotFound("There is nothing at " + path + ".");
      }
      return;
    }
    String dir = dirPrefix(key);
    Page<Blob> r = firstWithEntries(path, dir, 2);
    boolean marker = false;
    boolean other = false;
    for (Blob x : under(dir, r)) {
      if (x.getName().equals(dir) && !x.isDirectory()) {
        marker = true;
      } else {
        other = true;
      }
    }
    if (other) {
      throw new VfsException.NotEmpty("The folder " + path + " is not empty.");
    }
    if (!marker) {
      throw new VfsException.NotFound("There is nothing at " + path + ".");
    }
    call(path, () -> storage.delete(BlobId.of(bucket, dir)));      // an empty folder's marker
  }

  // ------------------------------------------------------------------------------------------------ probe, close

  @Override
  public void probe() throws VfsException {
    open();
    String dir = dirPrefix(prefix.toString());
    listing(VfsPath.ROOT, () -> page(dir, 1, null).getValues().iterator().hasNext());
  }

  @Override
  public void close() {
    if (closed.compareAndSet(false, true)) {
      try {
        storage.close();
      } catch (Exception e) {
        // closing never throws; nothing to keep
      }
    }
  }

  // ------------------------------------------------------------------------------------------------ errors

  private interface Request<T> {
    T run();
  }

  /**
   * A call that lists the bucket's objects. Listing answers an empty page for a prefix with nothing under it, never
   * 404, so a 404 here means the bucket itself is missing, whatever the store's words.
   */
  private <T> T listing(VfsPath what, Request<T> request) throws VfsException {
    try {
      return request.run();
    } catch (RuntimeException e) {
      if (e instanceof StorageException s && s.getCode() == 404 && !tokenRefused(e)) {
        return throwMissingBucket();
      }
      throw map(what, e, false);
    }
  }

  private static <T> T throwMissingBucket() throws VfsException {
    throw new VfsException.NotFound("The bucket does not exist.", VfsException.NotFound.Missing.CONTAINER);
  }

  private <T> T call(VfsPath what, Request<T> request) throws VfsException {
    try {
      return request.run();
    } catch (RuntimeException e) {
      throw map(what, e, false);
    }
  }

  /** The one place where the SDK's failures become the library's. Nothing of the SDK's text leaves unscrubbed. */
  private VfsException map(VfsPath what, RuntimeException e, boolean conditionalCreate) {
    int code = e instanceof StorageException s ? s.getCode() : -1;
    if (tokenRefused(e)) {
      return scrubber.sanitize(VfsException.AccessDenied::new, e);
    }
    if (code == 404) {
      String reason = e instanceof StorageException s ? String.valueOf(s.getReason()) : "";
      return reason.equals("notFound") && String.valueOf(e.getMessage()).contains("bucket")
          ? new VfsException.NotFound("The bucket does not exist.", VfsException.NotFound.Missing.CONTAINER)
          : new VfsException.NotFound("There is nothing at " + what + ".");
    }
    if (code == 401 || code == 403) {
      return scrubber.sanitize(VfsException.AccessDenied::new, e);
    }
    if (code == 412 || code == 409) {
      // Only a create that must not replace anything can mean "already exists"; elsewhere it is a conflict.
      return conditionalCreate ? scrubber.sanitize(VfsException.AlreadyExists::new, e)
          : scrubber.sanitize(VfsException.Unavailable::new, e);
    }
    if (code == 408 || code == 429 || code >= 500 || code == 0 || e instanceof UncheckedIOException) {
      return scrubber.sanitize(VfsException.Unavailable::new, e);
    }
    return scrubber.sanitize(VfsException::new, e);
  }

  /** Whether the failure is the token endpoint refusing the key (the store itself was never asked). */
  private static boolean tokenRefused(Throwable e) {
    int depth = 0;
    for (Throwable t = e; t != null && depth < 8; t = t.getCause(), depth++) {
      String m = String.valueOf(t.getMessage());
      if (m.contains("invalid_grant") || m.contains("invalid_client") || m.contains("Error getting access token")
          || t.getClass().getName().equals("com.google.api.client.auth.oauth2.TokenResponseException")) {
        return true;
      }
    }
    return false;
  }
}
