# Hosting the library

How a host (the Helix server, a PDI plugin, any Java program) supplies connections and secrets, chooses the acting user,
and uses the library: directly through `VfsClient`, or through commons-vfs2 as `vfsc://<connection>/<path>`.
The reasons behind the rules are in [DESIGN.md](DESIGN.md) sections 6, 8 and 13.

```
 the host                                          the library
 ───────────────────────────────────────────       ──────────────────────────────────────
 connection store ──┐                              VfsProviders.of("s3") ─▶ VfsProvider
 secret store      ─┼─▶ check access, unseal ─▶    provider.open(connection, secrets) ─▶ VfsClient
 users, roles      ─┘      (per call)                 client.list / read / write / ...
 audit log  ◀── connection, operation, path, user
```

The library knows **nothing about who is asking**. It authenticates to the store with the secrets it is given, for whoever
holds the client. Everything below is the host's job.

## 1. Store connections and secrets

- A connection (`VfsConnection`) is type, name, container (bucket or folder), prefix, authentication method and settings.
  It has no secrets and can be stored, shown and logged in clear.
- Secrets are the fields of the provider that are `secret()`, by name. Keep them apart from the settings, encrypted at rest,
  with the connection and the field name bound into the encryption so that a sealed value cannot be moved to another connection
  (data-access `CloudSecrets` does this).
- Unseal them for the call, hand them to `open`, drop them. Never log, return or cache them in clear. Show a stored secret as
  "set", never again.
- Build the settings form and the validation from `provider.fields()`, `authMethods()` and `presets()`, and check input with
  `provider.problems(connection, secrets)` before saving. Never put a secret field into `VfsConnection.settings`
  (`problems` reports it).
- Choose the narrowest prefix the connection needs. The prefix is the only place where a connection is confined to part of a
  bucket.
- Prefer credentials with the least access: read-only credentials for read-only connections. The library cannot tell a read
  from a write permission.

## 2. Check access, on every call

Before each operation decide whether *this user* may read, write, list or delete *this connection*. A client holds the
connection's credentials and may do everything they allow, for whoever has it. So:

- Check the user's share and role **before `open`**: opening costs credentials and sometimes a network call.
- Do not cache a decision where revocation must stop access at once.
- For a read-only caller, hand out a wrapper that refuses `write`, `mkdir`, `delete` and `copy`:

```java
final class ReadOnly implements VfsClient {
  private final VfsClient inner;
  ReadOnly(VfsClient inner) { this.inner = inner; }
  public void delete(VfsPath p) throws VfsException { throw new VfsException.AccessDenied("This connection is read-only for you."); }
  public VfsEntry write(VfsPath f, InputStream in, long length, String type, boolean overwrite) throws VfsException { throw new VfsException.AccessDenied("This connection is read-only for you."); }
  public void mkdir(VfsPath f) throws VfsException { throw new VfsException.AccessDenied("This connection is read-only for you."); }
  public void copy(VfsPath a, VfsPath b, boolean overwrite) throws VfsException { throw new VfsException.AccessDenied("This connection is read-only for you."); }
  public Page list(VfsPath f, String glob, int limit, String token) throws VfsException { return inner.list(f, glob, limit, token); }
  public VfsEntry stat(VfsPath p) throws VfsException { return inner.stat(p); }
  public InputStream read(VfsPath f) throws VfsException { return inner.read(f); }
  public void probe() throws VfsException { inner.probe(); }
  public void close() { inner.close(); }
}
```

## 3. Choose the acting user

A scheduled export, a pipeline step and a dashboard run without a person at the keyboard. The host decides whether such a
run acts as the schedule's owner, the requester or a service user, and checks **that** user's access to the connection when
it runs, not when the schedule was made. Put the acting user in the audit log with the connection, the operation, the path
and the result. Never log secrets or content. The library sees only the connection.

## 4. Use a client directly

```java
VfsProvider provider = VfsProviders.require(connection.type());          // or VfsProviders.load(loader), see section 6
if (!hostMayUse(user, connection, Access.READ)) { throw new Forbidden(); }
try (VfsClient client = provider.open(connection, vault.unseal(connection))) {
  Page page = client.list(VfsPath.of(userInput), "*.csv", 100, token);     // VfsPath.of at the edge: InvalidPath -> 400
  ...
} catch (VfsException.NotFound e)      { ... 404 }
  catch (VfsException.AccessDenied e)  { ... 403, and tell the owner to fix the connection }
  catch (VfsException.AlreadyExists e) { ... 409 }
  catch (VfsException e)               { ... 502 }
```

