package io.github.rmansoor.vfs.testkit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectMethod;

import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;

/**
 * Tests the kit itself. A contract suite that cannot fail proves nothing, so for each {@link Fault} this runs the named
 * kit test against a provider with that defect and requires that exactly that test fails; and it runs the same kit test
 * against a correct provider and requires that it passes.
 */
class FaultsAreCaughtTest {

  /** Runs one kit method against the in-memory provider with a fault; returns what the launcher saw. */
  private static Outcome run(Fault fault, String method) {
    FaultRun.fault = fault == null ? Fault.NONE : fault;
    try {
      var request = LauncherDiscoveryRequestBuilder.request().selectors(selectMethod(FaultRun.class, method)).build();
      Outcome out = new Outcome();
      LauncherFactory.create().execute(request, out);
      return out;
    } finally {
      FaultRun.fault = Fault.NONE;
    }
  }

  private static final class Outcome implements TestExecutionListener {
    int started;
    int skipped;
    final List<String> failed = new java.util.ArrayList<>();

    @Override
    public void executionSkipped(TestIdentifier id, String reason) {
      skipped++;
    }

    @Override
    public void executionFinished(TestIdentifier id, TestExecutionResult result) {
      if (!id.isTest()) {
        return;
      }
      started++;
      if (result.getStatus() == TestExecutionResult.Status.FAILED) {
        failed.add(id.getSource().filter(MethodSource.class::isInstance).map(s -> ((MethodSource) s).getMethodName()).orElse("?")
            + ": " + result.getThrowable().map(Throwable::getMessage).orElse(""));
      } else if (result.getStatus() == TestExecutionResult.Status.ABORTED) {
        skipped++;
      }
    }
  }

  @TestFactory
  Stream<DynamicTest> everyFaultIsCaughtByItsKitTest() {
    return Stream.of(Fault.values()).filter(f -> f != Fault.NONE).map(fault -> DynamicTest.dynamicTest(fault.name() + " is caught by " + fault.caughtBy, () -> {
      Outcome withFault = run(fault, fault.caughtBy);
      assertEquals(1, withFault.started + withFault.skipped, "the kit test must have run: " + fault.caughtBy);
      assertEquals(0, withFault.skipped, "the kit test was skipped, so it cannot catch " + fault);
      assertEquals(1, withFault.failed.size(), "the kit test " + fault.caughtBy + " must fail when " + fault + " is injected");
      assertTrue(withFault.failed.get(0).startsWith(fault.caughtBy), withFault.failed.toString());
      Outcome clean = run(null, fault.caughtBy);
      assertEquals(List.of(), clean.failed, "the kit test must pass on a correct provider: " + fault.caughtBy);
    }));
  }

  /** Every kit test is the target of at least one fault, except those that are tests of the set-up only. */
  @Test
  void everyKitTestHasAFaultThatItCatches() {
    var caught = java.util.Arrays.stream(Fault.values()).filter(f -> f != Fault.NONE).map(f -> f.caughtBy).collect(java.util.stream.Collectors.toSet());
    var all = new java.util.TreeSet<String>();
    for (var m : VfsProviderContract.class.getDeclaredMethods()) {
      if (m.isAnnotationPresent(Test.class)) {
        all.add(m.getName());
      }
    }
    all.removeAll(caught);
    // This one tests VfsPath itself, which no provider can get wrong; the mutation checks of the core cover it
    // (scripts/mutation.py, group "kit").
    all.remove("paths_refusedTextNeverBecomesAPath");
    assertEquals(java.util.Set.of(), all, "these kit tests are never shown to fail: add a Fault for each");
  }
}
