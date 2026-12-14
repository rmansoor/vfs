# VFS connections: design

This note describes `vfs-core`, the API that Helix, PDI and plain Java programs use to read and write files in cloud
storage. It is the reference for provider authors (VFS-2, VFS-3) and for the host integrations (VFS-4, VFS-5, VFS-7).
Epic: CWBA-388. Story: CWBA-389.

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
| `vfs-core` | VFS-1 (this one) | The API, `VfsPath`, errors, `Scrubber`, `NameFilter`, `ServiceLoader` discovery |
| `vfs-testkit` | VFS-2 | The JUnit 5 contract suite every provider passes |
| `vfs-commons` | VFS-2 | A commons-vfs2 2.10.0 `FileProvider` (`vfsc://<connection>/<path>`) over any provider |
| `vfs-local` | VFS-2 | A sample provider (a local folder) that proves the kit and the adapter |
| `vfs-s3`, `vfs-azure`, `vfs-gcs` | VFS-3 | The first cloud providers, each with its own vendor SDK |

Only `vfs-core` exists in the build now. The other modules are not declared as empty placeholders; each story adds its
`<module>` line to the root `pom.xml` (a comment there lists them). The root `pom.xml` already pins
`commons-vfs2` 2.10.0 in `dependencyManagement` and the JUnit version, so later modules inherit them. All modules
share one version, released together.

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
| No Pentaho or Kettle | the same script; and the Maven enforcer in the root `pom.xml` | a source, resource or class file that mentions the Pentaho packages; a pom dependency, plugin or parent from `org.pentaho*`, `pentaho` or `pentaho-kettle`; the enforcer also bans them transitively |
| No dependencies in the core | the Maven enforcer in `vfs-core/pom.xml` | any compile, runtime or provided dependency, direct or transitive |
| Full Javadoc | `maven-javadoc-plugin` with doclint `all` and failOnWarnings | a public type, method or record component without documentation |
| Warnings | `-Xlint:all -Werror` | any compiler warning |
| The checks themselves | `scripts/selftest-checks.sh` (CI) | a check that stops failing: it builds a Java 11 class, a class and a source file that mention the Pentaho packages, and poms with Pentaho and Kettle dependencies, and requires each to be caught |

CI (`.github/workflows/ci.yml`) runs all of it on JDK 17 and JDK 21 for every pull request.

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

`scripts/mutation.py` holds mutants, each of which removes one protection from the source: every `VfsPath` rule (and each
refused character), each form the `Scrubber` masks, the checks of `problems`, discovery, `NameFilter` and the value
types. It runs the tests for each and requires a failure. The result for this version is in the pull request of CWBA-389.
Run it when a rule changes; it takes a few minutes and is not part of CI.

## 12. Open points

- **Licence.** The repository has no licence file yet. The owner has to choose one before the first release.
- **Range reads.** `read` always starts at the beginning. The commons-vfs2 adapter (VFS-2) may need an offset and a length
  for random access; it can be added as a default method without a major version.
- **Server-side copy** has a method and a capability, but no provider implements it yet.
