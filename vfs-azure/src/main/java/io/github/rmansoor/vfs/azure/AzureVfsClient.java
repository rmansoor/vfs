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
      // An empty page can still carry a continuation token. Follow it before deciding the folder is missing.
      for (int pages = 1; raw.isEmpty() && hasNext(r) && pages < MAX_EMPTY_PAGES; pages++) {
        String token = r.getContinuationToken();
        r = call(folder, () -> firstPage(dir, max, token));
        raw = r == null ? List.of() : r.getValue();
      }
      if (raw.isEmpty() && !hasNext(r)) {
        if (isGen2Folder(properties(folder, key(folder)))) {
          return new Page(List.of(), null);            // an empty Data Lake Gen2 folder: there, with nothing in it
        }
        throw new VfsException.NotFound("There is no folder " + folder + ".");
      }
    }
    List<Item> items = new ArrayList<>();
    java.util.Set<String> folders = new java.util.HashSet<>();
    for (BlobItem b : raw) {
      boolean isFolder = Boolean.TRUE.equals(b.isPrefix())
          || (b.getMetadata() != null && "true".equalsIgnoreCase(b.getMetadata().get("hdi_isfolder")));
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
        if (folders.add(name)) {                          // a Gen2 marker and the prefix of its content are one folder
          items.add(new Item(name + "/", VfsEntry.folder(child)));
        }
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

  /** How many empty pages are followed to find out whether a folder exists. */
  private static final int MAX_EMPTY_PAGES = 20;

  private static boolean hasNext(PagedResponse<BlobItem> r) {
    return r != null && r.getContinuationToken() != null && !r.getContinuationToken().isEmpty();
  }

  /** One page of a hierarchical listing under a prefix, from a continuation token; {@code null} when there is none. */
  private PagedResponse<BlobItem> firstPage(String dir, int max, String after) {
    // With metadata, so that a Data Lake Gen2 folder marker (hdi_isfolder) is listed as the folder it is.
    ListBlobsOptions o = new ListBlobsOptions().setPrefix(dir.isEmpty() ? null : dir).setMaxResultsPerPage(max)
        .setDetails(new com.azure.storage.blob.models.BlobListDetails().setRetrieveMetadata(true));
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
      // A Data Lake Gen2 folder marker carries hdi_isfolder=true in its metadata; treat it as a folder.
      if (isGen2Folder(p)) {
        return VfsEntry.folder(path);
      }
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

  /**
   * Whether a blob is a Data Lake Storage Gen2 folder marker. The Azure portal (and tools that follow the ADLS Gen2
   * convention) create a zero-byte blob whose metadata contains {@code hdi_isfolder=true} to represent an empty
   * folder in a hierarchical namespace account. Such a blob must be treated as a folder, not as a file.
   */
  private static boolean isGen2Folder(BlobProperties p) {
    if (p == null || p.getMetadata() == null) {
      return false;
    }
    return "true".equalsIgnoreCase(p.getMetadata().get("hdi_isfolder"));
  }

  private boolean isFolder(VfsPath path, String key) throws VfsException {
    String dir = dirPrefix(key);
    PagedResponse<BlobItem> r = call(path, () -> firstPage(dir, 1, null));
    for (int pages = 1; (r == null || r.getValue().isEmpty()) && hasNext(r) && pages < MAX_EMPTY_PAGES; pages++) {
      String token = r.getContinuationToken();
      r = call(path, () -> firstPage(dir, 1, token));
    }
    if ((r == null || r.getValue().isEmpty()) && hasNext(r)) {
      VfsPath what = path;
      throw new VfsException.Unavailable("The store kept answering with empty pages; whether " + what + " is a folder is not known. Try again.");
    }
    return r != null && !r.getValue().isEmpty();
  }

  @Override
  public InputStream read(VfsPath file) throws VfsException {
    open();
    if (file.isRoot()) {
      throw new VfsException.InvalidPath("The root is a folder, not a file.");
    }
    String key = key(file);
    com.azure.storage.blob.specialized.BlobInputStream in = call(file, () -> container.getBlobClient(key).openInputStream());
    if (isGen2Folder(in.getProperties())) {
      in.close();                                       // BlobInputStream.close() declares nothing
      throw new VfsException.NotFound("There is no file " + file + "; it is a folder.");
    }
    return new Scrubbing(in);
  }

  /** Wraps the SDK's response stream so that any failure mid-read is scrubbed of secrets. */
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
    if (isFolder(file, key) || isGen2Folder(properties(file, key))) {
      throw new VfsException.AlreadyExists("There is a folder at " + file + ".");
    }
    // With a known length, a stream that ends early fails the upload before anything is committed.
    Tracking source = new Tracking(length >= 0 ? new Exact(in, length) : in);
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
      // 409/412 from the upload is AlreadyExists only when this was a conditional create.
      throw map(file, e, !overwrite);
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

  /**
   * The caller's stream, held to its announced length: it fails when the stream ends early, and when one more byte is
   * there after the announced ones. The SDK reads only the announced length, so without the extra read a longer stream
   * would be cut and published as complete.
   */
  private static final class Exact extends FilterInputStream {
    private final long expected;
    private long seen;
    private boolean ended;

    Exact(InputStream in, long expected) {
      super(in);
      this.expected = expected;
    }

    @Override
    public int read() throws IOException {
      if (ended) {
        return -1;
      }
      int b = super.read();
      if (b < 0) {
        checkShort();
        ended = true;
        return -1;
      }
      seen++;
      checkLong();
      return b;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      if (ended) {
        return -1;
      }
      int n = super.read(b, off, len);
      if (n < 0) {
        checkShort();
        ended = true;
        return -1;
      }
      seen += n;
      checkLong();
      return n;
    }

    private void checkShort() throws IOException {
      if (seen < expected) {
        throw new IOException("The stream ended after " + seen + " bytes but " + expected + " were announced; nothing was written.");
      }
    }

    /** At the announced length, one more read must find the end. */
    private void checkLong() throws IOException {
      if (seen > expected || (seen == expected && super.read() >= 0)) {
        throw new IOException("The stream holds more than the " + expected + " bytes that were announced; nothing was written.");
      }
      if (seen == expected) {
        ended = true;
      }
    }

    @Override
    public void close() {
      // the caller owns the stream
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
    BlobProperties p = properties(folder, key(folder));
    if (p != null && !isGen2Folder(p)) {
      // A real file is in the way. A Gen2 folder marker is not a file, so mkdir on it is a no-op.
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
    BlobProperties p = properties(path, key);
    if (p != null) {
      if (isGen2Folder(p)) {
        // A Data Lake Gen2 folder marker: treat it as a folder delete — refuse if there are entries under it.
        if (isFolder(path, key)) {
          throw new VfsException.NotEmpty("The folder " + path + " is not empty.");
        }
        // No entries under it: delete the marker blob itself.
        call(path, () -> {
          container.getBlobClient(key).delete();
          return null;
        });
        return;
      }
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
    return callConditional(what, request, false);
  }

  private <T> T callConditional(VfsPath what, Request<T> request, boolean isConditionalCreate) throws VfsException {
    try {
      return request.run();
    } catch (RuntimeException e) {
      throw map(what, e, isConditionalCreate);
    }
  }

  /** The one place where the SDK's failures become the library's. Nothing of the SDK's text leaves unscrubbed. */
  private VfsException map(VfsPath what, RuntimeException e, boolean isConditionalCreate) {
    if (e instanceof BlobStorageException s) {
      int status = s.getStatusCode();
      BlobErrorCode code = s.getErrorCode();
      if (status == 404) {
        return BlobErrorCode.CONTAINER_NOT_FOUND.equals(code)
            ? new VfsException.NotFound("The container does not exist.", VfsException.NotFound.Missing.CONTAINER)
            : new VfsException.NotFound("There is nothing at " + what + ".");
      }
      if (status == 401 || status == 403) {
        return scrubber.sanitize(VfsException.AccessDenied::new, e);
      }
      if (status == 412 || status == 409) {
        // Only a conditional create (write with overwrite=false) should become AlreadyExists. For all other
        // operations (reads, deletes, overwrites) a 409/412 is a transient conflict, not "already exists".
        return isConditionalCreate
            ? scrubber.sanitize(VfsException.AlreadyExists::new, e)
            : scrubber.sanitize(VfsException.Unavailable::new, e);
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
