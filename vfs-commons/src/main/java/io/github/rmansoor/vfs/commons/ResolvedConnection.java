package io.github.rmansoor.vfs.commons;

import io.github.rmansoor.vfs.VfsConnection;
import java.util.Map;
import java.util.Objects;

/**
 * What a {@link VfsConnectionResolver} returns: a connection, and the secrets to open it with.
 *
 * <p>The adapter hands both to {@link io.github.rmansoor.vfs.VfsProvider#open} and keeps no reference to the secrets
 * map. {@link #toString()} never shows a secret, so a record of this type can be logged or put in an error by mistake
 * without harm.</p>
 *
 * @param connection the connection to open
 * @param secrets    its secrets, by field name; may be empty
 */
public record ResolvedConnection(VfsConnection connection, Map<String, String> secrets) {

  /**
   * Checks the parts and copies the secrets.
   *
   * @param connection the connection
   * @param secrets    the secrets
   */
  public ResolvedConnection {
    Objects.requireNonNull(connection, "connection");
    secrets = Map.copyOf(Objects.requireNonNull(secrets, "secrets"));
  }

  /**
   * A description without the secrets.
   *
   * @return the connection and the number of secrets
   */
  @Override
  public String toString() {
    return "ResolvedConnection[connection=" + connection + ", secrets=" + secrets.size() + " set]";
  }
}
