#!/usr/bin/env bash
# P1-01 可执行回滚兼容测试（r8/r9/r10）：使用 r4（8b4e6c4）真实 ClaimJournal 源码编译的旧版解析器，
# 验证回滚门禁对 REFUNDING/REFUND_RETRYING/REFUND_RETRY_FAILED/REFUND_RETRY_UNKNOWN/REFUNDED
# 及 9 列 r10 记录默认 fail-closed；未决新状态不可迁移且原 WAL 不变；显式迁移后旧版 pendingClaims=0、
# 不自动 deposit、旧版 compact 不把 PAID 写回、原退款审计仍在新版本 sidecar 中可追溯。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

if [ -z "${JAVA_HOME:-}" ] && [ -d /home/user/tools/jdk17 ]; then
  export JAVA_HOME=/home/user/tools/jdk17
fi
if [ -n "${JAVA_HOME:-}" ]; then
  export PATH="$JAVA_HOME/bin:$PATH"
fi
MVN_BIN="${MVN_BIN:-mvn}"
if ! command -v "$MVN_BIN" >/dev/null 2>&1 && [ -x /home/user/tools/apache-maven-3.9.16/bin/mvn ]; then
  MVN_BIN=/home/user/tools/apache-maven-3.9.16/bin/mvn
fi
JAVAC_BIN="${JAVAC_BIN:-javac}"
JAVA_BIN="${JAVA_BIN:-java}"

if [ ! -f target/classes/com/xrsearch/storage/ClaimJournal.class ]; then
  "$MVN_BIN" -B -q -DskipTests compile
fi
if [ ! -f target/classes/com/xrsearch/compat/ServerThreads.class ]; then
  echo "[FAIL] 缺少 target/classes/com/xrsearch/compat/ServerThreads.class，请先执行 mvn -B -DskipTests compile"
  exit 1
fi

WORK="$(mktemp -d "${TMPDIR:-/tmp}/xrs-rollback-compat.XXXXXX")"
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$WORK/legacy-classes" "$WORK/probe-classes"

"$JAVAC_BIN" -encoding UTF-8 -cp "$ROOT/target/classes" -d "$WORK/legacy-classes" \
  "$ROOT/verification/legacy-r4/ClaimJournal.java"
"$JAVAC_BIN" -encoding UTF-8 -cp "$WORK/legacy-classes:$ROOT/target/classes" -d "$WORK/probe-classes" \
  "$ROOT/verification/legacy-r4/RollbackLegacyProbe.java"
SPIGOT_API_JAR="$(ls "$ROOT"/lib/spigot-api-*.jar 2>/dev/null | head -1 || true)"
LEGACY_CP="$WORK/probe-classes:$WORK/legacy-classes:$ROOT/target/classes${SPIGOT_API_JAR:+:$SPIGOT_API_JAR}"

PASS=0
FAIL=0
pass() { PASS=$((PASS+1)); echo "  [PASS] $1"; }
fail() { FAIL=$((FAIL+1)); echo "  [FAIL] $1"; }

OP="rollback-compat-op-0001"
OWNER="00000000-0000-0000-0000-000000000123"
POINT="world%3A20%3A64%3A20"
make_refunded_wal() {
  local target="$1"
  {
    printf '%s\t%s\t%s\t%s\t%s\t%s\n' "$OP" "$OWNER" "$POINT" 1700000000000 12.5 BEGIN
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$OP" "$OWNER" "$POINT" 1700000000000 12.5 WITHDRAWING 100.0
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$OP" "$OWNER" "$POINT" 1700000000000 12.5 PAID 100.0
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$OP" "$OWNER" "$POINT" 1700000000000 12.5 REFUNDING 100.0 87.5
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$OP" "$OWNER" "$POINT" 1700000000000 12.5 REFUNDED 100.0 87.5
  } > "$target"
}
make_refunding_wal() {
  local target="$1"
  {
    printf '%s\t%s\t%s\t%s\t%s\t%s\n' "$OP" "$OWNER" "$POINT" 1700000000000 12.5 BEGIN
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$OP" "$OWNER" "$POINT" 1700000000000 12.5 WITHDRAWING 100.0
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$OP" "$OWNER" "$POINT" 1700000000000 12.5 PAID 100.0
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$OP" "$OWNER" "$POINT" 1700000000000 12.5 REFUNDING 100.0 87.5
  } > "$target"
}
make_retrying_wal() {
  local target="$1"
  {
    printf '%s\t%s\t%s\t%s\t%s\t%s\n' "$OP" "$OWNER" "$POINT" 1700000000000 12.5 BEGIN
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$OP" "$OWNER" "$POINT" 1700000000000 12.5 WITHDRAWING 100.0
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$OP" "$OWNER" "$POINT" 1700000000000 12.5 PAID 100.0
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$OP" "$OWNER" "$POINT" 1700000000000 12.5 REFUNDING 100.0 87.5
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$OP" "$OWNER" "$POINT" 1700000000000 12.5 REFUND_RETRYING 100.0 87.5
  } > "$target"
}

