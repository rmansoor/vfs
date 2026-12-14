package io.github.rmansoor.vfs.azure;

import com.azure.core.exception.ClientAuthenticationException;
import com.azure.core.exception.HttpResponseException;
import com.azure.core.http.rest.PagedResponse;
import com.azure.core.util.BinaryData;
import com.azure.core.util.Context;
import com.azure.storage.blob.BlobClient;
import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.models.BlobErrorCode;
import com.azure.storage.blob.models.BlobHttpHeaders;
import com.azure.storage.blob.models.BlobItem;
import com.azure.storage.blob.models.BlobProperties;
import com.azure.storage.blob.models.BlobRequestConditions;
import com.azure.storage.blob.models.BlobStorageException;
import com.azure.storage.blob.models.ListBlobsOptions;
import com.azure.storage.blob.models.ParallelTransferOptions;
import com.azure.storage.blob.options.BlobParallelUploadOptions;
import com.azure.storage.blob.options.BlobUploadFromFileOptions;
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
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/** The client of {@link AzureProvider}: one container, one prefix in it, one SDK client. */
final class AzureVfsClient implements VfsClient {

  private static final String TOKEN_TAG = "az:";
  private static final Duration TIMEOUT = Duration.ofMinutes(30);
  private static final long MIN_BLOCK_SIZE = 8L << 20;

  private final BlobContainerClient container;
  private final VfsPath prefix;
  private final Scrubber scrubber;
  private final long maxObjectSize;
  private final Runnable onClose;
  private final AtomicBoolean closed = new AtomicBoolean();

