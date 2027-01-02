# VFS connections: design

This note describes `vfs-core`, the API that Helix, PDI and plain Java programs use to read and write files in cloud
storage. It is the reference for provider authors (VFS-2, VFS-3) and for the host integrations (VFS-4, VFS-5, VFS-7).
Epic: CWBA-388. Stories: CWBA-389 (the core), CWBA-390 (the contract kit, the commons-vfs2 adapter and the local provider).

## 1. Goals and limits

- **One library for two products.** Helix and PDI use the same API. The library depends on neither: it has no
  dependency on the Pentaho platform or Kettle, and the build fails if one appears (section 9).
- **Extensible.** A new storage service is a new module with a `VfsProvider` and a `META-INF/services` entry. Clients
  of the library change nothing.
- **Small.** `vfs-core` has no third-party runtime dependency. Logging uses `System.Logger`.
- **Java 17 bytecode.** PDI compiles with `release 17`. The Helix server runs Java 21, which loads it without trouble.
- **No Helix or PDI ideas in the API.** Users, roles, permissions, sharing, audit and the place where connections
  are stored belong to the host (section 8).

## 2. Modules

| Module | Story | Contents |
|---|---|---|
| `vfs-core` | VFS-1 | The API, `VfsPath`, errors, `Scrubber`, `NameFilter`, `ServiceLoader` discovery. No dependencies. |
| `vfs-testkit` | VFS-2 | The JUnit 5 contract suite every provider passes (section 12), and an in-memory provider. Depends on `vfs-core` and the JUnit API. |
| `vfs-commons` | VFS-2 | A commons-vfs2 2.10.0 `FileProvider` (`vfsc://<connection>/<path>`) over any provider (section 13). Depends on `vfs-core` and commons-vfs2. |
| `vfs-local` | VFS-2 | A provider over a local folder, the sample that proves the kit and the adapter (section 14). Depends on `vfs-core` only. |
| `vfs-s3`, `vfs-azure`, `vfs-gcs` | VFS-3 | The first cloud providers, each with its own vendor SDK |
| `vfs-sftp` | CWBA-1081 | SFTP, on Apache MINA SSHD's client (section 16). |
| `vfs-smb` | CWBA-1082 | SMB 2 and 3, on smbj (section 17). |
| `vfs-graph` | CWBA-1085 | SharePoint and OneDrive through Microsoft Graph, over the JDK's HTTP client (section 18). |

The modules that exist are declared in the root `pom.xml`; a story adds its `<module>` lines when it lands (a comment
there lists the ones to come). The root `pom.xml` pins `commons-vfs2` 2.10.0 in `dependencyManagement` and the JUnit
version, so modules inherit them. All modules share one version, released together. **No module depends on another
module's third-party libraries**: the core has none, the kit has the JUnit API, `vfs-commons` has commons-vfs2, and each
provider has its own SDK. A rule in each module's pom fails the build otherwise (section 9).

## 3. The API

Everything is in the package `io.github.rmansoor.vfs`.

```
VfsProviders ──finds──▶ VfsProvider ──open(VfsConnection, secrets)──▶ VfsClient
                           │                                             │
                  fields(), authMethods(),                  list / stat / read / write /
                  capabilities(), presets()                 mkdir / delete / probe / close
```

| Type | Role |
|---|---|
| `VfsProvider` | One kind of storage. Describes itself (type key, label, fields, authentication methods, capabilities, presets, maximum object size), checks a connection (`problems`) and opens clients. Stateless, thread-safe. |
| `VfsConnection` | Everything about a connection **except its secrets**: type, name, container (bucket, blob container or folder), prefix (the root inside the container), authentication method, settings. |
| `VfsClient` | One open connection. `list`, `stat`, `read`, `write`, `mkdir`, `delete`, `probe`, `close`, and the default methods `exists` and `copy`. |
| `VfsPath` | A path relative to the connection's root that cannot leave it (section 4). |
| `VfsEntry`, `Page` | A file or folder (path, kind, size, modified time); one page of a listing with an opaque continuation token. |
| `VfsField`, `VfsPreset` | Describe the settings and secrets a provider takes (so a host can build a form and check input), and ready-made settings such as the S3-compatible endpoints. |
| `Capability` | `NATIVE_FOLDERS`, `CONDITIONAL_CREATE`, `SERVER_COPY`. |
| `VfsException` | The one checked error, with the subclasses `NotFound`, `AlreadyExists`, `AccessDenied`, `Unsupported`, `Unavailable`, `InvalidPath`, `NotEmpty`. |
| `Scrubber` | Removes secrets from text and from errors (section 6). |
| `NameFilter` | The one definition of the listing's glob (`*.csv;*.txt`). |
| `VfsProviders` | `all()`, `of(type)`, `require(type)` and `load(ClassLoader)`: discovery with `ServiceLoader`. |

### Behaviour that every provider shares

- **Roots.** Every path is relative to the connection's root: its container plus its prefix. A provider builds the
  store's key by joining the prefix and the path (`VfsPath.resolve`), and strips the prefix from what it lists
  (`VfsPath.relativeTo`).
- **Listing.** `list(folder, glob, limit, pageToken)` returns the entries directly in a folder, ordered by name, each
  once. The limit is 1 to 1,000 (`Page.MAX_LIMIT`); zero or less means 1,000, and a larger one is lowered to it. The
  host pages with `Page.nextToken()`. The glob applies to files only: folders are always listed so a user can open
  them. A folder that does not exist (or is a file) is `NotFound`; the root of an empty store is an empty page.
- **Write.** `write(file, in, length, contentType, overwrite)` creates the folders above the file, reads `in` to its end
  and does not close it. With `overwrite = false` an existing file is never replaced: atomically if the provider has
  `CONDITIONAL_CREATE`, best effort (check, then write) if not. `length` may be `-1` when unknown, and then the
  provider may buffer. A folder at the path is `AlreadyExists` whatever `overwrite` says.
- **Folders.** With `NATIVE_FOLDERS` a folder is an object and an empty folder persists. Without it (object stores) a
  folder exists exactly while something is under it, and `mkdir` may do nothing. `mkdir` of an existing folder is not
  an error.
