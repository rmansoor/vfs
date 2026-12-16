package io.github.rmansoor.vfs.s3;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.rmansoor.vfs.Scrubber;
import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsPath;
import java.io.ByteArrayInputStream;
import java.lang.reflect.Proxy;
import java.util.List;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.S3Exception;

/** Store answers that MinIO doesn't give on demand: endless empty pages, and 409 or 412 on any call. No Docker. */
class S3ScriptedStoreTest {

  /** How the scripted store answers. */
  private static final class Script {
    boolean emptyPagesForever;
    boolean fileExists;
    S3Exception putFailure;
    S3Exception deleteFailure;
    boolean stored;

    VfsClient client() throws Exception {
      S3Client s3 = (S3Client) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {S3Client.class}, (proxy, m, args) -> {
        switch (m.getName()) {
          case "listObjectsV2" -> {
            return emptyPagesForever
                ? ListObjectsV2Response.builder().isTruncated(true).nextContinuationToken("more").keyCount(0).build()
                : ListObjectsV2Response.builder().isTruncated(false).keyCount(0).build();
          }
          case "headObject" -> {
            if (fileExists) {
              return HeadObjectResponse.builder().contentLength(1L).build();
            }
            throw S3Exception.builder().statusCode(404).message("not found").build();
          }
          case "putObject" -> {
            ((RequestBody) args[1]).contentStreamProvider().newStream().readAllBytes();
            if (putFailure != null) {
              throw putFailure;
            }
            stored = true;
            return null;
          }
          case "deleteObject" -> {
            if (deleteFailure != null) {
              throw deleteFailure;
            }
            return null;
          }
          case "close" -> {
            return null;
          }
          default -> throw new UnsupportedOperationException(m.getName());
        }
      });
      return new S3VfsClient(s3, "bucket", VfsPath.ROOT, Scrubber.NONE);
    }
  }

  private static S3Exception status(int code) {
    return (S3Exception) S3Exception.builder().statusCode(code).message("status " + code)
        .awsErrorDetails(AwsErrorDetails.builder().errorCode(code == 409 ? "OperationAborted" : "PreconditionFailed").build()).build();
  }

  private static VfsPath p(String s) throws Exception {
    return VfsPath.of(s);
  }

  @Test
  void afterTwentyEmptyPagesTheAnswerIsUnavailableNotAGuess() throws Exception {
    for (String call : List.of("list", "stat", "delete", "write")) {
      Script s = new Script();
      s.emptyPagesForever = true;
      VfsClient c = s.client();
      assertThrows(VfsException.Unavailable.class, () -> {
        switch (call) {
          case "list" -> c.list(p("zzz"), null, 0, null);
          case "stat" -> c.stat(p("zzz"));
          case "delete" -> c.delete(p("zzz"));
          default -> c.write(p("zzz"), new ByteArrayInputStream(new byte[] {1}), 1, null, true);
        }
      }, call);
      assertFalse(s.stored, call + " wrote nothing");
    }
  }

  @Test
  void aConflictOnAnOverwriteIsNotAlreadyExists() throws Exception {
    Script s = new Script();
    s.putFailure = status(409);
    assertThrows(VfsException.Unavailable.class,
        () -> s.client().write(p("a.txt"), new ByteArrayInputStream(new byte[] {1}), 1, null, true));
  }

  @Test
  void aCreateThatMustNotReplaceIsAlreadyExistsOn412() throws Exception {
    Script s = new Script();
    s.putFailure = status(412);
    assertThrows(VfsException.AlreadyExists.class,
        () -> s.client().write(p("a.txt"), new ByteArrayInputStream(new byte[] {1}), 1, null, false));
  }

  @Test
  void aConflictOnADeleteIsNotAlreadyExists() throws Exception {
    Script s = new Script();
    s.fileExists = true;
    s.deleteFailure = status(409);
    assertThrows(VfsException.Unavailable.class, () -> s.client().delete(p("a.txt")));
  }
}
