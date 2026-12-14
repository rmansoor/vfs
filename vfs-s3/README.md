# vfs-s3: Amazon S3 and S3-compatible stores

A VFS provider of type `s3`, on the AWS SDK for Java 2.x (2.42.13) over the JDK's own HTTP client. It reads and writes
files in one bucket (the connection's *container*), below a prefix (the connection's *prefix*), for Amazon S3 and for
stores that speak its API: MinIO, Wasabi, Cloudflare R2, Backblaze B2, IBM Cloud Object Storage, Oracle OCI Object Storage.

It is the S3 adapter of the Helix cloud connections (data-access CWBA-376), moved behind `VfsProvider` and `VfsClient`.
Read [`docs/DESIGN.md`](../docs/DESIGN.md) for the API and [`docs/HOSTING.md`](../docs/HOSTING.md) for what a host does.

```xml
<dependency>
  <groupId>io.github.rmansoor.vfs</groupId><artifactId>vfs-s3</artifactId><version>0.1.0-SNAPSHOT</version>
</dependency>
```

The provider is found by `ServiceLoader` (`VfsProviders.of("s3")`).

## Connection

| Field | Kind | Used with | Meaning |
|---|---|---|---|
| container | connection | all | The bucket name. One name, no `/`. |
| prefix | connection | all | A folder in the bucket. Everything the client does stays below it. |
| `accessKey` | setting | `keys` | The access key id. Required. It is not a secret, as in the data-access connections. |
| `secretKey` | **secret** | `keys` | The secret access key. Required. |
| `sessionToken` | **secret** | `keys` | For temporary credentials (STS). Optional. |
| `region` | setting | all | The bucket's region. Default `us-east-1`. Stores that ignore it take any value; R2 uses `auto`. |
| `endpoint` | setting | all | The address of an S3-compatible store or an emulator, `http` or `https`. Empty for Amazon S3. |
| `pathStyleAccess` | setting | all | `true` or `false`. With an endpoint the default is `true`. |

`provider.problems(connection, secrets)` checks all of this without contacting the store, and never repeats a value in
a message. An endpoint that still holds a placeholder of a preset (`{host}`) is a problem until it is filled in. An
endpoint with a user name or password in it is a problem: credentials belong with the secrets.

With an endpoint the client also asks for request checksums and checks response checksums only where the API requires
them, because several S3-compatible stores refuse the newer defaults of the SDK.

### Authentication methods

`keys` (the default) and `iam`.

**`keys`.** The access key, the secret key and, for temporary credentials, the session token. The secrets reach the
provider only through `open`; the provider never stores them. Every message is scrubbed of them.

### The `iam` method

**Warning: this method uses the server's own identity, not the identity of the user who made the connection.** The
provider hands the SDK's default credential chain to the client: the environment variables and system properties of the
server process (`AWS_ACCESS_KEY_ID`, `aws.accessKeyId`, ...), the profile files of the user that runs the server
(`~/.aws`), a web identity token, and the role of the container, the instance or the task that the server runs on.
Whatever that identity may do in S3, every user of such a connection may do, in every bucket, not only in the
connection's bucket.

So:

- A host allows the `iam` method to administrators only, and says so on its screen.
- Give the server's role the least permissions that its connections need (see below), not `s3:*`.
- Do not use it where the server's role is also used for other things (a role that can read the server's own backups
  is readable through such a connection).
- Where the server has no identity at all, the first call is `VfsException.AccessDenied` ("Unable to load credentials").

The method needs no secret and no `accessKey`.

### Presets

`provider.presets()` lists the settings for six S3-compatible stores. A host's form copies them into a new connection,
and the user fills in the placeholders.

| Preset | Endpoint | Region | Path-style |
|---|---|---|---|
| `minio` (MinIO) | `http://{host}:9000` | `us-east-1` | true |
| `wasabi` (Wasabi) | `https://s3.{region}.wasabisys.com` | `us-east-1` | false |
| `r2` (Cloudflare R2) | `https://{account}.r2.cloudflarestorage.com` | `auto` | true |
| `b2` (Backblaze B2) | `https://s3.{region}.backblazeb2.com` | `us-west-004` | false |
| `ibm` (IBM Cloud Object Storage) | `https://s3.{region}.cloud-object-storage.appdomain.cloud` | `us-south` | false |
| `oci` (Oracle OCI Object Storage) | `https://{namespace}.compat.objectstorage.{region}.oraclecloud.com` | `us-ashburn-1` | true |

Only MinIO is tested here (the contract kit runs against it in CI). The other presets are the endpoints as each vendor
documents them; they have not been run against the real services.

## Permissions (least privilege)

The IAM policy of the identity, for a connection to `bucket` with prefix `reports/` (leave the `Condition` out if the
connection has no prefix):

Read only (list, stat, read, "Test connection"):

