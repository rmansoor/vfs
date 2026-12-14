package io.github.rmansoor.vfs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class NameFilterTest {

  @Test
  void nothingOrBlankMatchesEverything() {
    assertSame(NameFilter.ALL, NameFilter.of(null));
    assertSame(NameFilter.ALL, NameFilter.of(""));
    assertSame(NameFilter.ALL, NameFilter.of("  "));
    assertSame(NameFilter.ALL, NameFilter.of(";;"));
    assertTrue(NameFilter.ALL.matchesAll() && NameFilter.ALL.test("anything"));
    assertEquals("*", NameFilter.ALL.toString());
  }

  @Test
  void starAndQuestionMarkAreTheOnlyWildcards() {
    NameFilter csv = NameFilter.of("*.csv");
    assertTrue(csv.test("orders.csv") && csv.test(".csv") && csv.test("a.b.csv"));
    assertFalse(csv.test("orders.csv.bak") || csv.test("orders.txt") || csv.test("csv"));
    NameFilter q = NameFilter.of("o?ders.csv");
    assertTrue(q.test("orders.csv") && q.test("oXders.csv"));
    assertFalse(q.test("oders.csv") || q.test("oooders.csv"));
    assertTrue(NameFilter.of("*").test("") && NameFilter.of("*").matchesAll() == false);
    assertTrue(NameFilter.of("a*b*c").test("aXbYc") && NameFilter.of("a*b*c").test("abc") && NameFilter.of("a*b*c").test("abcbc"));
    assertFalse(NameFilter.of("a*b*c").test("acb"));
    assertTrue(NameFilter.of("**a**").test("xax"));
  }

  @Test
  void regexCharactersStandForThemselves() {
    NameFilter f = NameFilter.of("a.b(1)[x]+$^{2}|.csv");
    assertTrue(f.test("a.b(1)[x]+$^{2}|.csv"));
    assertFalse(f.test("aXb(1)[x]+$^{2}|.csv"));
    assertFalse(NameFilter.of(".*(").test("abc"));
    assertTrue(NameFilter.of(".*(").test(".abc("));
  }

  @Test
  void severalPatternsAreAlternatives() {
    NameFilter f = NameFilter.of("*.csv;*.txt");
    assertTrue(f.test("a.csv") && f.test("a.txt"));
    assertFalse(f.test("a.json"));
    assertTrue(NameFilter.of(" *.csv ; ; *.txt ").test("b.txt"));
    assertEquals("*.csv;*.txt", f.toString());
  }

  @Test
  void caseIsIgnored() {
    assertTrue(NameFilter.of("o?ders.CSV").test("orders.csv"));
    assertTrue(NameFilter.of("*.csv").test("ORDERS.CSV"));
    assertTrue(NameFilter.of("ÄÖ*").test("äöx"));
  }

  @Test
  void aFilterMatchesAWholeNameOnly() {
    assertFalse(NameFilter.of("orders").test("orders.csv"));
    assertTrue(NameFilter.of("orders").test("orders"));
    assertFalse(NameFilter.of("a/b").test("b"));
  }

  @Test
  void aHostileFilterCannotSlowTheMatcher() {
    String pattern = "a*".repeat(100) + "b";
    NameFilter f = NameFilter.of(pattern);
    assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertFalse(f.test("a".repeat(5000))));
  }

  @Test
  void aVeryLongFilterIsRefused() {
    assertEquals(256, NameFilter.MAX_LENGTH);
    NameFilter.of("a".repeat(256));
    assertThrows(IllegalArgumentException.class, () -> NameFilter.of("a".repeat(257)));
  }
}
