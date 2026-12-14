package io.github.rmansoor.vfs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The value types: connection, entry, page, field, preset, capability. */
class ModelTest {

  // ---- VfsConnection

  @Test
  void aConnectionHoldsNoSecretFieldAndCopiesItsSettings() {
    Map<String, String> settings = new HashMap<>(Map.of("region", "eu"));
    VfsConnection c = VfsConnection.of("s3", "sales", "bucket", settings);
    settings.put("region", "us");
    assertEquals("eu", c.setting("region"));
    assertNull(c.setting("nope"));
    assertThrows(UnsupportedOperationException.class, () -> c.settings().put("x", "y"));
    assertSame(VfsPath.ROOT, c.prefix());
    assertNull(c.authMethod());
    assertEquals(List.of("type", "name", "container", "prefix", "authMethod", "settings"),
      java.util.Arrays.stream(VfsConnection.class.getRecordComponents()).map(java.lang.reflect.RecordComponent::getName).toList(),
      "a new component must be checked: a secret must never become part of a connection");
  }

  @Test
  void aConnectionIsChecked() throws Exception {
    assertSame(VfsPath.ROOT, new VfsConnection("s3", "n", "b", null, null, Map.of()).prefix());
    for (String type : new String[] {"S3", "3s", "a b", "", "a".repeat(33), "s3/../x"}) {
      assertThrows(IllegalArgumentException.class, () -> VfsConnection.of(type, "n", "b", Map.of()), type);
    }
    for (String name : new String[] {"", " ", "a\nb", "x".repeat(201)}) {
      assertThrows(IllegalArgumentException.class, () -> VfsConnection.of("s3", name, "b", Map.of()), name);
    }
    assertThrows(IllegalArgumentException.class, () -> VfsConnection.of("s3", "n", "b\u0000", Map.of()));
    assertThrows(NullPointerException.class, () -> VfsConnection.of("s3", "n", null, Map.of()));
    VfsConnection c = VfsConnection.of("s3", "n", "b", Map.of()).withPrefix(VfsPath.of("p/q")).withAuthMethod("iam");
    assertEquals("p/q", c.prefix().toString());
    assertEquals("iam", c.authMethod());
    assertFalse(c.toString().contains("secret"));
  }

  // ---- VfsEntry

  @Test
  void anEntryIsAFileOrAFolder() throws Exception {
    Instant t = Instant.parse("2026-12-13T10:00:00Z");
    VfsEntry f = VfsEntry.file(VfsPath.of("a/b.csv"), 12, t);
    assertEquals("b.csv", f.name());
    assertTrue(f.isFile() && !f.isFolder());
    VfsEntry d = VfsEntry.folder(VfsPath.of("a"));
    assertTrue(d.isFolder());
    assertEquals(VfsEntry.UNKNOWN_SIZE, d.size());
    assertNull(d.modified());
    assertEquals(0, VfsEntry.file(VfsPath.of("empty"), 0, null).size());
    assertThrows(IllegalArgumentException.class, () -> VfsEntry.file(VfsPath.ROOT, -2, null));
    assertThrows(IllegalArgumentException.class, () -> new VfsEntry(VfsPath.ROOT, VfsEntry.Kind.FOLDER, 5, null));
    assertThrows(NullPointerException.class, () -> new VfsEntry(null, VfsEntry.Kind.FILE, 1, null));
  }

  // ---- Page

  @Test
  void aPageIsImmutableAndKnowsWhetherMoreFollow() throws Exception {
    List<VfsEntry> list = new java.util.ArrayList<>(List.of(VfsEntry.folder(VfsPath.of("a"))));
    Page last = new Page(list, null);
    list.clear();
    assertEquals(1, last.entries().size());
    assertFalse(last.hasMore());
    assertTrue(new Page(List.of(), "t").hasMore());
    assertThrows(UnsupportedOperationException.class, () -> last.entries().clear());
  }

  @Test
  void theLimitIsOneToOneThousand() {
    assertEquals(1000, Page.MAX_LIMIT);
    assertEquals(1000, Page.limit(0));
    assertEquals(1000, Page.limit(-5));
    assertEquals(1, Page.limit(1));
    assertEquals(500, Page.limit(500));
    assertEquals(1000, Page.limit(1000));
    assertEquals(1000, Page.limit(1001));
    assertEquals(1000, Page.limit(Integer.MAX_VALUE));
  }

  // ---- VfsField and VfsPreset

