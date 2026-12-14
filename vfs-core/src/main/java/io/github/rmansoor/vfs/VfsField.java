package io.github.rmansoor.vfs;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * One setting or secret of a provider's connection, described so that a host can build a form, check input, and
 * know what to store where. A field with {@link #secret()} set goes in the secrets map handed to
 * {@link VfsProvider#open}; every other field goes in {@link VfsConnection#settings()}.
 *
 * @param name        the key, starting with a letter, then letters, digits, {@code _}, {@code .} or {@code -}
 * @param label       the name to show, in English; hosts translate it by {@code name}
 * @param type        how it is entered
 * @param secret      whether it is a secret: stored encrypted by the host, never shown again, never logged
 * @param required    whether the field must have a value when it applies
 * @param authMethods the authentication methods the field applies to (see {@link VfsProvider#authMethods}); empty
 *                    means all of them. Unmodifiable.
 * @param choices     the allowed values of a {@link Type#CHOICE} field; empty for other types. Unmodifiable.
 * @param defaultValue the value to start with, or {@code null}; a secret has none
 * @param help        a sentence for the user, or {@code null}
 */
public record VfsField(String name, String label, Type type, boolean secret, boolean required, Set<String> authMethods,
                       List<String> choices, String defaultValue, String help) {

  /** How a field is entered. */
  public enum Type {
    /** One line of text. */
    STRING,
    /** Several lines of text, such as a key file's content. */
    TEXT,
    /** A whole number. */
    NUMBER,
    /** {@code true} or {@code false}. */
    BOOLEAN,
    /** One of {@link VfsField#choices()}. */
    CHOICE
  }

  /**
   * Checks the parts and copies the collections.
   *
   * @param name the key
   * @param label the name to show
   * @param type how it is entered
   * @param secret whether it is a secret
   * @param required whether it must have a value
   * @param authMethods the methods it applies to; empty for all
   * @param choices the allowed values of a choice
   * @param defaultValue the default, or null
   * @param help a sentence for the user, or null
   */
  public VfsField {
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(label, "label");
    Objects.requireNonNull(type, "type");
    if (!name.matches("[A-Za-z][A-Za-z0-9_.-]*")) {
      throw new IllegalArgumentException("not a field name: " + name);
    }
    authMethods = Set.copyOf(Objects.requireNonNull(authMethods, "authMethods"));
    choices = List.copyOf(Objects.requireNonNull(choices, "choices"));
    if (type == Type.CHOICE && choices.isEmpty()) {
      throw new IllegalArgumentException("a choice field needs choices: " + name);
    }
    if (type != Type.CHOICE && !choices.isEmpty()) {
      throw new IllegalArgumentException("only a choice field has choices: " + name);
    }
    if (secret && defaultValue != null) {
      throw new IllegalArgumentException("a secret has no default value: " + name);
    }
    if (secret && type == Type.BOOLEAN) {
      throw new IllegalArgumentException("a secret is text: " + name);
    }
  }

  /**
   * An optional one-line text setting that applies to every authentication method. Use the {@code with} methods to
   * change it.
   *
   * @param name  the key
   * @param label the name to show
   * @return the field
   */
  public static VfsField string(String name, String label) {
    return new VfsField(name, label, Type.STRING, false, false, Set.of(), List.of(), null, null);
  }

  /**
   * An optional secret, one line, that applies to every authentication method.
   *
   * @param name  the key
   * @param label the name to show
   * @return the field
   */
  public static VfsField secret(String name, String label) {
    return new VfsField(name, label, Type.STRING, true, false, Set.of(), List.of(), null, null);
  }

  /**
   * An optional choice field.
   *
   * @param name    the key
   * @param label   the name to show
   * @param choices the allowed values
   * @return the field
   */
  public static VfsField choice(String name, String label, List<String> choices) {
    return new VfsField(name, label, Type.CHOICE, false, false, Set.of(), choices, null, null);
  }

  /**
   * A copy that must have a value.
   *
   * @return the new field
   */
  public VfsField asRequired() {
    return new VfsField(name, label, type, secret, true, authMethods, choices, defaultValue, help);
  }

  /**
   * A copy that applies only to the given authentication methods.
   *
   * @param methods the methods
   * @return the new field
   */
  public VfsField forAuth(String... methods) {
    return new VfsField(name, label, type, secret, required, Set.of(methods), choices, defaultValue, help);
  }

  /**
   * A copy with another type.
   *
   * @param newType the type
   * @return the new field
   */
  public VfsField ofType(Type newType) {
    return new VfsField(name, label, newType, secret, required, authMethods, choices, defaultValue, help);
  }

  /**
   * A copy with a default value.
   *
   * @param value the default
   * @return the new field
   */
  public VfsField withDefault(String value) {
    return new VfsField(name, label, type, secret, required, authMethods, choices, value, help);
  }

  /**
   * A copy with a help sentence.
   *
   * @param text the help
   * @return the new field
   */
  public VfsField withHelp(String text) {
    return new VfsField(name, label, type, secret, required, authMethods, choices, defaultValue, text);
  }

  /**
   * Whether the field applies to an authentication method.
   *
   * @param method the method
   * @return true when the field applies to every method or to this one
   */
  public boolean appliesTo(String method) {
    return authMethods.isEmpty() || authMethods.contains(method);
  }
}
