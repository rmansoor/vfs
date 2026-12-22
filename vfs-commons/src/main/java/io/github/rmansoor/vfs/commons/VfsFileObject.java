package io.github.rmansoor.vfs.commons;

import io.github.rmansoor.vfs.Page;
import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsEntry;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsPath;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import org.apache.commons.vfs2.FileName;
import org.apache.commons.vfs2.FileObject;
import org.apache.commons.vfs2.FileSystemException;
import org.apache.commons.vfs2.FileType;
import org.apache.commons.vfs2.provider.AbstractFileName;
import org.apache.commons.vfs2.provider.AbstractFileObject;

/** A file or folder of a connection. All state is the cached {@link VfsEntry}; every operation goes to the client. */
final class VfsFileObject extends AbstractFileObject<VfsFileSystem> {

  private final VfsPath path;
  /** The entry from the last {@code stat} or listing; {@code null} when there is nothing at the path. */
  private VfsEntry entry;
  private boolean loaded;

  VfsFileObject(AbstractFileName name, VfsFileSystem fs, VfsPath path) {
    super(name, fs);
    this.path = path;
  }

  VfsPath vfsPath() {
    return path;
  }

  private synchronized void forget() {
    entry = null;
    loaded = false;
  }

  /** Remembers what a listing already told, so the children need no {@code stat} of their own. */
  private synchronized void preset(VfsEntry e) {
    entry = e;
    loaded = true;
  }

  @Override
  protected void doDetach() {
    forget();
  }

  @Override
  protected void onChange() {
    forget();
  }

  @Override
  protected FileType doGetType() throws Exception {
    VfsEntry e = loadEntry();
    return e == null ? FileType.IMAGINARY : e.isFolder() ? FileType.FOLDER : FileType.FILE;
  }

  /** The entry at the path, from the cache or a {@code stat}; {@code null} when nothing is there. A failed stat caches nothing. */
  private synchronized VfsEntry loadEntry() throws FileSystemException {
    if (!loaded) {
      VfsFileSystem fs = getAbstractFileSystem();
      VfsEntry found = fs.call(getName(), "Cannot get the type of", c -> {
        try {
          return c.stat(path);
        } catch (VfsException.NotFound e) {
          return null;
        }
      });
      if (found == null && fs.madeFolder(path)) {
        // an empty folder made through this file system (object stores keep no folder until something is under it)
        found = VfsEntry.folder(path);
      }
      entry = found;
      loaded = true;
    }
    return entry;
  }

  @Override
  protected long doGetContentSize() throws Exception {
    VfsEntry e = loadEntry();
    if (e == null || e.size() < 0) {
      throw new VfsFileSystemException(VfsFileSystemException.Kind.UNSUPPORTED,
          "The size of \"" + getName().getFriendlyURI() + "\" is not known.");
    }
    return e.size();
  }

  @Override
  protected long doGetLastModifiedTime() throws Exception {
    VfsEntry e = loadEntry();
    if (e == null || e.modified() == null) {
      throw new VfsFileSystemException(VfsFileSystemException.Kind.UNSUPPORTED,
          "The modification time of \"" + getName().getFriendlyURI() + "\" is not known.");
    }
    return e.modified().toEpochMilli();
  }

  /** All entries of this folder; the pages are followed to the end. An empty folder made here has none. */
  private List<VfsEntry> listAll() throws FileSystemException {
    VfsFileSystem fs = getAbstractFileSystem();
    if (fs.madeFolder(path)) {
      try {
        return listStore(fs);
      } catch (VfsFileSystemException e) {
        if (e.kind() == VfsFileSystemException.Kind.NOT_FOUND) {
          return List.of();
        }
        throw e;
      }
    }
    return listStore(fs);
  }

  private List<VfsEntry> listStore(VfsFileSystem fs) throws FileSystemException {
    List<VfsEntry> out = new ArrayList<>();
    String token = null;
    do {
      final String next = token;
      Page page = fs.call(getName(), "Cannot list", c -> c.list(path, null, Page.MAX_LIMIT, next));
      out.addAll(page.entries());
      token = page.nextToken();
    } while (token != null);
    return out;
  }

  @Override
  protected String[] doListChildren() throws Exception {
    return listAll().stream().map(VfsEntry::name).toArray(String[]::new);
  }

  @Override
  protected FileObject[] doListChildrenResolved() throws Exception {
    List<VfsEntry> entries = listAll();
    FileObject[] out = new FileObject[entries.size()];
    AbstractFileName me = (AbstractFileName) getName();
    String base = me.getPath().equals("/") ? "" : me.getPath();
    for (int i = 0; i < out.length; i++) {
      VfsEntry e = entries.get(i);
      FileName childName = me.createName(base + "/" + e.name(), e.isFolder() ? FileType.FOLDER : FileType.FILE);
      FileObject child = getAbstractFileSystem().resolveFile(childName);
      if (child instanceof VfsFileObject v) {
        v.forget();
        v.preset(e);
      }
      out[i] = child;
    }
    return out;
  }

  @Override
  protected InputStream doGetInputStream(int bufferSize) throws Exception {
    return getAbstractFileSystem().call(getName(), "Cannot read", c -> c.read(path));
  }

  @Override
  protected OutputStream doGetOutputStream(boolean append) throws Exception {
    if (append) {
      throw new VfsFileSystemException(VfsFileSystemException.Kind.UNSUPPORTED,
          "Cannot append to \"" + getName().getFriendlyURI() + "\": a connection can replace a file, not extend it.");
    }
    VfsFileSystem fs = getAbstractFileSystem();
    VfsClient client = fs.client();
    OutputStream spool = new SpoolingOutputStream(client, path, e -> fs.fail(getName(), "Cannot write", e));
    return new OutputStream() {
      @Override
      public void write(int b) throws IOException {
        spool.write(b);
      }

      @Override
      public void write(byte[] b, int off, int len) throws IOException {
        spool.write(b, off, len);
      }

      @Override
      public void flush() throws IOException {
        spool.flush();
      }

      @Override
      public void close() throws IOException {
        spool.close();
        // written: the store has the folders above it now
        fs.wroteAt(path);
      }
    };
  }

  @Override
  protected void doCreateFolder() throws Exception {
    getAbstractFileSystem().call(getName(), "Cannot create the folder", c -> {
      c.mkdir(path);
      return null;
    });
    getAbstractFileSystem().rememberFolder(path);
  }

  @Override
  protected void doDelete() throws Exception {
    VfsFileSystem fs = getAbstractFileSystem();
    boolean made = fs.madeFolder(path);
    fs.call(getName(), "Cannot delete", c -> {
      try {
        c.delete(path);
      } catch (VfsException.NotFound e) {
        if (!made) {
          throw e;
        }
        // an empty folder made here: the store never had it
      }
      return null;
    });
    fs.forgetFolder(path);
  }
}
