#!/usr/bin/env bash
# P0-03 真实进程 kill -9 + 重启恢复验证。
# 依赖本机 JDK / Maven（可用 JAVA_HOME / MAVEN_HOME 覆盖），不访问网络。
set -euo pipefail
cd "$(dirname "$0")/.."

MVN_BIN="${MVN_BIN:-mvn}"
if ! command -v "$MVN_BIN" >/dev/null 2>&1; then
  if [ -x /home/user/tools/apache-maven-3.9.16/bin/mvn ]; then
    MVN_BIN=/home/user/tools/apache-maven-3.9.16/bin/mvn
  fi
fi
if [ -z "${JAVA_HOME:-}" ] && [ -d /home/user/tools/jdk17 ]; then
  export JAVA_HOME=/home/user/tools/jdk17
fi
if [ -n "${JAVA_HOME:-}" ]; then
  export PATH="$JAVA_HOME/bin:$PATH"
fi

LOG_DIR="${CRASH_LOG_DIR:-target/crash-recovery-logs}"
mkdir -p "$LOG_DIR"

"$MVN_BIN" -B -q -DskipTests test-compile dependency:build-classpath \
  -Dmdep.outputFile=target/test-classpath.txt -Dmdep.includeScope=test
CLASSPATH="target/classes:target/test-classes:$(cat target/test-classpath.txt)"

STAGES=(after_charge after_reveal before_claim before_cooldown_commit after_commit)
PASS=0
FAIL=0

run_stage() {
  local stage="$1"
  local dir="target/crash-probe/$stage"
  rm -rf "$dir"
  mkdir -p "$dir"
  local setup_log="$LOG_DIR/$stage-setup.log"
  local recover_log="$LOG_DIR/$stage-recover.log"
  local second_log="$LOG_DIR/$stage-recover-second.log"

  java -cp "$CLASSPATH" com.xrsearch.storage.CrashRecoveryProbe setup "$dir" "$stage" >"$setup_log" 2>&1 &
  local pid=$!
  local ready=0
  for _ in $(seq 1 300); do
    if grep -q "READY" "$setup_log" 2>/dev/null; then ready=1; break; fi
    if ! kill -0 "$pid" 2>/dev/null; then break; fi
    sleep 0.1
  done
  if [ "$ready" != "1" ]; then
    echo "[FAIL] $stage setup 未到达 READY"; cat "$setup_log"; FAIL=$((FAIL+1)); return
  fi
  kill -9 "$pid" 2>/dev/null || true
  wait "$pid" 2>/dev/null || true

  echo "=== stage=$stage ==="
  echo "  setup pid=$pid kill_signal=SIGKILL(kill -9) ready=1"
  if ! java -cp "$CLASSPATH" com.xrsearch.storage.CrashRecoveryProbe recover "$dir" "$stage" >"$recover_log" 2>&1; then
    echo "[FAIL] $stage 首次恢复失败"; cat "$recover_log"; FAIL=$((FAIL+1)); return
  fi
  grep "VERIFY_OK" "$recover_log" || true
  # 独立第三 JVM 再次启动：验证已提交/已回滚记录不会重复处理。
  if ! java -cp "$CLASSPATH" com.xrsearch.storage.CrashRecoveryProbe recover "$dir" "$stage" >"$second_log" 2>&1; then
    echo "[FAIL] $stage 二次重启恢复失败"; cat "$second_log"; FAIL=$((FAIL+1)); return
  fi
  grep "VERIFY_OK" "$second_log" || true
  PASS=$((PASS+1))
}

for stage in "${STAGES[@]}"; do
  run_stage "$stage"
done

echo "CRASH_RECOVERY_PASS=$PASS FAIL=$FAIL"
[ "$FAIL" -eq 0 ]
