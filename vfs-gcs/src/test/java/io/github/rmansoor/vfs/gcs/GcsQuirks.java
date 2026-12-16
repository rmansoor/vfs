package io.github.rmansoor.vfs.gcs;

import com.google.api.gax.paging.Page;
import com.google.cloud.ReadChannel;
import com.google.cloud.storage.Blob;
import com.google.cloud.storage.Storage;
import com.google.cloud.storage.StorageException;
import io.github.rmansoor.vfs.testkit.VfsProviderContract.StoreQuirk;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/** Wraps the SDK's {@link Storage} so that the real store (fake-gcs-server) shows a quirk the kit asks for. */
final class GcsQuirks {

  /** The token of the empty page that comes before the real first page. */
  private static final String EMPTY_PAGE_TOKEN = "kit-empty-first-page";

  private GcsQuirks() {
  }

  static Storage wrap(Storage real, StoreQuirk quirk, String failureText) {
    return (Storage) Proxy.newProxyInstance(GcsQuirks.class.getClassLoader(), new Class<?>[] {Storage.class}, (proxy, m, args) -> {
      if (quirk == StoreQuirk.EMPTY_FIRST_PAGES && m.getName().equals("list") && args != null && args.length == 2
          && args[1] instanceof Storage.BlobListOption[] options) {
        List<Storage.BlobListOption> kept = new ArrayList<>();
        boolean hasToken = false;
        boolean ours = false;
        for (Storage.BlobListOption o : options) {
          if (o.equals(Storage.BlobListOption.pageToken(EMPTY_PAGE_TOKEN))) {
            ours = true;
          } else {
            hasToken |= String.valueOf(o).contains("PAGE_TOKEN");
            kept.add(o);
          }
        }
        if (!hasToken && !ours) {
          return emptyPage();
        }
        return real.list((String) args[0], kept.toArray(new Storage.BlobListOption[0]));
      }
      if (quirk == StoreQuirk.READ_FAILS_MID_STREAM && m.getName().equals("reader")) {
        return failingAfterOneByte((ReadChannel) call(real, m, args), failureText);
      }
      return call(real, m, args);
    });
  }

  private static Object call(Object target, Method m, Object[] args) throws Throwable {
    try {
      return m.invoke(target, args);
    } catch (InvocationTargetException e) {
      throw e.getCause();
    }
  }

  private static Page<Blob> emptyPage() {
    return new Page<>() {
      @Override
      public boolean hasNextPage() {
        return true;
      }

      @Override
      public String getNextPageToken() {
        return EMPTY_PAGE_TOKEN;
      }

      @Override
      public Page<Blob> getNextPage() {
        throw new UnsupportedOperationException();
      }

      @Override
      public Iterable<Blob> iterateAll() {
        return List.of();
      }

      @Override
      public Iterable<Blob> getValues() {
        return List.of();
      }
    };
  }

  /** A channel that gives one byte of the real content and then fails with a store error. */
  private static ReadChannel failingAfterOneByte(ReadChannel real, String failureText) {
    boolean[] gaveOne = {false};
    return (ReadChannel) Proxy.newProxyInstance(GcsQuirks.class.getClassLoader(), new Class<?>[] {ReadChannel.class}, (proxy, m, args) -> {
      if (m.getName().equals("read") && args != null && args.length == 1 && args[0] instanceof ByteBuffer dst) {
        if (!gaveOne[0]) {
          gaveOne[0] = true;
          ByteBuffer one = ByteBuffer.allocate(1);
          int n = real.read(one);
          if (n > 0) {
            dst.put(one.flip());
          }
          return n;
        }
        throw new StorageException(503, failureText);
      }
      return call(real, m, args);
    });
  }
}