make_failed_wal() {
  local target="$1"
  {
    printf '%s\t%s\t%s\t%s\t%s\t%s\n' "$OP" "$OWNER" "$POINT" 1700000000000 12.5 BEGIN
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$OP" "$OWNER" "$POINT" 1700000000000 12.5 WITHDRAWING 100.0
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$OP" "$OWNER" "$POINT" 1700000000000 12.5 PAID 100.0
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$OP" "$OWNER" "$POINT" 1700000000000 12.5 REFUNDING 100.0 87.5 1
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$OP" "$OWNER" "$POINT" 1700000000000 12.5 REFUND_RETRYING 100.0 87.5 2
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$OP" "$OWNER" "$POINT" 1700000000000 12.5 REFUND_RETRY_FAILED 100.0 87.5 2
  } > "$target"
}
make_unknown_wal() {
  local target="$1"
  {
    printf '%s\t%s\t%s\t%s\t%s\t%s\n' "$OP" "$OWNER" "$POINT" 1700000000000 12.5 BEGIN
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$OP" "$OWNER" "$POINT" 1700000000000 12.5 WITHDRAWING 100.0
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$OP" "$OWNER" "$POINT" 1700000000000 12.5 PAID 100.0
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$OP" "$OWNER" "$POINT" 1700000000000 12.5 REFUNDING 100.0 87.5 1
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$OP" "$OWNER" "$POINT" 1700000000000 12.5 REFUND_RETRYING 100.0 87.5 2
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$OP" "$OWNER" "$POINT" 1700000000000 12.5 REFUND_RETRY_UNKNOWN 100.0 87.5 2
  } > "$target"
}
make_wide_wal() {
  local target="$1"
  {
    printf '%s\t%s\t%s\t%s\t%s\t%s\n' "$OP" "$OWNER" "$POINT" 1700000000000 12.5 BEGIN
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$OP" "$OWNER" "$POINT" 1700000000000 12.5 WITHDRAWING 100.0
    printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$OP" "$OWNER" "$POINT" 1700000000000 12.5 COMMITTED 100.0 87.5 1
  } > "$target"
}

echo "=== P1-01 rollback compatibility (legacy r4 parser 8b4e6c4) ==="
REFUNDED_WAL="$WORK/claims.journal.refunded"
REFUNDING_WAL="$WORK/claims.journal.refunding"
RETRYING_WAL="$WORK/claims.journal.retrying"
FAILED_WAL="$WORK/claims.journal.failed"
UNKNOWN_WAL="$WORK/claims.journal.unknown"
WIDE_WAL="$WORK/claims.journal.wide9"
make_refunded_wal "$REFUNDED_WAL"
make_refunding_wal "$REFUNDING_WAL"
make_retrying_wal "$RETRYING_WAL"
make_failed_wal "$FAILED_WAL"
make_unknown_wal "$UNKNOWN_WAL"
make_wide_wal "$WIDE_WAL"

