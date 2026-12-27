# vfs-sftp: SFTP (SSH File Transfer Protocol)

A VFS provider of type `sftp`, on Apache MINA SSHD's client (2.18.0; `sshd-core` and `sshd-sftp`, nothing else). It
reads and writes files in one folder on an SSH server (the connection's *container*), below a prefix (the connection's
*prefix*). Read [`docs/DESIGN.md`](../docs/DESIGN.md) for the API and [`docs/HOSTING.md`](../docs/HOSTING.md) for what a
host does.

```xml
<dependency>
  <groupId>io.github.rmansoor.vfs</groupId><artifactId>vfs-sftp</artifactId><version>0.2.0-SNAPSHOT</version>
</dependency>
```

The provider is found by `ServiceLoader` (`VfsProviders.of("sftp")`). `slf4j-api` is `provided`: the host has it.

## Connection

| Field | Kind | Used with | Meaning |
|---|---|---|---|
| container | connection | all | The absolute path of a folder on the server, such as `/home/sales/exports`. It must exist. No `.` or `..` folders. |
| prefix | connection | all | A folder inside it. Its folders are made when something is written into them. |
| `host` | setting | all | The server's name or address. Required. |
| `port` | setting | all | `22` when empty. |
| `username` | setting | all | The account to sign in as. Required. |
| `hostKey` | setting | all | The server's key, pinned. Required: see below. |
| `password` | **secret** | `password` | The account's password. |
| `privateKey` | **secret** | `key` | The content of a private key file: OpenSSH or PEM, RSA or ECDSA. |
| `passphrase` | **secret** | `key` | The private key's passphrase, when it has one. |

`provider.problems(connection, secrets)` checks all of this without contacting the server (a private key is read, to
tell a wrong passphrase early) and never repeats a value in a message.

### The host key

There is no "trust any host". A connection names the server's key in `hostKey`, as either of:

- its fingerprint, as `ssh-keygen -lf` prints it: `SHA256:` and 43 characters (a trailing `=` is accepted);
- the key itself, as a line of `ssh-keyscan` or `known_hosts` (`[host] <type> <base64> [comment]`).

Several values, separated by commas, for a server with more than one key, or one that is about to change its key. To get
them from a machine that already trusts the server: `ssh-keyscan -t rsa,ecdsa <host>`, or `ssh-keygen -lf` on the
server's `/etc/ssh/ssh_host_*_key.pub`. A server whose key matches none is refused as `AccessDenied` ("it may not be the
server you meant") **before** the password or the key is sent.

### Authentication methods

`password` (the default) and `key`. The client offers **only** the connection's own credentials. It never reads the
`~/.ssh/config`, the keys in `~/.ssh` or the SSH agent of the process it runs in (a Helix server, a PDI worker), so a
connection can't borrow the host's own access to a server (`SftpIsolationTest`).

## Permissions (least privilege)

Give the account access to the container's folder only: read for reading, write for writing. A `chroot` (OpenSSH's
`ChrootDirectory` with `ForceCommand internal-sftp`) keeps the account out of the rest of the server whatever the
folder's links do. The provider runs no command on the server: SFTP only, no shell.

## Behaviour

- **Folders** are the server's own (`NATIVE_FOLDERS`): `mkdir` makes one, an empty folder exists, and deleting a folder
  that isn't empty is `NotEmpty`.
- **Links.** Every path is resolved one name at a time on the client, with `lstat` and `readlink`, and must stay inside
  the connection's folder (the container and the prefix); the calls then use the resolved path. A link that points
  inside works; one that leads out is `AccessDenied` for reading, writing, listing and deleting, and a listing leaves it
  out. Deleting a link deletes the link itself. The server's own `realpath` isn't trusted for this: Apache MINA's server
  doesn't apply it to links. A user who can change the folder's content on the server can still swap a folder for a link
  between the check and the use: the folder belongs where only trusted accounts can write (or in a chroot).
- **Writes** go to a hidden temporary file in the same folder (`.vfs-upload-<uuid>.tmp`, opened with create-exclusive,
  never listed), then are published in one step, so a reader sees the old content or the new, and a failed write leaves
  nothing behind:
  - **replace**: OpenSSH's `posix-rename@openssh.com` (atomic). A server without that extension can't replace
    atomically: the old file is removed first, then the new one renamed.
  - **create only** (`overwrite = false`, `CONDITIONAL_CREATE`): the protocol's plain rename, which refuses a name that
    exists. OpenSSH's `sftp-server` does it with a hard link, so of two creators exactly one wins. On a file system
    without hard links OpenSSH falls back to check-then-rename, which isn't atomic; other servers do what their own
    rename does.
- **Listings** come in name order, from one directory read; a page token (`sf1:`) holds the last name.
- **Errors** are mapped from the SFTP status codes; the server's message (which may name its paths) is never repeated,
  and every other text goes through the connection's `Scrubber`. A dropped session during a read fails the read: it
  never looks like a shorter file.

## Limits

- **Ed25519 keys** (`ssh-ed25519`) aren't supported, neither as the client's key nor as the only host key: MINA SSHD
  needs an extra library for them (net.i2p EdDSA or Bouncy Castle), which this module doesn't bring. Use RSA or ECDSA;
  most servers offer an RSA or ECDSA host key as well.
- **One session per client**, not shared between threads beyond what the SFTP channel allows.
- **Timeouts.** Connecting may take 20 seconds, and signing in (with the key exchange) another 20.

## Tests

`SftpContractTest` and `SftpViaCommonsContractTest` run the contract kit, directly and through `vfs-commons`, against
Apache MINA SSHD's server in the test's JVM (no Docker). `SftpProviderTest` covers the host-key pin, key sign-in, the
checks, links and temporary files; `SftpIsolationTest` the host's `~/.ssh`.

`SftpOpenSshContractTest` and `SftpOpenSshViaCommonsContractTest` run the kit against OpenSSH: `atmoz/sftp:alpine`,
pinned by the digest of its amd64 image and started by Testcontainers, with an RSA host key and a password made for the
run. The image is amd64 only and OpenSSH's sandbox can't start under emulation, so on another Docker (Apple silicon) they
are skipped and say why; CI runs them on amd64 with `-Dvfs.emulators.required=true`.

The kit also runs against any outside server:

```sh
VFS_SFTP_IT_PASSWORD=... mvn -pl vfs-sftp test -Dtest='Sftp*ContractTest' -Dvfs.sftp.it.host=127.0.0.1 \
  -Dvfs.sftp.it.port=2222 -Dvfs.sftp.it.user=kit -Dvfs.sftp.it.hostKey="$(ssh-keyscan -p 2222 -t ecdsa 127.0.0.1 | cut -d' ' -f2-)" \
  -Dvfs.sftp.it.base=/upload
```

`vfs.sftp.it.base` is a writable folder on the server; each test makes its own folder inside it and removes it after.
