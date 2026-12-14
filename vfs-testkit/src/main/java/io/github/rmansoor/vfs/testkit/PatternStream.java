package io.github.rmansoor.vfs.testkit;

import java.io.IOException;
import java.io.InputStream;

/**
 * A stream of a given length whose bytes are computed, not stored, so a test can write a file of 100 MB and read it back
 * in constant memory. {@link #verify} checks that another stream has exactly the same bytes.
 */
public final class PatternStream extends InputStream {

  private final long length;
  private final long seed;
  private long position;

  /**
   * Creates the stream.
   *
   * @param length the number of bytes
   * @param seed   a number that changes the pattern
   */
  public PatternStream(long length, long seed) {
    this.length = length;
    this.seed = seed;
  }

  private static byte at(long pos, long seed) {
    return (byte) ((pos ^ (pos >>> 7) ^ (pos >>> 15) ^ seed) * 31);
  }

  @Override
  public int read() {
    return position >= length ? -1 : at(position++, seed) & 0xff;
  }

  @Override
  public int read(byte[] b, int off, int len) {
    if (len == 0) {
      return 0;
    }
    if (position >= length) {
      return -1;
    }
    int n = (int) Math.min(len, length - position);
    for (int i = 0; i < n; i++) {
      b[off + i] = at(position++, seed);
    }
    return n;
  }

  /**
   * Reads a stream to its end and compares it with the pattern.
   *
   * @param in     the stream to check (not closed)
   * @param length the length it must have
   * @param seed   the seed it must have
   * @return {@code null} when it matches, else a sentence that says where it differs
   * @throws IOException when {@code in} fails
   */
  public static String verify(InputStream in, long length, long seed) throws IOException {
    byte[] buf = new byte[64 * 1024];
    long pos = 0;
    int n;
    while ((n = in.read(buf)) >= 0) {
      for (int i = 0; i < n; i++, pos++) {
        if (pos >= length) {
          return "the stream is longer than " + length + " bytes";
        }
        if (buf[i] != at(pos, seed)) {
          return "the byte at offset " + pos + " differs";
        }
      }
    }
    return pos == length ? null : "the stream has " + pos + " bytes, not " + length;
  }
}
