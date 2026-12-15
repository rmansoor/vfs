# vfs-azure: Azure Blob Storage and Data Lake Storage Gen2

A VFS provider of type `azure`, on the Azure Storage Blob SDK (12.33.0) with Azure Identity (1.18.2), over OkHttp
(`azure-core-http-okhttp` 1.13.4; no Netty). It reads and writes files in one blob container (the connection's
*container*), below a prefix (the connection's *prefix*).

It is the Azure adapter of the Helix cloud connections (data-access CWBA-376), moved behind `VfsProvider` and
`VfsClient`. Read [`docs/DESIGN.md`](../docs/DESIGN.md) for the API and [`docs/HOSTING.md`](../docs/HOSTING.md) for what a
host does.

```xml
<dependency>
  <groupId>io.github.rmansoor.vfs</groupId><artifactId>vfs-azure</artifactId><version>0.1.0-SNAPSHOT</version>
</dependency>
```

The provider is found by `ServiceLoader` (`VfsProviders.of("azure")`).

## Connection

| Field | Kind | Used with | Meaning |
|---|---|---|---|
| container | connection | all | The blob container. One name, no `/`. |
| prefix | connection | all | A folder in the container. Everything the client does stays below it. |
| `accountName` | setting | all | The storage account, 3 to 24 lower case letters and digits. Required. |
| `endpoint` | setting | all | A sovereign cloud, a private endpoint or Azurite. `https://<account>.blob.core.windows.net` when empty. |
| `sharedKey` | **secret** | `sharedKey` | The account key. |
| `sasToken` | **secret** | `sas` | A shared access signature, with or without the leading `?`. |
| `tenantId` | setting | `servicePrincipal` | The Microsoft Entra ID tenant. |
| `clientId` | setting | `servicePrincipal` | The application (client) id. |
| `clientSecret` | **secret** | `servicePrincipal` | The application's client secret. |

`provider.problems(connection, secrets)` checks all of this without contacting the store, and never repeats a value in
a message. An endpoint with a user name, a password or a query (a SAS token pasted into it) is a problem: those belong
with the secrets. A service principal's endpoint must be `https`, because the SDK will not send a bearer token over
plain `http`.

### Authentication methods

`sharedKey` (the default), `sas` and `servicePrincipal`, as in the data-access connections.

- **`sharedKey`.** The storage account's key. It gives every right in the whole account, every container, so prefer
  one of the others for a connection that a user may use.
- **`sas`.** A shared access signature: scoped to the container (or the account), to a set of permissions, and to a time.
  The provider uses it as it is. When it ends, every call is `AccessDenied`; the host stores a new one.
  The whole token and its `sig` parameter (raw and decoded) are removed from every message.
- **`servicePrincipal`.** A Microsoft Entra ID application with a client secret. Its role assignments decide what it may
  do. A token request that gets no answer within 60 seconds fails as `AccessDenied` ("No token from Microsoft Entra ID
  within 60 seconds"): the identity library would otherwise wait without a limit for an authority that cannot be
  reached, and hold the caller's thread.

## Permissions (least privilege)

**Service principal (Azure RBAC).** Assign the role on the container, not on the account or the subscription:

- read only: **Storage Blob Data Reader**;
- read and write: **Storage Blob Data Contributor**.

Both cover listing, reading, writing and deleting blobs (`Microsoft.Storage/storageAccounts/blobServices/containers/blobs/*`
data actions). Nothing else is needed: the client never creates containers and never reads the account's keys.

**SAS token.** A container SAS (or a service SAS) with:

- read only: `r` (read) and `l` (list);
- read and write: `r`, `l`, `a` (add), `c` (create), `w` (write) and `d` (delete).

Without `l`, "Test connection" and every listing are `AccessDenied`, while reading a known file works (tested).

**Account key.** Cannot be limited: prefer a SAS or a service principal.

## Behaviour

- **Folders.** In a flat namespace there are none: a folder exists exactly while a blob is under it. `mkdir` creates
  nothing (and refuses a path that is a file). The provider does not declare `NATIVE_FOLDERS`.
- **Data Lake Storage Gen2** (a hierarchical namespace) is reached through the blob endpoint, as in the data-access
  connections. It is **untested**: Azurite has no hierarchical namespace. One difference is known from Azure's
  documentation: on such an account a folder is also a blob of its own (with the metadata `hdi_isfolder=true`). The
  provider does not read that metadata, as data-access did not, so a folder made by another tool may be listed both as
  a folder and as an empty file of the same name. Supporting Gen2 properly is a follow-up.
- **Listing.** Direct children only, with the paging of `List Blobs` (up to 1,000 per page). The order is the store's,
  UTF-8 bytes of the names, in which a folder sorts as its name followed by `/`: a folder `a` comes after a file
  `a.txt`. A glob filters files only, and a page that the glob empties may still carry a token. Names that a `VfsPath`
  refuses (a `:`, a `%`, a trailing space) cannot be addressed and are left out. The data-access limit of 10,000
  entries per listing does not apply, because a host pages.
- **Writing.** A file is uploaded from the stream in blocks (at least 8 MiB, at most 100 MiB, two at a time) and
  committed in one step, so it appears whole or not at all; a file up to 8 MiB is one request. The largest file is
  50,000 blocks of 100 MiB, about 4.8 TiB (`maxObjectSize()`). A stream of unknown length is first copied to a
  temporary file in `java.io.tmpdir`.
- **Conditional create.** With `overwrite = false` the upload carries `If-None-Match: *`, which the store checks when it
  commits: atomic (`CONDITIONAL_CREATE`, tested by the kit's race of eight writers against Azurite).
- **Errors.** 404 is `NotFound` (`ContainerNotFound` says the container does not exist), 401 and 403 and a failed token
  are `AccessDenied`, 409 and 412 are `AlreadyExists`, 408, 429, 5xx and network failures are `Unavailable`. Messages are
  built from the SDK's text with the secrets removed, and carry no SDK exception as a cause.
- **Retries.** Three tries, waiting 1 and then 2 seconds (the SDK's default is four tries and up to two minutes). A
  store that cannot be reached therefore fails in seconds.
- **Timeouts.** Connect 15 s, read and write 2 minutes, a whole upload or listing 30 minutes, a token 60 s.
- **Not offered.** Server-side copy, range reads, snapshots, versions, leases, access tiers, container creation.
- **Threads.** The client is thread-safe. `close()` stops the client's own OkHttp dispatcher and empties its pool.

## Size

Measured with `scripts/footprint.sh vfs-azure`:

- the module's own jar: 25 KB
- everything it brings at run time (18 jars, `vfs-core` included): about 7.7 MiB. The largest are Reactor (1.9 MiB),
  the Kotlin standard library that OkHttp needs (1.7 MiB), the blob SDK (0.9 MiB), azure-core (0.9 MiB), OkHttp
  (0.8 MiB) and MSAL (0.4 MiB).
- not brought: Netty, Jackson, SLF4J (see below), JNA and the MSAL persistence extension.

## What the host provides

`slf4j-api` and Jackson (`jackson-databind` with `jackson-datatype-jsr310`, 2.x), as for the data-access cloud
connections, where the Helix web application provides both. The module declares them `provided`; the tests run with
Jackson 2.18.10. No SLF4J binding is brought, and the library's own code logs with `System.Logger`.

A host that already ships OkHttp 4 or the Kotlin standard library gets the newer version by Maven's usual rules; OkHttp
5 is not supported by `azure-core-http-okhttp` 1.13.

## Tests

- `AzureContractTest`, `AzureViaCommonsContractTest`: the contract kit, directly and through `vfs-commons`, against
  Azurite with the account key.
- `AzureSasContractTest`: the contract kit with a container SAS (the `sas` method).
- `AzureBehaviourTest`: unaddressable names, ordering, prefix confinement, the size limit, a missing container, a
  read-only SAS, an expired SAS.
- `AzureServicePrincipalTest`: the `servicePrincipal` method against an authority that cannot be reached: it fails in
  time, as `AccessDenied`, without the client secret. A real Entra ID tenant is not used, so a successful sign-in of a
  service principal is **not** tested.
- `AzureStubServerTest`: a stub store whose errors repeat the account key and the SAS signature.
- `AzureProviderTest`: the description of the provider and `problems`.

The tests that need Azurite start it with Testcontainers (`mcr.microsoft.com/azure-storage/azurite:3.35.0`, with
Azurite's published development account). Without Docker they are skipped, unless `-Dvfs.emulators.required=true` is
given, as CI does: then they fail.
