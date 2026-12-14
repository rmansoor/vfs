package io.github.rmansoor.vfs;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;

/**
 * One kind of storage (Amazon S3, Azure Blob Storage, a local folder, ...): what it is called, what a connection to
 * it needs, what it can do, and how to open a {@link VfsClient}. Providers are found with {@link VfsProviders}, so
 * a provider class is listed in {@code META-INF/services/io.github.rmansoor.vfs.VfsProvider} and has a public
 * constructor without arguments.
 *
 * <p>Implementations are stateless and thread-safe: one instance serves every connection of its type at once.
 * Everything here describes the provider and does not depend on a connection, except {@link #open} and
 * {@link #problems}.</p>
 */
public interface VfsProvider {

  /**
   * The key of this kind of storage, which a {@link VfsConnection} names: lower case letters, digits and
   * {@code -}, starting with a letter (see {@link VfsConnection#TYPE_PATTERN}). Stable for ever once released.
   *
   * @return the type, for example {@code s3}
   */
  String type();

  /**
   * The name to show to users.
   *
   * @return the label, in English, for example {@code Amazon S3}
   */
  String label();

  /**
   * The settings and secrets a connection of this type takes, in the order to show them.
   *
   * @return the fields; unmodifiable
   */
  List<VfsField> fields();

  /**
   * The ways to authenticate. A {@link VfsField} names the methods it applies to.
   *
   * @return the method names; the first is the default; never empty
   */
  List<String> authMethods();

  /**
   * What this provider can do beyond the basics.
   *
   * @return the capabilities; unmodifiable
   */
  Set<Capability> capabilities();

  /**
   * Ready-made settings for services that speak this provider's protocol (for example S3-compatible stores).
   *
   * @return the presets; empty for most providers
   */
  default List<VfsPreset> presets() {
    return List.of();
  }

  /**
   * The largest file the store accepts, when it has such a limit.
   *
   * @return the size in bytes, or empty when there is no limit or it is not known
   */
  default OptionalLong maxObjectSize() {
    return OptionalLong.empty();
  }

  /**
   * Opens a client for a connection. This checks the arguments and builds the client, and does not need to contact
   * the store: {@link VfsClient#probe} does that. The client keeps what it needs of the secrets; the host keeps
   * nothing alive that it does not want to, and closes the client when it is done.
   *
   * @param connection the connection, whose {@link VfsConnection#type()} is this provider's
   * @param secrets    the secret field values by field name, as the host just unsealed them; never stored, logged or
   *                   put in a message by the library (use a {@link Scrubber} made from them). The provider copies
   *                   what it keeps.
   * @return a client; the caller closes it
   * @throws VfsException when the connection or secrets are unusable, or the store cannot be set up. The
   *                      {@link VfsException.InvalidPath} subclass is for an invalid prefix.
   * @throws IllegalArgumentException when the connection is of another type
   */
  VfsClient open(VfsConnection connection, Map<String, String> secrets) throws VfsException;

  /**
   * Checks a connection and its secrets against {@link #fields()}, without contacting the store, so that a host can
   * tell the user what to fix before it saves or opens. It reports: an unknown authentication method; a required
   * field with no value (for the method in use); a value that is not a number, a boolean, or one of the choices; a
   * setting or secret that no field names; and a secret field's value found among the settings (a secret that was
   * about to be stored in the clear). The texts name fields and never contain a value.
   *
   * <p>Providers may override this to add checks of their own, and should keep the same promise about values.</p>
   *
   * @param connection the connection
   * @param secrets    the secrets by field name (may be empty)
   * @return one text per problem; empty when the connection is fine
   */
  default List<String> problems(VfsConnection connection, Map<String, String> secrets) {
    List<String> out = new ArrayList<>();
    if (!type().equals(connection.type())) {
      out.add("The connection is of type '" + connection.type() + "', not '" + type() + "'.");
      return out;
    }
    String method = connection.authMethod() == null ? authMethods().get(0) : connection.authMethod();
    if (!authMethods().contains(method)) {
      out.add("'" + method + "' is not an authentication method of " + label() + " (one of " + authMethods() + ").");
      method = authMethods().get(0);
    }
    Map<String, VfsField> byName = new HashMap<>();
    for (VfsField f : fields()) {
      byName.put(f.name(), f);
    }
    for (String key : connection.settings().keySet()) {
      VfsField f = byName.get(key);
      if (f == null) {
        out.add("'" + key + "' is not a setting of " + label() + ".");
      } else if (f.secret()) {
        out.add("'" + key + "' is a secret and must not be kept with the settings.");
      }
    }
    for (String key : secrets.keySet()) {
      VfsField f = byName.get(key);
      if (f == null) {
        out.add("'" + key + "' is not a secret of " + label() + ".");
      } else if (!f.secret()) {
        out.add("'" + key + "' is not a secret, so it belongs with the settings.");
      }
    }
    for (VfsField f : fields()) {
      if (!f.appliesTo(method)) {
        continue;
      }
      String value = f.secret() ? secrets.get(f.name()) : connection.settings().get(f.name());
      if (value == null || value.isEmpty()) {
        if (f.required()) {
          out.add("'" + f.name() + "' is required" + (f.authMethods().isEmpty() ? "" : " for " + method) + ".");
        }
        continue;
      }
      switch (f.type()) {
        case NUMBER -> {
          try {
            Long.parseLong(value.trim());
          } catch (NumberFormatException e) {
            out.add("'" + f.name() + "' must be a whole number.");
          }
        }
        case BOOLEAN -> {
          if (!value.equals("true") && !value.equals("false")) {
            out.add("'" + f.name() + "' must be true or false.");
          }
        }
        case CHOICE -> {
          if (!f.choices().contains(value)) {
            out.add("'" + f.name() + "' must be one of " + f.choices() + ".");
          }
        }
        default -> {
        }
      }
    }
    return out;
  }
}
