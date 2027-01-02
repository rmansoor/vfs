# vfs-graph: SharePoint and OneDrive (Microsoft Graph)

A VFS provider of type `graph`. It reads and writes files in one folder of a **drive** through the Microsoft Graph REST
API: a SharePoint document library, or a OneDrive. The connection's *container* is the drive's id, its *prefix* a folder
in the drive. The app signs in as itself with an app registration of Microsoft Entra (client credentials): a client
secret or a certificate. Read [`docs/DESIGN.md`](../docs/DESIGN.md) for the API and [`docs/HOSTING.md`](../docs/HOSTING.md)
for what a host does.

```xml
<dependency>
  <groupId>io.github.rmansoor.vfs</groupId><artifactId>vfs-graph</artifactId><version>0.3.0-SNAPSHOT</version>
</dependency>
```

The provider is found by `ServiceLoader` (`VfsProviders.of("graph")`).

**No third-party dependency.** Graph is called with the JDK's `java.net.http.HttpClient` (not the Graph SDK), and the
module reads JSON itself. Only `vfs-core` comes with it (the build fails otherwise), so it adds one jar of about 40 KB to a
host.

Per-user OneDrive, where each user signs in and Helix sees only what that user can, is a story of its own (CWBA-1048).
This module is the app's own access to the drives an admin grants it.

## Connection

