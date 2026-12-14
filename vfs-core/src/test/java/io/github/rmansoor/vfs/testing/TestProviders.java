package io.github.rmansoor.vfs.testing;

import io.github.rmansoor.vfs.Capability;
import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsField;
import io.github.rmansoor.vfs.VfsPreset;
import io.github.rmansoor.vfs.VfsProvider;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Providers for the tests, listed in the test class path's META-INF/services file (some deliberately broken). */
public final class TestProviders {

  private TestProviders() {
  }

  /** A provider with every kind of field. */
  public static class Fake implements VfsProvider {
    @Override
    public String type() {
      return "fake";
    }

    @Override
    public String label() {
      return "Fake storage";
    }

    @Override
    public List<VfsField> fields() {
      return List.of(
        VfsField.string("region", "Region").asRequired(),
        VfsField.string("accessKey", "Access key").asRequired().forAuth("keys"),
        VfsField.secret("secretKey", "Secret key").asRequired().forAuth("keys"),
        VfsField.secret("sessionToken", "Session token").forAuth("keys"),
        VfsField.string("port", "Port").ofType(VfsField.Type.NUMBER),
        VfsField.string("pathStyle", "Path style").ofType(VfsField.Type.BOOLEAN),
        VfsField.choice("mode", "Mode", List.of("fast", "safe")));
    }

    @Override
    public List<String> authMethods() {
      return List.of("keys", "iam");
    }

    @Override
    public Set<Capability> capabilities() {
      return Set.of(Capability.CONDITIONAL_CREATE);
    }

    @Override
    public List<VfsPreset> presets() {
      return List.of(new VfsPreset("minio", "MinIO", Map.of("pathStyle", "true")));
    }

    @Override
    public VfsClient open(VfsConnection connection, Map<String, String> secrets) throws VfsException {
      throw new VfsException.Unsupported("The fake provider opens nothing.");
    }
  }

  /** The same type as {@link Fake}, found later: it must lose. */
  public static class Duplicate extends Fake {
    @Override
    public String label() {
      return "Duplicate of fake";
    }
  }

  /** A second, valid provider that sorts before "fake". */
  public static class Alpha extends Fake {
    @Override
    public String type() {
      return "alpha";
    }
  }

  /** A type that is not allowed. */
  public static class BadType extends Fake {
    @Override
    public String type() {
      return "Bad Type";
    }
  }

  /** A provider that fails when asked about itself. */
  public static class Throws extends Fake {
    @Override
    public String type() {
      throw new IllegalStateException("broken");
    }
  }

  /** A provider that fails to construct. */
  public static class ConstructorFails extends Fake {
    /** Always fails. */
    public ConstructorFails() {
      throw new IllegalStateException("cannot construct");
    }
  }

  /** A provider with no authentication methods. */
  public static class NoAuth extends Fake {
    @Override
    public String type() {
      return "noauth";
    }

    @Override
    public List<String> authMethods() {
      return List.of();
    }
  }
}
