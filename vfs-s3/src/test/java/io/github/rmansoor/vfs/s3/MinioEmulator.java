package io.github.rmansoor.vfs.s3;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.net.URI;
import java.time.Duration;
import java.util.UUID;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.containers.wait.strategy.WaitAllStrategy;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.S3Object;

/**
 * One MinIO container for the whole test run, started on first use. The access key and secret key are MinIO's
 * settings for this throw-away container, in test code only.
 *
 * <p>Without Docker the tests that need it are skipped, unless {@code -Dvfs.emulators.required=true} is given (CI does),
 * and then they fail.</p>
 */
final class MinioEmulator {
  static final String IMAGE = "bitnamilegacy/minio:2025.7.23-debian-12-r5";
  static final String ACCESS_KEY = "vfs-test-access";
  static final String SECRET_KEY = "vfs-test-secret-0123456789";
  static final String BUCKET = "vfs-kit";

  private static GenericContainer<?> container;
  private static String failure;

  private MinioEmulator() {
  }

  /** The address of the emulator; skips the test (or fails it, when emulators are required) without Docker. */
  static synchronized String endpoint() {
    if (container == null && failure == null) {
      try {
        assumeDocker();
        GenericContainer<?> c = new GenericContainer<>(DockerImageName.parse(IMAGE))
            .withEnv("MINIO_ROOT_USER", ACCESS_KEY)
            .withEnv("MINIO_ROOT_PASSWORD", SECRET_KEY)
            .withEnv("BITNAMI_DEBUG", "true")
            .withLogConsumer(MinioEmulator::log)
            .withExposedPorts(9000)
            // The image's entrypoint starts MinIO for its setup, stops it and starts it again. Wait for the second start,
            // or the first tests meet the restart as connection resets.
            .waitingFor(new WaitAllStrategy(WaitAllStrategy.Mode.WITH_MAXIMUM_OUTER_TIMEOUT)
                .withStrategy(Wait.forLogMessage("(?s).*\\*\\* Starting MinIO \\*\\*.*", 1))
                .withStrategy(Wait.forHttp("/minio/health/live").forPort(9000))
                .withStartupTimeout(Duration.ofMinutes(3)));
        c.start();
        container = c;
        try (S3Client admin = admin()) {
          admin.createBucket(b -> b.bucket(BUCKET));
        }
      } catch (RuntimeException | Error e) {
        failure = "MinIO could not be started: " + e.getMessage();
        if (Boolean.getBoolean("vfs.emulators.required")) {
          throw e;
        }
      }
    }
    if (container == null) {
      assumeTrue(Boolean.getBoolean("vfs.emulators.required") && false, failure);
    }
    return "http://" + container.getHost() + ":" + container.getMappedPort(9000);
  }

  private static void assumeDocker() {
    boolean docker = DockerClientFactory.instance().isDockerAvailable();
    if (!docker && Boolean.getBoolean("vfs.emulators.required")) {
      throw new IllegalStateException("Docker is required (vfs.emulators.required=true) and is not available.");
    }
    assumeTrue(docker, "Docker is not available: the MinIO tests are skipped.");
  }

  /** MinIO's own log, kept with the test reports (CI uploads them when a build fails). */
  private static void log(org.testcontainers.containers.output.OutputFrame frame) {
    try {
      java.nio.file.Path dir = java.nio.file.Path.of("target", "surefire-reports");
      java.nio.file.Files.createDirectories(dir);
      java.nio.file.Files.writeString(dir.resolve("minio-container.log"), frame.getUtf8String(),
          java.nio.charset.StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
    } catch (java.io.IOException e) {
      // a log that cannot be written does not fail a test
    }
  }

  /** An SDK client with the emulator's root credentials, to make the bucket and to look at what the provider did. */
  static S3Client admin() {
    return S3Client.builder()
        .httpClient(UrlConnectionHttpClient.create())
        .region(Region.US_EAST_1)
        .endpointOverride(URI.create("http://" + container.getHost() + ":" + container.getMappedPort(9000)))
        .forcePathStyle(true)
        .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
        .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
        .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(ACCESS_KEY, SECRET_KEY)))
        .build();
  }

  static String uniquePrefix(String base) {
    return base + "/" + UUID.randomUUID();
  }

  /** Deletes every object under a prefix. */
  static void deleteAll(String prefix) {
    try (S3Client s3 = admin()) {
      String token = null;
      do {
        ListObjectsV2Response r = s3.listObjectsV2(ListObjectsV2Request.builder().bucket(BUCKET).prefix(prefix + "/").continuationToken(token).build());
        for (S3Object o : r.contents()) {
          s3.deleteObject(DeleteObjectRequest.builder().bucket(BUCKET).key(o.key()).build());
        }
        token = r.isTruncated() ? r.nextContinuationToken() : null;
      } while (token != null);
    }
  }
}
