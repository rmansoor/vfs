package io.github.rmansoor.vfs.commons;

import io.github.rmansoor.vfs.Capability;
import io.github.rmansoor.vfs.NameFilter;
import io.github.rmansoor.vfs.Page;
import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsEntry;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsField;
import io.github.rmansoor.vfs.VfsPath;
import io.github.rmansoor.vfs.VfsPreset;
import io.github.rmansoor.vfs.VfsProvider;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import org.apache.commons.vfs2.CacheStrategy;
import org.apache.commons.vfs2.FileObject;
import org.apache.commons.vfs2.FileSystemException;
import org.apache.commons.vfs2.FileSystemOptions;
import org.apache.commons.vfs2.FileType;
import org.apache.commons.vfs2.cache.SoftRefFilesCache;
import org.apache.commons.vfs2.impl.DefaultFileSystemManager;

/**
 * A {@link VfsProvider} <em>through</em> the commons-vfs2 adapter: its clients speak commons-vfs2's API to a
 * {@code vfsc://} file system, which speaks to the real provider. The contract kit runs against it, so what a provider
 * passes directly it must also pass through {@code vfs-commons}.
 *
 * <p>It translates commons-vfs2's behaviour into the {@link VfsClient} contract the way a host would: an operation that
 * commons-vfs2 does not offer is answered as the contract says (no atomic create, so
 * {@link Capability#CONDITIONAL_CREATE} is not declared; no server-side copy), and an error that the adapter raised is
 * turned back into the {@link VfsException} of its kind. Nothing here hides a defect of the adapter: every byte,
 * name, size and error passes through the adapter's own code.</p>
 *
 * <p>Test code only; it is in the test jar of {@code vfs-commons} for {@code vfs-local} to use.</p>
 */
public final class CommonsBridgeProvider implements VfsProvider {

  private final VfsProvider underlying;

  /**
   * A bridge over a provider.
   *
   * @param underlying the provider that the adapter opens
   */
  public CommonsBridgeProvider(VfsProvider underlying) {
    this.underlying = underlying;
  }

  @Override
  public String type() {
    return underlying.type();
  }

  @Override
  public String label() {
    return underlying.label() + " (through commons-vfs2)";
  }

  @Override
  public List<VfsField> fields() {
    return underlying.fields();
  }

  @Override
  public List<String> authMethods() {
    return underlying.authMethods();
  }

  @Override
  public List<VfsPreset> presets() {
    return underlying.presets();
  }

  @Override
  public Set<Capability> capabilities() {
    Set<Capability> out = EnumSet.noneOf(Capability.class);
    out.addAll(underlying.capabilities());
    out.remove(Capability.CONDITIONAL_CREATE);
    out.remove(Capability.SERVER_COPY);
    return out;
  }

  @Override
  public OptionalLong maxObjectSize() {
    return underlying.maxObjectSize();
  }

  @Override
  public List<String> problems(VfsConnection connection, Map<String, String> secrets) {
    return underlying.problems(connection, secrets);
  }

  @Override
  public VfsClient open(VfsConnection connection, Map<String, String> secrets) throws VfsException {
    if (!type().equals(connection.type())) {
      throw new IllegalArgumentException("not a connection of type " + type());
    }
    try {
      DefaultFileSystemManager manager = new DefaultFileSystemManager();
      manager.setFilesCache(new SoftRefFilesCache());
      manager.setCacheStrategy(CacheStrategy.ON_RESOLVE);
      VfsConnectionResolver resolver = (name, options) -> {
        if (!name.equals(connection.name())) {
          throw new VfsException.NotFound("There is no such connection.");
        }
        return new ResolvedConnection(connection, secrets);
      };
      manager.addProvider(VfsUris.SCHEME, new VfsConnectionFileProvider(resolver, t -> t.equals(underlying.type()) ? Optional.of(underlying) : Optional.empty()));
      manager.init();
      return new Client(manager, connection.name());
    } catch (FileSystemException e) {
      throw new VfsException.Unavailable("Cannot set up commons-vfs2: " + e.getMessage());
    }
  }

  private static final class Client implements VfsClient {
    private final DefaultFileSystemManager manager;
    private final String name;
    private final FileSystemOptions options = new FileSystemOptions();
    private volatile boolean closed;

    Client(DefaultFileSystemManager manager, String name) {
      this.manager = manager;
      this.name = name;
    }

    private void check() {
      if (closed) {
        throw new IllegalStateException("The client is closed.");
      }
    }

    private FileObject file(VfsPath p) throws VfsException {
      check();
      try {
        FileObject fo = manager.resolveFile(VfsUris.of(name, p), options);
        fo.refresh();
        return fo;
      } catch (FileSystemException e) {
        throw map(e);
      }
    }

    /** The error of a commons-vfs2 exception: the adapter's kind if it raised one, else a plain one. */
    private static VfsException map(Throwable e) {
      VfsFileSystemException v = VfsFileSystemException.find(e);
      if (v != null) {
        return v.asVfsException();
      }
      return new VfsException.Unavailable(String.valueOf(e.getMessage()));
    }

    private VfsEntry entryOf(VfsPath p, FileObject fo) throws VfsException {
      try {
        if (!fo.exists()) {
          throw new VfsException.NotFound("There is nothing at that path.");
        }
        if (fo.getType() == FileType.FOLDER) {
          return VfsEntry.folder(p);
        }
        return VfsEntry.file(p, fo.getContent().getSize(), Instant.ofEpochMilli(fo.getContent().getLastModifiedTime()));
      } catch (FileSystemException e) {
        throw map(e);
      }
    }