- Parse every user-supplied path with `VfsPath.of` at the edge; map `InvalidPath` to a 400 answer.
- Treat page tokens as opaque: return them as given.
- Show `VfsException.getMessage()` to administrators, not to anonymous callers: it can name buckets and hosts.
- A client is cheap to open for a one-off call. To keep one, key the cache on the connection **and the version of its
  secrets**, so that a changed password takes effect, and close it when the connection changes or is deleted.

## 5. Use commons-vfs2: `vfsc://`

`vfs-commons` makes every connection a commons-vfs2 file system, so code that already speaks commons-vfs2 (PDI steps, the
file browser, VFS-based tools) reads and writes it without code for each store.

### 5.1 Register the provider

```java
DefaultFileSystemManager manager = new DefaultFileSystemManager();     // or PDI's, or a StandardFileSystemManager
manager.addProvider(VfsUris.SCHEME, new VfsConnectionFileProvider(resolver));
manager.init();

FileObject file = manager.resolveFile(VfsUris.of("sales", VfsPath.of("2026/q1.csv")), options);
try (InputStream in = file.getContent().getInputStream()) { ... }
```

`VfsUris.of(connection, path)` writes the connection's name correctly for a URI (`%XX` for `% / ? # @ : \` and the space). Names
and paths with spaces and Unicode work as they are.

### 5.2 Write the resolver

```java
VfsConnectionResolver resolver = (name, options) -> {
  User user = ActingUser.INSTANCE.user(options);                       // from the options, see 5.3
  Connection stored = connections.find(name).orElseThrow(() -> new VfsException.NotFound("There is no such connection."));
  if (!access.mayUse(user, stored, Access.READ_WRITE)) {
    throw new VfsException.AccessDenied("You may not use this connection.");
  }
  return new ResolvedConnection(stored.toVfsConnection(), vault.unseal(stored));
};
```

- The name is decoded: `Größe 100%` arrives as that, not as `Gr%C3%B6%C3%9Fe...`.
- Throw `NotFound` and `AccessDenied` with a message that is safe for the caller to read. An exception that is not a
  `VfsException` is reported by its class name only, because a host's own bug may put anything in its message.
- `ResolvedConnection.toString()` never shows the secrets, but do not log the secrets map yourself.

### 5.3 The acting user goes into the options

commons-vfs2 keeps one file system for each root URI **and each `FileSystemOptions`**, and the resolver is called once for each
file system. So the options are how a resolver learns who is asking, and how two users get two file systems, two decisions and
two clients, and never share one:

```java
public final class ActingUser extends FileSystemConfigBuilder {
  public static final ActingUser INSTANCE = new ActingUser();
  @Override protected Class<? extends FileSystem> getConfigClass() { return VfsFileSystem.class; }
  public FileSystemOptions options(User user) { FileSystemOptions o = new FileSystemOptions(); setParam(o, "user", user.id()); return o; }
  public String userId(FileSystemOptions o)   { return getString(o, "user"); }
}

manager.resolveFile(uri, ActingUser.INSTANCE.options(user));
```

Option values need `equals` and `hashCode` (strings and numbers do). Do not use one shared file system for several users.

### 5.4 Lifetime, rotation and revocation

- The client is opened on the **first use** of a file system (a `getType()`, a read, a listing), not when a name is resolved,
  once even when threads arrive together, and closed when the file system is closed.
- **The resolver's answer stands for the life of the file system.** It is not asked again for each call. To make a changed
  secret, a revoked share or a deleted connection take effect, close the file system:
  `manager.closeFileSystem(file.getFileSystem())`, or `manager.close()` at the end of a session. The next use opens a new
  client and asks the resolver again. A host that must stop access at once also checks on its side (section 2), or hands
  out short-lived file systems, one per job.
- Close the manager when the job or session ends: that closes every client the manager opened.
- `((VfsFileSystem) file.getFileSystem()).probe()` is the "Test connection" button.

