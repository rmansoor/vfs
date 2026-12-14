# Writing a provider

A provider is one module that makes a storage service available to every client of the library: Helix, PDI, and any code
that uses commons-vfs2. This page takes you from an empty module to one that passes the contract kit. Read
[DESIGN.md](DESIGN.md) sections 3 to 7 first for the rules of the API; this page does not repeat them.

`vfs-local` (a local folder, no dependencies) is the smallest real example, and
`vfs-testkit/.../InMemoryProvider.java` is the smallest complete one.

## 1. The module

```xml
<artifactId>vfs-acme</artifactId>

<dependencies>
  <dependency>                                   <!-- the API -->
    <groupId>io.github.rmansoor.vfs</groupId><artifactId>vfs-core</artifactId>
  </dependency>
  <dependency>                                   <!-- your store's SDK, and only that -->
    <groupId>com.acme</groupId><artifactId>acme-sdk</artifactId><version>1.2.3</version>
  </dependency>
  <dependency>                                   <!-- the contract kit -->
    <groupId>io.github.rmansoor.vfs</groupId><artifactId>vfs-testkit</artifactId><scope>test</scope>
  </dependency>
  <dependency>
    <groupId>org.junit.jupiter</groupId><artifactId>junit-jupiter</artifactId><version>${junit.version}</version><scope>test</scope>
  </dependency>
</dependencies>
```

- Add the module to `<modules>` in the root `pom.xml` and its pom to `POMS` in `scripts/version.sh`.
- **Bring only your own SDK.** Copy the `maven-enforcer-plugin` block of `vfs-local/pom.xml` and list your SDK's groups in
  `<includes>`. A dependency of another provider, or of the host's world, then fails the build, and
  `scripts/selftest-dependencies.sh` shows that the rule fails when it should (add a case for your module).
- **Java 17 bytecode** (`maven.compiler.release` is inherited from the root pom) and **no `org.pentaho` anywhere**: the build
  checks both for every module.
- Exclude from the SDK what a host should not get: HTTP client implementations that clash with its own, logging bindings
  (the library logs with `System.Logger`). The poms of `vfs-s3`, `vfs-azure` and `vfs-gcs` show the exclusions each needed.
- Register the provider for discovery: `src/main/resources/META-INF/services/io.github.rmansoor.vfs.VfsProvider` with the class
  name. The class needs a public constructor without arguments, and must be safe to create when the SDK is missing a
  configuration: `VfsProviders` skips a provider that fails to load and logs why.

## 2. The provider

```java
public final class AcmeProvider implements VfsProvider {
  public String type()           { return "acme"; }                    // [a-z][a-z0-9-]{0,31}, unique
  public String label()          { return "Acme Storage"; }
  public List<String> authMethods() { return List.of("key", "token"); } // the first is the default
  public List<VfsField> fields() {
    return List.of(
        VfsField.string("endpoint", "Endpoint"),                          // settings: kept with the connection
        VfsField.secret("accessKey", "Access key"));                      // secrets: the host stores them apart
  }
  public Set<Capability> capabilities() { return Set.of(Capability.CONDITIONAL_CREATE); }
  public OptionalLong maxObjectSize()    { return OptionalLong.of(5L << 40); }

  public VfsClient open(VfsConnection connection, Map<String, String> secrets) throws VfsException { ... }
}
```

- **Fields describe the form.** A host builds its screen and its validation from `fields()`: name, label, type, whether it is
  secret and required, the authentication methods it applies to. `problems(connection, secrets)` (a default method) checks a
  connection against them without contacting the store; override it for rules the fields cannot say, and never put a value
  in a message. `presets()` lists ready-made settings (S3-compatible endpoints).
- **Capabilities are promises the kit tests.** Declare `NATIVE_FOLDERS` only if an empty folder persists. Declare
  `CONDITIONAL_CREATE` only if `write(overwrite = false)` is atomic (the kit races eight writers); leave it out for
  best-effort check-then-write, which still must never replace a file when run one call after another. Declare
  `SERVER_COPY` only if you override `copy`.
- **`open` may do no I/O.** Cloud SDK clients connect when first used; the kit accepts `AccessDenied` from `open` or from
  the first call. `open` throws `IllegalArgumentException` for a connection of another type.
- **Statelessness.** The provider is created once and shared; keep no per-connection state in it. A host's secrets reach you
  only through `open`.

## 3. The client

The Javadoc of `VfsClient` is the specification. Points that providers most often get wrong, each held by a kit test:

