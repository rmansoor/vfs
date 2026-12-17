package io.github.rmansoor.vfs.s3;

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
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CommonPrefix;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;

/** The client of {@link S3Provider}: one bucket, one prefix in it, one SDK client. */
final class S3VfsClient implements VfsClient {

  private static final String TOKEN_TAG = "s3:";

  /** A create of up to this many bytes is kept in memory, so that it can be sent again to a store without conditional writes. */
  static final long REPLAY_LIMIT = 8L << 20;

  private final S3Client s3;
  private final String bucket;
  private final VfsPath prefix;
  private final Scrubber scrubber;
  private final AtomicBoolean closed = new AtomicBoolean();
  /** Set when the store answered 501 to a conditional create: from then on a create checks first (best effort). */
  private volatile boolean conditionalUnsupported;

  private final long maxObjectSize;

  S3VfsClient(S3Client s3, String bucket, VfsPath prefix, Scrubber scrubber) {
    this(s3, bucket, prefix, scrubber, S3Provider.MAX_OBJECT_SIZE);
  }

  /** With another size limit, so that a test can reach it without writing 5 GiB. */
  S3VfsClient(S3Client s3, String bucket, VfsPath prefix, Scrubber scrubber, long maxObjectSize) {
    this.maxObjectSize = maxObjectSize;
    this.s3 = s3;
    this.bucket = bucket;
    this.prefix = prefix;
    this.scrubber = scrubber;
  }

  // ------------------------------------------------------------------------------------------------ keys

  private void open() {
    if (closed.get()) {
      throw new IllegalStateException("The client is closed.");
    }
  }

  /** The store's key of a path: the connection's prefix, then the path. Too long together is InvalidPath. */
  private String key(VfsPath path) throws VfsException.InvalidPath {
    return prefix.resolve(path).toString();
  }