### 5.5 What to expect

- **Errors** are `FileSystemException`s; use `VfsFileSystemException.find(e)` to get the `kind()` (`NOT_FOUND`,
  `ACCESS_DENIED`, ...) from the wrapper that commons-vfs2 puts around it. Messages have no secret and no cause.
- **Writing** replaces the file; it cannot append, and cannot ask for "create only if absent". The bytes are held until the
  stream is closed (memory up to 1 MiB, then an owner-only temporary file), and **closing commits**: close a stream only
  when its content is complete.
- **Listing** reads a folder to the end. A folder with millions of entries needs `VfsClient.list`, which pages.
- **Not offered:** rename and move (copy, then delete), random access, attributes, listeners.
- **Cached state.** A `FileObject` remembers its type, size and children. Call `refresh()` to read them again, and resolve one
  `FileObject` for each thread.

### 5.6 Hostile input

URIs come from users and from pipelines. A path that cannot be a `VfsPath`, `..` that leaves the root, encodings
(`%2e%2e`, `%252e%252e`), `${variables}`, backslashes and control characters is refused with `INVALID_PATH`, before the
resolver or the store is reached. The error says which rule, and does not repeat the URI. A URI with a user, a password, a
port or a query is refused: **a password never belongs in a URI**; connections get their secrets from the resolver.

## 6. Class loaders

PDI plugins, servlet containers and OSGi keep libraries in loaders of their own.

- `VfsProviders.load(classLoader)` finds the providers in that loader.
- `new VfsConnectionFileProvider(resolver, type -> ...)` takes your own lookup from a connection's type to a provider.
- `vfs-commons` needs commons-vfs2 **2.10.0**, the version PDI ships, from the host. Do not bundle another.

**The cloud providers** need from the host what their SDKs log and parse with: `slf4j-api` for all three, Jackson
(`jackson-databind` and `jackson-datatype-jsr310`) for `vfs-azure` and `jackson-core` for `vfs-gcs`. The Helix web application
and PDI have them. Everything else comes with the module (see each module's README for its size). Put a provider's jars in the
same loader as `vfs-core`.

## 7. The two hosts

**Helix (VFS-4, VFS-5).** A platform service, `IVfsConnectionService`, owns the connections: encrypted secrets, sharing with
roles and users, read, write and scheduled-output permissions, and audit. It checks before each call (section 2), unseals the
secrets for the call (section 4), and answers with the `VfsException` kinds. Datasets, scheduled report output and the
Studio Pipelines file browser use the service, and none of them sees a secret. If they use commons-vfs2, the service is the
resolver (section 5.2) and the acting user for a schedule is chosen as in section 3.

**PDI (VFS-7).** A Kettle plugin adds the "VFS connection" type to PDI's connection manager and mounts it with
`VfsConnectionFileProvider` in PDI's file system manager. The resolver reads PDI's connection store and its encrypted
passwords; the acting user is the PDI user (or the Carte or Tray worker's service user); steps then read and write
`vfsc://name/path`. The plugin supplies commons-vfs2 2.10.0 and the provider jars it wants.

**Methods that use the server's identity.** The S3 method `iam` signs with the credentials of the server process (its
environment, its profile files, its instance or task role). Every user of such a connection acts with the server's identity.
Allow it to administrators only (see `vfs-s3/README.md`).

## 8. The local provider

`vfs-local` reads and writes a folder of the server. **Do not let users define local connections.** The provider found by
`ServiceLoader` refuses every container until an administrator sets the system property `vfs.local.roots` to the folders that
may be used; then connections can only name a folder inside them, and links cannot leave the root. Use it for tests, for
small installations, and as the sample for new providers.

## 9. Checklist

- [ ] Secrets are stored apart, encrypted, bound to their connection, and never logged.
- [ ] Access is checked before `open` and on every call; the acting user is known and in the audit log.
- [ ] User paths are parsed with `VfsPath.of` at the edge.
- [ ] Clients and file systems are closed; cached ones are keyed on the version of the secrets.
- [ ] With commons-vfs2: the acting user is in the options; the file system is closed to rotate or revoke; streams are closed
  only when complete.
- [ ] Error messages go to administrators, not to anonymous callers.
