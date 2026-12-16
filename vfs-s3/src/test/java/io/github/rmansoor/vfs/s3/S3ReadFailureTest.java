package io.github.rmansoor.vfs.s3;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.rmansoor.vfs.Scrubber;
import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsPath;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.util.Map;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;

/** A read that fails half way never shows a secret, whatever the SDK put in its message. No Docker. */
class S3ReadFailureTest {

  private static final String SECRET = "super-secret-key-0123456789";

  private static VfsClient clientWhoseStreamFails(RuntimeException failure) {
    InputStream broken = new InputStream() {
      @Override
      public int read() {
        throw failure;
      }

      @Override
      public int read(byte[] b, int off, int len) {
        throw failure;
      }
    };
    S3Client s3 = (S3Client) Proxy.newProxyInstance(S3ReadFailureTest.class.getClassLoader(), new Class<?>[] {S3Client.class},
        (proxy, m, args) -> {
          if (m.getName().equals("getObject")) {
            return new ResponseInputStream<>(GetObjectResponse.builder().build(), AbortableInputStream.create(broken));
          }
          if (m.getName().equals("close")) {
            return null;
          }
          throw new UnsupportedOperationException(m.getName());
        });
    try {
      return new S3VfsClient(s3, "bucket", VfsPath.ROOT, Scrubber.of(Map.of("secretKey", SECRET)));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  @Test
  void aFailureInTheMiddleOfAReadIsAnIOExceptionWithoutTheSecret() throws Exception {
    try (VfsClient c = clientWhoseStreamFails(new IllegalStateException("signing with " + SECRET + " failed"))) {
      try (InputStream in = c.read(VfsPath.of("x.txt"))) {
        IOException e = assertThrows(IOException.class, in::read);
        assertFalse(e.getMessage().contains(SECRET), e.getMessage());
        assertTrue(e.getMessage().contains("****"), "masked, not dropped: " + e.getMessage());
        assertEquals(null, e.getCause(), "no raw SDK exception in the chain");
      }
    }
  }

  @Test
  void theSameHoldsForTheBulkRead() throws Exception {
    try (VfsClient c = clientWhoseStreamFails(new IllegalStateException(SECRET))) {
      try (InputStream in = c.read(VfsPath.of("x.txt"))) {
        IOException e = assertThrows(IOException.class, () -> in.read(new byte[8], 0, 8));
        assertFalse(e.getMessage().contains(SECRET), e.getMessage());
      }
    }
  }
}
