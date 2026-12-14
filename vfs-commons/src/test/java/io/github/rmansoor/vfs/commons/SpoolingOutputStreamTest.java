package io.github.rmansoor.vfs.commons;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsPath;
import io.github.rmansoor.vfs.testkit.InMemoryProvider;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class SpoolingOutputStreamTest {

  private InMemoryProvider provider;
  private VfsClient client;

  @BeforeEach
  void setUp() throws Exception {
    provider = new InMemoryProvider();
    String container = provider.createStore(null);
    client = provider.open(VfsConnection.of(InMemoryProvider.TYPE, "t", container, Map.of()), Map.of());
  }

  @AfterEach
  void tearDown() {
    client.close();
  }

  private static VfsPath p(String s) throws Exception {
    return VfsPath.of(s);
  }

  private static Set<Path> spoolFiles() throws IOException {
    try (Stream<Path> s = Files.list(Path.of(System.getProperty("java.io.tmpdir")))) {
      return s.filter(f -> f.getFileName().toString().startsWith("vfsc-") && f.getFileName().toString().endsWith(".part")).collect(java.util.stream.Collectors.toSet());
    }
  }

  private byte[] stored(String path) throws Exception {
    try (InputStream in = client.read(p(path))) {
      return in.readAllBytes();
    }
  }

  @Test
  void smallContentStaysInMemoryAndIsWrittenOnClose() throws Exception {
    Set<Path> before = spoolFiles();
    SpoolingOutputStream out = new SpoolingOutputStream(client, p("small.bin"), e -> new IOException(e), 100);
    out.write(new byte[] {1, 2, 3});
    out.write(4);
    assertFalse(out.spilled());
    assertFalse(client.exists(p("small.bin")), "nothing is written before close");
    out.close();
    assertArrayEquals(new byte[] {1, 2, 3, 4}, stored("small.bin"));
    assertEquals(before, spoolFiles());
  }

  @Test
  void contentOverTheLimitMovesToAPrivateTemporaryFileThatIsDeletedOnClose() throws Exception {
    Set<Path> before = spoolFiles();
    byte[] data = new byte[1000];
    for (int i = 0; i < data.length; i++) {
      data[i] = (byte) (i * 7);
    }
    SpoolingOutputStream out = new SpoolingOutputStream(client, p("dir/large.bin"), e -> new IOException(e), 100);
    out.write(data, 0, 60);
    assertFalse(out.spilled());
    out.write(data, 60, 940);
    assertTrue(out.spilled(), "over the limit");
    Set<Path> during = spoolFiles();
    during.removeAll(before);
    assertEquals(1, during.size(), "one temporary file");
    Path tmp = during.iterator().next();
    if (Files.getFileStore(tmp).supportsFileAttributeView("posix")) {
      assertEquals(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), Files.getPosixFilePermissions(tmp),
          "only the owner may read the spooled bytes");
    }
    out.close();
    out.close();
    assertArrayEquals(data, stored("dir/large.bin"));
    assertFalse(Files.exists(tmp), "the temporary file is deleted on close");
    assertEquals(before, spoolFiles());
  }

  @Test
  void aFailedUploadIsAnIoExceptionAndTheTemporaryFileIsStillDeleted() throws Exception {
    Set<Path> before = spoolFiles();
    VfsFileSystemException[] seen = new VfsFileSystemException[1];
    SpoolingOutputStream out = new SpoolingOutputStream(client, p("big.bin"), e -> {
      seen[0] = new VfsFileSystemException(VfsFileSystemException.kindOf(e), e.getMessage());
      return seen[0];
    }, 10);
    out.write(new byte[50]);
    client.close(); // the next call on it is an IllegalStateException
    IOException e = assertThrows(IOException.class, out::close);
    assertTrue(e instanceof VfsFileSystemException, e.toString());
    assertEquals(VfsFileSystemException.Kind.UNAVAILABLE, ((VfsFileSystemException) e).kind());
    assertEquals(before, spoolFiles());
    String container = provider.createStore(null);
    client = provider.open(VfsConnection.of(InMemoryProvider.TYPE, "t", container, Map.of()), Map.of());
  }

  @Test
  void errorsOfTheStoreCloseWithTheMappedException() throws Exception {
    SpoolingOutputStream out = new SpoolingOutputStream(client, VfsPath.ROOT, e -> new VfsFileSystemException(VfsFileSystemException.kindOf(e), e.getMessage()), 100);
    out.write(1);
    IOException e = assertThrows(IOException.class, out::close);
    assertEquals(VfsFileSystemException.Kind.INVALID_PATH, ((VfsFileSystemException) e).kind());
  }

  @Test
  void writingAfterCloseIsAnError() throws Exception {
    SpoolingOutputStream out = new SpoolingOutputStream(client, p("x.bin"), e -> new IOException(e), 100);
    out.close();
    assertThrows(IOException.class, () -> out.write(1));
    assertEquals(0, stored("x.bin").length, "an empty stream writes an empty file");
  }

  @Test
  void theLengthGivenToTheStoreIsTheNumberOfBytesWritten() throws Exception {
    SpyProvider spy = new SpyProvider();
    String container = spy.inner.createStore(null);
    try (VfsClient spied = spy.open(VfsConnection.of(InMemoryProvider.TYPE, "t", container, Map.of()), Map.of())) {
      SpoolingOutputStream inMemory = new SpoolingOutputStream(spied, p("len.bin"), e -> new IOException(e), 100);
      inMemory.write(new byte[7]);
      inMemory.write(new byte[8]);
      inMemory.close();
      assertEquals(15, spy.lastWriteLength, "the content stayed in memory");
      SpoolingOutputStream spilled = new SpoolingOutputStream(spied, p("len2.bin"), e -> new IOException(e), 5);
      spilled.write(new byte[7]);
      spilled.write(new byte[8]);
      spilled.close();
      assertEquals(15, spy.lastWriteLength, "the content went through a temporary file");
      assertEquals(15, spied.stat(p("len2.bin")).size());
    }
  }
}
