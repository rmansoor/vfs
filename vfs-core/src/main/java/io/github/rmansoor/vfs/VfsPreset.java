package io.github.rmansoor.vfs;

import java.util.Map;
import java.util.Objects;

/**
 * A ready-made set of settings for a service that speaks a provider's protocol, for example the endpoint and
 * path-style setting of MinIO or Cloudflare R2 for an S3 provider. A host's form offers presets and copies the
 * settings into the new connection, where the user can change them. A preset never holds a secret.
 *
 * @param key      a short stable id, lower case letters, digits and {@code -}
 * @param label    the name to show
 * @param settings values for the provider's non-secret {@link VfsField fields}, by field name; unmodifiable
 */
public record VfsPreset(String key, String label, Map<String, String> settings) {

  /**
   * Checks the parts and copies the settings.
   *
   * @param key the id
   * @param label the name to show
   * @param settings the settings it fills in
   */
  public VfsPreset {
    Objects.requireNonNull(key, "key");
    Objects.requireNonNull(label, "label");
    if (!key.matches("[a-z0-9][a-z0-9-]{0,31}")) {
      throw new IllegalArgumentException("a preset key is lower case letters, digits and -");
    }
    settings = Map.copyOf(Objects.requireNonNull(settings, "settings"));
  }
}