  AzureVfsClient(BlobContainerClient container, VfsPath prefix, Scrubber scrubber, long maxObjectSize, Runnable onClose) {
    this.container = container;
    this.prefix = prefix;
    this.scrubber = scrubber;
    this.maxObjectSize = maxObjectSize;
    this.onClose = onClose;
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
  public Page list(VfsPath folder, String glob, int limit, String pageToken) throws VfsException {
    open();
    NameFilter filter = NameFilter.of(glob);
    String after = decode(pageToken);
    int max = Page.limit(limit);
    String dir = dirPrefix(key(folder));
    PagedResponse<BlobItem> r = call(folder, () -> firstPage(dir, max, after));
    List<BlobItem> raw = r == null ? List.of() : r.getValue();
    if (after == null && !folder.isRoot() && raw.isEmpty()) {
      throw new VfsException.NotFound("There is no folder " + folder + ".");
    }
    List<Item> items = new ArrayList<>();
    for (BlobItem b : raw) {
      boolean isFolder = Boolean.TRUE.equals(b.isPrefix());
      String name = b.getName().substring(dir.length());
      if (isFolder) {
        name = name.endsWith("/") ? name.substring(0, name.length() - 1) : name;
      }
      if (name.isEmpty() || VfsPath.nameProblem(name) != null) {
        continue;                                       // a name nobody can address
      }
      VfsPath child = child(folder, name);
      if (child == null) {
        continue;
      }
      if (isFolder) {
        items.add(new Item(name + "/", VfsEntry.folder(child)));
      } else if (filter.test(name)) {
        long size = b.getProperties() == null || b.getProperties().getContentLength() == null ? 0 : b.getProperties().getContentLength();
        Instant modified = b.getProperties() == null || b.getProperties().getLastModified() == null ? null
            : b.getProperties().getLastModified().toInstant();
        items.add(new Item(name, VfsEntry.file(child, size, modified)));
      }
    }
    items.sort((x, y) -> compareUtf8(x.sortKey, y.sortKey));
    List<VfsEntry> out = new ArrayList<>();
    for (Item i : items) {
      out.add(i.entry);
    }
    String next = r != null && r.getContinuationToken() != null && !r.getContinuationToken().isEmpty() ? encode(r.getContinuationToken()) : null;
    return new Page(out, next);
  }

  /** One page of a hierarchical listing under a prefix, from a continuation token; {@code null} when there is none. */
  private PagedResponse<BlobItem> firstPage(String dir, int max, String after) {
    ListBlobsOptions o = new ListBlobsOptions().setPrefix(dir.isEmpty() ? null : dir).setMaxResultsPerPage(max);
    Iterator<PagedResponse<BlobItem>> pages = container.listBlobsByHierarchy("/", o, TIMEOUT).iterableByPage(after).iterator();
    return pages.hasNext() ? pages.next() : null;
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
    BlobProperties p = properties(path, key);
    if (p != null) {
      return VfsEntry.file(path, p.getBlobSize(), p.getLastModified() == null ? null : p.getLastModified().toInstant());
    }
    if (isFolder(path, key)) {
      return VfsEntry.folder(path);
    }
    throw new VfsException.NotFound("There is nothing at " + path + ".");
  }

  /** The blob's properties, or {@code null} when there is no such blob. */
  private BlobProperties properties(VfsPath path, String key) throws VfsException {
    try {
      return call(path, () -> container.getBlobClient(key).getProperties());
    } catch (VfsException.NotFound e) {
      return null;
    }
  }

  private boolean isFolder(VfsPath path, String key) throws VfsException {
    String dir = dirPrefix(key);
    PagedResponse<BlobItem> r = call(path, () -> firstPage(dir, 1, null));
    return r != null && !r.getValue().isEmpty();
  }

  @Override
  public InputStream read(VfsPath file) throws VfsException {
    open();
    if (file.isRoot()) {
      throw new VfsException.InvalidPath("The root is a folder, not a file.");
    }
    String key = key(file);
    return call(file, () -> container.getBlobClient(key).openInputStream());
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
    Tracking source = new Tracking(in);
    Path spool = null;
    try {
      BlobClient blob = container.getBlobClient(key);
      BlobHttpHeaders headers = contentType == null ? null : new BlobHttpHeaders().setContentType(contentType);
      BlobRequestConditions conditions = overwrite ? null : new BlobRequestConditions().setIfNoneMatch("*");   // a conditional create
      long size = length;
      if (length < 0) {
        spool = Files.createTempFile("vfs-azure-", ".upload");
        Files.copy(new LimitedStream(source, maxObjectSize), spool, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        size = Files.size(spool);
      }
      // Blocks of at least 8 MiB; larger ones for a file that would need more than 50,000 of them.
      long block = Math.max(MIN_BLOCK_SIZE, (size + AzureProvider.MAX_BLOCKS - 1) / AzureProvider.MAX_BLOCKS);
      if (block > AzureProvider.MAX_BLOCK_SIZE) {
        throw tooBig();
      }
      ParallelTransferOptions transfer = new ParallelTransferOptions().setBlockSizeLong(block).setMaxSingleUploadSizeLong(block).setMaxConcurrency(2);
      if (spool != null) {
        BlobUploadFromFileOptions o = new BlobUploadFromFileOptions(spool.toString()).setParallelTransferOptions(transfer);
        o.setHeaders(headers);
        o.setRequestConditions(conditions);
        blob.uploadFromFileWithResponse(o, TIMEOUT, Context.NONE);
      } else {
        BlobParallelUploadOptions o = new BlobParallelUploadOptions(BinaryData.fromStream(source, length)).setParallelTransferOptions(transfer);
        o.setHeaders(headers);
        o.setRequestConditions(conditions);
        blob.uploadWithResponse(o, TIMEOUT, Context.NONE);
      }
    } catch (VfsException e) {
      throw e;
    } catch (TooBig e) {
      throw tooBig();
    } catch (IOException | UncheckedIOException e) {
      throw scrubber.sanitize(VfsException.Unavailable::new, source.failure != null ? source.failure : e);
    } catch (RuntimeException e) {
      if (source.failure != null) {
        throw scrubber.sanitize(VfsException.Unavailable::new, source.failure);
      }
      throw map(file, e);
    } finally {
      if (spool != null) {
        try {
          Files.deleteIfExists(spool);
        } catch (IOException e) {
          // a temporary file that stays is in the system's temporary folder; nothing to do about it here
        }
      }
    }
    BlobProperties p = properties(file, key);
    return p == null ? VfsEntry.file(file, Math.max(length, 0), Instant.now())
        : VfsEntry.file(file, p.getBlobSize(), p.getLastModified() == null ? null : p.getLastModified().toInstant());
  }

  private VfsException.Unsupported tooBig() {
    return new VfsException.Unsupported("A file this large cannot be written; the most is " + maxObjectSize + " bytes.");
  }

  /** Remembers a failure of the caller's stream: the SDK may wrap it, and it is not the store's fault. */
  private static final class Tracking extends FilterInputStream {
    private volatile IOException failure;

    Tracking(InputStream in) {
      super(in);
    }

    @Override
    public int read() throws IOException {
      try {
        return super.read();
      } catch (IOException e) {
        failure = e;
        throw e;
      }
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      try {
        return super.read(b, off, len);
      } catch (IOException e) {
        failure = e;
        throw e;
      }
    }

    @Override
    public void close() {
      // the caller owns the stream: a write reads it and never closes it
    }

    @Override
    public boolean markSupported() {
      return false;
    }
  }

  /** Stops a copy that passes the limit, so that a stream of unknown length cannot fill the disk. */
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
  }

  /** Thrown inside a copy that passed the size limit. */
  private static final class TooBig extends IOException {
    private static final long serialVersionUID = 1L;

    TooBig() {
      super("too large");
    }
  }

  // ------------------------------------------------------------------------------------------------ mkdir, delete

  @Override
  public void mkdir(VfsPath folder) throws VfsException {
    open();
    if (folder.isRoot()) {
      return;
    }
    if (properties(folder, key(folder)) != null) {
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
    if (properties(path, key) != null) {
      call(path, () -> {
        container.getBlobClient(key).delete();
        return null;
      });
      return;
    }
    if (isFolder(path, key)) {
      throw new VfsException.NotEmpty("The folder " + path + " is not empty.");
    }
    throw new VfsException.NotFound("There is nothing at " + path + ".");
  }

  // ------------------------------------------------------------------------------------------------ probe, close

  @Override
  public void probe() throws VfsException {
    open();
    String dir = dirPrefix(prefix.toString());
    call(VfsPath.ROOT, () -> firstPage(dir, 1, null));
  }

  @Override
  public void close() {
    if (closed.compareAndSet(false, true)) {
      try {
        onClose.run();
      } catch (RuntimeException e) {
        // closing never throws; the HTTP client's idle connections time out by themselves
      }
    }
  }

  // ------------------------------------------------------------------------------------------------ errors

  private interface Request<T> {
    T run();
  }

  private <T> T call(VfsPath what, Request<T> request) throws VfsException {
    try {
      return request.run();
    } catch (RuntimeException e) {
      throw map(what, e);
    }
  }

  /** The one place where the SDK's failures become the library's. Nothing of the SDK's text leaves unscrubbed. */
  private VfsException map(VfsPath what, RuntimeException e) {
    if (e instanceof BlobStorageException s) {
      int status = s.getStatusCode();
      BlobErrorCode code = s.getErrorCode();
      if (status == 404) {
        return new VfsException.NotFound(BlobErrorCode.CONTAINER_NOT_FOUND.equals(code) ? "The container does not exist."
            : "There is nothing at " + what + ".");
      }
      if (status == 401 || status == 403) {
        return scrubber.sanitize(VfsException.AccessDenied::new, e);
      }
      if (status == 412 || status == 409) {
        return scrubber.sanitize(VfsException.AlreadyExists::new, e);
      }
      if (status == 408 || status == 429 || status >= 500) {
        return scrubber.sanitize(VfsException.Unavailable::new, e);
      }
      return scrubber.sanitize(VfsException::new, e);
    }
    if (authenticationFailed(e)) {
      return scrubber.sanitize(VfsException.AccessDenied::new, e);
    }
    if (e instanceof HttpResponseException h && h.getResponse() != null) {
      int status = h.getResponse().getStatusCode();
      return scrubber.sanitize(status == 401 || status == 403 ? VfsException.AccessDenied::new : VfsException::new, e);
    }
    if (e instanceof UncheckedIOException || causedByIo(e)) {
      return scrubber.sanitize(VfsException.Unavailable::new, e);
    }
    return scrubber.sanitize(VfsException::new, e);
  }

  /** Whether getting a token failed: the SDK may wrap that failure in a plain RuntimeException. */
  private static boolean authenticationFailed(Throwable e) {
    int depth = 0;
    for (Throwable t = e; t != null && depth < 8; t = t.getCause(), depth++) {
      if (t instanceof ClientAuthenticationException || t.getClass().getSimpleName().equals("CredentialUnavailableException")) {
        return true;
      }
    }
    return false;
  }

  private static boolean causedByIo(Throwable e) {
    int depth = 0;
    for (Throwable t = e; t != null && depth < 8; t = t.getCause(), depth++) {
      if (t instanceof IOException) {
        return true;
      }
    }
    return false;
  }
}
