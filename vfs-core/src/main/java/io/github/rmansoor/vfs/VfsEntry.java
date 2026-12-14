package io.github.rmansoor.vfs;

import java.time.Instant;
import java.util.Objects;

/**
 * A file or folder in a listing or a {@link VfsClient#stat} answer.
 *
 * @param path     where it is, relative to the connection's root ({@link VfsPath#ROOT} for the root folder itself)
 * @param kind     file or folder
 * @param size     the size in bytes, or {@link #UNKNOWN_SIZE} for a folder or when the store does not say
 * @param modified when it was last modified, or {@code null} for a folder or when the store does not say
 */
public record VfsEntry(VfsPath path, Kind kind, long size, Instant modified) {

  /** The value of {@link #size()} when there is no size. */
  public static final long UNKNOWN_SIZE = -1;

  /** What an entry is. */
  public enum Kind {
    /** A file (an object). */
    FILE,
    /** A folder (a directory, or a prefix that has entries under it). */
    FOLDER
  }

  /**
   * Checks the parts: a folder has no size.
   *
   * @param path the path
   * @param kind file or folder
   * @param size the size, or UNKNOWN_SIZE
   * @param modified the modified time, or null
   */
  public VfsEntry {
    Objects.requireNonNull(path, "path");
    Objects.requireNonNull(kind, "kind");
    if (size < UNKNOWN_SIZE) {
      throw new IllegalArgumentException("size must be " + UNKNOWN_SIZE + " (unknown) or more");
    }
    if (kind == Kind.FOLDER && size != UNKNOWN_SIZE) {
      throw new IllegalArgumentException("a folder has no size");
    }
  }

  /**
   * A file entry.
   *
   * @param path     the file's path
   * @param size     the size in bytes, or {@link #UNKNOWN_SIZE}
   * @param modified the last modified time, or {@code null}
   * @return the entry
   */
  public static VfsEntry file(VfsPath path, long size, Instant modified) {
    return new VfsEntry(path, Kind.FILE, size, modified);
  }

  /**
   * A folder entry.
   *
   * @param path the folder's path
   * @return the entry
   */
  public static VfsEntry folder(VfsPath path) {
    return new VfsEntry(path, Kind.FOLDER, UNKNOWN_SIZE, null);
  }

  /**
   * The entry's own name, without the folders above it.
   *
   * @return the name; {@code ""} for the root
   */
  public String name() {
    return path.name();
  }

  /**
   * Whether this is a file.
   *
   * @return true for a file
   */
  public boolean isFile() {
    return kind == Kind.FILE;
  }

  /**
   * Whether this is a folder.
   *
   * @return true for a folder
   */
  public boolean isFolder() {
    return kind == Kind.FOLDER;
  }
}
