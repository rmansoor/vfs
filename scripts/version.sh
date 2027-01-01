#!/usr/bin/env bash
# Semantic versioning for this repository. VERSION (at the root) is the single source of truth; this
# script copies it into every file that also carries the version, and checks that they agree.
#
#   scripts/version.sh                 print the current version (same as `get`)
#   scripts/version.sh set 1.4.0       set VERSION and every versioned file (X.Y.Z[-pre], e.g. 1.4.0-rc.1)
#   scripts/version.sh sync            copy VERSION into every versioned file
#   scripts/version.sh check           exit 1 when a versioned file disagrees with VERSION
#   scripts/version.sh valid 1.4.0     exit 1 unless the argument is a semantic version
#   scripts/version.sh release         print the release version: VERSION without -SNAPSHOT
#   scripts/version.sh next minor      print the next development version (patch|minor|major), e.g. 1.5.0-SNAPSHOT
#
# The default branch always carries X.Y.Z-SNAPSHOT; only a release commit (tagged vX.Y.Z) carries X.Y.Z.
# See RELEASING.md.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
VERSION_FILE="$ROOT/VERSION"

# Files that carry the version: the project <version> of each pom (the first <version> element, so keep
# it ahead of any other), and the "version" of each npm package (none here).
POMS=(pom.xml vfs-core/pom.xml vfs-testkit/pom.xml vfs-commons/pom.xml vfs-local/pom.xml vfs-s3/pom.xml vfs-azure/pom.xml vfs-gcs/pom.xml vfs-sftp/pom.xml vfs-smb/pom.xml)
NPM_PACKAGES=()

SEMVER='^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)(-[0-9A-Za-z-]+(\.[0-9A-Za-z-]+)*)?$'

die() { echo "version.sh: $*" >&2; exit 1; }
current() { [[ -f "$VERSION_FILE" ]] || die "no VERSION file"; tr -d ' \t\r\n' < "$VERSION_FILE"; }
valid() { [[ "$1" =~ $SEMVER ]] || die "'$1' is not a semantic version (X.Y.Z or X.Y.Z-prerelease)"; }

pom_version() { perl -0ne 'print $1 if /<version>\s*([^<\s]+)\s*<\/version>/' "$1"; }
set_pom() { V="$2" perl -0pi -e 's/<version>\s*[^<\s]+\s*<\/version>/<version>$ENV{V}<\/version>/' "$1"; }

npm_version() { node -p "require(process.argv[1]).version" "$1"; }
set_npm() {
  node - "$1" "$2" <<'JS'
const fs = require('fs');
const [dir, version] = process.argv.slice(2);
for (const name of ['package.json', 'package-lock.json']) {
  const file = `${dir}/${name}`;
  if (!fs.existsSync(file)) continue;
  const json = JSON.parse(fs.readFileSync(file, 'utf8'));
  json.version = version;
  if (json.packages && json.packages['']) json.packages[''].version = version;
  fs.writeFileSync(file, JSON.stringify(json, null, 2) + '\n');
}
JS
}

sync() {
  local v; v="$(current)"; valid "$v"
  for p in ${POMS[@]+"${POMS[@]}"}; do set_pom "$ROOT/$p" "$v"; done
  for n in ${NPM_PACKAGES[@]+"${NPM_PACKAGES[@]}"}; do set_npm "$ROOT/$n" "$v"; done
}

check() {
  local v bad=0 found; v="$(current)"; valid "$v"
  for p in ${POMS[@]+"${POMS[@]}"}; do
    found="$(pom_version "$ROOT/$p")"
    [[ "$found" == "$v" ]] || { echo "$p has $found, VERSION has $v" >&2; bad=1; }
  done
  for n in ${NPM_PACKAGES[@]+"${NPM_PACKAGES[@]}"}; do
    for f in package.json package-lock.json; do
      [[ -f "$ROOT/$n/$f" ]] || continue
      found="$(npm_version "$ROOT/$n/$f")"
      [[ "$found" == "$v" ]] || { echo "$n/$f has $found, VERSION has $v" >&2; bad=1; }
    done
  done
  (( bad == 0 )) || die "versions disagree: run scripts/version.sh sync"
  echo "$v"
}

next() {
  local part="${1:-minor}" v="${2:-$(current)}" major minor patch
  v="${v%%-*}"; valid "$v"
  IFS=. read -r major minor patch <<< "$v"
  case "$part" in
    major) echo "$((major + 1)).0.0-SNAPSHOT" ;;
    minor) echo "$major.$((minor + 1)).0-SNAPSHOT" ;;
    patch) echo "$major.$minor.$((patch + 1))-SNAPSHOT" ;;
    *) die "next takes patch, minor or major" ;;
  esac
}

case "${1:-get}" in
  get) current; echo ;;
  set) [[ $# -eq 2 ]] || die "usage: set X.Y.Z[-pre]"; valid "$2"; echo "$2" > "$VERSION_FILE"; sync; echo "$2" ;;
  sync) sync; current; echo ;;
  check) check ;;
  valid) [[ $# -eq 2 ]] || die "usage: valid X.Y.Z[-pre]"; valid "$2"; echo "$2" ;;
  release) v="$(current)"; echo "${v%-SNAPSHOT}" ;;
  next) next "${2:-minor}" "${3:-}" ;;
  *) die "unknown command '$1' (get, set, sync, check, release, next)" ;;
esac

# CWBA-1318 probe: not a docs change, not a module change
