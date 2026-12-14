package io.github.rmansoor.vfs.commons;

import io.github.rmansoor.vfs.VfsException;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import org.apache.commons.vfs2.FileSystemException;

/**
 * The commons-vfs2 exception for a {@link VfsException}. It keeps the {@linkplain #kind() kind} of the error, so a
 * caller can still answer "not found" or "access denied" without reading text, and its message never holds a secret.
 *
 * <p>commons-vfs2 often wraps what a file system throws in a {@code FileSystemException} of its own ("Could not read
 * the contents of ..."). Use {@link #find(Throwable)} to get this exception out of such a chain.</p>
 *
 * <p>There is no cause: the original {@link VfsException} is not kept, so nothing that it carried reaches a log
 * through this exception.</p>
 */
public final class VfsFileSystemException extends FileSystemException {

  private static final long serialVersionUID = 1L;

  /** What went wrong, in the terms of {@link VfsException}. */
  public enum Kind {
    /** {@link VfsException.NotFound}. */
    NOT_FOUND,
    /** {@link VfsException.AlreadyExists}. */
    ALREADY_EXISTS,
    /** {@link VfsException.AccessDenied}. */
    ACCESS_DENIED,
    /** {@link VfsException.Unsupported}. */
    UNSUPPORTED,
    /** {@link VfsException.Unavailable}. */
    UNAVAILABLE,
    /** {@link VfsException.InvalidPath}. */
    INVALID_PATH,
    /** {@link VfsException.NotEmpty}. */
    NOT_EMPTY,
    /** Any other {@link VfsException}. */
    OTHER
  }

  /** What went wrong. */
  private final Kind kind;

  /** The message, free of secrets. */
  private final String text;

  /**
   * Creates the exception.
   *
   * @param kind what went wrong
   * @param text a message free of secrets
   */
  public VfsFileSystemException(Kind kind, String text) {
    super("vfs.vfsc/" + Objects.requireNonNull(kind, "kind").name().toLowerCase(java.util.Locale.ROOT));
    this.kind = kind;
    this.text = Objects.requireNonNull(text, "text");
  }

  /**
   * What went wrong.
   *
   * @return the kind
   */
  public Kind kind() {
    return kind;
  }

  /**
   * The message, in plain English (commons-vfs2 would look the code up in a message file).
   *
   * @return the message
   */
  @Override
  public String getMessage() {
    return text;
  }

  /**
   * The kind that a {@link VfsException} belongs to.
   *
   * @param e the error
   * @return its kind
   */
  public static Kind kindOf(VfsException e) {
    if (e instanceof VfsException.NotFound) {
      return Kind.NOT_FOUND;
    } else if (e instanceof VfsException.AlreadyExists) {
      return Kind.ALREADY_EXISTS;
    } else if (e instanceof VfsException.AccessDenied) {
      return Kind.ACCESS_DENIED;
    } else if (e instanceof VfsException.Unsupported) {
      return Kind.UNSUPPORTED;
    } else if (e instanceof VfsException.Unavailable) {
      return Kind.UNAVAILABLE;
    } else if (e instanceof VfsException.InvalidPath) {
      return Kind.INVALID_PATH;
    } else if (e instanceof VfsException.NotEmpty) {
      return Kind.NOT_EMPTY;
    }
    return Kind.OTHER;
  }

  /**
   * The {@link VfsException} for this kind, with this message. The stack trace is the one of this exception.
   *
   * @return the equivalent error
   */
  public VfsException asVfsException() {
    VfsException e = switch (kind) {
      case NOT_FOUND -> new VfsException.NotFound(text);
      case ALREADY_EXISTS -> new VfsException.AlreadyExists(text);
      case ACCESS_DENIED -> new VfsException.AccessDenied(text);
      case UNSUPPORTED -> new VfsException.Unsupported(text);
      case UNAVAILABLE -> new VfsException.Unavailable(text);
      case INVALID_PATH -> new VfsException.InvalidPath(text);
      case NOT_EMPTY -> new VfsException.NotEmpty(text);
      case OTHER -> new VfsException(text);
    };
    e.setStackTrace(getStackTrace());
    return e;
  }

  /**
   * Looks for this exception in an exception and its causes.
   *
   * @param t an exception from commons-vfs2
   * @return the first {@code VfsFileSystemException} in the chain, or {@code null}
   */
  public static VfsFileSystemException find(Throwable t) {
    Set<Throwable> seen = new HashSet<>();
    for (Throwable c = t; c != null && seen.add(c); c = c.getCause()) {
      if (c instanceof VfsFileSystemException v) {
        return v;
      }
    }
    return null;
  }
}
