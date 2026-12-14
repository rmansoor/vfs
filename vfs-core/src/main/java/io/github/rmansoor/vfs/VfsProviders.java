package io.github.rmansoor.vfs;

import java.lang.System.Logger.Level;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;

/**
 * Finds the {@link VfsProvider}s on the class path, through {@link ServiceLoader}. A provider jar lists its class in
 * {@code META-INF/services/io.github.rmansoor.vfs.VfsProvider}; the host needs no code per provider, and gets exactly
 * the providers whose jars it has.
 *
 * <p>One broken provider must not take the others down. A class that cannot be loaded, a provider that fails its
 * constructor, one whose {@link VfsProvider#type()} is not valid, and a second provider of an already seen type are
 * each skipped with a warning to the {@code io.github.rmansoor.vfs} logger ({@link System.Logger}). With two providers
 * of one type the first found wins. The result is sorted by type.</p>
 *
 * <p>Plugin hosts (OSGi, PDI plugins, servlet containers) keep libraries in their own class loader. Use
 * {@link #load(ClassLoader)} with the loader that holds the provider jars. {@link #all()} uses the loader of this
 * library. Nothing is cached: each call looks again, so a host that wants to cache does so itself.</p>
 */
public final class VfsProviders {

  private static final System.Logger LOG = System.getLogger("io.github.rmansoor.vfs");

  private static final int MAX_FAILURES = 100;

  private VfsProviders() {
  }

  /**
   * The providers visible to this library's class loader.
   *
   * @return the providers, sorted by type; unmodifiable
   */
  public static List<VfsProvider> all() {
    return load(VfsProviders.class.getClassLoader());
  }

  /**
   * The providers visible to a class loader.
   *
   * @param loader the loader that holds the provider jars (not {@code null})
   * @return the providers, sorted by type; unmodifiable
   */
  public static List<VfsProvider> load(ClassLoader loader) {
    return collect(ServiceLoader.load(VfsProvider.class, loader).iterator());
  }

  /**
   * The provider of a type.
   *
   * @param type the type, such as {@code s3}
   * @return the provider, or empty when no jar provides it
   */
  public static Optional<VfsProvider> of(String type) {
    return all().stream().filter(p -> p.type().equals(type)).findFirst();
  }

  /**
   * The provider of a type, or an error that says which types exist.
   *
   * @param type the type
   * @return the provider
   * @throws VfsException.Unsupported when no provider has the type
   */
  public static VfsProvider require(String type) throws VfsException.Unsupported {
    List<VfsProvider> all = all();
    return all.stream().filter(p -> p.type().equals(type)).findFirst().orElseThrow(() ->
      new VfsException.Unsupported("No VFS provider for '" + type + "' is installed; installed: "
        + all.stream().map(VfsProvider::type).toList() + "."));
  }

  /** Collects providers from an iterator that may throw while loading one. Visible for tests. */
  static List<VfsProvider> collect(Iterator<VfsProvider> it) {
    Map<String, VfsProvider> byType = new LinkedHashMap<>();
    int failures = 0;
    while (failures < MAX_FAILURES) {
      VfsProvider p;
      try {
        if (!it.hasNext()) {
          break;
        }
        p = it.next();
      } catch (ServiceConfigurationError | RuntimeException | LinkageError e) {
        failures++;
        LOG.log(Level.WARNING, "A VFS provider was skipped, it could not be loaded: {0}", String.valueOf(e.getMessage()));
        continue;
      }
      String problem = problem(p);
      if (problem != null) {
        LOG.log(Level.WARNING, "A VFS provider ({0}) was skipped: {1}", p.getClass().getName(), problem);
      } else if (byType.containsKey(p.type())) {
        LOG.log(Level.WARNING, "The VFS provider {0} was skipped: type ''{1}'' is already provided by {2}",
          p.getClass().getName(), p.type(), byType.get(p.type()).getClass().getName());
      } else {
        byType.put(p.type(), p);
      }
    }
    List<VfsProvider> out = new ArrayList<>(byType.values());
    out.sort(Comparator.comparing(VfsProvider::type));
    return List.copyOf(out);
  }

  private static String problem(VfsProvider p) {
    try {
      String type = p.type();
      if (type == null || !type.matches(VfsConnection.TYPE_PATTERN)) {
        return "its type is not valid";
      }
      if (p.label() == null || p.authMethods() == null || p.authMethods().isEmpty() || p.fields() == null
        || p.capabilities() == null) {
        return "its description is incomplete (label, authentication methods, fields and capabilities are required)";
      }
      return null;
    } catch (RuntimeException | LinkageError e) {
      return "it failed when asked to describe itself: " + e.getClass().getName();
    }
  }
}
