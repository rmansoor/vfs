package io.github.rmansoor.vfs.gcs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.api.gax.paging.Page;
import com.google.cloud.WriteChannel;
import com.google.cloud.storage.Blob;
import com.google.cloud.storage.Storage;
import com.google.cloud.storage.StorageException;
import com.google.cloud.storage.TestBlobs;
import io.github.rmansoor.vfs.Scrubber;
import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsEntry;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsPath;
import java.io.ByteArrayInputStream;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Cases a real store rarely produces on demand (an empty page that still has a token, a 409 on a plain call), run
 * against a store whose answers are scripted. No Docker.
 */
class GcsScriptedStoreTest {

  private static final String BUCKET = "b";
  private static final com.google.cloud.storage.StorageOptions OPTIONS = com.google.cloud.storage.StorageOptions.newBuilder()
      .setProjectId("p").setCredentials(com.google.cloud.NoCredentials.getInstance()).build();

  /** A page of a listing: the blobs, and the token of the next page or null. */
  private record ScriptedPage(List<Blob> blobs, String next) implements Page<Blob> {
    @Override
    public boolean hasNextPage() {
      return next != null;
    }

    @Override
    public String getNextPageToken() {
      return next;
    }

    @Override
    public Page<Blob> getNextPage() {
      throw new UnsupportedOperationException();
    }

    @Override
    public Iterable<Blob> iterateAll() {
      return blobs;
    }

    @Override
    public Iterable<Blob> getValues() {
      return blobs;
    }
  }

  /** The store: listings answer from a queue; a writer's close() fails with {@code closeFailure}. */
  private static final class Script {
    final Deque<ScriptedPage> pages = new ArrayDeque<>();
    int listCalls;
    StorageException closeFailure;
    boolean published;
    Storage storage;

    Script() {
      storage = (Storage) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Storage.class}, (proxy, m, args) -> {
        switch (m.getName()) {
          case "list" -> {
            listCalls++;
            return pages.isEmpty() ? new ScriptedPage(List.of(), null) : pages.poll();
          }
          case "get" -> {
            return null;
          }
          case "writer" -> {
            return (WriteChannel) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {WriteChannel.class}, (p, wm, wa) -> {
              switch (wm.getName()) {
                case "write" -> {
                  ByteBuffer b = (ByteBuffer) wa[0];
                  int n = b.remaining();
                  b.position(b.limit());                   // consumed, as a real channel does
                  return n;
                }
                case "close" -> {
                  if (closeFailure != null) {
                    throw closeFailure;
                  }
                  published = true;
                  return null;
                }
                default -> {
                  return null;
                }
              }
            });
          }
          case "close" -> {
            return null;
          }
          case "getOptions" -> {
            return OPTIONS;
          }
          default -> throw new UnsupportedOperationException(m.getName());
        }
      });
    }

    VfsClient client() {
      return new GcsVfsClient(storage, BUCKET, VfsPath.ROOT, Scrubber.NONE, 1L << 30);
    }

    Blob blob(String name) {
      return TestBlobs.blob(storage, BUCKET, name, 1);
    }
  }

  private static VfsPath p(String s) throws Exception {
    return VfsPath.of(s);
  }

  @Test
  void aFolderWhoseFirstPageIsEmptyButHasATokenIsFoundOnTheNextPage() throws Exception {
    Script s = new Script();
    s.pages.add(new ScriptedPage(List.of(), "t1"));                        // nothing under the prefix, but more to come
    s.pages.add(new ScriptedPage(List.of(s.blob("zzz/file.txt")), null));
    var page = s.client().list(p("zzz"), null, 0, null);
    assertEquals(List.of("file.txt"), page.entries().stream().map(VfsEntry::name).toList());
    assertEquals(2, s.listCalls, "the empty page's token was followed to a second page");
  }

  @Test
  void aFolderWhoseEveryPageIsEmptyIsStillMissing() throws Exception {
    Script s = new Script();
    s.pages.add(new ScriptedPage(List.of(), "t1"));
    s.pages.add(new ScriptedPage(List.of(), null));
    assertThrows(VfsException.NotFound.class, () -> s.client().list(p("zzz"), null, 0, null));
  }

  @Test
  void statFindsAFolderWhoseEntriesAreOnALaterPage() throws Exception {
    Script s = new Script();
    s.pages.add(new ScriptedPage(List.of(), "t1"));
    s.pages.add(new ScriptedPage(List.of(s.blob("zzz/file.txt")), null));
    assertEquals(VfsEntry.Kind.FOLDER, s.client().stat(p("zzz")).kind());
  }

  @Test
  void anOverwriteThatConflictsIsNotAlreadyExists() throws Exception {
    Script s = new Script();
    s.closeFailure = new StorageException(409, "conflict");
    assertThrows(VfsException.Unavailable.class,
        () -> s.client().write(p("a.txt"), new ByteArrayInputStream(new byte[] {1}), 1, null, true));
  }

  @Test
  void aCreateThatMustNotReplaceIsAlreadyExistsOn412() throws Exception {
    Script s = new Script();
    s.closeFailure = new StorageException(412, "precondition");
    assertThrows(VfsException.AlreadyExists.class,
        () -> s.client().write(p("a.txt"), new ByteArrayInputStream(new byte[] {1}), 1, null, false));
  }

  @Test
  void aStreamShorterThanAnnouncedIsNeverPublished() throws Exception {
    Script s = new Script();
    assertThrows(VfsException.Unavailable.class,
        () -> s.client().write(p("a.txt"), new ByteArrayInputStream(new byte[9]), 10, null, true));
    assertFalse(s.published, "the channel was abandoned, not closed");
  }

  @Test
  void aCompleteStreamIsPublished() throws Exception {
    Script s = new Script();
    s.client().write(p("a.txt"), new ByteArrayInputStream(new byte[10]), 10, null, true);
    assertTrue(s.published);
  }

  @Test
  void afterTwentyEmptyPagesTheAnswerIsUnavailableNotAGuess() throws Exception {
    for (String call : List.of("list", "stat", "delete", "write")) {
      Script s = new Script();
      for (int i = 0; i < 25; i++) {
        s.pages.add(new ScriptedPage(List.of(), "t" + i));
      }
      VfsClient c = s.client();
      assertThrows(VfsException.Unavailable.class, () -> {
        switch (call) {
          case "list" -> c.list(p("zzz"), null, 0, null);
          case "stat" -> c.stat(p("zzz"));
          case "delete" -> c.delete(p("zzz"));
          default -> c.write(p("zzz"), new ByteArrayInputStream(new byte[] {1}), 1, null, true);
        }
      }, call);
      assertFalse(s.published, call + " wrote nothing");
    }
  }

  @Test
  void aStreamLongerThanAnnouncedIsNeverPublished() throws Exception {
    Script s = new Script();
    assertThrows(VfsException.Unavailable.class,
        () -> s.client().write(p("a.txt"), new ByteArrayInputStream(new byte[11]), 10, null, true));
    assertFalse(s.published, "the channel was abandoned, not closed");
  }
}