| Rule | Kit test |
|---|---|
| Build the store's key from `connection.prefix().resolve(path)`, never from text. It throws `InvalidPath` when the two are too long together, before anything is sent. Strip the prefix with `relativeTo` from what you list. | `paths_aPrefixAndAPathTooLongTogetherAreInvalid` |
| `list` returns direct children only, ordered by name, each once, with paths from the connection's root. The glob is `NameFilter.of(glob)` (it throws `IllegalArgumentException` for a long one) and applies to files only: folders are always listed. A limit of zero or less, or over 1,000, is 1,000. A page token you did not issue is `IllegalArgumentException`. A page may hold fewer entries than the limit and still have a token (when the glob removed some). | `listing_*` |
| `list` of a missing folder, or of a file, is `NotFound`; the root of an empty store is an empty page and `stat(ROOT)` is a folder. | `listing_missingFolderAndFileAreNotFound`, `root_statIsAFolder` |
| `write` creates the folders above the file, reads `in` to its end, **does not close it**, and turns an `IOException` from it into `Unavailable`. A folder at the path is `AlreadyExists` whatever `overwrite` says. | `write_*` |
| A replaced file is exactly the new content. Publish atomically where the store allows (a temporary name, then a rename or a conditional put). | `roundTrip_allByteValuesAndShrinkingOverwrite` |
| `delete` is not recursive: a folder with entries is `NotEmpty`, nothing is removed. Missing is `NotFound`. The root is `InvalidPath`. | `delete_*`, `root_isNotAFile` |
| `mkdir` of a folder that exists is not an error; of a file, `AlreadyExists`. Without `NATIVE_FOLDERS` it may do nothing, and a folder exists exactly while it has entries. | `folders_*` |
| `read` of a folder or a missing file is `NotFound`; the root is `InvalidPath`. | `read_missingAndFolders`, `root_isNotAFile` |
| After `close()` every call is an `IllegalStateException`, and `close()` twice does nothing. | `close_endsTheClient` |
| One client is used by several threads at once. | `threads_oneClientServesManyThreads` |

## 4. Errors and secrets

- Throw the `VfsException` subclass that says what happened; a host answers from the class, not from the text.
- **A message never carries a secret, and never a path of the server.** Write messages yourself. Text that comes from a vendor
  SDK or a server goes through a `Scrubber` built from the secrets you received:

  ```java
  Scrubber scrubber = Scrubber.of(secrets);                       // in open(); keep it with the client
  try {
    return sdk.getObject(key);
  } catch (SdkException e) {
    throw scrubber.sanitize(VfsException.AccessDenied::new, e);   // a VfsException of the kind you pick; no raw cause
  }
  ```

  `sanitize` keeps the SDK's exception out of the cause chain, because a cause carries its raw message into every log.
  A secret that you fetched yourself (a token from a metadata service) is added with `scrubber.with(token)`.
- Map the SDK's failures to kinds once, in one method: 404 to `NotFound`, 401 and 403 to `AccessDenied`, 409 and
  precondition failures to `AlreadyExists`, a throttle or a timeout to `Unavailable`, an unsupported feature to `Unsupported`.
- The kit searches every exception that it provokes for the secrets of your test root: message, `toString`, causes and printed
  stack trace (suppressed exceptions too).

## 5. Passing the kit

```java
class AcmeContractTest extends VfsProviderContract {
  private final AcmeProvider provider = new AcmeProvider();

  @Override protected VfsProvider provider() { return provider; }            // always the same instance

  @Override protected TestRoot newRoot() {                                    // an empty root, unique to the test
    String prefix = "kit/" + UUID.randomUUID();
    VfsConnection c = new VfsConnection("acme", "kit", BUCKET, VfsPath.of(prefix), "key", Map.of("endpoint", ENDPOINT));
    return new TestRoot(c, Map.of("accessKey", ACCESS_KEY), () -> removeEverythingUnder(prefix));
  }

  @Override protected Optional<Map<String, String>> wrongSecrets(TestRoot good) {
    return Optional.of(Map.of("accessKey", "definitely-not-the-key"));      // omit if your store has no credentials
  }
}
```

- A root is empty and yours alone: a temporary folder, or a unique prefix in a bucket of an emulator. The cleanup removes it.
- Secrets in `TestRoot` and `wrongSecrets` must be **at least 8 characters**, or the kit cannot tell them from text.
- Override `pagingEntries()` (default 1,100 files) for a slow store, and `largeObjectSize()` (100 MB and one byte) if your
  store cannot take it. The 100 MB test is tagged `slow`: `mvn verify -Dvfs.excluded.groups=none` runs it.
- Tests that do not apply skip themselves: a provider without credentials skips the credential test, one without
  `CONDITIONAL_CREATE` the race. Nothing needs to be switched off by hand.
- A kit test that fails is a defect of the provider, or a rule that the kit states and you disagree with: raise the second
  as a change to the kit and `DESIGN.md`, not as an override.

**Also run the kit through the adapter**, so that your provider is known to work for commons-vfs2 code. Add `vfs-commons`
(and its `test-jar`) as test dependencies, as `vfs-local` does, and:

```java
class AcmeViaCommonsContractTest extends AcmeContractTest {
  private final VfsProvider bridge = new CommonsBridgeProvider(provider);
  @Override protected VfsProvider provider() { return bridge; }
}
```

The bridge does not declare `CONDITIONAL_CREATE` (commons-vfs2 cannot ask for it), so the race is skipped there.

## 6. Before you open the pull request

- [ ] `mvn verify` passes on JDK 17 and 21; Javadoc is complete (`doclint all`).
- [ ] The kit passes directly and through the adapter, including `-Dvfs.excluded.groups=none`.
- [ ] The module's dependency rule names your SDK, and `scripts/selftest-dependencies.sh` has a case for it.
- [ ] A README for the module: settings, authentication methods, the permissions or roles it needs (least privilege for
  read-only against read-write), presets, and what it adds to the size of a host (its jars).
- [ ] You tried to break the protections once: remove the scrubbing of an error, the prefix join, the path check; a test
  must fail. Add mutants for them to `scripts/mutation.py` (group per module, a `RUNS` entry for its tests).
