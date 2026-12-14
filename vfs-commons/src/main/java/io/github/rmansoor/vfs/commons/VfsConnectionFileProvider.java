package io.github.rmansoor.vfs.commons;

import io.github.rmansoor.vfs.VfsProvider;
import io.github.rmansoor.vfs.VfsProviders;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import org.apache.commons.vfs2.Capability;
import org.apache.commons.vfs2.FileSystem;
import org.apache.commons.vfs2.FileSystemException;
import org.apache.commons.vfs2.FileSystemOptions;
import org.apache.commons.vfs2.provider.AbstractFileName;
import org.apache.commons.vfs2.provider.AbstractOriginatingFileProvider;

/**
 * A commons-vfs2 file provider for {@code vfsc://<connection>/<path>}: the connection named in the URI, whatever its
 * storage ({@code VfsProvider}), appears as a file system. Register it with a manager:
 *
 * <pre>{@code
 * DefaultFileSystemManager manager = new DefaultFileSystemManager();
 * manager.addProvider(VfsUris.SCHEME, new VfsConnectionFileProvider(resolver));
 * manager.init();
 * FileObject file = manager.resolveFile(VfsUris.of("reports", VfsPath.of("2026/q1.csv")), options);
 * }</pre>
 *
 * <p><strong>What it offers.</strong> Types, listing, reading, writing (replacing the file, never appending), creating
 * folders, deleting files and empty folders, size and modification time. Not offered: rename and move (use copy and
 * delete), attributes, random access, and listeners. Writing keeps the bytes until the stream is closed, then
 * uploads them in one call; see {@link VfsFileSystem}. The adapter cannot ask for an atomic create ("only if the file
 * does not exist"): use the {@link io.github.rmansoor.vfs.VfsClient} for that.</p>
 *
 * <p><strong>Paths.</strong> A name is the connection's name (percent-encoded in the URI, see {@link VfsUris}) and a
 * path that {@link io.github.rmansoor.vfs.VfsPath} accepts. Anything else is refused when the URI is parsed, and
 * again when a file object is made, with {@link VfsFileSystemException.Kind#INVALID_PATH}: {@code ..} that leaves the
 * root, encodings ({@code %2e%2e}, {@code %252e}), {@code ${variables}}, backslashes, control characters, and the rest
 * of the {@code VfsPath} rules. A path cannot leave the connection's root.</p>
 *
 * <p><strong>Secrets.</strong> None are kept here or put into a URI. The {@link VfsConnectionResolver} gives them to the
 * file system when it opens the client (see {@link VfsFileSystem}).</p>
 *
 * <p>The provider is thread-safe, as commons-vfs2 requires of its providers.</p>
 */
public final class VfsConnectionFileProvider extends AbstractOriginatingFileProvider {

  private static final Collection<Capability> CAPABILITIES = List.of(
      Capability.CREATE, Capability.DELETE, Capability.GET_TYPE, Capability.GET_LAST_MODIFIED, Capability.LIST_CHILDREN,
      Capability.READ_CONTENT, Capability.WRITE_CONTENT, Capability.URI);

  private final VfsConnectionResolver resolver;
  private final Function<String, Optional<VfsProvider>> providers;

  /**
   * A provider that finds the storage providers with {@code ServiceLoader} ({@link VfsProviders#of}).
   *
   * @param resolver the host's connections
   */
  public VfsConnectionFileProvider(VfsConnectionResolver resolver) {
    this(resolver, VfsProviders::of);
  }

  /**
   * A provider with its own lookup of storage providers, for a host that keeps them in a class loader of its own
   * (see {@link VfsProviders#load}).
   *
   * @param resolver  the host's connections
   * @param providers finds the {@link VfsProvider} for a connection's type
   */
  public VfsConnectionFileProvider(VfsConnectionResolver resolver, Function<String, Optional<VfsProvider>> providers) {
    this.resolver = Objects.requireNonNull(resolver, "resolver");
    this.providers = Objects.requireNonNull(providers, "providers");
    setFileNameParser(new VfsFileNameParser());
  }

  @Override
  protected FileSystem doCreateFileSystem(org.apache.commons.vfs2.FileName rootName, FileSystemOptions options) throws FileSystemException {
    return new VfsFileSystem((AbstractFileName) rootName, options, resolver, providers);
  }

  /**
   * Finds a file by URI. commons-vfs2's own version wraps a URI that cannot be parsed in a message that quotes the whole
   * URI; this one lets the parser's error through, which says what is wrong and does not repeat the URI (a URI that someone
   * built carelessly may hold anything, even a password).
   */
  @Override
  public org.apache.commons.vfs2.FileObject findFile(org.apache.commons.vfs2.FileObject baseFile, String uri, FileSystemOptions options)
      throws FileSystemException {
    org.apache.commons.vfs2.FileName name = parseUri(baseFile != null ? baseFile.getName() : null, uri);
    return findFile(name, options);
  }

  @Override
  public Collection<Capability> getCapabilities() {
    return CAPABILITIES;
  }
}