    @Override
    public Page list(VfsPath folder, String glob, int limit, String pageToken) throws VfsException {
      NameFilter filter = NameFilter.of(glob);
      String after = null;
      if (pageToken != null) {
        if (!pageToken.startsWith("b1:")) {
          throw new IllegalArgumentException("not a page token of this client");
        }
        try {
          after = new String(Base64.getUrlDecoder().decode(pageToken.substring(3)), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
          throw new IllegalArgumentException("not a page token of this client");
        }
      }
      FileObject fo = file(folder);
      List<VfsEntry> all = new ArrayList<>();
      try {
        if (!fo.exists() || fo.getType() != FileType.FOLDER) {
          throw new VfsException.NotFound("There is no such folder.");
        }
        for (FileObject child : fo.getChildren()) {
          String childName = child.getName().getBaseName();
          VfsPath cp = folder.child(childName);
          if (child.getType() == FileType.FOLDER) {
            all.add(VfsEntry.folder(cp));
          } else if (filter.test(childName)) {
            all.add(VfsEntry.file(cp, child.getContent().getSize(), Instant.ofEpochMilli(child.getContent().getLastModifiedTime())));
          }
        }
      } catch (FileSystemException e) {
        throw map(e);
      }
      all.sort(Comparator.comparing(VfsEntry::name));
      int max = Page.limit(limit);
      List<VfsEntry> out = new ArrayList<>();
      boolean more = false;
      for (VfsEntry e : all) {
        if (after != null && e.name().compareTo(after) <= 0) {
          continue;
        }
        if (out.size() == max) {
          more = true;
          break;
        }
        out.add(e);
      }
      String token = more ? "b1:" + Base64.getUrlEncoder().withoutPadding().encodeToString(out.get(out.size() - 1).name().getBytes(StandardCharsets.UTF_8)) : null;
      return new Page(out, token);
    }

    @Override
    public VfsEntry stat(VfsPath path) throws VfsException {
      return entryOf(path, file(path));
    }

    @Override
    public InputStream read(VfsPath file) throws VfsException {
      if (file.isRoot()) {
        throw new VfsException.InvalidPath("The root is not a file.");
      }
      FileObject fo = file(file);
      try {
        if (!fo.exists() || fo.getType() != FileType.FILE) {
          throw new VfsException.NotFound("There is no such file.");
        }
        return fo.getContent().getInputStream();
      } catch (FileSystemException e) {
        throw map(e);
      }
    }

    @Override
    public VfsEntry write(VfsPath file, InputStream in, long length, String contentType, boolean overwrite) throws VfsException {
      if (file.isRoot()) {
        throw new VfsException.InvalidPath("The root is not a file.");
      }
      FileObject fo = file(file);
      Path spool = null;
      try {
        if (fo.exists()) {
          if (fo.getType() == FileType.FOLDER) {
            throw new VfsException.AlreadyExists("A folder is there.");
          }
          if (!overwrite) {
            throw new VfsException.AlreadyExists("A file is already there.");
          }
        }
        // commons-vfs2 commits a write when the stream closes, so a source that fails half way must be found out before:
        // the content goes to a temporary file first.
        spool = Files.createTempFile("vfsc-bridge-", ".tmp");
        try (OutputStream tmp = Files.newOutputStream(spool)) {
          in.transferTo(tmp);
        } catch (IOException e) {
          throw new VfsException.Unavailable("Could not read the content to write.");
        }
        // commons-vfs2 has no announced length; the bridge keeps the VfsClient contract by checking it here.
        if (length > 0 && Files.size(spool) < length) {
          throw new VfsException.Unavailable("The stream ended after " + Files.size(spool) + " bytes but " + length + " were announced.");
        }
        if (length >= 0 && Files.size(spool) > length) {
          throw new VfsException.Unavailable("The stream holds more than the " + length + " bytes that were announced.");
        }
        try (InputStream src = Files.newInputStream(spool); OutputStream out = fo.getContent().getOutputStream()) {
          src.transferTo(out);
        }
      } catch (FileSystemException e) {
        throw map(e);
      } catch (IOException e) {
        throw map(e);
      } finally {
        if (spool != null) {
          try {
            Files.deleteIfExists(spool);
          } catch (IOException ignored) {
            // not the point
          }
        }
      }
      return entryOf(file, file(file));
    }

    @Override
    public void mkdir(VfsPath folder) throws VfsException {
      FileObject fo = file(folder);
      try {
        if (fo.exists() && fo.getType() == FileType.FILE) {
          throw new VfsException.AlreadyExists("A file is in the way.");
        }
        fo.createFolder();
      } catch (FileSystemException e) {
        throw map(e);
      }
    }

    @Override
    public void delete(VfsPath path) throws VfsException {
      if (path.isRoot()) {
        throw new VfsException.InvalidPath("The root cannot be deleted.");
      }
      FileObject fo = file(path);
      try {
        if (!fo.exists()) {
          throw new VfsException.NotFound("There is nothing at that path.");
        }
        if (!fo.delete()) {
          // commons-vfs2 answers false, and throws nothing, for a folder that has children.
          fo.refresh();
          if (fo.getType() == FileType.FOLDER && fo.getChildren().length > 0) {
            throw new VfsException.NotEmpty("The folder is not empty.");
          }
          throw new VfsException.Unavailable("The delete did not happen.");
        }
      } catch (FileSystemException e) {
        throw map(e);
      }
    }

    @Override
    public void probe() throws VfsException {
      FileObject root = file(VfsPath.ROOT);
      try {
        ((VfsFileSystem) root.getFileSystem()).probe();
      } catch (FileSystemException e) {
        throw map(e);
      }
    }

    @Override
    public void close() {
      if (!closed) {
        closed = true;
        manager.close();
      }
    }
  }
}
