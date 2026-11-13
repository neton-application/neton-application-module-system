#!/usr/bin/env bash
set -euo pipefail

# Starts a fresh loopback-only PostgreSQL instance; never connects to an existing database.
cd "$(dirname "$0")/.."
pgbin="${PG_BIN:-$(pg_config --bindir)}"
pgport="${NETON_AUDIT_TEST_PG_PORT:-55489}"
httpport="${NETON_AUDIT_TEST_HTTP_PORT:-58149}"
temp="$(mktemp -d -t neton-operation-audit.XXXXXX)"
cleanup() {
  "$pgbin/pg_ctl" -D "$temp/data" -m immediate stop >/dev/null 2>&1 || true
  find "$temp" -depth -delete
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

"$pgbin/initdb" -D "$temp/data" -A trust -U audit_runner >/dev/null
"$pgbin/pg_ctl" -D "$temp/data" -l "$temp/postgres.log" -o "-h 127.0.0.1 -p $pgport -k $temp" -w start
"$pgbin/createdb" -h 127.0.0.1 -p "$pgport" -U audit_runner audit_integration
export NETON_AUDIT_TEST_DATABASE_URI="postgresql://audit_runner:fixture@127.0.0.1:$pgport/audit_integration"
export NETON_AUDIT_TEST_HTTP_PORT="$httpport"
./gradlew macosArm64Test --tests 'logic.OperationAuditHttpPostgresTest' --console=plain
grep -F AUDIT_HTTP_POSTGRES_PASS build/test-results/macosArm64Test/TEST-logic.OperationAuditHttpPostgresTest.xml
