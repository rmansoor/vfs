package io.github.rmansoor.vfs.testkit;

import io.github.rmansoor.vfs.VfsConnection;
import java.util.Map;
import java.util.Objects;

/**
 * What a provider's test supplies to the contract kit: a connection to a root that is empty and that the test owns,
 * the secrets that open it, and what to do when the test is over.
 *
 * @param connection the connection to the empty root; its container and prefix are unique to this test
 * @param secrets    the secrets for {@code open}; empty for a store without credentials. A secret must be at least
 *                   {@value #MIN_SECRET_LENGTH} characters, or the kit cannot tell it from ordinary text
 * @param cleanup    removes the root (a temporary folder, a prefix in a bucket); may be {@code null}
 */
public record TestRoot(VfsConnection connection, Map<String, String> secrets, AutoCloseable cleanup) {

  /** The shortest secret that the kit can look for in messages without false alarms. */
  public static final int MIN_SECRET_LENGTH = 8;

  /**
   * Checks and copies the parts.
   *
   * @param connection the connection
   * @param secrets    the secrets
   * @param cleanup    the cleanup, or {@code null}
   */
  public TestRoot {
    Objects.requireNonNull(connection, "connection");
    secrets = Map.copyOf(Objects.requireNonNull(secrets, "secrets"));
  }

  /**
   * A root that needs no cleanup.
   *
   * @param connection the connection
   * @param secrets    the secrets
   * @return the root
   */
  public static TestRoot of(VfsConnection connection, Map<String, String> secrets) {
    return new TestRoot(connection, secrets, null);
  }
}
