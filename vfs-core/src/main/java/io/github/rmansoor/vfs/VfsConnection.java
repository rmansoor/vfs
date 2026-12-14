package io.github.rmansoor.vfs;

import java.util.Map;
import java.util.Objects;

/**
 * Where and how to reach a storage service: everything about a connection <em>except its secrets</em>. The host
 * stores connections (and their secrets, apart and encrypted), and hands a connection and its secrets to
 * {@link VfsProvider#open} for each use. A connection holds nothing that is not safe to show or log, which is why
 * secrets are never a field of it.
 *
 * @param type       the {@link VfsProvider#type()} that serves it
 * @param name       the host's name for the connection, used in messages (for example in {@code vfsc://name/path});
 *                   the library gives it no meaning
 * @param container  the top of the store: a bucket, a blob container, or for a local provider a folder; may be empty
 *                   when the provider has no such thing
 * @param prefix     the connection's root inside the container, {@link VfsPath#ROOT} for the top. Every path a client
 *                   receives is relative to this root, and is confined to it
 * @param authMethod one of the provider's {@link VfsProvider#authMethods()}, or {@code null} for its default (the
 *                   first)
 * @param settings   the values of the provider's non-secret {@link VfsField fields}, by name; unmodifiable, and
 *                   never holding a secret
 */
public record VfsConnection(String type, String name, String container, VfsPath prefix, String authMethod,
                            Map<String, String> settings) {

  /** The pattern a provider type must match: lower case letters, digits and {@code -}, starting with a letter. */
  public static final String TYPE_PATTERN = "[a-z][a-z0-9-]{0,31}";

  /**
   * Checks the parts and copies the settings.
   *
   * @param type the provider type
   * @param name the host's name for the connection
   * @param container the bucket, container or folder
   * @param prefix the root inside the container; null means the top
   * @param authMethod the authentication method; null means the default
   * @param settings the non-secret settings
   */
  public VfsConnection {
    Objects.requireNonNull(type, "type");
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(container, "container");
    if (!type.matches(TYPE_PATTERN)) {
      throw new IllegalArgumentException("not a provider type: " + type);
    }
    if (name.isBlank() || name.length() > 200 || name.chars().anyMatch(Character::isISOControl)) {
      throw new IllegalArgumentException("a connection name is 1 to 200 characters, without control characters");
    }
    if (container.length() > VfsPath.MAX_LENGTH || container.chars().anyMatch(Character::isISOControl)) {
      throw new IllegalArgumentException("the container is too long or has a control character");
    }
    prefix = prefix == null ? VfsPath.ROOT : prefix;
    settings = Map.copyOf(Objects.requireNonNull(settings, "settings"));
  }

  /**
   * A connection with the root of its container as its root and the provider's default authentication.
   *
   * @param type      the provider type
   * @param name      the host's name for the connection
   * @param container the bucket, container or folder
   * @param settings  the non-secret settings
   * @return the connection
   */
  public static VfsConnection of(String type, String name, String container, Map<String, String> settings) {
    return new VfsConnection(type, name, container, VfsPath.ROOT, null, settings);
  }

  /**
   * A copy with another root inside the container.
   *
   * @param newPrefix the new prefix
   * @return the new connection
   */
  public VfsConnection withPrefix(VfsPath newPrefix) {
    return new VfsConnection(type, name, container, newPrefix, authMethod, settings);
  }

  /**
   * A copy with another authentication method.
   *
   * @param method the method, or {@code null} for the provider's default
   * @return the new connection
   */
  public VfsConnection withAuthMethod(String method) {
    return new VfsConnection(type, name, container, prefix, method, settings);
  }

  /**
   * The value of a setting.
   *
   * @param key the field name
   * @return the value, or {@code null} when not set
   */
  public String setting(String key) {
    return settings.get(key);
  }
}
