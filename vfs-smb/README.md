# vfs-smb: SMB 2 and 3 (Windows and Samba shares)

A VFS provider of type `smb`, on [smbj](https://github.com/hierynomus/smbj) 0.14.0 (Apache License 2.0). It reads and
writes files in one folder of a share on a Windows or Samba server (the connection's *container* is the share, its *prefix*
a folder in it). Read [`docs/DESIGN.md`](../docs/DESIGN.md) for the API and [`docs/HOSTING.md`](../docs/HOSTING.md) for what
a host does.

```xml
<dependency>
  <groupId>io.github.rmansoor.vfs</groupId><artifactId>vfs-smb</artifactId><version>0.2.0-SNAPSHOT</version>
</dependency>
```

The provider is found by `ServiceLoader` (`VfsProviders.of("smb")`).

## What the host provides

`slf4j-api` and **Bouncy Castle** are `provided`, so the host's own copies are used and the same classes are never on the
class path twice. smbj needs Bouncy Castle for NTLM (the JDK has no MD4): **1.79 or later**, either `bcprov-jdk18on` or
`bcprov-jdk15to18`. The Helix server has `bcprov-jdk15to18` 1.85 in `WEB-INF/lib`. A host without one adds it. Only smbj,
its `asn-one` and `mbassador` come with this module (the build fails otherwise).

## Connection

| Field | Kind | Meaning |
|---|---|---|
| container | connection | The share: `\\server\share` or `//server/share`. Not a folder in it (use the prefix). |
| prefix | connection | A folder in the share. Its folders are made when something is written into them. |
| `port` | setting | `445` when empty. |
| `username` | setting | The account name alone (no `DOMAIN\` and no `@domain`). Required. |
| `domain` | setting | The Windows domain; empty for an account of the server itself. |
| `encryption` | setting | `when available` (default): SMB 3 encryption whenever the server offers it. `required`: a session the server doesn't encrypt is refused as `Unsupported`. |
| `password` | **secret** | The account's password. Sign-in is NTLM. |

`provider.problems(connection, secrets)` checks all of this without contacting the server and never repeats a value in a
message. The share's name may not hold `\ / : * ? " < > |` and is at most 80 characters.

## What it does and doesn't speak

- **SMB 2.0.2 to 3.1.1 only.** SMB 1 is never offered (no SMB 1 negotiate packet), so a server that speaks only SMB 1 is
  `Unsupported`, with a message that says so. SMB 1 is insecure and switched off on current Windows and Samba.
- **Messages are always signed.** A server that signs the account in as a *guest* (a wrong user name on some Samba
  settings) is refused as `AccessDenied`, because a guest session can't be signed.
- **No DFS.** A DFS referral would send the sign-in to a server the connection doesn't name, so referrals aren't followed.
- **NTLM only.** Kerberos is a later story.

## Permissions (least privilege)

Give the account access to the share and the folder it needs: read for reading, change for writing. The provider runs no
command on the server and uses no administrative share it isn't told about.

## Behaviour

- **Folders** are the share's own (`NATIVE_FOLDERS`): an empty folder exists, and deleting one that isn't empty is `NotEmpty`.
- **Links: Windows.** A Windows symbolic link is a reparse point: the server stops at it and smbj follows it on the
  client, within the share. After every open the provider asks the server for the name of what was opened, and refuses
  it (`AccessDenied`) unless it lies inside the connection's folder. Names are compared without case, on whole names
  (`Area 510` is not inside `Area 51`). A listing leaves out a link that leads out. Deleting a link deletes the link (the
  delete opens it as a reparse point), never what it leads to.
- **Links: Samba follows them itself, and no client can see them.** Without the SMB POSIX extensions, Samba resolves a
  Unix symbolic link on the server and reports it as the plain file or folder it leads to, under the link's own name, even
  to a client that asks for the reparse point. The provider can't tell such a link from a file, so on Samba keeping a
  connection inside its folder is the **share's** job. Set, on every share a connection uses:

  ```
  follow symlinks = no
  wide links = no
  ```

  `wide links = no` is Samba's default; some images (such as `ghcr.io/servercontainers/samba`) turn it on, and then a link
  may lead anywhere on the server's disk. With both set, Samba refuses every link that leads out, and the provider reports
  that as `NotFound` or `AccessDenied` (`SmbSambaBehaviourTest`). A link that stays inside the folder (`sub/back -> ..`)
  still works.
- **Writes** go to a hidden temporary file (`.vfs-upload-<uuid>.tmp`, opened with FILE_CREATE, never listed), then are
  renamed onto the name in **one step on the server**: replacing when overwriting, refusing a taken name otherwise, so of
  two creators exactly one wins (`CONDITIONAL_CREATE`) and a reader sees the old content or the new. A failed write deletes
  its temporary file.
- **Listings** come in name order; a page token (`sm1:`) holds the last name.
- **Errors** are mapped from NT status codes. The server's own text isn't repeated, and anything else goes through the
  connection's `Scrubber`. A read cut short fails; it never looks like a shorter file.

## Limits

- **A share's own rules.** Windows and Samba compare names without case and refuse some names (`CON`, `NUL`, names ending
  in a dot or a space). The provider reports what the server answers, and `VfsPath` already keeps `\`, `:` and control
  characters out.
- **Links on Samba** depend on the share's settings (above).
- **A race.** A user who can change the folder on the server can still swap a folder for a link between the check and the
  use. The share belongs where only trusted accounts can write.
- **One session per client**, not shared between threads beyond what smbj allows.
- **Timeouts**: connecting, signing in and each request may take 20 seconds.

## Tests

`SmbProviderTest` (9) needs no server: the share's address, the connection's checks, the configuration (no SMB 1 packet,
signing on, DFS off), a server that answers like an SMB 1-only one, an unreachable one, scrubbing, and the prefix check.
`SmbContractTest` and `SmbViaCommonsContractTest` run the contract kit, directly and through `vfs-commons`, against Samba
(`ghcr.io/servercontainers/samba`, pinned by digest, started by Testcontainers, a password made for the run, the share set
up as above). `SmbSambaBehaviourTest` shows that the hardened share refuses links that lead out. Without Docker the
Samba tests are skipped, unless `-Dvfs.emulators.required=true` is given (CI does).
