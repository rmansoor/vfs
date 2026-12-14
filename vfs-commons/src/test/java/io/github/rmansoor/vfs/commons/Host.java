package io.github.rmansoor.vfs.commons;

import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsProvider;
import io.github.rmansoor.vfs.testkit.InMemoryProvider;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.commons.vfs2.CacheStrategy;
import org.apache.commons.vfs2.FileSystemConfigBuilder;
import org.apache.commons.vfs2.FileSystemException;
import org.apache.commons.vfs2.FileSystemOptions;
import org.apache.commons.vfs2.cache.SoftRefFilesCache;
import org.apache.commons.vfs2.impl.DefaultFileSystemManager;

/**
 * A small host for the adapter tests: connections by name over an in-memory provider, a resolver that counts its calls
 * and records the options it saw, and a commons-vfs2 manager with the adapter registered.
 */
final class Host implements AutoCloseable {

  static final String PASSWORD = "correct-horse-battery";

  /** A host-defined option: who is acting. */
  static final class ActingUser extends FileSystemConfigBuilder {
    static final ActingUser INSTANCE = new ActingUser();

    @Override
    protected Class<? extends org.apache.commons.vfs2.FileSystem> getConfigClass() {
      return VfsFileSystem.class;
    }

    FileSystemOptions options(String user) {
      FileSystemOptions o = new FileSystemOptions();
      setParam(o, "user", user);
      return o;
    }

    String user(FileSystemOptions o) {
      return getString(o, "user");
    }
  }

  final InMemoryProvider store;
  final VfsProvider provider;
  final DefaultFileSystemManager manager = new DefaultFileSystemManager();
  final AtomicInteger resolves = new AtomicInteger();
  final List<String> actingUsers = new CopyOnWriteArrayList<>();
  final Map<String, ResolvedConnection> connections = new ConcurrentHashMap<>();
  /** Set to make the resolver fail. */
  volatile VfsException resolverFails;
  volatile RuntimeException resolverBreaks;
  /** Makes the resolver slow, so that threads that arrive together overlap in it. */
  volatile long resolveDelayMillis;

  Host(InMemoryProvider store) throws FileSystemException {
    this(store, store);
  }

  Host(InMemoryProvider store, VfsProvider provider) throws FileSystemException {
    this.store = store;
    this.provider = provider;
    manager.setFilesCache(new SoftRefFilesCache());
    manager.setCacheStrategy(CacheStrategy.ON_RESOLVE);
    manager.addProvider(VfsUris.SCHEME, new VfsConnectionFileProvider((name, options) -> {
      resolves.incrementAndGet();
      if (resolveDelayMillis > 0) {
        try {
          Thread.sleep(resolveDelayMillis);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
      actingUsers.add(String.valueOf(ActingUser.INSTANCE.user(options)));
      if (resolverFails != null) {
        throw resolverFails;
      }
      if (resolverBreaks != null) {
        throw resolverBreaks;
      }
      ResolvedConnection c = connections.get(name);
      if (c == null) {
        throw new VfsException.NotFound("There is no connection '" + name + "'.");
      }
      return c;
    }, type -> type.equals(provider.type()) ? Optional.of(provider) : Optional.empty()));
    manager.init();
  }

  /** Adds a connection with a new empty store, protected by {@link #PASSWORD}, and returns the container. */
  String add(String name) {
    String container = store.createStore(PASSWORD);
    connections.put(name, new ResolvedConnection(VfsConnection.of(InMemoryProvider.TYPE, name, container, Map.of()),
        Map.of(InMemoryProvider.PASSWORD, PASSWORD)));
    return container;
  }

  @Override
  public void close() {
    manager.close();
  }
}
