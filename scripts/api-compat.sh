#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 CrossWalk Data
# SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary
#
# API compatibility report (CWBA-1321, report only): compares the jar this build made with the jar of the latest release
# of the same library, using japicmp, and says the smallest version bump the difference needs. It never fails the build:
# a problem in the check itself is a warning, and the exit code is always 0. Blocking comes later (CWBA-1316), after
# two weeks of reports.
#
# The same file is kept in helix-plugin-core, vfs and pentaho-studio-common (scripts/api-compat.sh). Settings come from
# the environment so a repository only writes a caller step:
#   API_NAME            name in the report, for example vfs-core
#   API_BASELINE_REPO   owner/repo whose latest release holds the baseline jar
#   API_BASELINE_ASSET  asset name of the baseline jar, with {version} for the release version (no "v"), for example vfs-core-{version}.jar
#   API_NEW_JAR         the jar built from this commit
#   API_EXCLUDE         japicmp exclude list (default: *.internal and *.impl packages)
#   API_SPI_INCLUDE     optional japicmp include list: a second, separate report for the public SPI packages
#   API_PR_LABEL        optional bump label of the pull request (bump:major|minor|patch|none), compared with the result
#   API_BASELINE_JAR    use this jar as the baseline instead of the release (for tests of this script)
#   API_OUT             output folder (default api-compat-out); report.md, report.xml (and report-spi.*) are written there
# Needs java 17+, python3, curl, gh (GH_TOKEN in the environment) and sha256sum or shasum.
set -uo pipefail

JAPICMP_VERSION=0.23.1
JAPICMP_SHA256=f2300a8531b68e25b678247874a1eae13a07d6842a4a1236845481fc90c5c6c7

out=${API_OUT:-api-compat-out}
name=${API_NAME:?API_NAME is required}
summary=${GITHUB_STEP_SUMMARY:-/dev/null}
mkdir -p "$out"

warn() {
  echo "::warning::api-compat ($name): $*"
  { echo "### API compatibility: $name"; echo; echo "The check could not run: $*"; echo; echo "Report only; the build is not affected."; } >> "$summary"
  exit 0
}

sha256() { if command -v sha256sum >/dev/null; then sha256sum "$1" | cut -d' ' -f1; else shasum -a 256 "$1" | cut -d' ' -f1; fi; }

[ -f "${API_NEW_JAR:-}" ] || warn "the new jar ${API_NEW_JAR:-'(API_NEW_JAR unset)'} does not exist"

# japicmp itself, from Maven Central, checked against a pinned sha256
tool="$out/japicmp-$JAPICMP_VERSION.jar"
if [ ! -f "$tool" ]; then
  curl -fsSL --retry 3 -o "$tool" \
    "https://repo.maven.apache.org/maven2/com/github/siom79/japicmp/japicmp/$JAPICMP_VERSION/japicmp-$JAPICMP_VERSION-jar-with-dependencies.jar" \
    || warn "could not download japicmp $JAPICMP_VERSION"
fi
[ "$(sha256 "$tool")" = "$JAPICMP_SHA256" ] || { rm -f "$tool"; warn "japicmp $JAPICMP_VERSION does not match its pinned sha256"; }

# the baseline: the latest (non-pre-release) release of the library
if [ -n "${API_BASELINE_JAR:-}" ]; then
  old=$API_BASELINE_JAR; tag=local; asset=$(basename "$old"); API_BASELINE_REPO=${API_BASELINE_REPO:-local}
  [ -f "$old" ] || warn "the baseline jar $old does not exist"