# 1) 门禁必须对 REFUNDED（历史含 PAID）与 REFUNDING 都 fail-closed。
set +e
bash verification/check-rollback-safe.sh "$REFUNDED_WAL" > "$WORK/gate-refunded.out" 2>&1
GATE_REFUNDED=$?
bash verification/check-rollback-safe.sh "$REFUNDING_WAL" > "$WORK/gate-refunding.out" 2>&1
GATE_REFUNDING=$?
bash verification/check-rollback-safe.sh "$RETRYING_WAL" > "$WORK/gate-retrying.out" 2>&1
GATE_RETRYING=$?
bash verification/check-rollback-safe.sh "$FAILED_WAL" > "$WORK/gate-failed.out" 2>&1
GATE_FAILED=$?
bash verification/check-rollback-safe.sh "$UNKNOWN_WAL" > "$WORK/gate-unknown.out" 2>&1
GATE_UNKNOWN=$?
bash verification/check-rollback-safe.sh "$WIDE_WAL" > "$WORK/gate-wide.out" 2>&1
GATE_WIDE=$?
set -e
if [ "$GATE_REFUNDED" -ne 0 ] && grep -q "超出旧版本二进制解析范围" "$WORK/gate-refunded.out"; then
  pass "check-rollback-safe.sh 对含 REFUNDED+历史 PAID 的日志非零阻断 (exit=$GATE_REFUNDED)"
else
  fail "REFUNDED 日志未被门禁阻断: exit=$GATE_REFUNDED"; cat "$WORK/gate-refunded.out"
fi
if [ "$GATE_REFUNDING" -ne 0 ] && grep -q "超出旧版本二进制解析范围" "$WORK/gate-refunding.out"; then
  pass "check-rollback-safe.sh 对 REFUNDING 日志非零阻断 (exit=$GATE_REFUNDING)"
else
  fail "REFUNDING 日志未被门禁阻断: exit=$GATE_REFUNDING"; cat "$WORK/gate-refunding.out"
fi
if [ "$GATE_RETRYING" -ne 0 ] && grep -q "超出旧版本二进制解析范围" "$WORK/gate-retrying.out" \
    && grep -q "REFUND_RETRYING=1" "$WORK/gate-retrying.out"; then
  pass "check-rollback-safe.sh 对 REFUND_RETRYING 日志非零阻断 (exit=$GATE_RETRYING)"
else
  fail "REFUND_RETRYING 日志未被门禁阻断: exit=$GATE_RETRYING"; cat "$WORK/gate-retrying.out"
fi
if [ "$GATE_FAILED" -ne 0 ] && grep -q "超出旧版本二进制解析范围" "$WORK/gate-failed.out" \
    && grep -q "REFUND_RETRY_FAILED=1" "$WORK/gate-failed.out"; then
  pass "check-rollback-safe.sh 对 REFUND_RETRY_FAILED(9列) 日志非零阻断 (exit=$GATE_FAILED)"
else
  fail "REFUND_RETRY_FAILED 日志未被门禁阻断: exit=$GATE_FAILED"; cat "$WORK/gate-failed.out"
fi
if [ "$GATE_UNKNOWN" -ne 0 ] && grep -q "超出旧版本二进制解析范围" "$WORK/gate-unknown.out" \
    && grep -q "REFUND_RETRY_UNKNOWN=1" "$WORK/gate-unknown.out"; then
  pass "check-rollback-safe.sh 对 REFUND_RETRY_UNKNOWN(9列) 日志非零阻断 (exit=$GATE_UNKNOWN)"
else
  fail "REFUND_RETRY_UNKNOWN 日志未被门禁阻断: exit=$GATE_UNKNOWN"; cat "$WORK/gate-unknown.out"
fi
if [ "$GATE_WIDE" -ne 0 ] && grep -q "超出旧版本二进制解析范围" "$WORK/gate-wide.out" \
    && grep -Fq "9+ 列记录=1" "$WORK/gate-wide.out"; then
  pass "check-rollback-safe.sh 对非退款 9 列记录非零阻断，新列不会漏过门禁 (exit=$GATE_WIDE)"
