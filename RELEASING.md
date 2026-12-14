# Releasing

Versions follow semantic versioning (`docs/DESIGN.md`, section 10). `VERSION` is the single source of truth, and
`scripts/version.sh` copies it into `pom.xml` and the pom of every module (add every new module's pom to `POMS` in the script).

- `main` always carries `X.Y.Z-SNAPSHOT`. Every push to `main` publishes that snapshot to GitHub Packages.
- A release is cut by hand: **Actions > release > Run workflow**, from `main`. Leave the version empty to release
  `VERSION` without `-SNAPSHOT`, or give `X.Y.Z` or `X.Y.Z-rc.N`. Choose which part of the next version to bump
  (minor by default).

The workflow checks the version, builds and tests it on JDK 17 and 21, commits `Release X.Y.Z`, tags `vX.Y.Z`, commits
the next snapshot, and pushes all of it atomically. Then it publishes the tagged commit to GitHub Packages and creates
the GitHub release with the jars and checksums.

If publishing to GitHub Packages fails after the tag was pushed, fix the cause and run `mvn -B deploy -DskipTests` from
the tag `vX.Y.Z` with a token that has `write:packages`. GitHub Packages refuses to replace a released version, so a
bad release is fixed by a new patch release.

Consumers of the packages need a GitHub token with `read:packages` and a `<server>` entry for
`https://maven.pkg.github.com/rmansoor/vfs` in their Maven settings.

## Checks to run before the first release

- `python3 scripts/mutation.py` (a few minutes) after any change to `VfsPath`, `Scrubber`, `NameFilter` or `VfsProviders`.
- A licence file (open point in `docs/DESIGN.md`).
