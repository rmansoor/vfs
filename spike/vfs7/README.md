# VFS-7 spike: a Helix file system for PDI that decides on the run's user, every call (CWBA-395)

The four properties the CWBA-393 review asked to prove before building VFS-7. Run against **PDI 11.1's own `KettleVFS` and file-system manager** (the kettle-core and commons-vfs2 jars of a Helix 11.1 server, `_scratch/pentaho-server`), not a mock of them. Code: `spike/vfs7/src/spike/` in rmansoor/vfs (branch `CWBA-395-vfs7-spike`; not part of any module or build). Not on a running server; see "Not proven".

**Result: all four pass, and the two that guard the security boundary were each shown to fail against a provider with the defect they look for.**

## What was built (about 300 lines)
- `HelixVfsProvider`: a commons-vfs2 provider for its own scheme, `hvfs://<connection>/<path>`, registered next to PDI's `pvfs` in `KettleVFS`'s manager with `addProvider` at run time. It is **thin**: every type, size and read calls the service, `isAttached()` is false so commons-vfs2 caches nothing, and it holds no secret.
- `RunTokens`: the server's side of the acting user. A random 256-bit token per run, mapped to its user in a table only the server holds; `end()` voids it.
- **The user comes only from the run token.** The token travels in the file-system options the engine sets for the run, and the provider looks it up in `RunTokens` on every call. It never reads a user name from anywhere a pipeline can write.
- `Service`: a stand-in for `IVfsConnectionService` with #41's rule. Each call decides on the acting user and the shares as they are now, and writes an audit line.

## The four properties
| # | Property | Result | Seen |
|---|---|---|---|
| 1 | Two users with different access read the same address at the same moment | PASS | 20 concurrent reads each: suzy (shared) 20/20, tiffany (not) 0/20 |
| 2 | A share removed between two reads in one run stops the next call | PASS | read before, refused after, for another file **and the same file again** |
| 3 | A pipeline that sets its own user or token variables gains nothing | PASS | refused for a forged token, no token, an ended token, and `user`/`runToken` variables delivered the way a step's are |
| 4 | A PDI connection with the same name as a Helix one has a defined result | PASS | `pvfs://Sales` goes to PDI's connections only; `hvfs://Sales` to Helix's only. The scheme decides, never the name |

**Controls:**
- **Test 2** fails against a provider that decides access once per file system (`after=read`). That is what `vfs-commons`' resolver does today: it asks once per file system and keeps the answer.
- **Test 3** fails against a provider that trusts a `user` variable (`vars=read`).
- My first version of test 3 put the variables where no file system sees them. It "passed" even against the defect, so I rewrote it to deliver them as PDI's `KettleGenericFileSystemConfigBuilder` does for a step.

Every refusal and read is one audit line: 45 calls, 23 refused.

## What it means for VFS-7

### Use a scheme of its own (`hvfs://`), not `pvfs://` — this changes the address in #36
Owning `pvfs` would mean replacing PDI's `ConnectionFileProvider`, which also serves every PDI connection (Spoon, Carte, existing pipelines). With its own scheme, property 4 has one simple answer: the address says which store, a PDI connection named like a Helix one is never used in its place, and PDI's code is untouched. **#36 currently writes `pvfs://`; it should write `hvfs://`.** You approved #36 at `c4684a5a` and asked to leave it alone, so I haven't changed it. It's a one-constant change plus tests, and nothing can choose these values yet (the browse-only flag).

### `vfs-commons` as it is does not fit
- It resolves a connection **once per file system** and keeps the answer, so test 2 fails with it.
- It needs the connection's **secrets in-process** to open a provider, which the service by design never hands out.

VFS-7 is this thin provider calling the service, not the `vfsc` adapter.

### Connection names are case-insensitive in the address
commons-vfs2's host parser **lowercases the host**: `hvfs://Sales/...` reaches the provider as `sales`. The first run refused everyone because of it. The provider must look names up ignoring case, as `IVfsConnectionService.find` already does. Two connections differing only in case would collide, but #41 already refuses that (names are unique ignoring case). The same is worth checking for `pvfs` names in #36's round-trip test, which reads the name through PDI's parser rather than commons-vfs2's host parser.

## Not proven (what building VFS-7 still has to show)
- **That the engine can carry the token.** The spike sets the token in the options itself. VFS-7 needs the server to make the token when it starts a run (Studio Pipelines' run path, schedules as their owner) and the engine to put it into the file-system options of every step that opens a file. No step in a real transformation was run. This is the largest open piece.
- **That a step can't read the token's value and hand it on.** A token is a bearer credential for its run: a step that can read it (a JavaScript or a "Get variables" step) could give it to another run while it lasts. The token should therefore live in options set by the engine, not in a variable. It must end with the run and be bound to the run, for example to the server node and run id. Not tested.
- Writes, deletes and folder listing: only read, stat and size were built. The service has them all.
- A real `IVfsConnectionService` (#41) inside a running server, and real storage.
- Spoon and Carte on the desktop (CWBA-395's connection type) and Tray workers (wait for CWDI-208).
- Load: one service call per stat and read, nothing cached, is correct but not cheap for a step that stats many files. Measure on the scratch server before deciding on any per-run cache, and if one is added, test 2 must still pass.

## How to run it
```
L=~/Developer/kiro/_scratch/pentaho-server/tomcat/webapps/pentaho/WEB-INF/lib
CP=$(ls $L/{kettle-core,kettle-engine,commons-vfs2-2,commons-lang3,commons-logging,slf4j-api,metastore,pentaho-metastore-locator-api,pentaho-encryption-support,commons-io,guava,jackson-databind,jackson-core-2,jackson-annotations}*.jar | tr '\n' ':')
cd spike/vfs7 && mkdir -p out && javac -nowarn -cp "$CP" -d out src/spike/*.java && java -cp "out:$CP" spike.Spike
```
It prints PASS or FAIL per property and exits 1 on any failure.

Generated with Kiro