- **Delete** removes a file or an empty folder and is never recursive (`NotEmpty` for a folder with entries).
  Deleting what does not exist is `NotFound`. A host that wants it idempotent catches that.
- **Probe** lists the root with the connection's credentials: the "Test connection" button.
- **Max object size.** A write above `VfsProvider.maxObjectSize()` is `Unsupported`.

**VFS-2 changed nothing in `vfs-core`.** Its three modules were built on the API of VFS-1 as it was. The one change that
this note foresaw, a range read, turned out not to be needed (section 15). The kit did find a defect of the first
`vfs-local` (it did not check that a connection's prefix and a path are too long *together*, which `VfsPath.resolve` does
for a provider that uses it); the fix is in `vfs-local`, and the check is now a test of the kit (section 12).

### Changes to the sketch in the hand-over document

The sketch in `kiro-batch-4-vfs-library-2026-12-13.md` and the text of CWBA-389 were the starting point. Every
difference, with the reason:

| Change | Why |
|---|---|
| Added `VfsClient.stat(VfsPath)` returning a `VfsEntry`. | The commons-vfs2 adapter needs a file's type, size and time. Without `stat` it would list the parent folder for every `getContent().getSize()`. |
| `exists` is a default method, built on `stat`. | One thing less for a provider to write. A provider may override it with a cheaper call. |
| Added the default method `VfsClient.copy(from, to, overwrite)`, which throws `Unsupported`. | The story lists server-side copy as a capability, and a capability with no method behind it is not testable. A provider with `SERVER_COPY` overrides it. |
| Added `VfsException.NotEmpty`. | `delete` is not recursive, and none of the six named errors fits a folder that still has entries. |
| `VfsException` is a checked exception with the subclasses nested in it (`VfsException.NotFound` and so on). | The sketch writes `throws VfsException`. Nesting avoids a clash with `java.nio.file.AccessDeniedException` and similar names. |
| `VfsClient.close()` throws nothing. | A host closes clients in `finally` blocks. A checked `close` helps nobody. |
| `VfsConnection` is a record: `type`, `name`, `container`, `prefix`, `authMethod`, `settings`. Secrets are not a part of it. | The story says "with secrets kept apart". A connection can be logged, shown and stored in clear. A test pins the record's components, so a new one gets a review. |
| `VfsProvider.maxObjectSize()` (default: unknown) and `problems(connection, secrets)` were added; `presets()` has a default. | The story lists maximum object size. `problems` lets a host tell users what to fix without contacting the store (required fields, types, secrets stored with the settings). |
| `VfsField` is a record with a `Type` (`STRING`, `TEXT`, `NUMBER`, `BOOLEAN`, `CHOICE`). | The sketch only said "fields, each with the auth methods it applies to". A form needs the type. |
| `Page` is a record `(entries, nextToken)` and `NameFilter` defines the glob. | One definition of wildcards for every provider, with a matcher that cannot be slowed down by a user's pattern. |
| `VfsEntry` is a record `(path, kind, size, modified)`; size is `-1` for a folder or unknown. | Records are immutable and have equality for free. |
| `VfsProviders.load(ClassLoader)` and `require(type)` were added. | PDI plugins and servlet containers keep libraries in their own class loader. |
| `Scrubber` was added (section 6). | The story asks for a helper that hosts and providers share. |
| `VfsPath` refuses more than the sketch lists (section 4). | The sketch said to copy the cases from data-access `CloudPaths` and Studio Pipelines `FileBrowser.relative`. Their union is larger than the sketch's list. |

## 4. `VfsPath`: one set of path rules

A path is relative to the connection's root and cannot leave it. There is no absolute path, so there is no "above
the root". The empty path is the root (`VfsPath.ROOT`). `VfsPath.of` throws `VfsException.InvalidPath`;
`VfsPath.problem` returns the reason as text (or `null`) for a host that validates input without an exception. The
reason names the rule and never repeats the path. `VfsPath.nameProblem` checks one file or folder name.

| Rule | Refused | Why |
|---|---|---|
| Length | more than 1,024 characters | Bounds work, and S3 and Azure limit keys to about this |
| Absolute | a leading `/` (including `/` alone) | A path is below the root. The root is `""` |
| Empty name | `a//b`, `a//` | Object stores treat `a//b` and `a/b` differently; hosts disagree |
| Dot names | a `.` or `..` name | Traversal |
| Home | a name that starts with `~` | `~` and `~user` expand to a home directory in shells and some VFS layers (CWDI-232 refuses it anywhere in the path) |
| `\` | backslash | A separator on Windows, an escape elsewhere |
| `%` | percent sign | `%2e%2e` and `%252e%252e` are decoded later by URL and VFS layers, after the check |
| `$` | dollar sign | `${variable}` is substituted by PDI (and Kettle's VFS layer) |
| `:` and `@` | colon, at sign | A scheme (`file:`), a drive letter (`C:`), or `user:password@host` |
| `?` and `#` | question mark, number sign | A query or fragment in a URL |
| `*` `"` `<` `>` `\|` | wildcards and characters illegal in common file systems | |
| Control characters | U+0000 to U+001F, U+007F to U+009F | Log forging, terminal escapes, truncation in C libraries |
| Invisible characters | Unicode format characters (U+200B, U+202E, U+FEFF, ...), line and paragraph separators | Spoofing (a right-to-left override makes `evil.exe` look like `exe.live`), log forging |
| Surrogates | an unpaired surrogate | Cannot be encoded as UTF-8 |
| Edge spaces | a name that starts or ends with whitespace (Unicode included) | Silently trimmed by some stores and file systems |

A single trailing `/` is accepted as the spelling of a folder and dropped, so `a/b` and `a/b/` are the same path.
Nothing else is normalised. Unicode names, names with inner spaces, and names such as `...`, `..a` and `a..` are
valid. The full-width dot (U+FF0E) is an ordinary character: no store or file system treats it as `.`.

