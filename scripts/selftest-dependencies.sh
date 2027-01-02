#!/usr/bin/env bash
# Shows that the dependency rules of the modules fail when they should (run by CI): vfs-testkit may bring JUnit's API
# only, vfs-local nothing at all, vfs-commons only commons-vfs2 and its own three libraries, and no module may depend on
# Pentaho or Kettle is covered by scripts/selftest-checks.sh. The cloud providers: vfs-s3 may bring the AWS SDK for Java 2.x
# over the JDK's HTTP client (no Netty, no Apache client), vfs-azure the Azure SDKs over OkHttp, vfs-gcs Google's storage
# SDK over its HTTP transport (no gRPC), vfs-sftp Apache MINA SSHD only, vfs-smb smbj only, vfs-graph
# nothing at all. A rule that never fails proves nothing.
#
# Each case copies the project, adds one dependency to one module's pom, and runs Maven on that module and what it needs:
# the build must fail, with the message of the rule (a build that fails for another reason does not count).
# A control run with no change must pass first.
#
#   scripts/selftest-dependencies.sh            (MVN_ARGS="-o" runs Maven offline)
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
MVN_ARGS="${MVN_ARGS:-}"
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT

copy_project() {
  rsync -a --exclude target --exclude .git "$ROOT/" "$1/"
}

# run_maven DIR MODULE: prints Maven's output; the exit status is Maven's
run_maven() {
  (cd "$1" && mvn -B -ntp $MVN_ARGS -pl "$2" -am test-compile 2>&1)
}

add_dependency() { # dir module group artifact version
  python3 - "$1/$2/pom.xml" "$3" "$4" "$5" <<'PY'
import sys
path, group, artifact, version = sys.argv[1:]
s = open(path).read()
dep = f"<dependency><groupId>{group}</groupId><artifactId>{artifact}</artifactId><version>{version}</version></dependency>"
s = s.replace("<dependencies>", "<dependencies>" + dep, 1)
open(path, "w").write(s)
PY
}

expect_fail() { # name, module, group, artifact, version, message fragment
  local d="$tmp/$1"; mkdir -p "$d"; copy_project "$d"
  add_dependency "$d" "$2" "$3" "$4" "$5"
  if out="$(run_maven "$d" "$2")"; then echo "FAIL: '$1' was not caught"; exit 1; fi
  grep -q "$6" <<<"$out" || { echo "FAIL: '$1' failed for another reason:"; grep -n "ERROR" <<<"$out" | head -10; exit 1; }
  echo "ok: $1 is caught"
}

# Control: the project as it is builds.
d="$tmp/control"; mkdir -p "$d"; copy_project "$d"
run_maven "$d" vfs-local >/dev/null || { echo "FAIL: the control build must pass"; run_maven "$d" vfs-local | grep ERROR | head; exit 1; }
echo "ok: the unchanged project passes"