  @Test
  void aFieldIsChecked() {
    VfsField f = VfsField.string("accessKey", "Access key").asRequired().forAuth("keys").withHelp("h").withDefault("d");
    assertTrue(f.required() && !f.secret());
    assertTrue(f.appliesTo("keys") && !f.appliesTo("iam"));
    assertTrue(VfsField.string("region", "Region").appliesTo("anything"));
    assertEquals("d", f.defaultValue());
    assertEquals("h", f.help());
    assertTrue(VfsField.secret("k", "K").secret());
    for (String bad : new String[] {"", "1a", "a b", "a/b", "_a"}) {
      assertThrows(IllegalArgumentException.class, () -> VfsField.string(bad, "x"), bad);
    }
    assertThrows(IllegalArgumentException.class, () -> VfsField.choice("c", "C", List.of()));
    assertThrows(IllegalArgumentException.class, () -> VfsField.string("c", "C").ofType(VfsField.Type.NUMBER).withDefault("1").ofType(VfsField.Type.CHOICE));
    assertThrows(IllegalArgumentException.class, () -> new VfsField("c", "C", VfsField.Type.STRING, false, false, Set.of(), List.of("x"), null, null));
    assertThrows(IllegalArgumentException.class, () -> VfsField.secret("k", "K").withDefault("hunter2"));
    assertThrows(IllegalArgumentException.class, () -> VfsField.secret("k", "K").ofType(VfsField.Type.BOOLEAN));
    assertThrows(UnsupportedOperationException.class, () -> f.authMethods().add("x"));
  }

  @Test
  void aPresetIsChecked() {
    VfsPreset p = new VfsPreset("minio", "MinIO", Map.of("pathStyle", "true"));
    assertEquals("true", p.settings().get("pathStyle"));
    for (String bad : new String[] {"MinIO", "", "a b", "-a"}) {
      assertThrows(IllegalArgumentException.class, () -> new VfsPreset(bad, "x", Map.of()), bad);
    }
  }

  // ---- Capability and the provider defaults

  @Test
  void aProviderHasNoPresetsOrSizeLimitByDefault() {
    VfsProvider p = new VfsProvider() {
      @Override public String type() { return "x"; }
      @Override public String label() { return "X"; }
      @Override public List<VfsField> fields() { return List.of(); }
      @Override public List<String> authMethods() { return List.of("none"); }
      @Override public Set<Capability> capabilities() { return Set.of(); }
      @Override public VfsClient open(VfsConnection c, Map<String, String> s) { throw new UnsupportedOperationException(); }
    };
    assertEquals(List.of(), p.presets());
    assertEquals(OptionalLong.empty(), p.maxObjectSize());
    assertEquals(3, Capability.values().length);
  }

  // ---- VfsClient defaults

  @Test
  void copyIsUnsupportedAndExistsFollowsStat() throws Exception {
    VfsClient c = new VfsClient() {
      @Override public Page list(VfsPath f, String g, int l, String t) { return new Page(List.of(), null); }
      @Override public VfsEntry stat(VfsPath p) throws VfsException {
        if (p.toString().equals("here")) {
          return VfsEntry.folder(p);
        }
        if (p.toString().equals("denied")) {
          throw new VfsException.AccessDenied("no");
        }
        throw new VfsException.NotFound("no");
      }
      @Override public java.io.InputStream read(VfsPath f) { return null; }
      @Override public VfsEntry write(VfsPath f, java.io.InputStream in, long n, String t, boolean o) { return null; }
      @Override public void mkdir(VfsPath f) { }
      @Override public void delete(VfsPath p) { }
      @Override public void probe() { }
      @Override public void close() { }
    };
    assertTrue(c.exists(VfsPath.of("here")));
    assertFalse(c.exists(VfsPath.of("gone")));
    assertThrows(VfsException.AccessDenied.class, () -> c.exists(VfsPath.of("denied")));
    assertThrows(VfsException.Unsupported.class, () -> c.copy(VfsPath.of("a"), VfsPath.of("b"), false));
  }

  @Test
  void everyErrorKindIsAVfsException() {
    List<VfsException> all = List.of(new VfsException.NotFound("m"), new VfsException.AlreadyExists("m"), new VfsException.AccessDenied("m"),
      new VfsException.Unsupported("m"), new VfsException.Unavailable("m"), new VfsException.InvalidPath("m"), new VfsException.NotEmpty("m"),
      new VfsException.NotFound("m", new RuntimeException("c")), new VfsException.AlreadyExists("m", new RuntimeException("c")),
      new VfsException.AccessDenied("m", new RuntimeException("c")), new VfsException.Unsupported("m", new RuntimeException("c")),
      new VfsException.Unavailable("m", new RuntimeException("c")));
    assertEquals(12, all.size());
    for (VfsException e : all) {
      assertEquals("m", e.getMessage());
      assertFalse(((Object) e) instanceof RuntimeException, "errors are checked");
    }
    assertEquals("c", all.get(7).getCause().getMessage());
    assertEquals(7, java.util.stream.Stream.of(VfsException.class.getDeclaredClasses()).count());
  }
}