**The price.** An object whose name contains one of the refused characters cannot be reached through a connection,
and must be renamed in the store. This is the rule data-access applies today (CWBA-367, CWBA-376) and Studio Pipelines
applies to its file browser (CWDI-232). It is deliberate: a path that cannot escape is worth more than a path
for every object.

**What the tests do.**

- Every refused case is checked for *its own reason*, so a rule that is removed fails a test even when a second rule
  would still refuse the same path.
- Cases come from CWBA-376 / data-access `CloudSecretsAndPathsTest`, from CWDI-232 `FileBrowserTest` (`badPaths`, folder
  names, long paths) and from this library's own rules.
- All 65 control characters are tried at the start, middle and end of a path. All printable ASCII characters are
  tried, to pin the exact refused set.
- A seeded fuzz test builds 300,000 strings from path-like pieces. For every accepted path it checks that joining it to
  a folder with `java.nio` and normalising stays below the folder, that URL-decoding changes nothing, and that it has no
  `${`, backslash or `.`/`..` name.
- `scripts/mutation.py` removes each rule in turn and requires a test to fail (section 11).

A provider must still build the store's key from a `VfsPath` and never from a string. Where a store has its own
traversal (a local file system with symlinks), the provider must also check what the path resolves to; `VfsPath`
guarantees the text, not the file system.

## 5. Threading

- A `VfsProvider` is stateless and thread-safe. `VfsProviders` keeps no cache and no lock.
- A `VfsClient` may be used by several threads at once; the vendor SDK clients behind it are thread-safe. A stream
  from `read`, or passed to `write`, belongs to the calling thread.
- After `close()` a call throws `IllegalStateException`; `close()` twice does nothing and never throws.
- A client holds connections and sometimes threads. Open one per use, or keep one per connection version and close it
  when the connection changes or is deleted. A host that caches clients must key the cache on the connection **and its
  secrets' version**, so a changed password takes effect.
- `VfsPath`, `VfsConnection`, `VfsEntry`, `Page`, `VfsField`, `VfsPreset` and `NameFilter` are immutable.

## 6. Errors and secrets

**Error model.** Every operation throws a `VfsException` subclass, so a host can answer without parsing messages:

| Error | Meaning | A host usually answers |
|---|---|---|
| `NotFound` | the file, folder, bucket or prefix does not exist | 404 |
| `AlreadyExists` | the target exists and must not be replaced | 409 |
| `AccessDenied` | the store refused the credentials, or they may not do this | 403 (and tell the owner to fix the connection) |
| `Unsupported` | the provider or store cannot do this, or the object is too large | 501 or 400 |
| `Unavailable` | the store could not be reached or failed; try again later | 502 or 503 |
| `InvalidPath` | the path breaks the `VfsPath` rules; nothing was sent | 400 |
| `NotEmpty` | a folder cannot be deleted because it has entries | 409 |

`IllegalArgumentException` is for programming errors (a token that this client did not issue, a connection of another
type). `IllegalStateException` means a closed client. Hosts must also catch `VfsException` itself: later versions may add
subclasses.

**Secrets never travel in messages.** The library never stores a secret; it only receives them in the `secrets` map
of `open`. Three rules keep them out of text:

1. A `VfsException` message is written by the provider, never copied from outside. Text from an SDK or a server goes
   through a `Scrubber` made from the secrets (`Scrubber.of(secrets)`).
2. `Scrubber.sanitize(factory, error)` turns an SDK exception into a `VfsException` whose message is a scrubbed
   description of the whole cause chain. It copies the stack trace, but it does **not** keep the original as the cause,
   because a cause brings its unscrubbed message into every log that prints it.
3. The scrubber masks each secret as given and in the forms a client echoes it: URL-encoded (`%20` and `+`), Base64
   (four variants), JSON-escaped, each long line of a multi-line key, and the stripped value. Longer secrets go first.
   Secrets of any length are masked; a one-character secret garbles messages, which is the safe side. A composite
   secret (a JSON key file) is added part by part with `Scrubber.with(...)`.

`VfsConnection` has no secret field, `VfsProvider.problems` names fields and never values, `VfsPath` reasons never repeat
the path, and a `Scrubber` prints no secret. What the library cannot do: scrub a secret nobody told it about (a token
the provider fetched from a metadata service must be added with `with`), or change what a host logs itself.

## 7. Discovery

`VfsProviders.all()` reads `META-INF/services/io.github.rmansoor.vfs.VfsProvider` from the class loader of the
library. A host that keeps provider jars in another loader (a PDI plugin, an OSGi bundle, a webapp) calls
`VfsProviders.load(loader)`. Each provider class has a public constructor without arguments.

One broken provider does not hide the others. A class that cannot be loaded, a constructor that throws, a type that is
not valid (`[a-z][a-z0-9-]{0,31}`), an incomplete description, and a second provider of an already seen type are
skipped with a warning to the `io.github.rmansoor.vfs` logger. The first provider found for a type wins. The list is
sorted by type. There is no `module-info`: PDI and Helix load libraries from the class path of a plugin. The jar has the
automatic module name `io.github.rmansoor.vfs.core`.

## 8. What a host must do

The library authenticates to the **store**. It knows nothing about who is asking. The host (a Helix service, a PDI
plugin, an application) must do the rest.

**Store the secrets.**
- Keep a connection's secrets apart from its settings, encrypted at rest, with the connection and field name bound into
  the encryption so a sealed value cannot be moved to another connection (data-access `CloudSecrets` does this).
- Unseal them only for the call, hand them to `open`, and drop them. Never log, return or cache them in clear.
- Never put a secret field into `VfsConnection.settings`. `VfsProvider.problems` reports it.
- Use `VfsProvider.fields()` to know which fields are secret, and to show a secret as "set" and never show it again.

**Check access, on every call.**
- Decide whether *this user* may read, write, list or delete *this connection* before each operation. A client holds
  the connection's credentials and may do everything they allow, for anyone who has it.
- Do not cache a decision across calls where revocation must stop access at once (CWDI-232 fails closed this way).
- Hand a read-only caller a wrapper that refuses `write`, `mkdir`, `delete` and `copy`, and give read-only connections
  read-only credentials. The library cannot tell a read from a write permission.
