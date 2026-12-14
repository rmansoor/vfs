package io.github.rmansoor.vfs;

import java.io.InputStream;

/**
 * A connection to one storage service, opened by {@link VfsProvider#open}. Every path is a {@link VfsPath}, relative
 * to the connection's root, and a client never touches anything outside that root: a provider that hands the store a
 * key built from a {@link VfsPath} and the connection's prefix cannot leave it, because a {@link VfsPath} cannot.
 *
 * <p><strong>Threading.</strong> A client may be used by several threads at once. Streams it returns or takes are
 * not shared: each belongs to the thread using it. After {@link #close()}, calls throw
 * {@link IllegalStateException}.</p>
 *
 * <p><strong>Errors.</strong> Every operation throws {@link VfsException} subclasses only (plus
 * {@link IllegalArgumentException} for programming errors, such as a malformed page token). See {@link VfsException}.
 * </p>
 *
 * <p><strong>Folders.</strong> Stores differ. With {@link Capability#NATIVE_FOLDERS} a folder is an object and an
 * empty folder persists; without it a folder exists exactly while something is under it. The methods below say
 * what stays the same.</p>
 *
 * <p>The client checks nothing about <em>who</em> is asking. The host does that before it calls (see
 * {@code docs/DESIGN.md}).</p>
 */
public interface VfsClient extends AutoCloseable {

  /**
   * Lists the entries directly inside a folder, one page at a time.
   *
   * @param folder    the folder; {@link VfsPath#ROOT} for the connection's root
   * @param glob      a name filter for files (see {@link NameFilter}), or {@code null} for all; folders are always
   *                  listed, so a user can go down into them
   * @param limit     the most entries to return; zero or less, or more than {@link Page#MAX_LIMIT}, means
   *                  {@link Page#MAX_LIMIT}
   * @param pageToken {@code null} for the first page, else the {@link Page#nextToken()} of the previous page
   * @return the page; entries are ordered by name, each once
   * @throws VfsException.NotFound when the folder does not exist, or is a file
   * @throws VfsException          for other failures
   * @throws IllegalArgumentException when the token is not one this client handed out
   */
  Page list(VfsPath folder, String glob, int limit, String pageToken) throws VfsException;

  /**
   * Describes one file or folder.
   *
   * @param path the path; {@link VfsPath#ROOT} describes the root folder
   * @return its entry
   * @throws VfsException.NotFound when there is nothing at the path
   * @throws VfsException          for other failures
   */
  VfsEntry stat(VfsPath path) throws VfsException;

  /**
   * Opens a file for reading. The caller closes the stream.
   *
   * @param file the file
   * @return the content, from the start
   * @throws VfsException.NotFound  when there is no such file, or the path is a folder
   * @throws VfsException           for other failures
   * @throws VfsException.InvalidPath when the path is the root
   */
  InputStream read(VfsPath file) throws VfsException;

  /**
   * Writes a file. Missing folders above it are created. Without {@code overwrite}, an existing file is never
   * replaced: this is atomic when the provider has {@link Capability#CONDITIONAL_CREATE} and best effort otherwise.
   * Whether a failed write leaves a partial file is the store's behaviour: object stores publish the object only when
   * the upload is complete.
   *
   * @param file        the file
   * @param in          the content; read to its end and not closed
   * @param length      the number of bytes in {@code in}, or {@code -1} when not known (some providers then buffer)
   * @param contentType a media type such as {@code text/csv}, or {@code null} for the store's default
   * @param overwrite   whether to replace an existing file
   * @return the entry as stored
   * @throws VfsException.AlreadyExists when a file is there and {@code overwrite} is false, or a folder is there
   * @throws VfsException.Unsupported   when the content is larger than {@link VfsProvider#maxObjectSize()}
   * @throws VfsException.InvalidPath   when the path is the root
   * @throws VfsException               for other failures, including a failing {@code in} (an {@code IOException}
   *                                    from it is wrapped as {@link VfsException.Unavailable})
   */
  VfsEntry write(VfsPath file, InputStream in, long length, String contentType, boolean overwrite) throws VfsException;

  /**
   * Creates a folder, and the folders above it. Doing it for a folder that exists is not an error. With
   * {@link Capability#NATIVE_FOLDERS} missing, this may do nothing, and the folder exists once a file is put in it.
   *
   * @param folder the folder
   * @throws VfsException.AlreadyExists when a file is at the path
   * @throws VfsException               for other failures
   */
  void mkdir(VfsPath folder) throws VfsException;

  /**
   * Deletes a file, or an empty folder. This is not recursive.
   *
   * @param path the file or folder; not the root
   * @throws VfsException.NotFound    when there is nothing at the path
   * @throws VfsException.NotEmpty    when the path is a folder with entries in it
   * @throws VfsException.InvalidPath when the path is the root
   * @throws VfsException             for other failures
   */
  void delete(VfsPath path) throws VfsException;

  /**
   * Copies a file inside the store, when the provider has {@link Capability#SERVER_COPY}.
   *
   * @param from      the file to copy
   * @param to        where to put the copy
   * @param overwrite whether to replace an existing file
   * @throws VfsException.Unsupported without {@link Capability#SERVER_COPY} (the default)
   * @throws VfsException             for other failures, with the errors of {@link #read} and {@link #write}
   */
  default void copy(VfsPath from, VfsPath to, boolean overwrite) throws VfsException {
    throw new VfsException.Unsupported("This storage cannot copy inside the store.");
  }

  /**
   * Whether something is at the path.
   *
   * @param path the path
   * @return true for a file or folder
   * @throws VfsException for failures other than not being found
   */
  default boolean exists(VfsPath path) throws VfsException {
    try {
      stat(path);
      return true;
    } catch (VfsException.NotFound e) {
      return false;
    }
  }

  /**
   * Checks that the connection works: the root can be listed with these credentials. Use it for a "Test connection"
   * button.
   *
   * @throws VfsException.AccessDenied when the credentials are refused
   * @throws VfsException.NotFound     when the bucket, container or prefix does not exist
   * @throws VfsException.Unavailable  when the store cannot be reached
   * @throws VfsException              for other failures
   */
  void probe() throws VfsException;

  /** Releases what the client holds (connections, threads). Calling it again does nothing. Never throws. */
  @Override
  void close();
}
