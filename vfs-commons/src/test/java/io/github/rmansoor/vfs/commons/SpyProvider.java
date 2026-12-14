package io.github.rmansoor.vfs.commons;

import io.github.rmansoor.vfs.Capability;
import io.github.rmansoor.vfs.Page;
import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsEntry;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsField;
import io.github.rmansoor.vfs.VfsPath;
import io.github.rmansoor.vfs.VfsProvider;
import io.github.rmansoor.vfs.testkit.InMemoryProvider;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * An in-memory provider that records what the adapter asks of it: every call with its path, and how many {@code stat}
 * calls. It can also hide its listings, to play a store whose folder has entries that a listing does not show.
 */
final class SpyProvider implements VfsProvider {

  final InMemoryProvider inner = new InMemoryProvider();
  final List<String> calls = new CopyOnWriteArrayList<>();
  final AtomicInteger stats = new AtomicInteger();
  volatile boolean hideListings;
  /** The length given to the last {@code write}. */
  volatile long lastWriteLength = Long.MIN_VALUE;

  @Override
  public String type() {
    return inner.type();
  }

  @Override
  public String label() {
    return inner.label();
  }

  @Override
  public List<VfsField> fields() {
    return inner.fields();
  }

  @Override
  public List<String> authMethods() {
    return inner.authMethods();
  }

  @Override
  public Set<Capability> capabilities() {
    return inner.capabilities();
  }

  @Override
  public VfsClient open(VfsConnection connection, Map<String, String> secrets) throws VfsException {
    VfsClient d = inner.open(connection, secrets);
    return new VfsClient() {
      @Override
      public Page list(VfsPath folder, String glob, int limit, String pageToken) throws VfsException {
        calls.add("list " + folder);
        Page page = d.list(folder, glob, limit, pageToken);
        return hideListings ? new Page(List.of(), null) : page;
      }

      @Override
      public VfsEntry stat(VfsPath path) throws VfsException {
        calls.add("stat " + path);
        stats.incrementAndGet();
        return d.stat(path);
      }

      @Override
      public InputStream read(VfsPath file) throws VfsException {
        calls.add("read " + file);
        return d.read(file);
      }

      @Override
      public VfsEntry write(VfsPath file, InputStream in, long length, String contentType, boolean overwrite) throws VfsException {
        calls.add("write " + file);
        lastWriteLength = length;
        return d.write(file, in, length, contentType, overwrite);
      }

      @Override
      public void mkdir(VfsPath folder) throws VfsException {
        calls.add("mkdir " + folder);
        d.mkdir(folder);
      }

      @Override
      public void delete(VfsPath path) throws VfsException {
        calls.add("delete " + path);
        d.delete(path);
      }

      @Override
      public void probe() throws VfsException {
        calls.add("probe");
        d.probe();
      }

      @Override
      public void close() {
        d.close();
      }
    };
  }
}
