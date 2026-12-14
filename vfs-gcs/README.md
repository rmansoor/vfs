# vfs-gcs: Google Cloud Storage

A VFS provider of type `gcs`, on Google's storage SDK (`google-cloud-storage` 2.62.0) over its HTTP transport (the JSON
API; no gRPC transport). It reads and writes files in one bucket (the connection's *container*), below a prefix (the
connection's *prefix*).

It is the GCS adapter of the Helix cloud connections (data-access CWBA-376), moved behind `VfsProvider` and `VfsClient`.
Read [`docs/DESIGN.md`](../docs/DESIGN.md) for the API and [`docs/HOSTING.md`](../docs/HOSTING.md) for what a host does.

```xml
<dependency>
  <groupId>io.github.rmansoor.vfs</groupId><artifactId>vfs-gcs</artifactId><version>0.1.0-SNAPSHOT</version>
</dependency>
```

The provider is found by `ServiceLoader` (`VfsProviders.of("gcs")`).

## Connection

| Field | Kind | Meaning |
|---|---|---|
| container | connection | The bucket. One name, no `/`. |
| prefix | connection | A folder in the bucket. Everything the client does stays below it. |
| `serviceAccountKey` | **secret** (multi-line text) | The JSON key file of a service account. Required. |
| `endpoint` | setting | A private endpoint or an emulator. Google's when empty. |

`provider.problems(connection, secrets)` checks the bucket, the endpoint and that the key is a service account key,
without contacting Google, and never repeats a value in a message.

### Authentication

One method, `serviceAccount`, as in the data-access connections. The key must be a service account key
(`"type": "service_account"`). The provider reads it with `ServiceAccountCredentials.fromStream`, which refuses every
other type. Google's general loader (`GoogleCredentials.fromStream`) is not used, because it also accepts "external
account" files, whose `credential_source` makes the server fetch a URL or **run a command**. User credentials
(`authorized_user`) and the server's own Application Default Credentials are not accepted either. A test feeds the
provider an external account file whose command would create a file, and checks that it does not.

The key's `token_uri` is used as the file says (Google's is `https://oauth2.googleapis.com/token`). Whoever may store a
connection may therefore make the server send a signed token request to an address of their choice. That is the
behaviour of today's cloud connections, and only administrators store connections.

Every message is scrubbed of the whole key, its private key (whole and in its PEM lines) and the key id.

**Application Default Credentials** (the server's own identity, like the S3 `iam` method) are not offered. The
data-access connections did not offer them, and this story keeps their behaviour. Adding them is a decision for the
owner (see CWBA-391).

## Permissions (least privilege)

Grant the service account an IAM role **on the bucket** (not on the project), with an IAM Condition on the prefix if the
connection has one (`resource.name.startsWith("projects/_/buckets/BUCKET/objects/PREFIX/")`):

- read only: **Storage Object Viewer** (`roles/storage.objectViewer`): `storage.objects.get` and
  `storage.objects.list`;
- read and write: **Storage Object User** (`roles/storage.objectUser`), or a custom role with `storage.objects.get`,
  `storage.objects.list`, `storage.objects.create` and `storage.objects.delete`. A write that replaces an existing
  file also needs `storage.objects.delete` (GCS counts a replacement as a delete).

The client never creates buckets, reads bucket metadata, or changes IAM.

## Behaviour

- **Folders.** A flat namespace (the provider has not been run against a bucket with hierarchical namespace): a folder
  exists exactly while an object is under it. `mkdir` creates nothing (and refuses a path that is a file); the provider
  does not declare `NATIVE_FOLDERS`. A folder marker (an object whose name ends in `/`, which the Cloud Console makes)
  is a folder, not a file, and `delete` of the empty folder removes it.
- **Listing.** Direct children only, with the paging of `objects.list` (up to 1,000 per page). The order is the
  store's, UTF-8 bytes of the names, in which a folder sorts as its name followed by `/`: a folder `a` comes after a
  file `a.txt`. A glob filters files only; a page that the glob empties may still carry a token. Names that a
  `VfsPath` refuses are left out. Entries that do not start with the folder's prefix are dropped, whatever the server
  sends (see "Emulator" below). The data-access limit of 10,000 entries per listing does not apply, because a host
  pages.
- **Writing.** A resumable upload in chunks of 8 MiB, published when the stream has been read to its end, so a file
  appears whole or not at all; a file below 8 MiB is sent in one request. The largest object is **5 TiB**. When the
  caller's stream fails, the upload is abandoned and nothing is published. (The SDK's own
  `createFrom(InputStream)` publishes what it has sent so far in that case; the provider does not use it.) An abandoned
  upload expires on Google's side after a week.