- Check the user's share and role before `open`, because opening costs credentials and sometimes a network call.

**Choose the acting user.**
- A scheduled export runs without a person. The host decides whether it acts as the schedule's owner, the requester or a
  service user, and checks that user's access to the connection at run time.
  The library only sees the connection.
- Put the acting user in the host's audit log. Log operations (connection, operation, path, result); never log secrets
  or content.

**Handle input.**
- Parse every user-supplied path with `VfsPath.of` at the edge, and map `InvalidPath` to a 400 answer.
- Treat page tokens as opaque. Return them as given. A provider must refuse a token that it did not issue.
- Pass `Page.limit(n)`-compatible numbers; show "more" when `hasMore()`.
- Show `VfsException.getMessage()` to administrators, not to anonymous callers: it can name buckets and hosts.

**Keep the root.** Set the connection's prefix to the narrowest folder the connection needs. The prefix is the
only place where a connection is confined to a part of a bucket.

## 9. Build checks

| Check | Where | What fails |
|---|---|---|
| Java 17 bytecode | `scripts/CheckBuild.java`, run by Maven in `verify` for every module | any class file (main or test) with a major version other than 61 |
| Which libraries a module may bring | the Maven enforcer in each module's pom | `vfs-core`: any dependency outside the test scope. `vfs-testkit`: anything beyond `vfs-core` and the JUnit API. `vfs-commons`: anything beyond `vfs-core`, commons-vfs2 2.10.0 and its three libraries (commons-logging, commons-lang3, commons-io). `vfs-local`: anything beyond `vfs-core`. The same rule will hold each provider module to its own SDK |
| No Pentaho or Kettle | the same script; and the Maven enforcer in the root `pom.xml` | a source, resource or class file that mentions the Pentaho packages; a pom dependency, plugin or parent from `org.pentaho*`, `pentaho` or `pentaho-kettle`; the enforcer also bans them transitively |
| No dependencies in the core | the Maven enforcer in `vfs-core/pom.xml` | any compile, runtime or provided dependency, direct or transitive |
| Full Javadoc | `maven-javadoc-plugin` with doclint `all` and failOnWarnings | a public type, method or record component without documentation |
| Warnings | `-Xlint:all -Werror` | any compiler warning |
| The checks themselves | `scripts/selftest-checks.sh` (CI) | a check that stops failing: it builds a Java 11 class, a class and a source file that mention the Pentaho packages, and poms with Pentaho and Kettle dependencies, and requires each to be caught |

CI (`.github/workflows/ci.yml`) runs all of it on JDK 17 and JDK 21 for every pull request. The checks cover every module,
test classes included.

## 10. Versioning and releases

- **Semantic versioning**, `MAJOR.MINOR.PATCH`. `VERSION` is the one source; `scripts/version.sh` copies it into the poms
  and checks that they agree. `main` always carries `X.Y.Z-SNAPSHOT`.
- **0.x** is unstable: any release may change the API. Until 1.0 the story that adds a module may adjust `vfs-core`.
- **From 1.0 the SPI is stable.** `VfsProvider`, `VfsClient`, `VfsConnection`, `VfsField`, `VfsPreset`, `VfsEntry`,
  `Page`, `Capability`, the `VfsException` classes, `VfsPath` and `Scrubber` follow these rules:
  - *Patch:* fixes with the same API and the same behaviour.
  - *Minor:* new types; new methods on interfaces as `default` methods that are safe for an old implementation; new
    `Capability` constants (hosts ignore constants they do not know); new `VfsException` subclasses of an existing kind;
    new provider modules. A change that **loosens** a `VfsPath` rule is minor, needs a security review, and is named in
    the release notes, because a host's other layers may rely on the rule.
  - *Major:* removing or renaming anything; a new abstract method; a changed meaning; **tightening** a `VfsPath` rule
    (a stored path might stop working).
- A provider built against `1.x` runs with any `1.y`, `y >= x`. Provider modules share the core's version and are
  released together; the host takes them from one release.
- Releases are cut by hand with the `release` workflow (`RELEASING.md`). Artifacts go to GitHub Packages
  (`io.github.rmansoor.vfs`) and to a GitHub release.

## 11. Mutation checks

`scripts/mutation.py` holds mutants, each of which removes one protection from the source, runs the tests that must notice,
and requires a failure. The groups, and what judges them:

| Group | Mutants | Judged by |
|---|---|---|
| `path`, `scrub`, `provider`, `filter`, `model` | every `VfsPath` rule (and each refused character), each form the `Scrubber` masks, the checks of `problems`, discovery, `NameFilter`, the value types | the `vfs-core` tests |
| `kitcore` | the `VfsPath` rules that the kit's corpus of refused paths covers, mutated again | the kit's test `paths_refusedTextNeverBecomesAPath` |
| `kit` | every kit test made to return before it checks anything, and the kit's helpers for exceptions and secrets | `FaultsAreCaughtTest` (section 12) |
| `commons` | the adapter's path checks (parser and file objects), refusal of user info and queries, the secret scrubbing of every error path, closing, locking, listing, writing | the `vfs-commons` tests, which include the kit through the adapter |
| `local` | confinement (links, prefix, allowed folders, listing), atomic writes, error text, closing | the `vfs-local` tests, which include the kit |

Run `python3 scripts/mutation.py` (all groups; about an hour), or name groups, or `--only TEXT`. `--check` verifies that
every mutant still applies to the source without running Maven (seconds). Run it when a rule changes. It is not part of CI.
The results for this version are in the pull requests of CWBA-389 and CWBA-390.

## 12. The contract kit

`vfs-testkit` holds `VfsProviderContract`, an abstract JUnit 5 class. A provider's test extends it and supplies the
provider and a fresh, empty root for each test (a `TestRoot`: a connection, its secrets, and a cleanup). JUnit then runs
every test of the kit against the provider. `docs/WRITING-A-PROVIDER.md` shows how.

**What the kit tests** (about 40 tests, each named for the rule it holds):

