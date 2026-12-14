package io.github.rmansoor.vfs;

/**
 * Something a provider can do beyond the basic operations, so that a host can adapt (for example a screen can hide
 * "New folder" for a prefix-based store). The basic operations work on every provider and are not listed here.
 */
public enum Capability {

  /**
   * Folders exist as objects of their own, so an empty folder persists. Without this capability (an object store)
   * a folder exists only while something is stored under it, and {@link VfsClient#mkdir} may do nothing.
   */
  NATIVE_FOLDERS,

  /**
   * {@link VfsClient#write} with {@code overwrite = false} is atomic on the server: of two concurrent creators
   * exactly one succeeds. Without this capability the refusal to overwrite is best effort (a check followed by a
   * write), which a concurrent writer can beat.
   */
  CONDITIONAL_CREATE,

  /** {@link VfsClient#copy} copies inside the store without moving the data through the caller. */
  SERVER_COPY
}
