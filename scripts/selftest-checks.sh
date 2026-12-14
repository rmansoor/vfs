#!/usr/bin/env bash
# Shows that scripts/CheckBuild.java fails when it should (run by CI): a Java 11 class, a class and a source file that
# mention the Pentaho packages, and a pom with a Pentaho dependency. A check that never fails proves nothing.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
JAVA="${JAVA_HOME:+$JAVA_HOME/bin/}java"
JAVAC="${JAVA_HOME:+$JAVA_HOME/bin/}javac"
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
PKG="org.pent""aho"   # not written whole here, so this file passes the source check too

expect_fail() { # name, expected message fragment, module dir
  if out="$("$JAVA" "$ROOT/scripts/CheckBuild.java" 61 "$3" 2>&1)"; then echo "FAIL: '$1' was not caught"; echo "$out"; exit 1; fi
  grep -q "$2" <<<"$out" || { echo "FAIL: '$1' failed with the wrong message"; echo "$out"; exit 1; }
  echo "ok: $1 is caught"
}
expect_pass() {
  "$JAVA" "$ROOT/scripts/CheckBuild.java" 61 "$2" >/dev/null || { echo "FAIL: '$1' should pass"; exit 1; }
  echo "ok: $1 passes"
}

# 1. A clean module with Java 17 bytecode passes.
m="$tmp/clean"; mkdir -p "$m/src/main/java/a" "$m/target/classes"
echo 'package a; public class A {}' > "$m/src/main/java/a/A.java"
"$JAVAC" --release 17 -d "$m/target/classes" "$m/src/main/java/a/A.java"
expect_pass "Java 17 bytecode" "$m"

# 2. Bytecode that is not Java 17.
m="$tmp/old"; mkdir -p "$m/src/main/java/a" "$m/target/classes"
echo 'package a; public class A {}' > "$m/src/main/java/a/A.java"
"$JAVAC" --release 11 -d "$m/target/classes" "$m/src/main/java/a/A.java" 2>/dev/null
expect_fail "Java 11 bytecode" "class file version 55" "$m"

# 3. A source file and a class that mention the Pentaho packages.
m="$tmp/src"; mkdir -p "$m/src/main/java/a" "$m/target/classes"
printf 'package a; public class A { String s = "%s.x"; }\n' "$PKG" > "$m/src/main/java/a/A.java"
"$JAVAC" --release 17 -d "$m/target/classes" "$m/src/main/java/a/A.java"
expect_fail "a source file that mentions the Pentaho packages" "source mentions" "$m"
rm -r "$m/src"   # only the class file is left: it must be caught on its own
expect_fail "a class file that mentions the Pentaho packages" "class file refers" "$m"

# 4. A pom with a Pentaho dependency, and one with a Kettle dependency.
for g in "$PKG" "$PKG.di" pentaho-kettle; do
  m="$tmp/pom-$g"; mkdir -p "$m"
  cat > "$m/pom.xml" <<POM
<project><modelVersion>4.0.0</modelVersion><groupId>x</groupId><artifactId>x</artifactId><version>1</version>
<dependencies><dependency><groupId>$g</groupId><artifactId>y</artifactId><version>1</version></dependency></dependencies></project>
POM
  expect_fail "a pom dependency from $g" "pom has a dependency" "$m"
done
echo "All build-check self-tests passed."
