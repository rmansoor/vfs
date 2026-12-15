package io.github.rmansoor.vfs.s3;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsPath;
import java.io.ByteArrayInputStream;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The {@code iam} method takes its credentials from the server's own chain, not from the connection. The test supplies
 * them through the SDK's system properties (the first link of the chain), pointed at the emulator's credentials, so
 * that it never uses a real identity of the machine that runs it.
 */
class S3IamMethodTest {

  private static final String[] PROPERTIES = {"aws.accessKeyId", "aws.secretAccessKey", "aws.sessionToken"};

  private VfsConnection iam(String prefix) throws Exception {
    return new VfsConnection("s3", "iam", MinioEmulator.BUCKET, VfsPath.of(prefix), "iam", Map.of("endpoint", MinioEmulator.endpoint()));
  }

  @Test
  void theConnectionHoldsNoKeyAndTheServersIdentityDoesTheWork() throws Exception {
    String prefix = MinioEmulator.uniquePrefix("iam");
    String[] saved = new String[PROPERTIES.length];
    for (int i = 0; i < PROPERTIES.length; i++) {
      saved[i] = System.getProperty(PROPERTIES[i]);
    }
    try {
      System.setProperty("aws.accessKeyId", MinioEmulator.ACCESS_KEY);
      System.setProperty("aws.secretAccessKey", MinioEmulator.SECRET_KEY);
      System.clearProperty("aws.sessionToken");
      try (VfsClient c = new S3Provider().open(iam(prefix), Map.of())) {
        c.probe();
        c.write(VfsPath.of("by-iam.txt"), new ByteArrayInputStream("hi".getBytes()), 2, null, true);
        assertEquals(2, c.stat(VfsPath.of("by-iam.txt")).size());
      }
      System.setProperty("aws.secretAccessKey", "the-servers-identity-is-wrong");
      try (VfsClient c = new S3Provider().open(iam(prefix), Map.of())) {
        assertThrows(VfsException.AccessDenied.class, c::probe, "the identity of the server decides, and this one is wrong");
      }
    } finally {
      for (int i = 0; i < PROPERTIES.length; i++) {
        if (saved[i] == null) {
          System.clearProperty(PROPERTIES[i]);
        } else {
          System.setProperty(PROPERTIES[i], saved[i]);
        }
      }
      MinioEmulator.deleteAll(prefix);
    }
  }

  @Test
  void keysInTheConnectionAreNotUsedByTheIamMethodAndAreAProblem() throws Exception {
    VfsConnection withKeys = new VfsConnection("s3", "iam", "b", VfsPath.ROOT, "iam", Map.of("accessKey", "AKIAEXAMPLE"));
    // accessKey belongs to the keys method only; with iam a host may keep it, but the client never reads it.
    assertEquals(java.util.List.of(), new S3Provider().problems(withKeys, Map.of()));
  }
}