else
  fail "9 列日志未被门禁阻断: exit=$GATE_WIDE"; cat "$WORK/gate-wide.out"
fi
FORBIDDEN_CLAIM="不会再次""退款"
if grep -q "$FORBIDDEN_CLAIM" "$WORK/gate-refunded.out" "$WORK/gate-refunding.out" "$WORK/gate-retrying.out" "$WORK/gate-failed.out" "$WORK/gate-unknown.out" "$WORK/gate-wide.out"; then
  fail "门禁仍输出与旧版实测相反的绝对保证"
else
  pass "门禁输出不含与旧版实测相反的绝对保证"
fi

# 2) 旧版真实解析器在未迁移日志上复现：保留 PAID、模拟恢复 depositCalls=1、compact 重写 PAID。
cp "$REFUNDED_WAL" "$WORK/old-view-before.journal"
"$JAVA_BIN" -cp "$LEGACY_CP" com.xrsearch.storage.RollbackLegacyProbe "$WORK/old-view-before.journal" \
  > "$WORK/legacy-before.out" 2>&1
cat "$WORK/legacy-before.out" | sed 's/^/  [legacy-before] /'
if grep -q "LEGACY_PENDING=1" "$WORK/legacy-before.out" \
    && grep -q "LEGACY_PENDING_STATES=.*:PAID" "$WORK/legacy-before.out" \
    && grep -q "LEGACY_DEPOSIT_CALLS=1" "$WORK/legacy-before.out" \
    && grep -q "FILE_CONTAINS_PAID=true" "$WORK/legacy-before.out"; then
  pass "旧版 r4 真实解析器在未迁移日志上复现 pending=PAID / depositCalls=1 / 文件被重写为 PAID"
else
  fail "旧版 r4 真实解析器未复现预期缺陷"; cat "$WORK/legacy-before.out"
fi

# 3) REFUNDING 未决不可迁移，必须非零拒绝且不改文件。
cp "$REFUNDING_WAL" "$WORK/refunding-before.journal"
HASH_BEFORE="$(sha256sum "$WORK/refunding-before.journal" | awk '{print $1}')"
set +e
bash verification/migrate-rollback-safe.sh "$WORK/refunding-before.journal" > "$WORK/migrate-refunding.out" 2>&1
MIGRATE_REFUNDING=$?
set -e
HASH_AFTER="$(sha256sum "$WORK/refunding-before.journal" | awk '{print $1}')"
if [ "$MIGRATE_REFUNDING" -ne 0 ] && [ "$HASH_BEFORE" = "$HASH_AFTER" ] \
    && grep -q "REFUNDING" "$WORK/migrate-refunding.out"; then
  pass "显式迁移拒绝未决 REFUNDING 且保持原 WAL 不变 (exit=$MIGRATE_REFUNDING)"
else
  fail "显式迁移未正确拒绝 REFUNDING"; cat "$WORK/migrate-refunding.out"
fi
# REFUND_RETRYING 同样是非终态退款链状态，禁止迁移/回滚且不改文件。
cp "$RETRYING_WAL" "$WORK/retrying-before.journal"
RETRY_HASH_BEFORE="$(sha256sum "$WORK/retrying-before.journal" | awk '{print $1}')"
set +e
bash verification/migrate-rollback-safe.sh "$WORK/retrying-before.journal" > "$WORK/migrate-retrying.out" 2>&1
MIGRATE_RETRYING=$?
set -e
RETRY_HASH_AFTER="$(sha256sum "$WORK/retrying-before.journal" | awk '{print $1}')"
if [ "$MIGRATE_RETRYING" -ne 0 ] && [ "$RETRY_HASH_BEFORE" = "$RETRY_HASH_AFTER" ] \
    && grep -q "REFUND_RETRYING" "$WORK/migrate-retrying.out"; then
  pass "显式迁移拒绝未决 REFUND_RETRYING 且保持原 WAL 不变 (exit=$MIGRATE_RETRYING)"
else
  fail "显式迁移未正确拒绝 REFUND_RETRYING"; cat "$WORK/migrate-retrying.out"