  /** The prefix that lists a folder's content: its key and a slash, or nothing for the bucket's top. */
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
    ListObjectsV2Response r = after == null ? firstWithEntries(folder, dir, max)
        : call(folder, () -> s3.listObjectsV2(ListObjectsV2Request.builder().bucket(bucket).prefix(dir)
            .delimiter("/").maxKeys(max).continuationToken(after).build()));
    if (after == null && !folder.isRoot() && r.contents().isEmpty() && r.commonPrefixes().isEmpty()) {
      throw new VfsException.NotFound("There is no folder " + folder + ".");
    }
    List<Item> items = new ArrayList<>();
    for (S3Object o : r.contents()) {
      String name = o.key().substring(dir.length());
      if (name.isEmpty() || VfsPath.nameProblem(name) != null || !filter.test(name)) {
        continue;                                       // the folder's own marker, a name nobody can address, or a glob miss
      }
      VfsPath child = child(folder, name);
      if (child != null) {
        items.add(new Item(name, VfsEntry.file(child, o.size() == null ? 0 : o.size(), o.lastModified())));
      }
    }
    for (CommonPrefix p : r.commonPrefixes()) {
      String name = p.prefix().substring(dir.length());
      name = name.endsWith("/") ? name.substring(0, name.length() - 1) : name;
      if (VfsPath.nameProblem(name) != null) {
        continue;
      }
      VfsPath child = child(folder, name);
      if (child != null) {
        items.add(new Item(name + "/", VfsEntry.folder(child)));   // a folder sorts as its key does: the name, then /
      }
    }
    items.sort((x, y) -> compareUtf8(x.sortKey, y.sortKey));
    List<VfsEntry> out = new ArrayList<>();
    for (Item i : items) {
      out.add(i.entry);
    }
    String next = r.isTruncated() && r.nextContinuationToken() != null ? encode(r.nextContinuationToken()) : null;
    return new Page(out, next);
  }

  /** An entry with the key it sorts by. */
  private record Item(String sortKey, VfsEntry entry) {
  }

  private static VfsPath child(VfsPath folder, String name) {
    try {
      return folder.child(name);
    } catch (VfsException.InvalidPath e) {
      return null;                                      // too long to address
    }
  }

  /** Compares as UTF-8 bytes do, which is how the store orders keys. */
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
    HeadObjectResponse h = head(path, key);
    if (h != null) {
      return VfsEntry.file(path, h.contentLength() == null ? 0 : h.contentLength(), h.lastModified());
    }
    if (isFolder(path, key)) {
      return VfsEntry.folder(path);
    }
    throw new VfsException.NotFound("There is nothing at " + path + ".");
  }

  /** The object's head, or {@code null} when there is no such key. */
  private HeadObjectResponse head(VfsPath path, String key) throws VfsException {
    try {
      return call(path, () -> s3.headObject(HeadObjectRequest.builder().bucket(bucket).key(key).build()));
    } catch (VfsException.NotFound e) {
      return null;
    }
  }

  /** Whether any object is under the key as a folder. */
  private boolean isFolder(VfsPath path, String key) throws VfsException {
    ListObjectsV2Response r = firstWithEntries(path, dirPrefix(key), 1);
    return !r.contents().isEmpty() || !r.commonPrefixes().isEmpty();
  }

  /** How many empty pages are followed to find out whether a folder exists. */
  private static final int MAX_EMPTY_PAGES = 20;

  /**
   * The first page of a listing that has something under {@code dir}, or the last page when none has. A store may
   * answer a page with nothing and a token; that page says nothing about the folder.
   */
  private ListObjectsV2Response firstWithEntries(VfsPath what, String dir, int max) throws VfsException {
    ListObjectsV2Response r = call(what, () -> s3.listObjectsV2(ListObjectsV2Request.builder().bucket(bucket).prefix(dir)
        .delimiter("/").maxKeys(max).build()));
    for (int pages = 1; r.contents().isEmpty() && r.commonPrefixes().isEmpty() && Boolean.TRUE.equals(r.isTruncated())
        && r.nextContinuationToken() != null && pages < MAX_EMPTY_PAGES; pages++) {
      String token = r.nextContinuationToken();
      r = call(what, () -> s3.listObjectsV2(ListObjectsV2Request.builder().bucket(bucket).prefix(dir)
          .delimiter("/").maxKeys(max).continuationToken(token).build()));
    }
    if (r.contents().isEmpty() && r.commonPrefixes().isEmpty() && Boolean.TRUE.equals(r.isTruncated()) && r.nextContinuationToken() != null) {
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
    return new Scrubbing(call(file, () -> s3.getObject(GetObjectRequest.builder().bucket(bucket).key(key).build())));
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
    if (isFolder(file, key)) {
      throw new VfsException.AlreadyExists("There is a folder at " + file + ".");
    }
    Tracking source = new Tracking(length >= 0 ? new Exact(in, length) : in);
    Path spool = null;
    byte[] memory = null;
    try {
      RequestBody body;
      if (length >= 0 && !overwrite && !conditionalUnsupported && length <= REPLAY_LIMIT) {
        // A create may have to be sent twice (a store that answers 501): keep a small file in memory so it can.
        memory = readExactly(source, (int) length);
        if (source.read() >= 0) {                        // Exact has checked; this only makes the intent plain
          throw new IOException("The stream holds more than the " + length + " bytes that were announced.");
        }
        body = RequestBody.fromBytes(memory);
      } else if (length >= 0) {
        body = RequestBody.fromInputStream(source, length);
      } else {
        spool = Files.createTempFile("vfs-s3-", ".upload");
        Files.copy(new LimitedStream(source, maxObjectSize), spool, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        body = RequestBody.fromFile(spool);
      }
      boolean conditional = !overwrite && !conditionalUnsupported;
      if (!overwrite && conditionalUnsupported && head(file, key) != null) {
        throw new VfsException.AlreadyExists("There is already a file at " + file + ".");
      }
      try {
        put(key, contentType, body, conditional);
      } catch (S3Exception e) {
        if (conditional && notImplemented(e)) {
          // A store without conditional writes: check, then write. A narrow race that the store leaves open.
          conditionalUnsupported = true;
          if (spool == null && memory == null) {
            throw new VfsException.Unavailable("The store does not support conditional creates, and a stream this large cannot be sent twice; try the write again, which checks first.");
          }
          if (head(file, key) != null) {
            throw new VfsException.AlreadyExists("There is already a file at " + file + ".");
          }
          put(key, contentType, memory != null ? RequestBody.fromBytes(memory) : RequestBody.fromFile(spool), false);
        } else {
          throw e;
        }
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
      // 409/412 from the upload is AlreadyExists only when this was a create that must not replace anything.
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
    HeadObjectResponse h = head(file, key);
    return h == null ? VfsEntry.file(file, Math.max(length, 0), java.time.Instant.now())
        : VfsEntry.file(file, h.contentLength() == null ? 0 : h.contentLength(), h.lastModified());
  }

  private static byte[] readExactly(InputStream in, int length) throws IOException {
    byte[] data = new byte[length];
    int done = 0;
    while (done < length) {
      int n = in.read(data, done, length - done);
      if (n < 0) {
        throw new IOException("The data ended after " + done + " of " + length + " bytes.");
      }
      done += n;
    }
    return data;
  }

  private VfsException.Unsupported tooBig() {
    return new VfsException.Unsupported("A file this large cannot be written in one request; the most is " + maxObjectSize + " bytes.");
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
  private final class LimitedStream extends FilterInputStream {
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

  private void put(String key, String contentType, RequestBody body, boolean conditional) {
    PutObjectRequest.Builder req = PutObjectRequest.builder().bucket(bucket).key(key);
    if (contentType != null) {
      req.contentType(contentType);
    }
    if (conditional) {
      req.ifNoneMatch("*");           // a conditional create: the store refuses when the key exists
    }
    s3.putObject(req.build(), body);
  }

  private static boolean notImplemented(S3Exception e) {
    return e.statusCode() == 501 || (e.awsErrorDetails() != null && "NotImplemented".equals(e.awsErrorDetails().errorCode()));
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

  // ------------------------------------------------------------------------------------------------ mkdir, delete

  @Override
  public void mkdir(VfsPath folder) throws VfsException {
    open();
    if (folder.isRoot()) {
      return;
    }
    if (head(folder, key(folder)) != null) {
      throw new VfsException.AlreadyExists("There is a file at " + folder + ".");
    }
    // S3 has no folders: one exists while something is under it, so there is nothing to create.
  }

  @Override
  public void delete(VfsPath path) throws VfsException {
    open();
    if (path.isRoot()) {
      throw new VfsException.InvalidPath("The root cannot be deleted.");
    }
    String key = key(path);
    if (head(path, key) != null) {
      call(path, () -> s3.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(key).build()));
      return;
    }
    String dir = dirPrefix(key);
    ListObjectsV2Response r = firstWithEntries(path, dir, 2);
    boolean other = !r.commonPrefixes().isEmpty() || r.contents().stream().anyMatch(o -> !o.key().equals(dir));
    if (other) {
      throw new VfsException.NotEmpty("The folder " + path + " is not empty.");
    }
    if (r.contents().isEmpty()) {
      throw new VfsException.NotFound("There is nothing at " + path + ".");
    }
    call(path, () -> s3.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(dir).build()));   // an empty folder's marker
  }

  // ------------------------------------------------------------------------------------------------ probe, close

  @Override
  public void probe() throws VfsException {
    open();
    String dir = dirPrefix(prefix.toString());
    call(VfsPath.ROOT, () -> s3.listObjectsV2(ListObjectsV2Request.builder().bucket(bucket).prefix(dir).delimiter("/").maxKeys(1).build()));
  }

  @Override
  public void close() {
    if (closed.compareAndSet(false, true)) {
      try {
        s3.close();
      } catch (RuntimeException e) {
        // closing never throws; the SDK client holds nothing that needs more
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
      throw map(what, e, false);
    }
  }

  /** The one place where the SDK's failures become the library's. Nothing of the SDK's text leaves unscrubbed. */
  private VfsException map(VfsPath what, RuntimeException e, boolean conditionalCreate) {
    if (e instanceof S3Exception s) {
      String code = s.awsErrorDetails() == null ? "" : String.valueOf(s.awsErrorDetails().errorCode());
      int status = s.statusCode();
      if (status == 404) {
        return code.equals("NoSuchBucket") ? new VfsException.NotFound("The bucket does not exist.", VfsException.NotFound.Missing.CONTAINER)
            : new VfsException.NotFound("There is nothing at " + what + ".");
      }
      if (status == 401 || status == 403 || code.equals("ExpiredToken") || code.equals("InvalidToken")
          || code.equals("InvalidAccessKeyId") || code.equals("SignatureDoesNotMatch") || code.equals("AccessDenied")) {
        return scrubber.sanitize(VfsException.AccessDenied::new, e);
      }
      if (status == 412 || status == 409) {
        // Only a create that must not replace anything can mean "already exists"; elsewhere it is a conflict.
        return conditionalCreate ? scrubber.sanitize(VfsException.AlreadyExists::new, e)
            : scrubber.sanitize(VfsException.Unavailable::new, e);
      }
      if (status == 501) {
        return scrubber.sanitize(VfsException.Unsupported::new, e);
      }
      if (status == 408 || status == 429 || status >= 500) {
        return scrubber.sanitize(VfsException.Unavailable::new, e);
      }
      return scrubber.sanitize(VfsException::new, e);
    }
    if (e instanceof SdkClientException c && String.valueOf(c.getMessage()).contains("Unable to load credentials")) {
      return scrubber.sanitize(VfsException.AccessDenied::new, e);
    }
    if (e instanceof SdkClientException || e instanceof UncheckedIOException) {
      return scrubber.sanitize(VfsException.Unavailable::new, e);
    }
    return scrubber.sanitize(VfsException::new, e);
  }
}
