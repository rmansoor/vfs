package io.github.rmansoor.vfs.testkit;

import io.github.rmansoor.vfs.Capability;
import io.github.rmansoor.vfs.Page;
import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsEntry;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsField;
import io.github.rmansoor.vfs.VfsPath;
import io.github.rmansoor.vfs.VfsProvider;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/** An {@link InMemoryProvider} with one deliberate {@link Fault}: the kit must notice it. */
final class FaultyProvider implements VfsProvider {

  private final InMemoryProvider inner;
  private final Fault fault;
  private final Map<String, String> rightSecrets;

  FaultyProvider(InMemoryProvider inner, Fault fault, Map<String, String> rightSecrets) {
    this.inner = inner;
    this.fault = fault;
    this.rightSecrets = rightSecrets;
  }

  /** The options of the store behind a fault. */
  static InMemoryProvider.Options optionsFor(Fault fault) {
    return switch (fault) {
      case COPY_DECLARED_BUT_UNSUPPORTED -> new InMemoryProvider.Options(true, true, false, -1);
      case NATIVE_FOLDERS_DECLARED_BUT_NOT_KEPT -> InMemoryProvider.Options.OBJECT_STORE;
      default -> InMemoryProvider.Options.FULL;
    };
  }

  InMemoryProvider inner() {
    return inner;
  }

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
    return fault == Fault.NO_AUTH_METHODS ? List.of() : inner.authMethods();
  }

  @Override
  public Set<Capability> capabilities() {
    Set<Capability> out = EnumSet.noneOf(Capability.class);
    out.addAll(inner.capabilities());
    switch (fault) {
      case COPY_DECLARED_BUT_UNSUPPORTED -> out.add(Capability.SERVER_COPY);
      case COPY_WORKS_BUT_UNDECLARED -> out.remove(Capability.SERVER_COPY);
      case NATIVE_FOLDERS_DECLARED_BUT_NOT_KEPT -> out.add(Capability.NATIVE_FOLDERS);
      case NATIVE_FOLDERS_KEPT_BUT_UNDECLARED -> out.remove(Capability.NATIVE_FOLDERS);
      default -> {
      }
    }
    return out;
  }

  @Override
  public OptionalLong maxObjectSize() {
    return fault == Fault.MAX_SIZE_DECLARED_BUT_IGNORED ? OptionalLong.of(1024 * 1024) : inner.maxObjectSize();
  }

  @Override
  public List<String> problems(VfsConnection connection, Map<String, String> secrets) {
    List<String> out = new ArrayList<>(inner.problems(connection, secrets));
    if (fault == Fault.SECRET_IN_PROBLEMS && !out.isEmpty()) {
      connection.settings().forEach((k, v) -> out.add("The value '" + v + "' of " + k + " was given."));
    }
    return out;
  }

  @Override
  public VfsClient open(VfsConnection connection, Map<String, String> secrets) throws VfsException {
    Map<String, String> use = fault == Fault.WRONG_SECRET_ACCEPTED && !rightSecrets.isEmpty() ? rightSecrets : secrets;
    try {
      return new Client(inner.open(connection, use), secrets);
    } catch (VfsException.NotFound e) {
      if (fault == Fault.MISSING_CONTAINER_IS_A_MISSING_PATH) {
        throw new VfsException.NotFound(e.getMessage());
      }
      throw e;
    } catch (IllegalArgumentException e) {
      if (fault == Fault.FOREIGN_CONNECTION_ACCEPTED) {
        throw new VfsException.Unsupported("wrong kind of error");
      }
      throw e;
    }
  }

  /** Like {@link #open}, over a store with a quirk. */
  VfsClient openWithQuirk(VfsConnection connection, Map<String, String> secrets, VfsProviderContract.StoreQuirk quirk, String text)
      throws VfsException {
    return new Client(inner.openWithQuirk(connection, secrets, quirk, text), secrets);
  }

  private final class Client implements VfsClient {
    private final VfsClient d;
    private final String secret;
    private final AtomicInteger inside = new AtomicInteger();

    Client(VfsClient d, Map<String, String> secrets) {
      this.d = d;
      this.secret = secrets.get(InMemoryProvider.PASSWORD);
    }

    @FunctionalInterface
    private interface Op<T> {
      T run() throws VfsException;
    }

    private <T> T guard(Op<T> op) throws VfsException {
      if (fault == Fault.CLIENT_NOT_THREAD_SAFE) {
        if (inside.getAndIncrement() > 0) {
          inside.decrementAndGet();
          throw new ConcurrentModificationException("two threads in one client");
        }
        try {
          Thread.sleep(3);
          return translate(op);
        } catch (InterruptedException e) {
          throw new IllegalStateException(e);
        } finally {
          inside.decrementAndGet();
        }
      }
      return translate(op);
    }

    private <T> T translate(Op<T> op) throws VfsException {
      try {
        return op.run();
      } catch (VfsException.AccessDenied e) {
        switch (fault) {
          case SECRET_IN_MESSAGE -> throw new VfsException.AccessDenied("Denied. The password was " + secret);
          case SECRET_IN_CAUSE -> throw new VfsException.AccessDenied("Denied.", new RuntimeException("password=" + secret));
          case SECRET_IN_STACK_TRACE_CAUSE_OF_CAUSE ->
              throw new VfsException.AccessDenied("Denied.", new RuntimeException("sdk", new RuntimeException("with " + secret)));
          case SECRET_IN_SUPPRESSED_EXCEPTION -> {
            VfsException.AccessDenied denied = new VfsException.AccessDenied("Denied.");
            denied.addSuppressed(new RuntimeException("also tried " + secret));
            throw denied;
          }
          case DENIED_IS_UNAVAILABLE -> throw new VfsException.Unavailable("Denied, they say.");
          default -> throw e;
        }
      } catch (VfsException.InvalidPath e) {
        if (fault == Fault.PREFIX_JOIN_ERROR_BECOMES_NOT_FOUND) {
          throw new VfsException.NotFound("There is nothing there.");
        }
        throw e;
      } catch (VfsException.NotFound e) {
        if (fault == Fault.SECRET_IN_NOT_FOUND) {
          throw new VfsException.NotFound("Not found, using password " + secret);
        }
        if (fault == Fault.BLANK_ERROR_MESSAGE) {
          throw new VfsException.NotFound("   ");
        }
        throw e;
      }
    }

    private VfsPath fold(VfsPath path) throws VfsException {
      return fault == Fault.NAMES_ARE_FOLDED_TO_ASCII ? VfsPath.of(path.toString().replaceAll("[^\\x00-\\x7F]", "x")) : path;
    }

    @Override
    public Page list(VfsPath folder, String glob, int limit, String pageToken) throws VfsException {
      return guard(() -> {
        String token = fault == Fault.FOREIGN_TOKEN_ACCEPTED && pageToken != null && !pageToken.startsWith("m1:") ? null : pageToken;
        Page page;
        try {
          page = d.list(fold(folder), glob, fault == Fault.LIMIT_IGNORED ? Page.MAX_LIMIT : limit, token);
        } catch (VfsException.NotFound e) {
          if (fault == Fault.LIST_MISSING_FOLDER_IS_EMPTY) {
            return new Page(List.of(), null);
          }
          if (fault == Fault.MISSING_FOLDER_IS_A_MISSING_CONTAINER) {
            throw new VfsException.NotFound(e.getMessage(), VfsException.NotFound.Missing.CONTAINER);
          }
          throw e;
        }
        if (fault == Fault.EMPTY_PAGE_MEANS_MISSING && pageToken == null && !folder.isRoot() && page.entries().isEmpty()
            && page.nextToken() != null) {
          throw new VfsException.NotFound("There is no folder " + folder + ".");
        }
        List<VfsEntry> entries = new ArrayList<>(page.entries());
        switch (fault) {
          case UNSORTED_LISTING -> java.util.Collections.reverse(entries);
          case DOT_NAMES_HIDDEN_IN_LISTINGS -> entries.removeIf(e -> e.name().startsWith("."));
          case GLOB_HIDES_FOLDERS -> {
            if (glob != null && !glob.isBlank()) {
              entries.removeIf(VfsEntry::isFolder);
            }
          }
          case ENTRY_PATH_NOT_FROM_ROOT -> {
            List<VfsEntry> changed = new ArrayList<>();
            for (VfsEntry e : entries) {
              changed.add(new VfsEntry(VfsPath.of(e.name()), e.kind(), e.size(), e.modified()));
            }
            entries = changed;
          }
          default -> {
          }
        }
        return new Page(entries, fault == Fault.PAGE_TOKEN_DROPPED ? null : page.nextToken());
      });
    }

    @Override
    public VfsEntry stat(VfsPath path) throws VfsException {
      return guard(() -> {
        if (fault == Fault.ROOT_STAT_IS_NOT_FOUND && path.isRoot()) {
          throw new VfsException.NotFound("There is nothing there.");
        }
        VfsEntry e = d.stat(fold(path));
        if (fault == Fault.EMPTY_FILE_HAS_UNKNOWN_SIZE && e.isFile() && e.size() == 0) {
          return VfsEntry.file(e.path(), VfsEntry.UNKNOWN_SIZE, e.modified());
        }
        if (fault == Fault.MODIFIED_TIME_MISSING && e.isFile()) {
          return VfsEntry.file(e.path(), e.size(), null);
        }
        return e;
      });
    }

    @Override
    public boolean exists(VfsPath path) throws VfsException {
      if (fault == Fault.EXISTS_THROWS_FOR_MISSING) {
        stat(path);
        return true;
      }
      return VfsClient.super.exists(path);
    }

    @Override
    public InputStream read(VfsPath file) throws VfsException {
      return guard(() -> {
        try {
          InputStream in = d.read(fold(file));
          if (fault != Fault.READ_FAILURE_SHOWS_SECRET) {
            return in;
          }
          return new java.io.FilterInputStream(in) {
            @Override
            public int read() throws IOException {
              try {
                return super.read();
              } catch (IOException e) {
                throw new IOException("the store refused key " + secret);
              }
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
              try {
                return super.read(b, off, len);
              } catch (IOException e) {
                throw new IOException("the store refused key " + secret);
              }
            }
          };
        } catch (VfsException.NotFound e) {
          if (fault == Fault.READ_MISSING_IS_EMPTY) {
            return new ByteArrayInputStream(new byte[0]);
          }
          throw e;
        }
      });
    }

    @Override
    public VfsEntry write(VfsPath file, InputStream in, long length, String contentType, boolean overwrite) throws VfsException {
      return guard(() -> {
        VfsPath target = fold(file);
        if (fault == Fault.NULL_CONTENT_TYPE_FAILS && contentType == null) {
          throw new NullPointerException("contentType");
        }
        switch (fault) {
          case LONGER_STREAM_CUT -> {
            if (length >= 0) {
              byte[] first;
              try {
                first = in.readNBytes((int) length);
              } catch (IOException e) {
                throw new VfsException.Unavailable("could not read");
              }
              return d.write(target, new ByteArrayInputStream(first), first.length, contentType, overwrite);
            }
          }
          case TRUNCATED_STREAM_PUBLISHED -> {
            // Ignores the announced length: whatever the stream gave is published as the whole file.
            byte[] got;
            try {
              got = in.readAllBytes();
            } catch (IOException e) {
              throw new VfsException.Unavailable("could not read");
            }
            return d.write(target, new ByteArrayInputStream(got), got.length, contentType, overwrite);
          }
          case WRITE_REPORTS_WRONG_SIZE -> {
            VfsEntry e = d.write(target, in, length, contentType, overwrite);
            return VfsEntry.file(e.path(), e.size() + 1, e.modified());
          }
          case OVERWRITE_IGNORED -> {
            return d.write(target, in, length, contentType, true);
          }
          case CONDITIONAL_CREATE_NOT_ATOMIC -> {
            if (!overwrite) {
              if (d.exists(target)) {
                throw new VfsException.AlreadyExists("A file is already there.");
              }
              try {
                Thread.sleep(40);
              } catch (InterruptedException e) {
                throw new IllegalStateException(e);
              }
              return d.write(target, in, length, contentType, true);
            }
          }
          case WRITE_TRUNCATES_LARGE_FILES -> {
            return truncated(target, in, length, contentType, overwrite, 4L * 1024 * 1024);
          }
          case WRITE_TRUNCATES_HUGE_FILES -> {
            return truncated(target, in, length, contentType, overwrite, 6L * 1024 * 1024);
          }
          case PARENT_FOLDERS_NOT_CREATED -> {
            var parent = target.parent();
            if (parent.isPresent() && !parent.get().isRoot() && !d.exists(parent.get())) {
              throw new VfsException.NotFound("The folder above does not exist.");
            }
          }
          case OVERWRITE_OF_FOLDER_ALLOWED -> {
            if (d.exists(target) && d.stat(target).isFolder()) {
              return VfsEntry.file(target, 0, Instant.now());
            }
          }
          case OVERWRITE_KEEPS_OLD_TAIL -> {
            if (overwrite && d.exists(target) && d.stat(target).isFile()) {
              byte[] old;
              try (InputStream existing = d.read(target)) {
                old = existing.readAllBytes();
              } catch (IOException e) {
                throw new VfsException.Unavailable("could not read");
              }
              byte[] fresh;
              try {
                fresh = in.readAllBytes();
              } catch (IOException e) {
                throw new VfsException.Unavailable("could not read");
              }
              byte[] mixed = old.length > fresh.length ? old.clone() : fresh;
              System.arraycopy(fresh, 0, mixed, 0, fresh.length);
              return d.write(target, new ByteArrayInputStream(mixed), mixed.length, contentType, true);
            }
          }
          default -> {
          }
        }
        try {
          return d.write(target, in, length, contentType, overwrite);
        } catch (VfsException.Unavailable e) {
          if (fault == Fault.FAILING_INPUT_IS_NOT_UNAVAILABLE) {
            throw new VfsException("The write failed.");
          }
          throw e;
        } finally {
          if (fault == Fault.WRITE_CLOSES_INPUT) {
            try {
              in.close();
            } catch (IOException ignored) {
              // not the point
            }
          }
        }
      });
    }

    private VfsEntry truncated(VfsPath target, InputStream in, long length, String contentType, boolean overwrite, long keep) throws VfsException {
      InputStream limited = new InputStream() {
        private long n;

        @Override
        public int read() throws IOException {
          return n >= keep ? -1 : (n++ < Long.MAX_VALUE ? in.read() : -1);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
          if (n >= keep) {
            return -1;
          }
          int r = in.read(b, off, (int) Math.min(len, keep - n));
          if (r > 0) {
            n += r;
          }
          return r;
        }
      };
      VfsEntry e = d.write(target, limited, length < 0 ? -1 : Math.min(length, keep), contentType, overwrite);
      // Report what the caller expects, as a lying store would.
      return length > keep ? VfsEntry.file(e.path(), length, e.modified()) : e;
    }

    @Override
    public void mkdir(VfsPath folder) throws VfsException {
      guard(() -> {
        try {
          d.mkdir(fold(folder));
        } catch (VfsException.AlreadyExists e) {
          if (fault != Fault.MKDIR_OVER_FILE_ALLOWED) {
            throw e;
          }
        }
        return null;
      });
    }

    @Override
    public void delete(VfsPath path) throws VfsException {
      guard(() -> {
        if (fault == Fault.DELETE_ROOT_ALLOWED && path.isRoot()) {
          return null;
        }
        if (fault == Fault.DELETE_DOES_NOTHING && d.exists(fold(path)) && d.stat(fold(path)).isFile()) {
          return null;
        }
        try {
          d.delete(fold(path));
        } catch (VfsException.NotFound e) {
          if (fault != Fault.DELETE_MISSING_IS_SILENT) {
            throw e;
          }
        } catch (VfsException.NotEmpty e) {
          if (fault != Fault.DELETE_RECURSIVE) {
            throw e;
          }
          deleteTree(fold(path));
        }
        return null;
      });
    }

    private void deleteTree(VfsPath folder) throws VfsException {
      String token = null;
      do {
        Page page = d.list(folder, null, 0, token);
        for (VfsEntry e : page.entries()) {
          if (e.isFolder()) {
            deleteTree(e.path());
          } else {
            d.delete(e.path());
          }
        }
        token = page.nextToken();
      } while (token != null);
      d.delete(folder);
    }

    @Override
    public void copy(VfsPath from, VfsPath to, boolean overwrite) throws VfsException {
      guard(() -> {
        d.copy(fold(from), fold(to), overwrite);
        return null;
      });
    }

    @Override
    public void probe() throws VfsException {
      guard(() -> {
        if (fault == Fault.PROBE_FAILS) {
          throw new VfsException.Unavailable("The store cannot be reached.");
        }
        d.probe();
        return null;
      });
    }

    @Override
    public void close() {
      if (fault != Fault.CLOSE_IGNORED) {
        d.close();
      }
    }
  }
}