fi
# 旧版 r4 真实解析器面对 REFUND_RETRYING 同样会忽略未知状态并保留 PAID，证明门禁必须阻断。
cp "$RETRYING_WAL" "$WORK/old-retrying-view.journal"
"$JAVA_BIN" -cp "$LEGACY_CP" com.xrsearch.storage.RollbackLegacyProbe "$WORK/old-retrying-view.journal" \
  > "$WORK/legacy-retrying.out" 2>&1
if grep -q "LEGACY_PENDING=1" "$WORK/legacy-retrying.out" \
    && grep -q "LEGACY_PENDING_STATES=.*:PAID" "$WORK/legacy-retrying.out" \
    && grep -q "LEGACY_DEPOSIT_CALLS=1" "$WORK/legacy-retrying.out"; then
  pass "旧版 r4 解析器遇到 REFUND_RETRYING 会保留 PAID 并再次 deposit（证明必须门禁阻断）"
else
  fail "旧版 r4 解析器对 REFUND_RETRYING 的缺陷复现失败"; cat "$WORK/legacy-retrying.out"
fi

# 3b) r10 新状态 REFUND_RETRY_FAILED / REFUND_RETRY_UNKNOWN 与 9 列记录均不可迁移且原 WAL 不变。
for pair in "failed:$FAILED_WAL:REFUND_RETRY_FAILED" "unknown:$UNKNOWN_WAL:REFUND_RETRY_UNKNOWN" "wide:$WIDE_WAL:9+ 列记录"; do
  tag="${pair%%:*}"; rest="${pair#*:}"; wal="${rest%%:*}"; needle="${rest#*:}"
  cp "$wal" "$WORK/migrate-$tag.journal"
  h_before="$(sha256sum "$WORK/migrate-$tag.journal" | awk '{print $1}')"
  set +e
  bash verification/migrate-rollback-safe.sh "$WORK/migrate-$tag.journal" > "$WORK/migrate-$tag.out" 2>&1
  rc=$?
  set -e
  h_after="$(sha256sum "$WORK/migrate-$tag.journal" | awk '{print $1}')"
  if [ "$rc" -ne 0 ] && [ "$h_before" = "$h_after" ] && grep -Fq "$needle" "$WORK/migrate-$tag.out"; then
    pass "显式迁移拒绝 $tag（$needle）且保持原 WAL 不变 (exit=$rc)"
  else
    fail "显式迁移未正确拒绝 $tag"; cat "$WORK/migrate-$tag.out"
  fi
done
# 旧版 r4 真实解析器面对 r10 新状态（9 列行被跳过）同样保留 PAID 并再次 deposit，证明门禁必须阻断。
for pair in "failed:$FAILED_WAL" "unknown:$UNKNOWN_WAL"; do
  tag="${pair%%:*}"; wal="${pair#*:}"
  cp "$wal" "$WORK/old-$tag-view.journal"
  "$JAVA_BIN" -cp "$LEGACY_CP" com.xrsearch.storage.RollbackLegacyProbe "$WORK/old-$tag-view.journal" \
    > "$WORK/legacy-$tag.out" 2>&1
  if grep -q "LEGACY_PENDING=1" "$WORK/legacy-$tag.out" \
      && grep -q "LEGACY_PENDING_STATES=.*:PAID" "$WORK/legacy-$tag.out" \
      && grep -q "LEGACY_DEPOSIT_CALLS=1" "$WORK/legacy-$tag.out"; then
    pass "旧版 r4 解析器遇到 r10 $tag 新状态会保留 PAID 并再次 deposit（证明必须门禁阻断）"
  else
    fail "旧版 r4 解析器对 r10 $tag 新状态的缺陷复现失败"; cat "$WORK/legacy-$tag.out"
  fi
done