- the provider describes itself consistently; `problems` finds a foreign type and a secret among the settings and
  repeats no value; a connection of another type is refused with `IllegalArgumentException`; `probe` works;
- paths: every refused text of `PathCorpus.REFUSED` never becomes a `VfsPath`; a connection prefix and a path that are
  valid alone but too long together give `InvalidPath` from every operation; names with dots and dashes are ordinary;
- reading and writing: round trips of small, empty, all-byte-values and multi-megabyte files (with and without a length);
  an overwrite that shrinks leaves exactly the new content; the input stream is read to its end and not closed; a failing
  input is `Unavailable`; folders above a file are created; the root is not a file;
- conditional create: without `overwrite` an existing file or folder is never replaced; with `CONDITIONAL_CREATE` declared,
  eight threads racing to create one file in five rounds produce exactly one winner;
- folders: with `NATIVE_FOLDERS` an empty folder persists, also for a second client; without it a folder exists exactly
  while it has entries; `mkdir` is idempotent and refuses a file;
- `delete` is not recursive (`NotEmpty`, nothing lost), and `NotFound` for what is not there; `stat`, `exists`;
- listing: direct children only, ordered, with root-relative paths; the glob filters files case-insensitively and never
  hides folders; more than 1,000 entries come in pages that together hold each entry once, for several page sizes, with a
  glob and for oversized limits; a foreign token is `IllegalArgumentException`;
- unicode, spaces and punctuation in names (`PathCorpus.NAMES`); `copy` as declared by `SERVER_COPY`; the maximum object size;
  one client used by 24 tasks on 8 threads; `close` ends the client;
- credentials, for a provider that has them: wrong secrets give `AccessDenied` from `open` or from every call, and nothing
  changes;
- **secrets in every error**: every exception that a test provokes is searched, with `Scrubber`, for the secrets of the
  test: its message, `toString`, causes and printed stack trace (suppressed exceptions included). A provider whose test
  uses secrets shorter than 8 characters is told to use longer ones, because shorter ones cannot be told from text;
- the 100 MB test (`largeFile_hundredMegabytesRoundTrip`, 100 MB and one byte, written and read in constant memory) is
  tagged `slow`.

**The slow tag.** A normal build leaves out `slow` (the root pom sets Surefire's `excludedGroups` from the property
`vfs.excluded.groups`, default `slow`). Run everything with `mvn verify -Dvfs.excluded.groups=none`; CI does this for the
contract tests on JDK 21. A provider whose store cannot take 100 MB overrides `largeObjectSize()`.

**Capabilities are honoured both ways.** The kit tests what a provider declares, and that it does not do what it does
not declare: without `SERVER_COPY`, `copy` is `Unsupported`; without `NATIVE_FOLDERS`, an emptied folder is gone.

**Refused paths and "reaching the provider".** A `VfsPath` that is refused cannot be built, so no refused path ever reaches
a provider: the refusal happens at `VfsPath.of`, and `paths_refusedTextNeverBecomesAPath` holds the corpus. The one
`InvalidPath` that a provider itself must produce is the length of prefix and path together, which has its own test. The
adapter, which does receive text (URIs), has its own corpus tests (section 13).

**The kit tests itself.** A contract suite that cannot fail proves nothing. `FaultsAreCaughtTest` (in `vfs-testkit`) runs
the kit against a correct provider (the in-memory one, in four configurations) and against 52 providers each with one
deliberate defect (`Fault`): an overwrite that is not refused, a conditional create that is not atomic, no page token, a page
larger than its limit, a secret in a message, in a cause, in a suppressed exception, a recursive delete, a glob that hides
folders, a client that is not thread-safe, a close that does nothing, and so on. For each defect, the named kit test must fail,
and the same test must pass on the correct provider. A test that no defect can fail is reported by another test, so a new kit
test comes with its defect. The mutation script (section 11) also neutralises each kit test in turn.

**The in-memory provider** (`InMemoryProvider`) is a complete provider with options for the folder model, atomic create,
server-side copy and a size limit, and an optional password. It is in the kit's main jar, so that the adapter's tests and a
host's own tests can use a store with no disk and no emulator. It is not registered with `ServiceLoader`, so a host that scans
for providers never finds it by accident.

## 13. The commons-vfs2 adapter

`vfs-commons` makes any provider a commons-vfs2 file system, so code built on Apache Commons VFS (PDI included) uses a VFS
connection with no code of its own for each store. The host registers the provider with a manager and supplies a resolver:

```java
manager.addProvider(VfsUris.SCHEME, new VfsConnectionFileProvider(resolver));      // vfsc
FileObject file = manager.resolveFile(VfsUris.of("sales", VfsPath.of("2026/q1.csv")), options);
```

