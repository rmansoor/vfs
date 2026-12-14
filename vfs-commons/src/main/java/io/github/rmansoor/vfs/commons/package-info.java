/**
 * A commons-vfs2 file provider for VFS connections: any {@link io.github.rmansoor.vfs.VfsProvider} becomes a file
 * system under the scheme {@code vfsc}, as {@code vfsc://<connection>/<path>}.
 *
 * <p>The host registers {@link io.github.rmansoor.vfs.commons.VfsConnectionFileProvider} with its
 * {@code FileSystemManager} and supplies a {@link io.github.rmansoor.vfs.commons.VfsConnectionResolver}, which turns a
 * connection name into a connection and its secrets. This module never stores a secret. See {@code docs/HOSTING.md}.</p>
 */
package io.github.rmansoor.vfs.commons;
