/**
 * The VFS connections API: how a host (a Helix plugin, a PDI plugin or plain Java) reads and writes files in a
 * storage service through one interface, whatever the service.
 *
 * <p>A <em>provider</em> ({@link io.github.rmansoor.vfs.VfsProvider}) describes one kind of storage and opens
 * <em>clients</em> ({@link io.github.rmansoor.vfs.VfsClient}) for a <em>connection</em>
 * ({@link io.github.rmansoor.vfs.VfsConnection}). Every path a client receives is a
 * {@link io.github.rmansoor.vfs.VfsPath}: relative to the connection's root and unable to leave it. Providers are
 * found with {@link io.github.rmansoor.vfs.VfsProviders}.</p>
 *
 * <p>The library stores no secrets and knows nothing about users, roles or permissions; the host owns both. See
 * {@code docs/DESIGN.md} in the repository.</p>
 */
package io.github.rmansoor.vfs;