else
  tag=$(gh release view --repo "${API_BASELINE_REPO:?API_BASELINE_REPO is required}" --json tagName -q .tagName 2>/dev/null) \
    || warn "no release found in $API_BASELINE_REPO"
  version=${tag##*/}; version=${version#v}
  asset=${API_BASELINE_ASSET:?API_BASELINE_ASSET is required}; asset=${asset//\{version\}/$version}
  mkdir -p "$out/baseline"
  gh release download "$tag" --repo "$API_BASELINE_REPO" --pattern "$asset" --dir "$out/baseline" --clobber \
    || warn "could not download $asset of $API_BASELINE_REPO $tag"
  old="$out/baseline/$asset"
  [ -f "$old" ] || warn "$asset is not in $API_BASELINE_REPO $tag"
fi

exclude=${API_EXCLUDE-'*.internal;*.internal.*;*.impl;*.impl.*'}

# Level from japicmp's XML: MAJOR when a class, method, field or constructor is binary or source incompatible (a removal
# is both); MINOR when something public was added; PATCH when members changed compatibly; NONE when the API did not
# change. (japicmp's own "semver" badge in the Markdown is not used: without version numbers in the jar names it does
# not tell an addition from a compatible change.)
level_of() {
  python3 - "$1" <<'PY'
import sys, xml.etree.ElementTree as ET
root = ET.parse(sys.argv[1]).getroot()
level = 0  # 0 none, 1 patch, 2 minor, 3 major
for c in root.iter('class'):
    st = c.get('changeStatus')
    if st == 'UNCHANGED':
        continue
    if c.get('binaryCompatible') == 'false' or c.get('sourceCompatible') == 'false' or st == 'REMOVED':
        level = max(level, 3)
    elif st == 'NEW':
        level = max(level, 2)
    else:
        level = max(level, 1)
    for tag in ('method', 'field', 'constructor'):
        for m in c.iter(tag):
            ms = m.get('changeStatus')
            if m.get('binaryCompatible') == 'false' or m.get('sourceCompatible') == 'false' or ms == 'REMOVED':
                level = max(level, 3)
            elif ms == 'NEW':
                level = max(level, 2)
            elif ms == 'MODIFIED':
                level = max(level, 1)
print(['NONE', 'PATCH', 'MINOR', 'MAJOR'][level])
PY
}

run() { # run REPORT [japicmp args...]
  local report=$1; shift
  java -jar "$tool" -o "$old" -n "$API_NEW_JAR" -m --ignore-missing-classes --markdown "$@" > "$report" 2> "$report.err" \
    || { tail -n 5 "$report.err"; return 1; }
}

args=()
[ -z "$exclude" ] || args+=(-e "$exclude")
run "$out/report.md" --xml-file "$out/report.xml" "${args[@]}" || warn "japicmp failed (see the log of the step)"
level=$(level_of "$out/report.xml") || warn "could not read the japicmp XML report"
spi_level=""
if [ -n "${API_SPI_INCLUDE:-}" ]; then
  run "$out/report-spi.md" --xml-file "$out/report-spi.xml" -i "$API_SPI_INCLUDE" "${args[@]}" || warn "japicmp failed on the SPI packages (see the log of the step)"
  spi_level=$(level_of "$out/report-spi.xml") || warn "could not read the japicmp XML report of the SPI packages"
fi

# what the pull request's label says, against what the difference needs
rank() { case "$1" in MAJOR|major) echo 3;; MINOR|minor) echo 2;; PATCH|patch) echo 1;; *) echo 0;; esac; }
verdict=""
if [ -n "${API_PR_LABEL:-}" ]; then
  have=${API_PR_LABEL#bump:}
  need=$level; [ "$spi_level" = "" ] || [ "$(rank "$spi_level")" -le "$(rank "$level")" ] || need=$spi_level
  if [ "$(rank "$have")" -ge "$(rank "$need")" ]; then verdict="The label \`$API_PR_LABEL\` covers it."
  else verdict="The label \`$API_PR_LABEL\` is lower than the smallest bump the API difference needs (\`$need\`). Report only: nothing fails."; fi
fi

{
  echo "### API compatibility: $name (report only)"
  echo
  echo "Baseline: \`$asset\` of $API_BASELINE_REPO $tag. Compared with the jar built from this commit."
  echo
  echo "| Scope | Smallest version bump the difference needs |"
  echo "|---|---|"
  echo "| whole public API | **$level** |"
  [ -z "$spi_level" ] || echo "| SPI (\`$API_SPI_INCLUDE\`) | **$spi_level** |"
  echo
  echo "MAJOR = an incompatible change (binary or source), MINOR = additions only, PATCH = compatible changes inside existing members, NONE = no API difference (a change still needs at least a PATCH release). While the major version is 0, the project may release an incompatible change as a minor version (rule to be written in the release notes)."
  [ -z "$verdict" ] || { echo; echo "$verdict"; }
  echo
  echo "Exclusions: \`${exclude:-none}\`. The full report is in the artifact api-compat-report."
} >> "$summary"

echo "api-compat $name: $level${spi_level:+ (SPI: $spi_level)} against $tag"
exit 0
