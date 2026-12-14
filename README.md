# vfs

VFS connections: one storage library for Helix and PDI. Amazon S3 (and S3-compatible stores), Azure Blob Storage and
Google Cloud Storage come first, and more providers can be added as modules without changing the clients.

The library depends on neither the Pentaho platform nor Kettle, compiles to Java 17 bytecode, and never stores secrets.

| Module | State |
|---|---|
| `vfs-core`: the API, `VfsPath`, errors, secret scrubbing, discovery | here (CWBA-389) |
| `vfs-testkit`, `vfs-commons`, `vfs-local` | planned (CWBA-390) |
| `vfs-s3`, `vfs-azure`, `vfs-gcs` | planned (CWBA-391) |

```java
// A host finds the provider, opens a connection and uses the client. (The S3 module itself arrives with CWBA-391;
// the field names here are only an example.)
VfsProvider s3 = VfsProviders.require("s3");
VfsConnection connection = VfsConnection.of("s3", "sales", "my-bucket", Map.of("region", "eu-west-1"));
Map<String, String> secrets = Map.of("secretKey", "...");          // the host unseals these for the call
try (VfsClient client = s3.open(connection, secrets)) {
  Page page = client.list(VfsPath.of("exports/2026"), "*.csv", 100, null);
}
```

- Design, API and rules for hosts: [docs/DESIGN.md](docs/DESIGN.md)
- Releasing: [RELEASING.md](RELEASING.md)

## Build

Needs JDK 17 or later and Maven 3.9.

```
mvn verify                      # compile for release 17, tests, Javadoc, no-Pentaho and bytecode checks
bash scripts/selftest-checks.sh # shows that those checks fail when they should
python3 scripts/mutation.py     # removes each protection in turn; the tests must fail (a few minutes)
```

## Licence

Apache License 2.0. See [LICENSE](LICENSE).
