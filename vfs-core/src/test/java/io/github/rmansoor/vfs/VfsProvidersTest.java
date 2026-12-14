package io.github.rmansoor.vfs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.rmansoor.vfs.testing.TestProviders;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.ServiceConfigurationError;
import org.junit.jupiter.api.Test;

class VfsProvidersTest {

  @Test
  void theServiceFileIsReadAndBrokenProvidersAreSkipped() {
    List<VfsProvider> all = VfsProviders.all();
    // Listed: Fake, a missing class, a failing constructor, a bad type, a duplicate type, one that throws, no auth methods, Alpha.
    assertEquals(List.of("alpha", "fake"), all.stream().map(VfsProvider::type).toList());
    assertEquals("Fake storage", all.get(1).label());
    assertEquals(TestProviders.Fake.class, all.get(1).getClass(), "the first of two providers of one type wins");
  }

  @Test
  void aProviderIsFoundByType() throws Exception {
    assertEquals("fake", VfsProviders.of("fake").orElseThrow().type());
    assertEquals(Optional.empty(), VfsProviders.of("s3"));
    assertEquals(Optional.empty(), VfsProviders.of("noauth"));
    assertEquals(Optional.empty(), VfsProviders.of("Bad Type"));
    assertEquals("alpha", VfsProviders.require("alpha").type());
    VfsException.Unsupported e = assertThrows(VfsException.Unsupported.class, () -> VfsProviders.require("s3"));
    assertTrue(e.getMessage().contains("'s3'") && e.getMessage().contains("[alpha, fake]"), e.getMessage());
  }

  @Test
  void aHostCanLoadFromItsOwnClassLoader() {
    List<VfsProvider> viaLoader = VfsProviders.load(Thread.currentThread().getContextClassLoader());
    assertEquals(List.of("alpha", "fake"), viaLoader.stream().map(VfsProvider::type).toList());
    // An empty loader finds nothing, and does not fail.
    assertEquals(List.of(), VfsProviders.load(new java.net.URLClassLoader(new java.net.URL[0], null)));
  }

  @Test
  void theResultCannotBeChanged() {
    assertThrows(UnsupportedOperationException.class, () -> VfsProviders.all().add(new TestProviders.Fake()));
  }

  @Test
  void errorsWhileIteratingDoNotStopTheOthers() {
    List<Object> steps = new ArrayList<>(List.of(new TestProviders.Alpha(), new ServiceConfigurationError("bad file"),
      new IllegalStateException("odd"), new NoClassDefFoundError("Missing"), new TestProviders.Fake()));
    Iterator<VfsProvider> it = new Iterator<>() {
      private Object pending;

      @Override
      public boolean hasNext() {
        if (pending == null && !steps.isEmpty()) {
          pending = steps.remove(0);
        }
        if (pending instanceof Error error && !(pending instanceof NoClassDefFoundError)) {
          pending = null;
          throw error;
        }
        return pending != null;
      }

      @Override
      public VfsProvider next() {
        Object p = pending;
        pending = null;
        if (p instanceof RuntimeException r) {
          throw r;
        }
        if (p instanceof Error e) {
          throw e;
        }
        return (VfsProvider) p;
      }
    };
    assertEquals(List.of("alpha", "fake"), VfsProviders.collect(it).stream().map(VfsProvider::type).toList());
  }

  @Test
  void aForeverFailingIteratorEnds() {
    Iterator<VfsProvider> forever = new Iterator<>() {
      @Override
      public boolean hasNext() {
        throw new ServiceConfigurationError("always");
      }

      @Override
      public VfsProvider next() {
        throw new AssertionError();
      }
    };
    assertEquals(List.of(), VfsProviders.collect(forever));
  }

  @Test
  void aTypeThatFailsToDescribeItselfIsSkippedWhateverTheError() {
    List<VfsProvider> one = VfsProviders.collect(List.<VfsProvider>of(new TestProviders.Throws(), new TestProviders.Fake()).iterator());
    assertEquals(1, one.size());
    assertSame(TestProviders.Fake.class, one.get(0).getClass());
  }
}
