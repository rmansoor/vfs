package io.github.rmansoor.vfs.commons;

import io.github.rmansoor.vfs.Scrubber;
import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsPath;
import io.github.rmansoor.vfs.VfsProvider;
import java.util.Collection;
import java.util.Optional;
import java.util.function.Function;
import org.apache.commons.vfs2.Capability;
import org.apache.commons.vfs2.FileName;
import org.apache.commons.vfs2.FileObject;
import org.apache.commons.vfs2.FileSystemException;
import org.apache.commons.vfs2.FileSystemOptions;
import org.apache.commons.vfs2.provider.AbstractFileName;
import org.apache.commons.vfs2.provider.AbstractFileSystem;

/**
 * One connection as a commons-vfs2 file system.
 *
 * <p><strong>Life of the client.</strong> The {@link VfsClient} is opened on first use, with the connection and secrets
 * that the {@link VfsConnectionResolver} returns, and closed when this file system is closed (by
 * {@code FileSystemManager.closeFileSystem}, {@code close()} of the manager, or {@link #closeCommunicationLink()}). A
 * file system that is used after it was closed opens a new client, and so asks the resolver again: this is how a host
 * makes a changed secret, or a revoked share, take effect.</p>
 *
 * <p><strong>Secrets.</strong> The secrets map is passed to {@code open} and not kept. What stays is a {@link Scrubber},
 * which holds the secrets and their encoded forms for as long as the client lives, to clean the text of every error
 * once more before it leaves.</p>
 *
 * <p><strong>Threads.</strong> The client is opened under a lock, once, however many threads arrive together, and then
 * shared: {@link VfsClient} allows that. commons-vfs2's own rules for file objects apply on top (a
 * {@code FileObject} has cached state and is not for several threads at once; resolve one per thread).</p>
 */
public final class VfsFileSystem extends AbstractFileSystem {

  private final String connectionName;
  private final VfsConnectionResolver resolver;
  private final Function<String, Optional<VfsProvider>> providers;
  private final Object lock = new Object();
  private volatile VfsClient client;
  private volatile Scrubber scrubber = Scrubber.NONE;

  VfsFileSystem(AbstractFileName rootName, FileSystemOptions options, VfsConnectionResolver resolver,
                Function<String, Optional<VfsProvider>> providers) {
    super(rootName, null, options);
    this.connectionName = ((VfsFileName) rootName).connection();
    this.resolver = resolver;
    this.providers = providers;
  }

  /**
   * Checks that the connection works: it opens the client if needed and lists the root with the connection's
   * credentials (see {@link VfsClient#probe()}). Use it for a "Test connection" button.
   *
   * @throws FileSystemException a {@link VfsFileSystemException} with the kind of the problem
   */
  public void probe() throws FileSystemException {
    call(getRootName(), "Cannot reach the connection", c -> {
      c.probe();
      return null;
    });
  }

  /**
   * Whether a client is open now (it opens on first use).
   *
   * @return true when the file system holds an open client
   */
  public boolean hasOpenClient() {
    return client != null;
  }

  @Override
  protected void addCapabilities(Collection<Capability> caps) {
    caps.add(Capability.CREATE);
    caps.add(Capability.DELETE);
    caps.add(Capability.GET_TYPE);
    caps.add(Capability.GET_LAST_MODIFIED);
    caps.add(Capability.LIST_CHILDREN);
    caps.add(Capability.READ_CONTENT);
    caps.add(Capability.WRITE_CONTENT);
    caps.add(Capability.URI);
  }

  @Override
  protected FileObject createFile(AbstractFileName name) throws Exception {
    // The second place where a path is checked: whatever way a name was made (a URI, a relative name resolved
    // against another file, a listing), a file object exists only for a path that VfsPath accepts.
    VfsPath path = VfsFileNameParser.toVfsPath(name.getPath());
    return new VfsFileObject(name, this, path);
  }

  @Override
  protected void doCloseCommunicationLink() {
    VfsClient old;
    synchronized (lock) {
      old = client;
      client = null;
      scrubber = Scrubber.NONE;
    }
    if (old != null) {
      old.close();
    }
  }

  /** The open client; opens it on first use. */
  VfsClient client() throws FileSystemException {
    VfsClient c = client;
    if (c != null) {
      return c;
    }
    synchronized (lock) {
      if (client != null) {
        return client;
      }
      ResolvedConnection resolved;
      FileSystemOptions options = getFileSystemOptions() == null ? new FileSystemOptions() : getFileSystemOptions();
      try {
        resolved = resolver.resolve(connectionName, options);
      } catch (VfsException e) {
        throw new VfsFileSystemException(VfsFileSystemException.kindOf(e), "Cannot open the connection: " + e.getMessage());
      } catch (RuntimeException e) {
        // A host's own bug: its message may hold anything, so only its type is reported.
        throw new VfsFileSystemException(VfsFileSystemException.Kind.UNAVAILABLE,
            "Cannot open the connection: the connection resolver failed (" + e.getClass().getSimpleName() + ").");
      }
      if (resolved == null) {
        throw new VfsFileSystemException(VfsFileSystemException.Kind.NOT_FOUND, "Cannot open the connection: there is no such connection.");
      }
      Scrubber s = Scrubber.of(resolved.secrets());
      VfsProvider provider = providers.apply(resolved.connection().type()).orElse(null);
      if (provider == null) {
        throw new VfsFileSystemException(VfsFileSystemException.Kind.UNSUPPORTED,
            "Cannot open the connection: there is no provider of type '" + resolved.connection().type() + "'.");
      }
      try {
        c = provider.open(resolved.connection(), resolved.secrets());
      } catch (VfsException e) {
        throw new VfsFileSystemException(VfsFileSystemException.kindOf(e), "Cannot open the connection: " + s.scrub(e.getMessage()));
      } catch (IllegalArgumentException e) {
        throw new VfsFileSystemException(VfsFileSystemException.Kind.INVALID_PATH,
            "Cannot open the connection: " + s.scrub(e.getMessage()));
      } catch (RuntimeException e) {
        throw new VfsFileSystemException(VfsFileSystemException.Kind.UNAVAILABLE, "Cannot open the connection: " + s.describe(e));
      }
      scrubber = s;
      client = c;
      return c;
    }
  }

  /** An operation on the client. */
  @FunctionalInterface
  interface ClientOp<T> {
    T run(VfsClient client) throws VfsException;
  }

  /**
   * Runs an operation and turns every failure into a {@link VfsFileSystemException} without a secret.
   *
   * @param name   the file, for the message
   * @param action what is being done, for the message ("Cannot read")
   * @param op     the operation
   */
  <T> T call(FileName name, String action, ClientOp<T> op) throws FileSystemException {
    VfsClient c = client();
    try {
      return op.run(c);
    } catch (VfsException e) {
      throw fail(name, action, e);
    } catch (IllegalStateException e) {
      throw new VfsFileSystemException(VfsFileSystemException.Kind.UNAVAILABLE, action + " \"" + name.getFriendlyURI() + "\": the connection was closed.");
    } catch (RuntimeException e) {
      throw new VfsFileSystemException(VfsFileSystemException.Kind.UNAVAILABLE,
          action + " \"" + name.getFriendlyURI() + "\": " + scrubber.describe(e));
    }
  }

  /** The commons-vfs2 exception for an error of the client: same kind, text scrubbed once more, no cause. */
  VfsFileSystemException fail(FileName name, String action, VfsException e) {
    return new VfsFileSystemException(VfsFileSystemException.kindOf(e),
        action + " \"" + name.getFriendlyURI() + "\": " + scrubber.scrub(e.getMessage()));
  }
}