- **Conditional create.** With `overwrite = false` the upload carries `ifGenerationMatch=0`, which the store checks when
  it publishes: atomic (`CONDITIONAL_CREATE`, tested by the kit's race of eight writers).
- **Reading** reads the generation that `stat` found, so a file that is replaced while it is read fails instead of
  mixing two versions.
- **Errors.** 404 is `NotFound`, 401, 403 and a refused token are `AccessDenied`, 409 and 412 are `AlreadyExists`,
  408, 429, 5xx and network failures are `Unavailable`. Messages are built from the SDK's text with the secrets removed,
  and carry no SDK exception as a cause.
- **Timeouts.** Connect 15 s, read 120 s; the SDK's own retry settings otherwise.
- **Not offered.** Server-side copy, range reads, versions, holds, storage classes, bucket creation.
- **Threads.** The client is thread-safe; it holds one SDK client, closed by `close()`.

## Size

Measured with `scripts/footprint.sh vfs-gcs`:

- the module's own jar: 23 KB
- everything it brings at run time (46 jars, `vfs-core` included): about 14.7 MiB. The largest are Guava (2.9 MiB),
  Google's common protos (2.7 MiB), protobuf (1.8 MiB), the storage SDK (1.4 MiB) and its gRPC message classes
  (1.1 MiB, needed by the SDK's model even over HTTP), threetenbp, gax and commons-codec.

Not brought: the gRPC transport (`grpc-core`, `grpc-netty-shaded`), Conscrypt, the OpenTelemetry SDK and exporters,
Jackson's XML and JSR-310 modules, SLF4J.

Brought although they look like gRPC or tracing: `opentelemetry-api` and `opentelemetry-context` (the storage SDK fails
with `NoClassDefFoundError` without them, even when nothing is traced), and `grpc-context` with `grpc-api`
(`io.grpc.Context`, which OpenCensus calls on every request). The data-access cloud connections excluded both. Its
adapter was not run against a server in its tests, so the GCS connections of data-access may fail in the same way
unless the web application has these jars. That has not been checked on a running server.

## What the host provides

`slf4j-api` and `jackson-core` (2.x), as for the data-access cloud connections. The module declares them `provided`.
No SLF4J binding is brought, and the library's own code logs with `System.Logger`.

## Tests

- `GcsContractTest`, `GcsViaCommonsContractTest`: the contract kit, directly and through `vfs-commons`, against
  fake-gcs-server.
- `GcsBehaviourTest`: folder markers, unaddressable names, ordering, prefix confinement, a `;` in a folder name, a
  failed stream, the size limit, a missing bucket, and that the key is really used to sign in.
- `GcsProviderTest`: the description of the provider, `problems`, and the refusal of external account and user
  credential files.

### Emulator

The tests start `fsouza/fake-gcs-server:1.56.1` with Testcontainers. Version 1.52 ignores `ifGenerationMatch` on
resumable uploads and never returns a page token, so the kit fails on it; 1.56.1 does neither.

fake-gcs-server does not check credentials. So that a wrong key is refused somewhere, each test key names a local token
endpoint (`token_uri`) that issues a token only for a JWT signed with the run's own generated key. That is the SDK's
real sign-in path, with the refusal where Google's token endpoint would refuse. The keys are generated for each run.

fake-gcs-server, written in Go, drops a query parameter that contains a `;`. So listing a folder whose name has a `;`
lists the bucket's top instead. The client then shows nothing (`NotFound`) rather than another folder's entries. Google's
service handles the `;`, and files with a `;` are read and written by name either way.

Without Docker the tests are skipped, unless `-Dvfs.emulators.required=true` is given, as CI does: then they fail.
