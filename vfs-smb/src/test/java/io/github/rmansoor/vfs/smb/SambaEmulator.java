package io.github.rmansoor.vfs.smb;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

/**
 * One Samba server for the whole test run, started on first use: {@code ghcr.io/servercontainers/samba}, pinned by the
 * digest of its image index (it has amd64 and arm64 images, so Docker takes the one of the machine). One user,
 * {@value #USER}, with a password made for the run, and one share, {@value #SHARE}, on a tmpfs that the user owns, set
 * up as the README asks ({@code follow symlinks = no}, {@code wide links = no}).
 *
 * <p>Without Docker the tests that need it are skipped, unless {@code -Dvfs.emulators.required=true} is given (CI does),
 * and then they fail.</p>
 */
final class SambaEmulator {

  static final String IMAGE = "ghcr.io/servercontainers/samba@sha256:8de9da6e58266c851fdd8bf8fa970203805d473d61ff8cbff4abd01e6683222e";
  static final String USER = "kit";
  static final String SHARE = "kit";

  private static GenericContainer<?> container;
  private static SmbTarget target;
  private static String failure;

  private SambaEmulator() {
  }

  /** The server as a test target; skips the test (or fails it, when emulators are required) when it can't run. */
  @SuppressWarnings("resource")
  static synchronized SmbTarget target() {
    if (target == null && failure == null) {
      boolean required = Boolean.getBoolean("vfs.emulators.required");
      try {
        boolean docker = DockerClientFactory.instance().isDockerAvailable();
        if (!docker && required) {
          throw new IllegalStateException("Docker is required (vfs.emulators.required=true) and is not available.");
        }
        assumeTrue(docker, "Docker is not available: the Samba tests are skipped.");
        String password = UUID.randomUUID().toString();
        GenericContainer<?> c = new GenericContainer<>(DockerImageName.parse(IMAGE))
            .withEnv("ACCOUNT_" + USER, password)
            .withEnv("UID_" + USER, "1000")
            .withEnv("AVAHI_DISABLE", "1")
            .withEnv("WSDD2_DISABLE", "1")
            .withEnv("NETBIOS_DISABLE", "1")
            .withEnv("DISABLE_FRUIT_DEFAULTS", "1")
            .withEnv("SAMBA_VOLUME_CONFIG_" + SHARE, "[" + SHARE + "]; path = /shares/" + SHARE + "; valid users = " + USER
                + "; guest ok = no; read only = no; browseable = yes"
                // the hardening the README asks for: Samba follows links itself, invisibly to any client
                + "; follow symlinks = no; wide links = no")
            .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig()
                .withTmpFs(Map.of("/shares/" + SHARE, "rw,uid=1000,gid=1000,mode=0777")))
            .withExposedPorts(445)
            .waitingFor(Wait.forLogMessage(".*smbd version .* started.*", 1).withStartupTimeout(Duration.ofMinutes(3)));
        c.start();
        container = c;
        SmbTarget t = new SmbTarget(c.getHost(), c.getMappedPort(445), USER, password, SHARE, c);
        awaitReady(t);
        target = t;
      } catch (RuntimeException | Error e) {
        if (e instanceof org.opentest4j.TestAbortedException) {
          throw e;
        }
        failure = "The Samba server could not be started: " + e.getMessage();
        if (required) {
          throw e;
        }
      }
    }
    assumeTrue(target != null, failure);
    return target;
  }

  /**
   * smbd logs "started" before it takes connections, and Docker's port proxy accepts them meanwhile and resets them: sign
   * in until it answers.
   */
  private static void awaitReady(SmbTarget t) {
    long end = System.nanoTime() + Duration.ofSeconds(90).toNanos();
    RuntimeException last = null;
    while (System.nanoTime() < end) {
      try (var client = t.admin()) {
        client.probe();
        return;
      } catch (Exception e) {
        last = new IllegalStateException("Samba does not answer: " + e.getMessage(), e);
        try {
          Thread.sleep(500);
        } catch (InterruptedException ie) {
          Thread.currentThread().interrupt();
          throw last;
        }
      }
    }
    throw last == null ? new IllegalStateException("Samba does not answer") : last;
  }
}