# 4) 显式迁移 REFUNDED：退出码 0，备份 + 审计 sidecar 保留原始 PAID/REFUNDED 行。
bash verification/migrate-rollback-safe.sh "$REFUNDED_WAL" > "$WORK/migrate-refunded.out" 2>&1
cat "$WORK/migrate-refunded.out" | sed 's/^/  [migrate] /'
AUDIT="$REFUNDED_WAL.refunded-audit"
if [ -f "$AUDIT" ] \
    && grep -q "PAID" "$AUDIT" && grep -q "REFUNDING" "$AUDIT" && grep -q "REFUNDED" "$AUDIT" \
    && ls "$REFUNDED_WAL".rollback-backup-* >/dev/null 2>&1; then
  pass "显式迁移保留备份并把原始 BEGIN/WITHDRAWING/PAID/REFUNDING/REFUNDED 审计行写入 sidecar"
else
  fail "显式迁移缺少备份或审计 sidecar"; ls -la "$WORK"; cat "$AUDIT" 2>/dev/null || true
fi
if ! grep -q "ROLLED_BACK" "$REFUNDED_WAL" && ! grep -q "REFUNDED" "$REFUNDED_WAL" \
    && ! grep -q "REFUNDING" "$REFUNDED_WAL"; then
  pass "迁移后的活动 WAL 不含退款链状态且未伪造 ROLLED_BACK"
else
  fail "迁移后的活动 WAL 仍含退款链状态或被伪造成 ROLLED_BACK"; cat "$REFUNDED_WAL"
fi
set +e
bash verification/check-rollback-safe.sh "$REFUNDED_WAL" > "$WORK/gate-after-migrate.out" 2>&1
GATE_AFTER=$?
set -e
if [ "$GATE_AFTER" -eq 0 ]; then
  pass "显式迁移后 check-rollback-safe.sh 退出码 0"
else
  fail "显式迁移后门禁仍阻断: exit=$GATE_AFTER"; cat "$WORK/gate-after-migrate.out"
fi

# 5) 旧版真实解析器加载迁移结果：pendingClaims 为空、模拟恢复 depositCalls=0、
#    旧版 compact 后文件不得重新出现 PAID，审计 sidecar 仍可追溯原退款。
"$JAVA_BIN" -cp "$LEGACY_CP" com.xrsearch.storage.RollbackLegacyProbe "$REFUNDED_WAL" \
  > "$WORK/legacy-after.out" 2>&1
cat "$WORK/legacy-after.out" | sed 's/^/  [legacy-after] /'
if grep -q "LEGACY_PENDING=0" "$WORK/legacy-after.out" \
    && grep -q "LEGACY_DEPOSIT_CALLS=0" "$WORK/legacy-after.out" \
    && grep -q "FILE_CONTAINS_PAID=false" "$WORK/legacy-after.out" \
    && grep -q "FILE_CONTAINS_REFUNDED=false" "$WORK/legacy-after.out"; then
  pass "旧版 r4 真实解析器加载迁移结果：pendingClaims 为空、模拟恢复 depositCalls=0、未重写 PAID/REFUNDED"
else
  fail "旧版解析器加载迁移结果不符合预期"; cat "$WORK/legacy-after.out"
fi
if grep -q "PAID" "$AUDIT" && grep -q "REFUNDED" "$AUDIT"; then
  pass "原退款审计在迁移 sidecar 中仍可追溯（PAID/REFUNDING/REFUNDED 原始行保留）"
else
  fail "迁移后审计 sidecar 丢失原始退款链"
fi
# 二次以旧版解析器加载/压缩仍保持幂等。
"$JAVA_BIN" -cp "$LEGACY_CP" com.xrsearch.storage.RollbackLegacyProbe "$REFUNDED_WAL" \
  > "$WORK/legacy-after-second.out" 2>&1
if grep -q "LEGACY_PENDING=0" "$WORK/legacy-after-second.out" \
    && grep -q "FILE_CONTAINS_PAID=false" "$WORK/legacy-after-second.out"; then
  pass "旧版二次加载/压缩迁移结果仍 pending=0 且文件不出现 PAID"
else
  fail "旧版二次加载迁移结果异常"; cat "$WORK/legacy-after-second.out"
fi

echo "ROLLBACK_COMPAT_PASS=$PASS FAIL=$FAIL"
[ "$FAIL" -eq 0 ]
