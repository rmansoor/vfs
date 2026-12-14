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
- Writing a provider and passing the contract kit: [docs/WRITING-A-PROVIDER.md](docs/WRITING-A-PROVIDER.md)
- Supplying connections and secrets, and using the library from Helix, PDI or commons-vfs2 code: [docs/HOSTING.md](docs/HOSTING.md)
- Releasing: [RELEASING.md](RELEASING.md)

## Build

Needs JDK 17 or later and Maven 3.9.

```
mvn verify                      # every module: compile for release 17, tests, Javadoc, dependency, no-Pentaho and bytecode checks
mvn verify -Dvfs.excluded.groups=none   # the same, with the slow tests (100 MB files) of the contract kit
bash scripts/selftest-checks.sh         # shows that the source and bytecode checks fail when they should
bash scripts/selftest-dependencies.sh   # shows that each module's dependency rule fails when it should
python3 scripts/mutation.py             # removes each protection in turn; the tests must fail (about an hour)
python3 scripts/mutation.py --check     # checks that every mutant still applies (seconds)
```

## Licence

Apache License 2.0. See [LICENSE](LICENSE).
