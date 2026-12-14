package io.github.rmansoor.vfs.commons;

import io.github.rmansoor.vfs.VfsException;
import org.apache.commons.vfs2.FileSystemOptions;

/**
 * Turns the connection name in a {@code vfsc://<connection>/...} URI into a connection and its secrets. The host
 * writes it: it owns the connections, stores their secrets, and decides who may use them. The library never stores a
 * secret.
 *
 * <p><strong>When it is called.</strong> Once for each file system that commons-vfs2 creates, on the first use of that
 * file system (not when a file is resolved), and again after the file system was closed and is used anew. commons-vfs2
 * keeps one file system for each pair of root URI and {@link FileSystemOptions}, so a host that serves several users
 * puts the acting user (or anything else that must not be shared) into the options, and gets one file system, and one
 * call, for each.</p>
 *
 * <p><strong>What it must do.</strong> Check that the caller (known from the options, or from the thread) may use the
 * connection, throw {@link VfsException.AccessDenied} if not and {@link VfsException.NotFound} for a name that does not
 * exist, and unseal the secrets only now. The result of a call is used for as long as the file system stays open,
 * and not checked again, so a host that must stop access at once closes the file system (see {@code docs/HOSTING.md}).
 * </p>
 *
 * <p>Implementations must be thread-safe, and must not put a secret in an exception message.</p>
 */
@FunctionalInterface
public interface VfsConnectionResolver {

  /**
   * Finds a connection.
   *
   * @param name    the connection's name, as the host knows it (decoded: it may contain spaces and any Unicode)
   * @param options the options of the file system being created; never {@code null}
   * @return the connection and its secrets
   * @throws VfsException.NotFound     when there is no such connection
   * @throws VfsException.AccessDenied when the caller may not use it
   * @throws VfsException              for other failures
   */
  ResolvedConnection resolve(String name, FileSystemOptions options) throws VfsException;
}
