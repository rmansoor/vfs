package io.github.rmansoor.vfs.azure;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.BlobServiceClient;
import com.azure.storage.blob.BlobServiceClientBuilder;
import com.azure.storage.blob.models.BlobItem;
import com.azure.storage.blob.models.ListBlobsOptions;
import com.azure.storage.blob.sas.BlobContainerSasPermission;
import com.azure.storage.blob.sas.BlobServiceSasSignatureValues;
import com.azure.storage.common.StorageSharedKeyCredential;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

/**
 * One Azurite container for the whole test run, started on first use. The account name and key are Azurite's published
 * development account, the same on every installation; they are in test code only.
 *
 * <p>Without Docker the tests that need it are skipped, unless {@code -Dvfs.emulators.required=true} is given (CI does),
 * and then they fail.</p>
 */
final class AzuriteEmulator {
  static final String IMAGE = "mcr.microsoft.com/azure-storage/azurite:3.35.0";
  static final String ACCOUNT = "devstoreaccount1";
  /** Azurite's published development key. */
  static final String KEY = "Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==";
  static final String CONTAINER = "vfs-kit";

  private static GenericContainer<?> container;
  private static String failure;

  private AzuriteEmulator() {
  }

  /** The blob endpoint of the emulator's account; skips the test (or fails it, when emulators are required) without Docker. */
  static synchronized String endpoint() {
    if (container == null && failure == null) {
      try {
        boolean docker = DockerClientFactory.instance().isDockerAvailable();
        if (!docker && Boolean.getBoolean("vfs.emulators.required")) {
          throw new IllegalStateException("Docker is required (vfs.emulators.required=true) and is not available.");
        }
        assumeTrue(docker, "Docker is not available: the Azurite tests are skipped.");
        GenericContainer<?> c = new GenericContainer<>(DockerImageName.parse(IMAGE))
            .withCommand("azurite-blob", "--blobHost", "0.0.0.0", "--skipApiVersionCheck", "--loose")
            .withExposedPorts(10000)
            .waitingFor(Wait.forLogMessage(".*successfully listens on.*", 1).withStartupTimeout(Duration.ofMinutes(3)));
        c.start();
        container = c;
        admin().createBlobContainerIfNotExists(CONTAINER);
      } catch (RuntimeException | Error e) {
        failure = "Azurite could not be started: " + e.getMessage();
        if (Boolean.getBoolean("vfs.emulators.required")) {
          throw e;
        }
      }
    }
    assumeTrue(container != null, failure);
    return "http://" + container.getHost() + ":" + container.getMappedPort(10000) + "/" + ACCOUNT;
  }

  /** An SDK client with the account key, to make the container and to look at what the provider did. */
  static BlobServiceClient admin() {
    return new BlobServiceClientBuilder().endpoint("http://" + container.getHost() + ":" + container.getMappedPort(10000) + "/" + ACCOUNT)
        .credential(new StorageSharedKeyCredential(ACCOUNT, KEY)).buildClient();
  }

  static BlobContainerClient adminContainer() {
    return admin().getBlobContainerClient(CONTAINER);
  }

  /** A SAS token for the container, with every permission the provider may use, valid for an hour. */
  static String containerSas(String permissions) {
    BlobContainerSasPermission p = BlobContainerSasPermission.parse(permissions);
    return adminContainer().generateSas(new BlobServiceSasSignatureValues(OffsetDateTime.now().plusHours(1), p));
  }

  static String uniquePrefix(String base) {
    return base + "/" + UUID.randomUUID();
  }

  /** Deletes every blob under a prefix. */
  static void deleteAll(String prefix) {
    BlobContainerClient c = adminContainer();
    for (BlobItem b : c.listBlobs(new ListBlobsOptions().setPrefix(prefix + "/"), null)) {
      c.getBlobClient(b.getName()).deleteIfExists();
    }
  }
}