```json
{
  "Version": "2012-10-17",
  "Statement": [
    { "Effect": "Allow", "Action": "s3:ListBucket", "Resource": "arn:aws:s3:::bucket",
      "Condition": { "StringLike": { "s3:prefix": ["reports", "reports/*"] } } },
    { "Effect": "Allow", "Action": "s3:GetObject", "Resource": "arn:aws:s3:::bucket/reports/*" }
  ]
}
```

Read and write adds `s3:PutObject` (every write) and `s3:DeleteObject` (delete) on `arn:aws:s3:::bucket/reports/*`.
Nothing else is needed: the client never creates buckets, changes policies, lists buckets or uses multipart uploads.
`s3:GetObject` also covers the `HEAD` request that `stat` uses.

## Behaviour

- **Folders.** S3 has none: a folder exists exactly while an object is under it. `mkdir` creates nothing (and refuses
  a path that is a file). The provider does not declare `NATIVE_FOLDERS`. A *folder marker* (an object whose key ends in
  `/`, which some consoles make) is treated as an empty folder: it is not listed as a file, and `delete` of the empty
  folder removes it.
- **Listing.** Direct children only, with the paging of `ListObjectsV2` (up to 1,000 per page). The order is the order
  of the store's keys, UTF-8 bytes, in which a folder sorts as its name followed by `/`. A folder `a` therefore comes
  after a file `a.txt`, where an order by plain name would put it first. A glob filters files only, and a page that
  the glob empties may still carry a token. Keys whose names a `VfsPath` refuses (a `:`, a `%`, a trailing space,
  a double slash) cannot be addressed and are left out. The most that a page holds is 1,000 entries; the data-access
  limit of 10,000 entries per listing does not apply, because a host pages.
- **Writing.** One `PutObject` request: the object appears whole or not at all. The largest file is **5 GiB**
  (`maxObjectSize()`); the client never uses multipart uploads. A write with a known length streams; an unknown length
  is first copied to a temporary file (in `java.io.tmpdir`), which is why that file system needs room for it.
- **Conditional create.** With `overwrite = false` the request carries `If-None-Match: *`, and the store refuses it
  if the key exists: atomic on Amazon S3 and MinIO. The provider declares `CONDITIONAL_CREATE` for that. **A store that
  answers `501 Not Implemented` to the header** does not give an atomic create. The client then checks with a `HEAD`
  request and writes without the header: *best effort*, and two writers can both win the race. It remembers the answer
  for the life of the client. A create of up to 8 MiB is kept in memory so that this fallback is seamless. A larger
  stream cannot be sent twice, so that one write fails with `Unavailable` ("try the write again"), and the next
  one, which checks first, works.
- **Errors.** 404 is `NotFound` (`NoSuchBucket` says the bucket does not exist), 401, 403 and the expired or invalid
  token codes are `AccessDenied`, 409 and 412 are `AlreadyExists`, 501 is `Unsupported`, 408, 429 and 5xx and network
  failures are `Unavailable`. Messages are built from the SDK's text with the secrets removed
  (key, session token and their encoded forms), and carry no SDK exception as a cause.
- **Not offered.** Server-side copy (`SERVER_COPY`), range reads, versioning, multipart uploads, bucket creation.
- **Timeouts.** Connect 15 s, socket 120 s, a whole call 30 minutes.
- **Threads.** The client is thread-safe; it holds one SDK client, which is closed by `close()`.

## Size

Measured with `scripts/footprint.sh vfs-s3`:

- the module's own jar: 23 KB
- everything it brings at run time (32 jars, `vfs-core` included): about 8.0 MiB, of which the S3 service client is
  4.0 MiB and the SDK core, regions and auth libraries another 2.5 MiB.
- not brought: Netty, the Apache HTTP client, SLF4J (see below).

## What the host provides

`slf4j-api` (any 1.7 or 2.x). The AWS SDK logs through it. The module declares it `provided`, so a host that has it
(Helix and PDI do) gets one copy, and a host that has not must add it. No SLF4J binding is brought, and the library's
own code logs with `System.Logger`.

The SDK is configured with the JDK's HTTP client (`url-connection-client`). The Apache and Netty clients are excluded
from the build, and the build fails if one comes back.

## Tests

- `S3ContractTest`, `S3ViaCommonsContractTest`: the contract kit, directly and through `vfs-commons`, against MinIO.
- `S3MinioBehaviourTest`, `S3IamMethodTest`: folder markers, unaddressable keys, ordering, prefix confinement, the size
  limit, a missing bucket, a wrong key, the `iam` method (with the SDK's system properties pointed at the emulator).
- `S3StubServerTest`: a stub store for the 501 fallback and for errors that echo the secrets.
- `S3ProviderTest`, `S3DocumentationTest`: the description of the provider, `problems`, this README.

The tests that need MinIO start it with Testcontainers (`bitnamilegacy/minio`, the last MinIO image that is still on
Docker Hub). Without Docker they are skipped, unless `-Dvfs.emulators.required=true` is given, as CI does: then they
fail. `mvn verify -Dvfs.excluded.groups=none` also runs the 100 MB file test of the kit.