expect_fail "a third-party library in vfs-local"    vfs-local   commons-io commons-io 2.18.0 "vfs-local brings no third-party"
expect_fail "a third-party library in vfs-testkit"  vfs-testkit commons-io commons-io 2.18.0 "vfs-testkit may depend on vfs-core and the JUnit API only"
expect_fail "a second library in vfs-commons"       vfs-commons commons-codec commons-codec 1.17.1 "vfs-commons may depend on vfs-core and commons-vfs2"
expect_fail "commons-vfs2 in vfs-core"              vfs-core    org.apache.commons commons-vfs2 2.10.0 "vfs-core has no dependencies outside the test scope"
expect_fail "commons-vfs2 in vfs-testkit"           vfs-testkit org.apache.commons commons-vfs2 2.10.0 "vfs-testkit may depend on vfs-core and the JUnit API only"
expect_fail "commons-vfs2 in vfs-local"             vfs-local   org.apache.commons commons-vfs2 2.10.0 "vfs-local brings no third-party"
run_maven "$d" vfs-s3 >/dev/null || { echo "FAIL: the control build of vfs-s3 must pass"; run_maven "$d" vfs-s3 | grep ERROR | head; exit 1; }
echo "ok: vfs-s3 passes unchanged"
expect_fail "a third-party library in vfs-s3"       vfs-s3 commons-io commons-io 2.18.0 "vfs-s3 brings the AWS SDK"
expect_fail "the Azure SDK in vfs-s3"               vfs-s3 com.azure azure-storage-blob 12.33.0 "vfs-s3 brings the AWS SDK"
expect_fail "the Netty HTTP client in vfs-s3"       vfs-s3 software.amazon.awssdk netty-nio-client 2.42.13 "no Netty and no Apache client"
expect_fail "the Apache HTTP client in vfs-s3"      vfs-s3 software.amazon.awssdk apache-client 2.42.13 "no Netty and no Apache client"
expect_fail "the S3 SDK in vfs-local"               vfs-local software.amazon.awssdk s3 2.42.13 "vfs-local brings no third-party"
run_maven "$d" vfs-azure >/dev/null || { echo "FAIL: the control build of vfs-azure must pass"; run_maven "$d" vfs-azure | grep ERROR | head; exit 1; }
echo "ok: vfs-azure passes unchanged"
expect_fail "a third-party library in vfs-azure"    vfs-azure commons-io commons-io 2.18.0 "vfs-azure brings the Azure SDKs"
expect_fail "the AWS SDK in vfs-azure"              vfs-azure software.amazon.awssdk s3 2.42.13 "vfs-azure brings the Azure SDKs"
expect_fail "the Netty HTTP client in vfs-azure"    vfs-azure com.azure azure-core-http-netty 1.16.2 "over OkHttp (no Netty)"
run_maven "$d" vfs-gcs >/dev/null || { echo "FAIL: the control build of vfs-gcs must pass"; run_maven "$d" vfs-gcs | grep ERROR | head; exit 1; }
echo "ok: vfs-gcs passes unchanged"
expect_fail "a third-party library in vfs-gcs"      vfs-gcs commons-io commons-io 2.18.0 "vfs-gcs brings Google's storage SDK"
expect_fail "the AWS SDK in vfs-gcs"                vfs-gcs software.amazon.awssdk s3 2.42.13 "vfs-gcs brings Google's storage SDK"
expect_fail "the gRPC transport in vfs-gcs"         vfs-gcs io.grpc grpc-netty-shaded 1.76.2 "vfs-gcs brings Google's storage SDK"
expect_fail "the OpenTelemetry SDK in vfs-gcs"      vfs-gcs io.opentelemetry opentelemetry-sdk 1.52.0 "vfs-gcs brings Google's storage SDK"
expect_fail "the Google SDK in vfs-azure"           vfs-azure com.google.cloud google-cloud-storage 2.62.0 "vfs-azure brings the Azure SDKs"
run_maven "$d" vfs-sftp >/dev/null || { echo "FAIL: the control build of vfs-sftp must pass"; run_maven "$d" vfs-sftp | grep ERROR | head; exit 1; }
echo "ok: vfs-sftp passes unchanged"
expect_fail "a third-party library in vfs-sftp"     vfs-sftp commons-io commons-io 2.18.0 "vfs-sftp brings only Apache MINA SSHD"
expect_fail "JSch in vfs-sftp"                      vfs-sftp com.jcraft jsch 0.1.55 "vfs-sftp brings only Apache MINA SSHD"
expect_fail "the AWS SDK in vfs-sftp"               vfs-sftp software.amazon.awssdk s3 2.42.13 "vfs-sftp brings only Apache MINA SSHD"
run_maven "$d" vfs-smb >/dev/null || { echo "FAIL: the control build of vfs-smb must pass"; run_maven "$d" vfs-smb | grep ERROR | head; exit 1; }
echo "ok: vfs-smb passes unchanged"
expect_fail "a third-party library in vfs-smb"      vfs-smb commons-io commons-io 2.18.0 "vfs-smb brings only smbj"
expect_fail "jcifs-ng in vfs-smb"                   vfs-smb eu.agno3.jcifs jcifs-ng 2.1.10 "vfs-smb brings only smbj"
expect_fail "the AWS SDK in vfs-smb"                vfs-smb software.amazon.awssdk s3 2.42.13 "vfs-smb brings only smbj"
run_maven "$d" vfs-graph >/dev/null || { echo "FAIL: the control build of vfs-graph must pass"; run_maven "$d" vfs-graph | grep ERROR | head; exit 1; }
echo "ok: vfs-graph passes unchanged"
expect_fail "a third-party library in vfs-graph"    vfs-graph commons-io commons-io 2.18.0 "vfs-graph brings no third-party"
expect_fail "Jackson in vfs-graph"                  vfs-graph com.fasterxml.jackson.core jackson-databind 2.18.10 "vfs-graph brings no third-party"
expect_fail "the Azure SDK in vfs-graph"            vfs-graph com.azure azure-identity 1.18.2 "vfs-graph brings no third-party"
echo "All dependency self-tests passed."
