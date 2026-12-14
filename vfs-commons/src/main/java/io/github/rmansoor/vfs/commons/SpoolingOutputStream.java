package io.github.rmansoor.vfs.commons;

import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsPath;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.Cleaner;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.function.Function;

/**
 * The stream that commons-vfs2 gets for writing. commons-vfs2 pushes bytes into an {@link OutputStream}, and a
 * {@link VfsClient} pulls them from an {@link InputStream}, and needs the length to upload efficiently. So the bytes are
 * held until {@link #close()}: in memory up to {@value #MEMORY_LIMIT} bytes, then in a temporary file that only the
 * current user can read, deleted when the stream is closed (or collected). {@link #close()} writes the file, and a
 * failure surfaces from it as an {@link IOException}. A stream that is never closed writes nothing.
 */
final class SpoolingOutputStream extends OutputStream {

  /** Bytes kept in memory before the stream moves to a temporary file. */
  static final int MEMORY_LIMIT = 1024 * 1024;

  private static final Cleaner CLEANER = Cleaner.create();

  /** Holds what must be released, and is what the cleaner runs. */
  private static final class Spool implements Runnable {
    Path file;
    OutputStream fileOut;

    @Override
    public void run() {
      try {
        if (fileOut != null) {
          fileOut.close();
        }
      } catch (IOException ignored) {
        // nothing to do
      }
      if (file != null) {
        try {
          Files.deleteIfExists(file);
        } catch (IOException ignored) {
          // nothing to do
        }
      }
    }
  }

  private final VfsClient client;
  private final VfsPath path;
  private final Function<VfsException, IOException> errors;
  private final int memoryLimit;
  private final Spool spool = new Spool();
  private final Cleaner.Cleanable cleanable;
  private ByteArrayOutputStream memory = new ByteArrayOutputStream();
  private long length;
  private boolean closed;

  SpoolingOutputStream(VfsClient client, VfsPath path, Function<VfsException, IOException> errors) {
    this(client, path, errors, MEMORY_LIMIT);
  }

  SpoolingOutputStream(VfsClient client, VfsPath path, Function<VfsException, IOException> errors, int memoryLimit) {
    this.client = client;
    this.path = path;
    this.errors = errors;
    this.memoryLimit = memoryLimit;
    this.cleanable = CLEANER.register(this, spool);
  }

  /** Whether the content has moved to a temporary file. */
  boolean spilled() {
    return spool.file != null;
  }

  @Override
  public void write(int b) throws IOException {
    write(new byte[] {(byte) b}, 0, 1);
  }

  @Override
  public void write(byte[] b, int off, int len) throws IOException {
    if (closed) {
      throw new IOException("The stream is closed.");
    }
    if (len == 0) {
      return;
    }
    if (memory != null && memory.size() + len > memoryLimit) {
      spill();
    }
    if (memory != null) {
      memory.write(b, off, len);
    } else {
      spool.fileOut.write(b, off, len);
    }
    length += len;
  }

  private void spill() throws IOException {
    // Files.createTempFile makes the file readable by its owner only, where the file system has owners.
    spool.file = Files.createTempFile("vfsc-", ".part");
    spool.fileOut = Files.newOutputStream(spool.file, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
    memory.writeTo(spool.fileOut);
    memory = null;
  }

  @Override
  public void flush() throws IOException {
    if (!closed && spool.fileOut != null) {
      spool.fileOut.flush();
    }
  }

  @Override
  public void close() throws IOException {
    if (closed) {
      return;
    }
    closed = true;
    try {
      if (memory != null) {
        byte[] bytes = memory.toByteArray();
        memory = null;
        upload(new java.io.ByteArrayInputStream(bytes));
      } else {
        spool.fileOut.close();
        spool.fileOut = null;
        try (InputStream in = Files.newInputStream(spool.file)) {
          upload(in);
        }
      }
    } finally {
      cleanable.clean();
    }
  }

  private void upload(InputStream in) throws IOException {
    try {
      client.write(path, in, length, null, true);
    } catch (VfsException e) {
      throw errors.apply(e);
    } catch (IllegalStateException e) {
      throw new VfsFileSystemException(VfsFileSystemException.Kind.UNAVAILABLE, "The connection was closed during the write.");
    }
  }
}
