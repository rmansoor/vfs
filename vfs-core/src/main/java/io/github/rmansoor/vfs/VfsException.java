package io.github.rmansoor.vfs;

/**
 * The error every VFS operation throws. The subclasses name what went wrong, so a host can answer without parsing
 * messages.
 *
 * <p><strong>A message never carries a secret.</strong> Providers build messages from their own text, and run any text
 * that comes from a vendor SDK or a server through a {@link Scrubber} first (see {@link Scrubber#sanitize}). Hosts may
 * therefore show or log {@link #getMessage()}. They should still not log a cause they got from elsewhere.</p>
 */
public class VfsException extends Exception {

  private static final long serialVersionUID = 1L;

  /**
   * An error with a message.
   *
   * @param message what went wrong, free of secrets
   */
  public VfsException(String message) {
    super(message);
  }

  /**
   * An error with a message and a cause. The cause must not hold a secret in its own message or in its causes: pass
   * {@link Scrubber#sanitize} output, not a raw vendor exception, when the cause may.
   *
   * @param message what went wrong, free of secrets
   * @param cause   the underlying error, free of secrets
   */
  public VfsException(String message, Throwable cause) {
    super(message, cause);
  }

  /**
   * The file or folder (or the connection's root) does not exist. {@link #missing()} says which: something under the
   * root, or the bucket or container itself. Callers decide by it, never by the message.
   */
  public static final class NotFound extends VfsException {
    private static final long serialVersionUID = 1L;

    /** What is missing. */
    public enum Missing {
      /** A file or folder under the connection's root: a write may still create it. */
      PATH,
      /**
       * The connection's bucket or container (for a local connection, its folder or root folder): nothing written
       * through the connection can create it.
       */
      CONTAINER
    }

    /** What is missing. */
    private final Missing missing;

    /**
     * Creates the error for a missing file or folder ({@link Missing#PATH}).
     *
     * @param message what was not found, free of secrets
     */
    public NotFound(String message) {
      this(message, Missing.PATH);
    }

    /**
     * Creates the error.
     *
     * @param message what was not found, free of secrets
     * @param missing what is missing
     */
    public NotFound(String message, Missing missing) {
      super(message);
      this.missing = java.util.Objects.requireNonNull(missing, "missing");
    }

    /**
     * Creates the error for a missing file or folder ({@link Missing#PATH}), with a cause.
     *
     * @param message what was not found, free of secrets
     * @param cause   the underlying error, free of secrets
     */
    public NotFound(String message, Throwable cause) {
      super(message, cause);
      this.missing = Missing.PATH;
    }

    /**
     * What is missing: a path under the root, or the bucket or container.
     *
     * @return what is missing
     */
    public Missing missing() {
      return missing;
    }
  }

  /**
   * The target exists and the call must not replace it: a write with {@code overwrite = false}, or a write over a
   * folder, or a folder created where a file is.
   */
  public static final class AlreadyExists extends VfsException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error.
     *
     * @param message what exists, free of secrets
     */
    public AlreadyExists(String message) {
      super(message);
    }

    /**
     * Creates the error with a cause.
     *
     * @param message what exists, free of secrets
     * @param cause   the underlying error, free of secrets
     */
    public AlreadyExists(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /**
   * The storage service refused the credentials or the credentials may not do this (wrong password, expired token,
   * missing role). This is the service's answer, not the host's own permission check.
   */
  public static final class AccessDenied extends VfsException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error.
     *
     * @param message why access was refused, free of secrets
     */
    public AccessDenied(String message) {
      super(message);
    }

    /**
     * Creates the error with a cause.
     *
     * @param message why access was refused, free of secrets
     * @param cause   the underlying error, free of secrets
     */
    public AccessDenied(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /**
   * The provider or store cannot do this (see {@link Capability}), or the call is not allowed there: for example
   * {@link VfsClient#copy} on a provider without {@link Capability#SERVER_COPY}, or a file over the store's maximum
   * object size.
   */
  public static final class Unsupported extends VfsException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error.
     *
     * @param message what is not supported, free of secrets
     */
    public Unsupported(String message) {
      super(message);
    }

    /**
     * Creates the error with a cause.
     *
     * @param message what is not supported, free of secrets
     * @param cause   the underlying error, free of secrets
     */
    public Unsupported(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /**
   * The store could not be reached or failed: no network, a timeout, a server error, throttling. The same call may
   * work later.
   */
  public static final class Unavailable extends VfsException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error.
     *
     * @param message what failed, free of secrets
     */
    public Unavailable(String message) {
      super(message);
    }

    /**
     * Creates the error with a cause.
     *
     * @param message what failed, free of secrets
     * @param cause   the underlying error, free of secrets
     */
    public Unavailable(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /**
   * A path or file name breaks the rules of {@link VfsPath}. Nothing was sent to the store. Providers also throw it
   * when a path is valid in general but not here (for example, the operation needs a file and the path is the root).
   */
  public static final class InvalidPath extends VfsException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error.
     *
     * @param message why the path is refused
     */
    public InvalidPath(String message) {
      super(message);
    }
  }

  /** A folder cannot be deleted because it still holds files or folders. {@link VfsClient#delete} is not recursive. */
  public static final class NotEmpty extends VfsException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the error.
     *
     * @param message which folder is not empty, free of secrets
     */
    public NotEmpty(String message) {
      super(message);
    }
  }
}