**Names.** `vfsc://<connection>/<path>`. The connection's name is whatever the host calls it, written with `%XX` for the
characters that a URI cannot hold (`% / ? # @ : \` and the space), as UTF-8; `VfsUris` builds such URIs. The URI has no
user, password, port or query: any of those is refused, with a message that does not repeat the URI. (commons-vfs2's own
`resolveFile` quotes the whole URI in the message when a URI cannot be parsed. The provider overrides `findFile` so that the
parser's own message is the one that reaches the caller.) The path is a `VfsPath`. `%XX` escapes of non-ASCII characters in
a path are decoded as UTF-8, because commons-vfs2 decodes byte by byte; a malformed escape is refused. The ASCII escapes are
left to commons-vfs2 and decoded once.

**A path cannot leave the root, in two places.** The parser checks the path of every URI with `VfsPath`: `..` that leaves the
root, encodings (`%2e%2e`, and `%252e`, which decodes to `%`, which `VfsPath` refuses), `${variables}`, backslashes, control
characters, invisible characters, `~`, over-long paths. Relative names (`file.resolveFile("..")`, children from a listing)
never pass through the parser, so the file system checks again whenever it makes a file object (`createFile`). Both checks
have their own tests, and each is mutated on its own. Dots that stay inside the root (`a/./b`, `a/c/../b`) are normalised
by commons-vfs2 and are fine. The store is never called with a path that `VfsPath` refuses, and `VfsPath` guarantees the text;
what the path means in the store (a symlink on a local disk) is the provider's to confine (section 14).

**The resolver.** `VfsConnectionResolver.resolve(name, FileSystemOptions)` returns a `ResolvedConnection` (a connection and its
secrets) or throws `NotFound`, `AccessDenied` or another `VfsException`. The host stores the secrets, unseals them here, and
decides whether the caller may use the connection (`docs/HOSTING.md`). The library never stores a secret.

**Life of a file system.** commons-vfs2 keeps one `FileSystem` for each pair of root URI and `FileSystemOptions`. The adapter's
`VfsFileSystem` opens its `VfsClient` on the first use (not when a name is resolved), under a lock, so that threads that arrive
together cause one `resolve` and one `open`. The client is closed when the file system is closed: by
`manager.closeFileSystem`, by `manager.close()`, or by `closeCommunicationLink()`. A file system that is used after it was
closed opens a new client and asks the resolver again. This is how a rotated secret or a revoked share takes effect, and
it is the host's tool for that: **the resolver's answer stands for the life of the file system.** A host that serves several
users puts the acting user into the options (any `FileSystemConfigBuilder` value; options are part of commons-vfs2's cache
key), and gets a separate file system, resolve and client for each.

**Secrets.** The resolver's secret map is passed to `open` and then dropped: the file system keeps no reference to it. What
stays, for as long as the client lives, is a `Scrubber`, which holds the secrets and their encoded forms in order to clean
the text of every error once more. The client itself holds the secrets, as it must. Both are released when the file system is
closed (a test checks that the scrubber is reset). The adapter's error text is `action "friendly URI": scrubbed message`:
the messages of `VfsException` are scrubbed by the provider by contract, and again here; the text of an unexpected
`RuntimeException` goes through `Scrubber.describe`; the text of a failing resolver is the message of its `VfsException`, or
only the class name for any other exception, because a host's own bug may say anything. No cause is kept.

**Errors.** `VfsFileSystemException` (a `FileSystemException`) has a `kind()` (`NOT_FOUND`, `ALREADY_EXISTS`, `ACCESS_DENIED`,
`UNSUPPORTED`, `UNAVAILABLE`, `INVALID_PATH`, `NOT_EMPTY`, `OTHER`), `asVfsException()` for the matching `VfsException`, and
`find(Throwable)` to pull it out of the wrapper that commons-vfs2 often puts around it ("Could not read the contents of...").
Its message is plain English and never has a secret or a cause.

**What it offers.** Types, listing, reading, writing, creating folders, deleting files and empty folders, size and
modification time. A listing follows every page and gives each child its type and size from the listing, with no further
call. Not offered: rename and move (use copy and delete), append, random access, attributes, listeners, atomic create.
commons-vfs2's own `delete()` returns `false` for a folder with children and does not call the store; the store's `NotEmpty`
shows only when a listing hid something.

**Empty folders in an object store (CWBA-395).** Without `NATIVE_FOLDERS` a folder exists only while something is under it,
so a folder just made with `createFolder()` would read as missing, and a caller that makes a folder and then writes into it
(PDI's file steps check that the parent exists before they write) would refuse. The adapter's `VfsFileSystem` therefore
remembers the folders made through it: its file objects show such a folder (and the folders above it) as an empty folder
until something is written under it, which puts it in the store, or it is deleted. The store and its clients are unchanged,
so the `VfsClient` contract holds as it is, and another file system, client or server does not see the folder. The memory
lives only as long as the cached file system, in that process, and keeps at most 1000 folders, the oldest forgotten first.
That is enough for a caller that makes the folder right before it writes, as PDI does; a folder meant to stay empty needs a
store with native folders.

**Writing.** commons-vfs2 pushes bytes into an `OutputStream` and a `VfsClient` pulls them from an `InputStream` and wants the
length. So the bytes wait until `close()`: in memory up to 1 MiB, then in a temporary file readable by its owner only, which is
deleted when the stream is closed (and by a `Cleaner` when an unclosed stream is collected). `close()` writes the file, replacing
any that exists, and a failure of the store surfaces from `close()` as an `IOException`. **Closing commits.** A stream that is
never closed writes nothing; a stream closed after its source failed commits the part it has. A host whose source can fail
should hold its content first, as the test bridge does.

**Threads.** The `VfsFileSystem` and its client may be used from several threads. commons-vfs2 `FileObject`s have cached state
(type, size, children) and are not for several threads at once: resolve one per thread. The cached state can be stale: call
`refresh()` to read it again. `VfsFileSystem.probe()` is the "Test connection" button.

**Limits.** A folder's listing is read to the end into memory (commons-vfs2's `getChildren()` returns an array). A folder of
millions of entries needs the `VfsClient`, which pages.

**The adapter's own contract.** `CommonsBridgeProvider` (in the test jar of `vfs-commons`) is a `VfsProvider` whose clients
speak commons-vfs2's API to a `vfsc://` file system over a real provider. The contract kit runs against it, so every provider
that passes the kit directly is also run through the adapter, which then has to give the same answers: the same bytes, names,
sizes, errors and secret-free messages. The bridge answers the parts of the contract that commons-vfs2 does not offer as the
contract says (no atomic create: `CONDITIONAL_CREATE` is not declared; no copy), and turns the adapter's errors back into
`VfsException`s by their kind. `vfs-commons` runs the kit through the adapter over the in-memory provider (with native
folders, and as an object store with a size limit), and `vfs-local` runs it over the local provider. On top of that,
`VfsConnectionFileProviderTest` and `VfsConnectionLifecycleTest` test the adapter through commons-vfs2's API: URIs, hostile
paths, folders, replacing, large files, resolver errors, options, closing, threads and secrets.

## 14. The local provider

`vfs-local` has no third-party dependency. Its container is the absolute path of a folder; the connection's root is that
folder plus the prefix. It is a sample that is also useful for tests and small installations, and it is where a provider's
confinement problems are easiest to see.

**Which folders.** The provider made by `ServiceLoader` allows **nothing** until the system property `vfs.local.roots` names
folders (separated by the platform's path separator), and then only containers inside those. A host that finds the jar on its
class path therefore does not give its users the server's disk. A provider made with `new LocalProvider(folders)` allows those.

**It cannot leave its root.** Every path is walked one name at a time. A name that is a symbolic link is resolved with
`toRealPath`, and the result must be inside the root (the container plus the prefix), or the call is `AccessDenied`: for
reading, writing, creating and listing alike. A link that points inside the root works. A dangling link and a loop are
refused (a write must not create a file at the target of a dangling link). A listing leaves out what it would refuse. Deleting
a link deletes the link. The prefix is confined to the container in the same way, so a link inside a prefix cannot reach the
rest of the container. The checks are in `LocalConfinementTest`, with every kind of link, and each is mutated.

**The limit.** Java has no `openat`: a user who can change the folder's content on the same machine can swap a folder for a
link between the check and the use. The root belongs where only trusted users can write.

**Writes** go to a hidden temporary file in the same folder (`.vfs-upload-...`, never listed), then are published in one step:
an atomic move to replace, a hard link to create (it fails if the name exists), so a reader sees the old content or the new,
never part of it, and a failed write leaves nothing behind. Where the file system has no hard links the provider falls back to
check-then-move, which is not atomic. New files get the permissions of any new file: the user's umask applies.

**Names.** Files whose names `VfsPath` refuses cannot be addressed and are not listed. Devices, pipes and sockets are not
files. Errors never name a path of the server: they say what happened and give an I/O error by its type.

## 15. The cloud providers (VFS-3)

`vfs-s3`, `vfs-azure` and `vfs-gcs` are the adapters of the data-access cloud connections (CWBA-376) behind `VfsProvider`
and `VfsClient`: the same fields, authentication methods, presets, endpoint override and conditional create. Each module's
README has its settings, methods, permissions and limits. **VFS-3 changed nothing in `vfs-core`, `vfs-testkit` or
`vfs-commons`.** What they share:

- **One bucket or container, one prefix.** The store's key is always `prefix.resolve(path)`. A listing drops what is not
  under the folder's own prefix, and names that `VfsPath` refuses.
- **No native folders.** All three declare `CONDITIONAL_CREATE` only. A folder exists while an object is under it; a folder
  marker (a key ending in `/`) is an empty folder.
- **The store's order.** A listing comes in the order of the store's keys (UTF-8 bytes), where a folder sorts as its name and
  `/`. The kit's order test is within the Basic Multilingual Plane and holds for that order too (section 19).
- **Page tokens** are the store's own continuation tokens, wrapped with a tag of the provider (`s3:`, `az:`, `gs:`), so that a
  token of another provider is refused.
- **Writes** are published whole or not at all, also when the caller's stream fails (tested for each). A stream of unknown
  length is spooled to a temporary file by S3 and Azure; GCS streams it.
- **Errors** are mapped in one method per client, and every text of the SDK goes through the client's `Scrubber`, which holds
  the secrets and the forms derived from them (the SAS signature, the private key of a GCS key file).
- **Dependencies.** Each module's enforcer rule names the groups of its SDK; nothing else may be compile or runtime. The HTTP
  client is the JDK's (S3), OkHttp (Azure) or Google's (GCS); Netty, the Apache client and the gRPC transport are banned.
  `slf4j-api` (and Jackson for Azure and GCS) are `provided`: the host has them, as Helix and PDI do.
- **Emulators.** Each passes the kit, directly and through `vfs-commons`, against MinIO, Azurite and fake-gcs-server, started
  by Testcontainers. CI runs them with `-Dvfs.emulators.required=true`, so a missing Docker fails the build.

## 16. The SFTP provider (CWBA-1081)

`vfs-sftp` is the first provider of a file server rather than an object store. Its container is the absolute path of a
folder on the server, and it declares `NATIVE_FOLDERS` and `CONDITIONAL_CREATE`. The module's README has the fields and
limits; these are the decisions behind them.

- **Library.** Apache MINA SSHD 2.18.0, the current stable line (3.0 is still a milestone). Only `sshd-core`,
  `sshd-sftp` and their `sshd-common`; `slf4j-api` is `provided`. JSch and its forks were not taken: MINA is maintained
  by the ASF, supports current key exchanges and ciphers, and has an SFTP server the tests run in their own JVM.
- **The host key is pinned, always.** A connection without `hostKey` is invalid, and a server whose key matches none of
  its values is refused before any credential is sent (the test counts the server's sign-in attempts). There is no
  trust-on-first-use: the provider has nowhere to remember a key, and the host's `known_hosts` is not its to read.
- **Nothing of the host process.** The client is built without the `~/.ssh/config` resolver, without the default key
  files and without an agent, so that a connection made in a console can't use the server process's own SSH access.
- **Confinement on the client.** SFTP has no `openat`, and servers differ in what `realpath` does with links (MINA's
  doesn't resolve them). Every path is therefore resolved one name at a time with `lstat` and `readlink` (at most 40
  links), checked against the resolved folder, and the call is made on the resolved path. Section 14's limit holds here
  too: a user who can write in the folder on the server can race the check.
- **Writes** are a temporary file and a rename: `posix-rename@openssh.com` to replace, the protocol's rename (which refuses
  a taken name) to create. Without that extension, replacing removes the old file first; the README says so.
- **Tests.** The kit runs against MINA's server in-process, directly and through `vfs-commons`, on every build, and
  against OpenSSH (`atmoz/sftp:alpine`, pinned by digest, started by Testcontainers) where Docker runs amd64: in CI with
  `-Dvfs.emulators.required=true`. OpenSSH's sandbox can't start under emulation, so on Apple silicon those tests skip.
  The README shows how to run the kit against any other server.

## 17. The SMB provider (CWBA-1082)

`vfs-smb` is the second file-server provider. Its container is a share (`\\server\share`), and it declares
`NATIVE_FOLDERS` and `CONDITIONAL_CREATE`. The module's README has the fields and limits; these are the decisions behind
them.

- **Library.** smbj 0.14.0 (Apache License 2.0), the maintained SMB 2/3 client for Java. jcifs-ng is LGPL and is not used.
  Its runtime libraries are `asn-one` and `mbassador`; `slf4j-api` and Bouncy Castle are `provided`.
- **Bouncy Castle is the host's** (reviewer decision, 26 Dec). NTLM needs MD4, which the JDK lacks, so smbj needs
  `bcprov` (1.79 or later, `jdk18on` or `jdk15to18`). The Helix server already ships `bcprov-jdk15to18` 1.85, and a second
  copy of the same classes on one class path is a failure waiting to happen, so the module excludes it from smbj and marks
  it `provided`. The tests have it on their class path. When SMB goes into the PDI plugin, the bcprov that PDI 10.1 and 11.1
  ship is checked then (the D1 gate compares jars).
- **No SMB 1, ever.** The dialects are 2.0.2 to 3.1.1 and the multi-protocol negotiate (which sends an SMB 1 packet) is
  off, so a server that speaks only SMB 1 is refused as `Unsupported` with a message that names SMB 1. The unit test stands
  in for such a server with a socket that closes on the SMB 2 negotiate.
- **Signing required, DFS off.** A guest session can't be signed and is refused. A DFS referral would send the sign-in to a
  server the connection doesn't name.
- **Confinement.** On Windows a symbolic link is a reparse point that smbj follows on the client, so the check is made
  after the open: the server's name of what was opened must lie inside the prefix (whole names, without case). A delete
  opens the entry as a reparse point, so that a link is removed itself. **Samba is different, and no client can do the
  check there:** without the SMB POSIX extensions it resolves a Unix link on the server and reports the link as the file
  or folder it leads to, under the link's own name, even when asked for the reparse point (seen against Samba 4.23). So on
  Samba confinement is the share's setting: `follow symlinks = no` and `wide links = no`, which the README asks for and
  the Samba tests use. Section 14's race also holds.
- **Writes** are a temporary file opened with FILE_CREATE and one rename onto the name (replacing, or refused when taken).
  SMB's rename is atomic on the server, which is what makes the create-only write safe.
- **Tests.** The unit tests need no server. The kit runs against Samba in a container started by Testcontainers, directly
  and through `vfs-commons`.

## 18. The SharePoint and OneDrive provider (CWBA-1085)

`vfs-graph` reaches SharePoint document libraries and OneDrive drives through Microsoft Graph. Its container is a drive id,
and it declares `NATIVE_FOLDERS` and `CONDITIONAL_CREATE`. The module's README has the fields, the Graph permissions and the
limits; these are the decisions behind them.

- **No SDK.** Graph's REST API over the JDK's `HttpClient`, and a small JSON reader of its own. The Graph SDK would bring
  Kiota, OkHttp, the Azure identity libraries and their Jackson and Netty; this module brings nothing but `vfs-core`, and its
  rule is `vfs-local`'s.
- **The app's own identity (client credentials)**, with a client secret or a certificate (an RS256 client assertion with the
  certificate's thumbprint). Each user signing in with their own account is CWBA-1048: it needs a sign-in flow and a token
  store in the host, not in the library.
- **No host in the settings.** The cloud is a choice (`global`, `usgov`, `usgov-dod`, `china`) that picks Microsoft's
  addresses. A setting with a URL would let whoever edits a connection send the secret, or the token, to any server.
- **Where the token goes.** Only to the cloud's Graph address: a next-page link elsewhere isn't followed, and Graph's
  pre-authenticated upload and download URLs (on SharePoint's hosts) get no token and must be https. Redirects are never
  followed by the HTTP client; the one redirect of a download is followed by hand, without the token.
- **`open` signs in and checks the drive**, as the file-server providers connect in `open`: a missing drive is then
  `NotFound` of the container wherever the client is used (the commons-vfs2 adapter reads any `NotFound` from `stat` as
  "nothing there"). The token is kept by the client, not the provider, which holds no state.
- **Create-only** is `@microsoft.graph.conflictBehavior=fail`, on the simple upload (up to 4 MiB) and on the upload session
  (larger files, chunks of 10 MiB), so Graph decides and the race has one winner.
- **Delete** is recursive in Graph, not in the contract: a folder is deleted only when it has no entries, with `If-Match` on
  its eTag, and checked again when that fails.
- **Throttling** is retried after `Retry-After` (else 1, 2, 4, 8 s), five sends, then `Unavailable`; a wait over a minute is
  `Unavailable` at once rather than a call that hangs.
- **Tests.** No test tenant: the kit runs against a scripted Graph in the test's JVM, directly, through `vfs-commons` and
  with a certificate; the stub is stricter than Graph where that finds faults. A kit run against a real tenant is in the
  tests, skipped unless configured; the README lists the steps.

## 19. Open points

- **Licence.** Apache License 2.0 (`LICENSE`), chosen by the owner.
- **Range reads.** `read` always starts at the beginning, and `vfs-commons` does not offer random access
  (`Capability.RANDOM_ACCESS_READ` is not declared), so VFS-2 does not need an offset or a length. A step that wants to
  read the tail of a large file would need one: it can be added as a default method without a major version.
- **Server-side copy** has a method and a capability, but no provider implements it yet. The adapter does not offer it either:
  commons-vfs2 copies by reading and writing.
- **Atomic create through commons-vfs2.** commons-vfs2 has no "create only if absent", so the adapter cannot offer
  `overwrite = false`. A host that needs it uses the `VfsClient`.
- **Order of a listing.** The kit asks for entries ordered by name for names within the Basic Multilingual Plane. Stores
  that order by UTF-8 bytes (S3) and Java's `String` order differ for supplementary characters (emoji) against characters
  above U+E000. A provider may keep its store's order; the contract does not yet say which. The three cloud providers keep
  the store's order, in which a folder `a` sorts after a file `a.txt` (as `a/`), where `VfsPath`'s order puts it first.
- **Per-call authorisation in the adapter.** The resolver is asked once for each file system, and its decision stands until
  the file system is closed (section 13). A host that must withdraw access at once closes the file system, or uses a
  `VfsClient` wrapper that checks on every call.
