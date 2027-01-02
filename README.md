# vfs

VFS connections: one storage library for Helix and PDI. Amazon S3 (and S3-compatible stores), Azure Blob Storage and
Google Cloud Storage come first, and more providers can be added as modules without changing the clients.

The library depends on neither the Pentaho platform nor Kettle, compiles to Java 17 bytecode, and never stores secrets.

| Module | State |
|---|---|
| `vfs-core`: the API, `VfsPath`, errors, secret scrubbing, discovery | here (CWBA-389) |
| `vfs-testkit`: the JUnit 5 contract suite every provider passes, and an in-memory provider for tests | here (CWBA-390) |
| `vfs-commons`: a commons-vfs2 2.10.0 file provider, `vfsc://<connection>/<path>`, over any provider | here (CWBA-390) |
| `vfs-local`: a provider over a local folder; the sample that proves the kit and the adapter | here (CWBA-390) |
| [`vfs-s3`](vfs-s3/README.md): Amazon S3 and S3-compatible stores (AWS SDK 2.x over the JDK's HTTP client) | here (CWBA-391) |
| [`vfs-azure`](vfs-azure/README.md): Azure Blob Storage (Azure Storage Blob SDK over OkHttp) | here (CWBA-391) |
| [`vfs-gcs`](vfs-gcs/README.md): Google Cloud Storage (Google's storage SDK over HTTP) | here (CWBA-391) |
| [`vfs-sftp`](vfs-sftp/README.md): a folder on an SSH server over SFTP (Apache MINA SSHD), host key pinned | here (CWBA-1081) |
| [`vfs-smb`](vfs-smb/README.md): a Windows or Samba share over SMB 2 and 3 (smbj), no SMB 1 | here (CWBA-1082) |
| [`vfs-graph`](vfs-graph/README.md): SharePoint document libraries and OneDrive through Microsoft Graph (JDK HTTP client, no SDK) | here (CWBA-1085) |

```java
// A host finds the provider, opens a connection and uses the client.
VfsProvider s3 = VfsProviders.require("s3");
VfsConnection connection = new VfsConnection("s3", "sales", "my-bucket", VfsPath.of("reports"), "keys",
    Map.of("accessKey", "AKIA...", "region", "eu-west-1"));
Map<String, String> secrets = Map.of("secretKey", "...");          // the host unseals these for the call
try (VfsClient client = s3.open(connection, secrets)) {
  Page page = client.list(VfsPath.of("exports/2026"), "*.csv", 100, null);
}
```

- Design, API and rules for hosts: [docs/DESIGN.md](docs/DESIGN.md)
- Writing a provider and passing the contract kit: [docs/WRITING-A-PROVIDER.md](docs/WRITING-A-PROVIDER.md)
- Supplying connections and secrets, and using the library from Helix, PDI or commons-vfs2 code: [docs/HOSTING.md](docs/HOSTING.md)
- Releasing: [RELEASING.md](RELEASING.md)

## Build

Needs JDK 17 or later and Maven 3.9.

```
mvn verify                      # every module; the cloud providers' tests need Docker (skipped without it)
mvn verify -Dvfs.emulators.required=true   # as CI: without Docker the emulator tests fail instead of skipping
mvn verify                      # every module: compile for release 17, tests, Javadoc, dependency, no-Pentaho and bytecode checks
mvn verify -Dvfs.excluded.groups=none   # the same, with the slow tests (100 MB files) of the contract kit
bash scripts/selftest-checks.sh         # shows that the source and bytecode checks fail when they should
bash scripts/selftest-dependencies.sh   # shows that each module's dependency rule fails when it should
scripts/footprint.sh vfs-s3 vfs-azure vfs-gcs   # what each provider adds to a host: its jar and its runtime jars
python3 scripts/mutation.py             # removes each protection in turn; the tests must fail (about an hour)
python3 scripts/mutation.py --check     # checks that every mutant still applies (seconds)
```

## Licence

Apache License 2.0. See [LICENSE](LICENSE).
