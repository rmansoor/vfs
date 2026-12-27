package io.github.rmansoor.vfs.sftp;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayOutputStream;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyPairResourceWriter;
import org.apache.sshd.common.digest.BuiltinDigests;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;

/**
 * One OpenSSH server for the whole test run, started on first use: {@code atmoz/sftp:alpine}, pinned by digest. Its
 * RSA host key is made for the run and copied in, so the tests pin a key they know; the password is made for the run
 * too. User {@value #USER}, chrooted to its home, with the writable folder {@value #BASE}.
 *
 * <p>The image exists for amd64 only, and OpenSSH's seccomp sandbox can't start under emulation, so on another Docker
 * (Apple silicon) the tests are skipped, saying why. Without Docker they are skipped too, unless
 * {@code -Dvfs.emulators.required=true} is given (CI does, on amd64), and then they fail.</p>
 */
final class OpenSshEmulator {

  /**
   * The amd64 image of {@code atmoz/sftp:alpine}, by its own digest (the tag's index is
   * {@code sha256:cf3fbb95fb4577657af5962164a3dc020df68d56ad416014f5b9fafdec62dbb3}): pulling the index needs a
   * platform, which Testcontainers doesn't pass.
   */
  static final String IMAGE = "atmoz/sftp@sha256:754a1f877f347223549fe6efa146ceacc099b26529a47618aa373adceda992c6";
  static final String USER = "kit";
  static final String BASE = "/upload";

  private static GenericContainer<?> container;
  private static SftpTarget target;
  private static String failure;

  private OpenSshEmulator() {
  }

  /** The server as a test target; skips the test (or fails it, when emulators are required) when it can't run. */
  static synchronized SftpTarget target() {
    if (target == null && failure == null) {
      boolean required = Boolean.getBoolean("vfs.emulators.required");
      try {
        boolean docker = DockerClientFactory.instance().isDockerAvailable();
        if (!docker && required) {
          throw new IllegalStateException("Docker is required (vfs.emulators.required=true) and is not available.");
        }
        assumeTrue(docker, "Docker is not available: the OpenSSH tests are skipped.");
        String arch = String.valueOf(DockerClientFactory.instance().getInfo().getArchitecture()).toLowerCase(Locale.ROOT);
        if (!(arch.equals("x86_64") || arch.equals("amd64"))) {
          failure = "Docker runs " + arch + ": the OpenSSH image is amd64 only and its sandbox can't run emulated, so the "
              + "OpenSSH tests are skipped (CI runs them).";
        } else {
          KeyPair hostKey = rsaKey();
          String password = UUID.randomUUID().toString();
          GenericContainer<?> c = new GenericContainer<>(DockerImageName.parse(IMAGE))
              .withCommand(USER + ":" + password + ":::" + BASE.substring(1))
              .withCopyToContainer(Transferable.of(privateKey(hostKey), 0600), "/etc/ssh/ssh_host_rsa_key")
              // OpenSSH 9.8+ penalises an address after failed sign-ins (the kit's wrong-password tests), and then
              // refuses every connection from it for a while: off on this throwaway server, so later tests can connect
              .withCopyToContainer(Transferable.of("PerSourcePenalties no\n", 0644), "/etc/ssh/sshd_config.d/vfs-tests.conf")
              .withExposedPorts(22)
              .waitingFor(Wait.forLogMessage(".*Server listening on.*", 1).withStartupTimeout(Duration.ofMinutes(2)));
          c.start();
          container = c;
          target = new SftpTarget(Map.of("host", c.getHost(), "port", Integer.toString(c.getMappedPort(22)),
              "username", USER, "hostKey", KeyUtils.getFingerPrint(BuiltinDigests.sha256, hostKey.getPublic())),
              password, BASE, null);
        }
      } catch (RuntimeException | Error e) {
        if (e instanceof org.opentest4j.TestAbortedException) {
          throw e;
        }
        failure = "The OpenSSH server could not be started: " + e.getMessage();
        if (required) {
          throw e;
        }
      }
    }
    assumeTrue(target != null, failure);
    return target;
  }

  private static KeyPair rsaKey() {
    try {
      KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
      g.initialize(3072);
      return g.generateKeyPair();
    } catch (java.security.GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }

  private static byte[] privateKey(KeyPair key) {
    try {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      OpenSSHKeyPairResourceWriter.INSTANCE.writePrivateKey(key, "vfs-sftp-test-host", null, out);
      return out.toByteArray();
    } catch (java.io.IOException | java.security.GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }
}