| Field | Kind | Meaning |
|---|---|---|
| container | connection | The **drive id**, as Graph gives it (`b!...` for SharePoint and OneDrive for Business). Letters, digits, `!`, `_` and `-`. See "Finding the drive id". |
| prefix | connection | A folder in the drive. It is made when something is written into it. |
| `tenant` | setting | The directory (tenant) id, or a domain of the tenant such as `contoso.onmicrosoft.com`. Not `common`, `organizations` or `consumers`. Required. |
| `clientId` | setting | The app registration's application (client) id, a GUID. Required. |
| `cloud` | setting | `global` (default, Microsoft 365), `usgov` (GCC High), `usgov-dod` (DoD) or `china` (21Vianet). Picks Microsoft's sign-in and Graph addresses. |
| `clientSecret` | **secret** | Method `secret` (the default): a client secret's *value*. |
| `certificate` | **secret** | Method `certificate`: the RSA private key (PKCS #8, `-----BEGIN PRIVATE KEY-----`, not encrypted) and its certificate (`-----BEGIN CERTIFICATE-----`), as PEM in one text. |

**No setting names a host.** The token is sent only to Microsoft's sign-in and Graph addresses of the chosen cloud, so a
connection can't be pointed at a server that would collect the secret or the token.

`provider.problems(connection, secrets)` checks all of this without contacting Microsoft and never repeats a value: the
drive id's characters, the tenant and client id, and that the certificate text holds an RSA key in PKCS #8 form and the
certificate that belongs to it (a PKCS #1 key, `-----BEGIN RSA PRIVATE KEY-----`, is refused with the `openssl` command
that converts it). An expired certificate is `AccessDenied` on `open`, with the date it expired.

**A certificate is better than a secret**: it can't be read from a request, and Microsoft limits how long a secret may
live. Make one with, for example,

```
openssl req -x509 -newkey rsa:2048 -nodes -days 365 -subj "/CN=helix-vfs" -keyout key.pem -out cert.pem
cat key.pem cert.pem      # the text for the 'certificate' secret
```

and upload `cert.pem` (only the certificate) under the app registration's *Certificates & secrets*. The provider signs a
client assertion (RFC 7523, RS256, the certificate's SHA-1 thumbprint as `x5t`, valid for ten minutes) for each token.

## Permissions (least privilege)

Application permissions of Microsoft Graph, granted by an admin (admin consent). The app sees nothing a permission
doesn't give it.

| Need | Permission | How |
|---|---|---|
| **Read and write one site's libraries (recommended)** | `Sites.Selected` | Consent to `Sites.Selected`, then give the app the role `write` on that one site (below). The app sees no other site. |
| Read only, one site | `Sites.Selected` | The same, with the role `read`. Writes and deletes are then `AccessDenied`. |
| One user's OneDrive, app-only | `Sites.Selected` | A OneDrive for Business is a personal site (`https://contoso-my.sharepoint.com/personal/...`): grant the role on that site. To be checked in the real-tenant run. |
| Avoid | `Files.ReadWrite.All`, `Sites.ReadWrite.All` (application) | Every site and **every user's OneDrive** in the tenant. |

Granting a role on a site with `Sites.Selected` needs a SharePoint or global admin once, for example in Graph Explorer
(signed in as the admin, with `Sites.FullControl.All` consented for Graph Explorer):

```
GET  https://graph.microsoft.com/v1.0/sites/contoso.sharepoint.com:/sites/Finance      -> the site's "id"
POST https://graph.microsoft.com/v1.0/sites/{site-id}/permissions
     {"roles": ["write"], "grantedToIdentities": [{"application": {"id": "<client id>", "displayName": "Helix VFS"}}]}
```

or with PnP PowerShell: `Grant-PnPAzureADAppSitePermission -AppId <client id> -DisplayName "Helix VFS" -Site <site URL> -Permissions Write`.

Microsoft has also added narrower grants on a single list or library (`Lists.SelectedOperations.Selected`). They are
newer and weren't tried here; `Sites.Selected` is the one this provider is documented and tested for.

## Finding the drive id

In Graph Explorer, or with any token that may read the site:

```
GET https://graph.microsoft.com/v1.0/sites/{site-id}/drives            -> each library's "id" and "name"
GET https://graph.microsoft.com/v1.0/users/{user}/drive?$select=id     -> a user's OneDrive (needs a user-read permission)
```

## What it calls

| Operation | Graph calls |
|---|---|
| Sign-in | `POST {login}/{tenant}/oauth2/v2.0/token` (client credentials, scope `https://graph.microsoft.com/.default`). The token is kept with the client until five minutes before it ends; a 401 from Graph renews it once. |
| `open` | the sign-in and `GET /drives/{drive}?$select=id`, so wrong credentials (`AccessDenied`) and a missing drive (`NotFound` of the container) are known at once |
| `stat`, `exists` | `GET /drives/{drive}/root:/{path}:?$select=...` |
| `list` | the folder's `stat`, then `GET /drives/{drive}/items/{id}/children?$select=...&$top=999`, following `@odata.nextLink` |
| `read` | `GET /drives/{drive}/items/{id}/content`, which answers with a redirect to a pre-authenticated download URL; that URL is read **without** the token |
| `write` up to 4 MiB | `PUT /drives/{drive}/root:/{path}:/content?@microsoft.graph.conflictBehavior=fail` (or `replace` when overwriting) |
| `write` over 4 MiB | `POST .../root:/{path}:/createUploadSession` with the same conflict behaviour, then the chunks (multiples of 320 KiB, 10 MiB each) to the session's pre-authenticated upload URL **without** the token; a failed upload deletes its session |
| `mkdir`, and the folders above a written file | `POST .../children` with `"folder": {}` and `conflictBehavior=fail` |
| `delete` | `GET .../children?$top=1` for a folder, then `DELETE /drives/{drive}/items/{id}` (with `If-Match` for a folder) |
| `probe` | `GET /drives/{drive}?$select=id`, and the prefix's `stat` |

## Behaviour

- **Folders** are the drive's own (`NATIVE_FOLDERS`): an empty folder exists.
- **Create without overwrite** sends `@microsoft.graph.conflictBehavior=fail`, on the simple upload and on the upload
  session, so Graph refuses a name that is taken and of two creators exactly one wins (`CONDITIONAL_CREATE`). A replace
  makes a new version of the file (the library's versioning settings apply).
- **Delete is not recursive, though Graph's is.** A folder is deleted only when it is empty: the provider checks its entries,
  then sends the DELETE with `If-Match` on the folder's eTag, so a folder that changed in between is checked again instead
  of deleted with what arrived. A deleted item goes to the site's **recycle bin**.
- **Throttling.** A 429 (or 502, 503, 504) is sent again after the `Retry-After` it gives, else after 1, 2, 4, 8 seconds:
  five sends in all. Then the call is `Unavailable`. A `Retry-After` over 60 seconds is `Unavailable` at once, with the wait.
- **Where the token goes.** Only to Graph's address of the cloud. A next-page link elsewhere is not followed
  (`Unavailable`); upload and download URLs must be https and get no token.
- **Errors** are mapped by status: 401/403 `AccessDenied`, 404 `NotFound` (a missing drive is `NotFound` of the
  *container*), 409/412 on a create `AlreadyExists`, 400 `InvalidPath`, 413 `Unsupported`, 423 (locked, checked out) and
  507 (quota) `Unavailable`. A refused sign-in says which AADSTS code it was and what it means (wrong or expired secret,
  app or tenant not found, certificate not registered), never the rest of Entra's text. Every text from Microsoft goes
  through the connection's `Scrubber`, which also knows the access token, the client assertion and every pre-authenticated
  URL. A read cut short fails; it never looks like a shorter file.
- **Listings** come in name order. Graph lists in its own order, so each page reads the whole folder and sorts it; a page
  token (`gr1:`) holds the last name.

## Limits

- **SharePoint's names.** It refuses `" * : < > ? / \ |`, leading and trailing spaces, and some names (`.lock`, `CON`,
  `desktop.ini`, `_vti_` anywhere, names starting with `~$`). Graph answers 400, which is `InvalidPath`. `VfsPath` already
  keeps most of these out. Names compare **without case**.
- **Path length.** SharePoint takes at most 400 characters for a file's whole path in the site (library and folders
  included). The kit's long-path rule is checked against the stub only.
- **Size.** 250 GB a file. A write of **unknown length over 4 MiB** is copied to a temporary file first (readable by the
  process's user only, deleted right after), because an upload session needs the size up front. A host that knows the
  length avoids it.
- **Large folders.** Every page of a listing reads the whole folder. Thousands of entries are fine; hundreds of thousands
  are slow.
- **Notebooks** (OneNote) and other packages aren't shown, and can't be read as files.
- **No server-side copy** (Graph's copy is asynchronous); `copy` is `Unsupported`.
- **Timeouts**: 20 seconds to connect; 10 minutes for a call or a chunk; 2 minutes for a download to start.

## Tests

- `GraphContractTest` and `GraphViaCommonsContractTest` run the contract kit, directly and through `vfs-commons`, against
  `GraphStub`: a scripted Graph and token endpoint in the test's JVM (no network, no Microsoft account). It keeps drives in
  memory and answers as Graph documents it, and is stricter where that shows a fault: a simple upload over 4 MiB, a missing
  parent, an `Authorization` header on an upload or download URL are refused, and its DELETE of a folder is recursive, as
  Graph's is. `GraphCertificateContractTest` runs the kit signing in with a certificate (made by `keytool` for the run);
  the stub checks the assertion's signature, thumbprint, audience and times.
- `GraphScriptedStoreTest`: throttling and `Retry-After`, upload sessions and their chunks, the conflict behaviour on the
  wire, the token's cache and renewal, where the token is never sent, a folder that changes before its delete, error bodies
  that repeat secrets, a missing drive or prefix.
- `GraphProviderTest`: fields, checks, clouds, the client assertion, path encoding, JSON.
- `GraphTenantContractTest` runs the kit against a real tenant, and is skipped unless it is configured (below).

### Checking against a real tenant

Optional; nothing in the build needs it. You need a Microsoft 365 tenant where you may register apps and consent.

1. In the Entra admin center, *App registrations* > *New registration*, single tenant. Note the *Application (client) id*
   and the *Directory (tenant) id*.
2. *API permissions* > *Add* > *Microsoft Graph* > *Application permissions* > `Sites.Selected`; *Grant admin consent*.
3. Make a test site (or use one that holds nothing important), and grant the app `write` on it (see "Permissions").
4. Add a client secret (*Certificates & secrets*), or upload a certificate as shown above.
5. Find the drive id of the site's *Documents* library (see "Finding the drive id").
6. Run, with your values:

   ```
   export VFS_GRAPH_TENANT=<tenant id> VFS_GRAPH_CLIENT_ID=<client id> VFS_GRAPH_DRIVE=<drive id>
   export VFS_GRAPH_CLIENT_SECRET=<secret value>            # or: export VFS_GRAPH_CERTIFICATE_FILE=/path/to/key-and-cert.pem
   mvn -pl vfs-graph -am test -Dsurefire.failIfNoSpecifiedTests=false -Dtest=GraphTenantContractTest
   ```

   Each test works in a new folder `vfs-kit/<uuid>` of the library and deletes it (into the recycle bin; empty it after).
   The paging test uploads 1,001 small files, so the run takes a while and may be throttled (which the provider waits out).
   Expected: everything passes except the long-path rule (SharePoint's 400-character limit) and, possibly, names in the
   kit's corpus that SharePoint refuses (`InvalidPath`). Note which.
7. Check also: with the role `read` instead of `write`, a write is `AccessDenied`; a drive of another site is
   `AccessDenied` or `NotFound`; an expired or deleted secret names AADSTS7000222 or AADSTS7000215.
8. Remove the secret, the app's site permission and the test site when you are done.
