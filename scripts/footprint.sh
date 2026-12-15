#!/usr/bin/env bash
# What a provider module adds to a host: the size of its own jar, and of everything it brings at run time (its runtime
# dependencies, vfs-core included; "provided" libraries such as slf4j-api are not counted, because the host has them).
#
#   scripts/footprint.sh vfs-s3 [vfs-azure vfs-gcs ...]     (MVN_ARGS="-o" runs Maven offline)
#
# Prints, per module: the own jar, the number of runtime jars, their total, and the ten largest.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
MVN_ARGS="${MVN_ARGS:-}"
[ $# -gt 0 ] || { echo "usage: $0 module [module...]"; exit 2; }

bytes() { stat -f %z "$1" 2>/dev/null || stat -c %s "$1"; }
human() { awk -v b="$1" 'BEGIN { printf "%.2f MiB (%d bytes)", b/1048576, b }'; }

for m in "$@"; do
  (cd "$ROOT" && mvn -B -ntp -q $MVN_ARGS -pl "$m" -am package -DskipTests -Dmaven.javadoc.skip=true \
      dependency:copy-dependencies -DincludeScope=runtime -DoutputDirectory='${project.build.directory}/footprint' >/dev/null)
  own="$(ls "$ROOT/$m"/target/"$m"-*.jar | grep -v -- '-sources\|-javadoc\|-tests' | head -1)"
  total=0; count=0
  while IFS= read -r j; do total=$((total + $(bytes "$j"))); count=$((count + 1)); done < <(ls "$ROOT/$m"/target/footprint/*.jar)
  echo "== $m"
  echo "own jar:            $(human "$(bytes "$own")")"
  echo "runtime jars:       $count, $(human "$total")  (own jar not included)"
  echo "total with own jar: $(human $((total + $(bytes "$own"))))"
  echo "largest:"
  ls -S "$ROOT/$m"/target/footprint/*.jar | head -10 | while IFS= read -r j; do printf '  %10d  %s\n' "$(bytes "$j")" "$(basename "$j")"; done
done
