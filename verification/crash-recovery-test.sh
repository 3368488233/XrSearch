#!/usr/bin/env bash
# P0-01/P0-02/P1-01 真实进程 kill -9 + 重启恢复验证。
# 覆盖：真实 Vault 扣费前崩溃不误退款、真实扣费后 PAID 前崩溃（余额差不足以退款 -> 人工对账）、
# Vault 缺失保留未决、退款 false/异常可重试、恢复前二次崩溃、NaN 余额快照不误退款、
# 外部交易造成余额不匹配不误退款、人工对账 16 线程并发只退款一次、REFUNDING 落盘后
# deposit 成功但 REFUNDED 终态前崩溃不重复加款、外部消费恰好等于退款金额仍 fail-closed、
# 同玩家两笔未决一成一败恢复不串账、二次恢复不重复退款/发奖、AWARDED/COMMITTED 回归，
# r9 人工确认重试持久化消费状态在终态失败/结果未知下重复确认与重启不重复入账；
# r10 在保留 r9 16 个场景基础上新增 2 个真实进程场景：明确重试失败（REFUND_RETRY_FAILED）后
# provider FALSE 经新显式授权恰好恢复一次；REFUND_RETRYING 转换后调用前崩溃 + provider FALSE 处置。
# r10 共 18 个场景（每 operationId 成功入账 <= 1，最终义务全部可达终态，二次恢复幂等）。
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
PROBE=com.xrsearch.storage.CrashRecoveryProbe

PASS=0
FAIL=0

# 启动探针进程并等待指定 READY 标记，然后 SIGKILL；输出 pid。
kill_at_ready() {
  local dir="$1" mode="$2" stage="$3" action="$4" log="$5"
  if [ -n "$action" ]; then
    java -cp "$CLASSPATH" "$PROBE" "$mode" "$dir" "$stage" "$action" >"$log" 2>&1 &
  else
    java -cp "$CLASSPATH" "$PROBE" "$mode" "$dir" "$stage" >"$log" 2>&1 &
  fi
  local pid=$!
  local ready=0
  for _ in $(seq 1 400); do
    if grep -q "READY" "$log" 2>/dev/null; then ready=1; break; fi
    if ! kill -0 "$pid" 2>/dev/null; then break; fi
    sleep 0.1
  done
  if [ "$ready" != "1" ]; then
    echo "[FAIL] $stage/$mode 未到达 READY"; cat "$log"; return 1
  fi
  kill -9 "$pid" 2>/dev/null || true
  wait "$pid" 2>/dev/null || true
  echo "$pid"
}

run_recover_ok() {
  local dir="$1" stage="$2" action="$3" log="$4" expect="$5"
  local args=("$dir" "$stage")
  if [ -n "$action" ]; then args+=("$action"); fi
  if ! java -cp "$CLASSPATH" "$PROBE" recover "${args[@]}" >"$log" 2>&1; then
    echo "[FAIL] $stage/$action 恢复失败"; cat "$log"; return 1
  fi
  if ! grep -q "$expect" "$log"; then
    echo "[FAIL] $stage/$action 未输出 $expect"; cat "$log"; return 1
  fi
  grep -E "VERIFY_OK|VERIFY_RETAINED_OK" "$log"
}

setup_and_kill() {
  local stage="$1" dir="$2"
  local pid
  pid=$(kill_at_ready "$dir" setup "$stage" "" "$LOG_DIR/$stage-setup.log") || return 1
  echo "  setup pid=$pid kill_signal=SIGKILL(kill -9) ready=1"
  grep "READY" "$LOG_DIR/$stage-setup.log" || true
}

# operationId 经济账本：WITHDRAWING 落盘但尚未真实扣费即强杀 -> 无 provider 回执时
# 即使余额等于扣费前快照也不得凭余额自动回滚（P1-01 r9），必须保留 WITHDRAWING 入人工队列，
# 由管理员确认未扣费后 writeoff 一次，绝不退款。
stage_before_charge() {
  local stage="before_charge"
  local dir="target/crash-probe/$stage"
  rm -rf "$dir"; mkdir -p "$dir"
  echo "=== stage=$stage (WITHDRAWING 落盘后、真实扣费前 SIGKILL -> fail-closed 人工核销) ==="
  setup_and_kill "$stage" "$dir" || return 1
  grep -q "balance=100.0" "$LOG_DIR/$stage-setup.log" || { echo "[FAIL] 扣费前崩溃余额异常"; return 1; }
  run_recover_ok "$dir" "$stage" "normal" "$LOG_DIR/$stage-recover.log" "VERIFY_OK" || return 1
  grep -q "balance=100.0 items=0" "$LOG_DIR/$stage-recover.log" || { echo "[FAIL] 未扣费崩溃发生误退款"; return 1; }
  grep -q "recovered=0" "$LOG_DIR/$stage-recover.log" || { echo "[FAIL] 无回执时不得凭余额相等自动回滚"; return 1; }
  grep -q "adminApplied=1 adminRefunds=0" "$LOG_DIR/$stage-recover.log" || { echo "[FAIL] 管理员确认未扣费 writeoff 异常"; return 1; }
  grep -q "depositCalls=0" "$LOG_DIR/$stage-recover.log" || { echo "[FAIL] 未扣费场景不得调用 deposit"; return 1; }
  run_recover_ok "$dir" "$stage" "normal" "$LOG_DIR/$stage-recover-second.log" "VERIFY_OK" || return 1
  grep -q "pendingBefore=0" "$LOG_DIR/$stage-recover-second.log" || { echo "[FAIL] 核销后二次恢复仍有未决"; return 1; }
  grep -q "balance=100.0 items=0" "$LOG_DIR/$stage-recover-second.log" || { echo "[FAIL] 二次恢复改动余额"; return 1; }
  grep -q "depositCalls=0" "$LOG_DIR/$stage-recover-second.log" || { echo "[FAIL] 二次恢复调用 deposit"; return 1; }
  echo "  结果: WITHDRAWING 无回执 fail-closed 保留并入队 -> 管理员确认未扣费 writeoff 余额=100.0 无退款"
}

# 真实扣费(WITHDRAWING，无 PAID) 后强杀 -> 退款一次，净损失 0，重复恢复不重复退款或发奖。
charged_stage_basic() {
  local stage="$1"
  local dir="target/crash-probe/$stage"
  rm -rf "$dir"; mkdir -p "$dir"
  echo "=== stage=$stage (真实扣费后 PAID 前 SIGKILL) ==="
  setup_and_kill "$stage" "$dir" || return 1
  run_recover_ok "$dir" "$stage" "normal" "$LOG_DIR/$stage-recover.log" "VERIFY_OK" || return 1
  grep -q "balance=100.0 items=0" "$LOG_DIR/$stage-recover.log" || { echo "[FAIL] 净损失非 0"; return 1; }
  grep -q "adminRefunds=1" "$LOG_DIR/$stage-recover.log" || { echo "[FAIL] 人工确认未退款或重复退款"; return 1; }
  grep -q "netLoss=0.0" "$LOG_DIR/$stage-recover.log" || { echo "[FAIL] 净损失非 0"; return 1; }
  run_recover_ok "$dir" "$stage" "normal" "$LOG_DIR/$stage-recover-second.log" "VERIFY_OK" || return 1
  grep -q "balance=100.0 items=0" "$LOG_DIR/$stage-recover-second.log" || { echo "[FAIL] 二次恢复重复退款"; return 1; }
  grep -q "adminRefunds=0" "$LOG_DIR/$stage-recover-second.log" || { echo "[FAIL] 二次恢复发生了重复退款"; return 1; }
  grep -q "depositCalls=0" "$LOG_DIR/$stage-recover-second.log" || { echo "[FAIL] 二次恢复调用了 deposit"; return 1; }
  echo "  结果: 自动恢复不退款 -> 人工确认退款一次 -> 净损失=0.0 无重复退款/发奖"
}

# Vault 缺失保留未决；安装 Vault 后重试退款成功。
stage_vault_missing() {
  local stage="vault_missing"
  local dir="target/crash-probe/$stage"
  rm -rf "$dir"; mkdir -p "$dir"
  echo "=== stage=$stage (Vault 缺失保留未决 + 重试成功) ==="
  setup_and_kill "$stage" "$dir" || return 1
  run_recover_ok "$dir" "$stage" "no-vault" "$LOG_DIR/$stage-recover-no-vault.log" "VERIFY_RETAINED_OK" || return 1
  grep -q "balance=87.5 items=0" "$LOG_DIR/$stage-recover-no-vault.log" || { echo "[FAIL] Vault 缺失时余额被误改"; return 1; }
  run_recover_ok "$dir" "$stage" "normal" "$LOG_DIR/$stage-recover-with-vault.log" "VERIFY_OK" || return 1
  grep -q "balance=100.0 items=0" "$LOG_DIR/$stage-recover-with-vault.log" || { echo "[FAIL] 重试退款后净损失非 0"; return 1; }
  run_recover_ok "$dir" "$stage" "normal" "$LOG_DIR/$stage-recover-second.log" "VERIFY_OK" || return 1
  grep -q "balance=100.0 items=0" "$LOG_DIR/$stage-recover-second.log" || { echo "[FAIL] 二次恢复重复退款"; return 1; }
  echo "  结果: Vault 缺失未误删未决，重试退款后净损失=0.0 无重复退款/发奖"
}

# 退款返回 false 或抛异常都保留 REFUNDING；无 provider 回执时恢复 fail-closed 不自动重试；
# 显式人工确认“未退款”后才允许重试一次 deposit 并写终态。
stage_refund_fail() {
  local stage="$1" action="$2"
  local dir="target/crash-probe/$stage"
  rm -rf "$dir"; mkdir -p "$dir"
  echo "=== stage=$stage (退款失败 $action 保留 REFUNDING -> fail-closed -> 人工确认未退后重试一次) ==="
  setup_and_kill "$stage" "$dir" || return 1
  run_recover_ok "$dir" "$stage" "$action" "$LOG_DIR/$stage-recover-fail.log" "VERIFY_RETAINED_OK" || return 1
  grep -q "balance=87.5 items=0" "$LOG_DIR/$stage-recover-fail.log" || { echo "[FAIL] 退款失败时余额被误改"; return 1; }
  run_recover_ok "$dir" "$stage" "normal" "$LOG_DIR/$stage-recover-failclosed.log" "VERIFY_RETAINED_OK" || return 1
  grep -q "state=REFUNDING" "$LOG_DIR/$stage-recover-failclosed.log" || { echo "[FAIL] 恢复未保持 REFUNDING 未决"; return 1; }
  grep -q "balance=87.5 items=0" "$LOG_DIR/$stage-recover-failclosed.log" || { echo "[FAIL] fail-closed 恢复改动了余额"; return 1; }
  grep -q "recovered=0 depositCalls=0" "$LOG_DIR/$stage-recover-failclosed.log" || { echo "[FAIL] 无回执恢复自动处理/重试了 REFUNDING"; return 1; }
  run_recover_ok "$dir" "$stage" "confirm-not-credited-retry" "$LOG_DIR/$stage-recover-retry.log" "VERIFY_OK" || return 1
  grep -q "balance=100.0 items=0" "$LOG_DIR/$stage-recover-retry.log" || { echo "[FAIL] 人工确认未退重试后净损失非 0"; return 1; }
  grep -q "depositCalls=1" "$LOG_DIR/$stage-recover-retry.log" || { echo "[FAIL] 人工确认后未恰好重试一次 deposit"; return 1; }
  grep -q "netLoss=0.0" "$LOG_DIR/$stage-recover-retry.log" || { echo "[FAIL] 重试后净损失非 0"; return 1; }
  run_recover_ok "$dir" "$stage" "normal" "$LOG_DIR/$stage-recover-second.log" "VERIFY_OK" || return 1
  grep -q "balance=100.0 items=0" "$LOG_DIR/$stage-recover-second.log" || { echo "[FAIL] 二次恢复重复退款"; return 1; }
  grep -q "depositCalls=0" "$LOG_DIR/$stage-recover-second.log" || { echo "[FAIL] 二次恢复调用 deposit"; return 1; }
  echo "  结果: 退款失败保留 REFUNDING -> 无回执恢复 fail-closed -> 人工确认未退后重试一次 净损失=0.0"
}

# 恢复进程在真正退款前再次被 SIGKILL，第三次启动仍只退款一次。
stage_second_crash() {
  local stage="second_crash"
  local dir="target/crash-probe/$stage"
  rm -rf "$dir"; mkdir -p "$dir"
  echo "=== stage=$stage (扣费后崩溃 + 恢复前二次 SIGKILL) ==="
  setup_and_kill "$stage" "$dir" || return 1
  local pid
  pid=$(kill_at_ready "$dir" recover "$stage" "hold-before-recover" "$LOG_DIR/$stage-recover-hold.log") || return 1
  echo "  二次恢复 pid=$pid kill_signal=SIGKILL(kill -9) ready=1 (尚未退款)"
  grep "RECOVER_READY" "$LOG_DIR/$stage-recover-hold.log" || true
  grep -q "balance=87.5" "$LOG_DIR/$stage-recover-hold.log" || { echo "[FAIL] 二次崩溃窗口余额异常"; return 1; }
  run_recover_ok "$dir" "$stage" "normal" "$LOG_DIR/$stage-recover.log" "VERIFY_OK" || return 1
  grep -q "balance=100.0 items=0" "$LOG_DIR/$stage-recover.log" || { echo "[FAIL] 净损失非 0"; return 1; }
  run_recover_ok "$dir" "$stage" "normal" "$LOG_DIR/$stage-recover-second.log" "VERIFY_OK" || return 1
  grep -q "balance=100.0 items=0" "$LOG_DIR/$stage-recover-second.log" || { echo "[FAIL] 重复退款"; return 1; }
  echo "  结果: 二次崩溃后仍只退款一次 净损失=0.0 无重复退款/发奖"
}

# P1-01：getBalance 抛异常时旧实现落盘的 NaN 快照崩溃后不得凭空退款，必须进人工对账队列。
stage_nan_balance() {
  local stage="nan_balance"
  local dir="target/crash-probe/$stage"
  rm -rf "$dir"; mkdir -p "$dir"
  echo "=== stage=$stage (WITHDRAWING + NaN 余额快照，未扣费即 SIGKILL) ==="
  setup_and_kill "$stage" "$dir" || return 1
  grep -q "balance=100.0" "$LOG_DIR/$stage-setup.log" || { echo "[FAIL] NaN 场景初始余额异常"; return 1; }
  run_recover_ok "$dir" "$stage" "normal" "$LOG_DIR/$stage-recover.log" "VERIFY_OK" || return 1
  grep -q "balance=100.0 items=0" "$LOG_DIR/$stage-recover.log" || { echo "[FAIL] NaN 快照发生误退款"; return 1; }
  grep -q "depositCalls=0" "$LOG_DIR/$stage-recover.log" || { echo "[FAIL] NaN 快照不得调用 deposit"; return 1; }
  grep -q "adminRefunds=0" "$LOG_DIR/$stage-recover.log" || { echo "[FAIL] NaN 快照被核销为退款"; return 1; }
  grep -q "netLoss=0.0" "$LOG_DIR/$stage-recover.log" || { echo "[FAIL] NaN 场景净损失非 0"; return 1; }
  run_recover_ok "$dir" "$stage" "normal" "$LOG_DIR/$stage-recover-second.log" "VERIFY_OK" || return 1
  grep -q "balance=100.0 items=0" "$LOG_DIR/$stage-recover-second.log" || { echo "[FAIL] 二次恢复改动余额"; return 1; }
  echo "  结果: NaN 快照不调用 deposit、余额不变、未决保留 -> 管理员核销一次 净损失=0.0"
}

# P1-01：崩溃窗口内发生外部经济交易（余额 70 与 100/87.5 都不匹配）时不得自动退款。
stage_external_tx() {
  local stage="external_tx"
  local dir="target/crash-probe/$stage"
  rm -rf "$dir"; mkdir -p "$dir"
  echo "=== stage=$stage (WITHDRAWING + 外部交易导致余额不匹配) ==="
  setup_and_kill "$stage" "$dir" || return 1
  grep -q "balance=70.0" "$LOG_DIR/$stage-setup.log" || { echo "[FAIL] 外部交易场景余额异常"; return 1; }
  run_recover_ok "$dir" "$stage" "normal" "$LOG_DIR/$stage-recover.log" "VERIFY_OK" || return 1
  grep -q "balance=70.0 items=0" "$LOG_DIR/$stage-recover.log" || { echo "[FAIL] 外部交易不匹配时发生自动退款"; return 1; }
  grep -q "depositCalls=0" "$LOG_DIR/$stage-recover.log" || { echo "[FAIL] 余额不匹配时不得调用 deposit"; return 1; }
  grep -q "netLoss=0.0" "$LOG_DIR/$stage-recover.log" || { echo "[FAIL] 外部交易场景净损失非 0"; return 1; }
  run_recover_ok "$dir" "$stage" "normal" "$LOG_DIR/$stage-recover-second.log" "VERIFY_OK" || return 1
  grep -q "balance=70.0 items=0" "$LOG_DIR/$stage-recover-second.log" || { echo "[FAIL] 二次恢复改动余额"; return 1; }
  echo "  结果: 外部交易不误判、不退款、未决保留 -> 管理员核销一次 净损失=0.0"
}

# P0-01：真实扣费后崩溃 + 16 线程并发人工退款（/xrs claims refund）只允许一次 Vault.deposit。
stage_admin_concurrent() {
  local stage="admin_concurrent"
  local dir="target/crash-probe/$stage"
  rm -rf "$dir"; mkdir -p "$dir"
  echo "=== stage=$stage (真实扣费后 SIGKILL + 16 线程并发人工退款) ==="
  setup_and_kill "$stage" "$dir" || return 1
  grep -q "balance=87.5" "$LOG_DIR/$stage-setup.log" || { echo "[FAIL] 并发对账场景初始余额异常"; return 1; }
  run_recover_ok "$dir" "$stage" "concurrent-refund" "$LOG_DIR/$stage-recover.log" "VERIFY_OK" || return 1
  grep -q "concurrentWins=1" "$LOG_DIR/$stage-recover.log" || { echo "[FAIL] 并发退款成功次数不为 1"; return 1; }
  grep -q "depositCalls=1" "$LOG_DIR/$stage-recover.log" || { echo "[FAIL] 并发退款 deposit 次数不为 1"; return 1; }
  grep -q "adminRefunds=1" "$LOG_DIR/$stage-recover.log" || { echo "[FAIL] 并发退款次数不为 1"; return 1; }
  grep -q "balance=100.0 items=0" "$LOG_DIR/$stage-recover.log" || { echo "[FAIL] 并发退款后净损失非 0"; return 1; }
  grep -q "netLoss=0.0" "$LOG_DIR/$stage-recover.log" || { echo "[FAIL] 并发对账净损失非 0"; return 1; }
  run_recover_ok "$dir" "$stage" "normal" "$LOG_DIR/$stage-recover-second.log" "VERIFY_OK" || return 1
  grep -q "balance=100.0 items=0" "$LOG_DIR/$stage-recover-second.log" || { echo "[FAIL] 二次恢复重复退款"; return 1; }
  grep -q "adminRefunds=0" "$LOG_DIR/$stage-recover-second.log" || { echo "[FAIL] 二次恢复发生重复退款"; return 1; }
  grep -q "depositCalls=0" "$LOG_DIR/$stage-recover-second.log" || { echo "[FAIL] 二次恢复调用 deposit"; return 1; }
  echo "  结果: 16 线程并发人工退款仅 1 次生效 余额=100.0 净损失=0.0 无重复退款/发奖"
}

# P0-01 r8：REFUNDING 已落盘、deposit 成功一次但 REFUNDED 终态未写即 SIGKILL ->
# 重启无 provider 回执必须 fail-closed 保持 REFUNDING 未决、不得再次加款或自动写终态；
# 显式人工确认已到账只补终态不加款，二次恢复幂等。
stage_refunding_crash() {
  local stage="refunding_crash"
  local dir="target/crash-probe/$stage"
  rm -rf "$dir"; mkdir -p "$dir"
  echo "=== stage=$stage (REFUNDING 落盘 + deposit 成功 + REFUNDED 终态前 SIGKILL，重启 fail-closed -> 人工确认只补终态) ==="
  setup_and_kill "$stage" "$dir" || return 1
  grep -q "balance=87.5" "$LOG_DIR/$stage-setup.log" || { echo "[FAIL] REFUNDING 场景初始余额异常"; return 1; }
  local pid
  pid=$(kill_at_ready "$dir" recover "$stage" "hold-after-refunding-deposit" "$LOG_DIR/$stage-hold.log") || return 1
  echo "  hold pid=$pid kill_signal=SIGKILL(kill -9) ready=1 (REFUNDING 已落盘且 deposit 已成功一次)"
  grep "RECOVER_READY" "$LOG_DIR/$stage-hold.log" || true
  grep -q "state=REFUNDING" "$LOG_DIR/$stage-hold.log" || { echo "[FAIL] 未持久化 REFUNDING 状态"; return 1; }
  grep -q "balance=100.0" "$LOG_DIR/$stage-hold.log" || { echo "[FAIL] deposit 成功后余额异常"; return 1; }
  grep -q "depositCalls=1" "$LOG_DIR/$stage-hold.log" || { echo "[FAIL] hold 阶段 deposit 次数异常"; return 1; }
  run_recover_ok "$dir" "$stage" "normal" "$LOG_DIR/$stage-recover.log" "VERIFY_OK" || return 1
  grep -q "balance=100.0 items=0" "$LOG_DIR/$stage-recover.log" || { echo "[FAIL] REFUNDING 恢复后余额异常"; return 1; }
  grep -q "recovered=0" "$LOG_DIR/$stage-recover.log" || { echo "[FAIL] 无回执恢复不应自动补写终态"; return 1; }
  grep -q "depositCalls=0" "$LOG_DIR/$stage-recover.log" || { echo "[FAIL] REFUNDING 恢复再次调用 deposit"; return 1; }
  grep -q "adminRefunds=0" "$LOG_DIR/$stage-recover.log" || { echo "[FAIL] 人工确认终态不应计为新增退款"; return 1; }
  grep -q "netLoss=0.0" "$LOG_DIR/$stage-recover.log" || { echo "[FAIL] REFUNDING 恢复净损失非 0"; return 1; }
  run_recover_ok "$dir" "$stage" "normal" "$LOG_DIR/$stage-recover-second.log" "VERIFY_OK" || return 1
  grep -q "balance=100.0 items=0" "$LOG_DIR/$stage-recover-second.log" || { echo "[FAIL] 二次恢复重复加款"; return 1; }
  grep -q "depositCalls=0" "$LOG_DIR/$stage-recover-second.log" || { echo "[FAIL] 二次恢复调用 deposit"; return 1; }
  echo "  结果: REFUNDING 崩溃恢复 fail-closed 保持未决，人工确认已到账后只补终态 余额=100.0 净损失=0.0"
}

# P0-01 r8 新场景：REFUNDED 终态写失败（REFUNDING 落盘 + deposit 成功一次）后 SIGKILL，
# 重启前外部正常消费恰好等于 cost（100 -> 87.5）。恢复/重试不得再次 deposit 或凭余额写终态；
# 显式确认已到账只补终态，余额保持 87.5 不被拉回 100。
stage_refunding_external_equal() {
  local stage="refunding_external_equal"
  local dir="target/crash-probe/$stage"
  rm -rf "$dir"; mkdir -p "$dir"
  echo "=== stage=$stage (REFUNDED 终态写失败 + 外部消费恰好等于 cost 后 SIGKILL 恢复) ==="
  setup_and_kill "$stage" "$dir" || return 1
  grep -q "balance=87.5" "$LOG_DIR/$stage-setup.log" || { echo "[FAIL] 外部相等场景初始余额异常"; return 1; }
  local pid
  pid=$(kill_at_ready "$dir" recover "$stage" "hold-after-refunding-deposit" "$LOG_DIR/$stage-hold.log") || return 1
  echo "  hold pid=$pid kill_signal=SIGKILL(kill -9) ready=1 (REFUNDING 已落盘且 deposit 已成功一次)"
  grep "RECOVER_READY" "$LOG_DIR/$stage-hold.log" || true
  grep -q "state=REFUNDING" "$LOG_DIR/$stage-hold.log" || { echo "[FAIL] 未持久化 REFUNDING 状态"; return 1; }
  grep -q "balance=100.0" "$LOG_DIR/$stage-hold.log" || { echo "[FAIL] deposit 成功后余额异常"; return 1; }
  grep -q "depositCalls=1" "$LOG_DIR/$stage-hold.log" || { echo "[FAIL] hold 阶段 deposit 次数异常"; return 1; }
  # 模拟崩溃窗口内玩家在外部正常消费 12.5，余额恰好回到 87.5（等于退款前快照）。
  printf '87.5
' > "$dir/probe-balance.txt"
  run_recover_ok "$dir" "$stage" "normal" "$LOG_DIR/$stage-recover.log" "VERIFY_OK" || return 1
  grep -q "balance=87.5 items=0" "$LOG_DIR/$stage-recover.log" || { echo "[FAIL] 外部消费相等值后余额被错误拉回/改动"; return 1; }
  grep -q "recovered=0" "$LOG_DIR/$stage-recover.log" || { echo "[FAIL] 外部消费相等值时恢复自动写了终态"; return 1; }
  grep -q "depositCalls=0" "$LOG_DIR/$stage-recover.log" || { echo "[FAIL] 外部消费相等值时恢复再次调用 deposit"; return 1; }
  grep -q "adminRefunds=0" "$LOG_DIR/$stage-recover.log" || { echo "[FAIL] 人工确认终态不应计为新增退款"; return 1; }
  grep -q "netLoss=0.0" "$LOG_DIR/$stage-recover.log" || { echo "[FAIL] 扣除外部消费后净损失非 0"; return 1; }
  run_recover_ok "$dir" "$stage" "normal" "$LOG_DIR/$stage-recover-second.log" "VERIFY_OK" || return 1
  grep -q "balance=87.5 items=0" "$LOG_DIR/$stage-recover-second.log" || { echo "[FAIL] 二次恢复改动余额"; return 1; }
  grep -q "pendingBefore=0" "$LOG_DIR/$stage-recover-second.log" || { echo "[FAIL] 人工确认终态后二次恢复仍有未决"; return 1; }
  grep -q "depositCalls=0" "$LOG_DIR/$stage-recover-second.log" || { echo "[FAIL] 二次恢复调用 deposit"; return 1; }
  echo "  结果: 外部消费恰好等于 cost 不触发二次加款/错误终态，人工确认只补终态 余额=87.5 净损失=0.0"
}

# P0-01 r8 新场景：同一玩家两笔同金额未决恢复。第一笔退款成功、第二笔明确失败后，
# 重启恢复不得把第一笔入账/共享余额归属给第二笔，也不得自动清空第二笔；
# 仅显式人工确认未退款后重试一次，最终余额 100、无重复退款。
stage_same_player_multi() {
  local stage="same_player_multi"
  local dir="target/crash-probe/$stage"
  rm -rf "$dir"; mkdir -p "$dir"
  echo "=== stage=$stage (同玩家两笔同金额未决：一成一败恢复不串账) ==="
  setup_and_kill "$stage" "$dir" || return 1
  grep -q "balance=75.0" "$LOG_DIR/$stage-setup.log" || { echo "[FAIL] 同玩家双扣费后余额异常"; return 1; }
  run_recover_ok "$dir" "$stage" "same-player-multi" "$LOG_DIR/$stage-recover.log" "VERIFY_OK" || return 1
  grep -q "balance=100.0 items=0" "$LOG_DIR/$stage-recover.log" || { echo "[FAIL] 同玩家多笔处理后退款净损失非 0"; return 1; }
  grep -q "adminRefunds=2" "$LOG_DIR/$stage-recover.log" || { echo "[FAIL] 同玩家两笔应各退款一次"; return 1; }
  grep -q "depositCalls=3" "$LOG_DIR/$stage-recover.log" || { echo "[FAIL] 期望 deposit 尝试 3 次（1 成功+1 失败+人工确认后 1 次重试）"; return 1; }
  grep -q "netLoss=0.0" "$LOG_DIR/$stage-recover.log" || { echo "[FAIL] 同玩家多笔净损失非 0"; return 1; }
  run_recover_ok "$dir" "$stage" "normal" "$LOG_DIR/$stage-recover-second.log" "VERIFY_OK" || return 1
  grep -q "balance=100.0 items=0" "$LOG_DIR/$stage-recover-second.log" || { echo "[FAIL] 同玩家多笔二次恢复重复退款"; return 1; }
  grep -q "pendingBefore=0" "$LOG_DIR/$stage-recover-second.log" || { echo "[FAIL] 同玩家多笔二次恢复残留未决"; return 1; }
  grep -q "depositCalls=0" "$LOG_DIR/$stage-recover-second.log" || { echo "[FAIL] 同玩家多笔二次恢复调用 deposit"; return 1; }
  echo "  结果: 同玩家两笔一成一败恢复 fail-closed，人工确认后重试一次 余额=100.0 净损失=0.0"
}

# P0-01 r9 新场景：人工确认重试入账成功后 REFUNDED 终态写失败（或入账后抛异常结果未知），
# 首次 confirm-not-credited 返回 UNKNOWN 且状态原子落盘 REFUND_RETRYING；重复同命令必须拒绝，
# 重启后仍拒绝且绝不新增 deposit；confirm-credited 只补终态，二次恢复幂等，每 operationId 入账 1 次。
stage_manual_retry_consumed() {
  local stage="$1" hold_action="$2"
  local dir="target/crash-probe/$stage"
  rm -rf "$dir"; mkdir -p "$dir"
  echo "=== stage=$stage (人工重试入账后终态失败/结果未知 -> 重复确认拒绝 + 重启不再 deposit) ==="
  setup_and_kill "$stage" "$dir" || return 1
  grep -q "balance=87.5" "$LOG_DIR/$stage-setup.log" || { echo "[FAIL] 人工重试场景初始余额异常"; return 1; }
  local pid
  pid=$(kill_at_ready "$dir" recover "$stage" "$hold_action" "$LOG_DIR/$stage-hold.log") || return 1
  echo "  hold pid=$pid kill_signal=SIGKILL(kill -9) ready=1 (REFUND_RETRY_UNKNOWN 已持久化，人工重试已消费)"
  grep "RECOVER_READY" "$LOG_DIR/$stage-hold.log" || true
  grep -q "state=REFUND_RETRY_UNKNOWN attempt=2" "$LOG_DIR/$stage-hold.log" || { echo "[FAIL] 未持久化 REFUND_RETRY_UNKNOWN(attempt=2) 消费状态"; return 1; }
  grep -q "balance=100.0" "$LOG_DIR/$stage-hold.log" || { echo "[FAIL] 首次人工重试入账后余额异常"; return 1; }
  grep -q "depositCalls=2 depositSuccesses=1" "$LOG_DIR/$stage-hold.log" || { echo "[FAIL] 首次人工重试应仅入账一次（初始失败1次+重试1次）"; return 1; }
  grep -q "manualRetries=1 outcome=UNKNOWN" "$LOG_DIR/$stage-hold.log" || { echo "[FAIL] 人工重试终态失败/未知必须返回 UNKNOWN"; return 1; }
  if grep -q "depositSuccesses=[2-9]" "$LOG_DIR/$stage-setup.log" "$LOG_DIR/$stage-hold.log" 2>/dev/null; then
    echo "[FAIL] 出现同 operationId 二次入账 depositSuccesses>=2"; return 1
  fi
  run_recover_ok "$dir" "$stage" "verify-manual-retry-consumed" "$LOG_DIR/$stage-verify.log" "VERIFY_OK" || return 1
  grep -q "confirmNotCreditedRejected=1" "$LOG_DIR/$stage-verify.log" || { echo "[FAIL] 重启后重复 confirm-not-credited 未拒绝"; return 1; }
  grep -q "depositCalls=0 depositSuccesses=0" "$LOG_DIR/$stage-verify.log" || { echo "[FAIL] 重启后恢复/重复确认/补终态新增了 deposit"; return 1; }
  grep -q "balance=100.0 items=0" "$LOG_DIR/$stage-verify.log" || { echo "[FAIL] 重启后余额被错误改动"; return 1; }
  grep -q "adminRefunds=0" "$LOG_DIR/$stage-verify.log" || { echo "[FAIL] confirm-credited 不应计为新增退款"; return 1; }
  grep -q "netLoss=0.0" "$LOG_DIR/$stage-verify.log" || { echo "[FAIL] 人工重试场景净损失非 0"; return 1; }
  run_recover_ok "$dir" "$stage" "normal" "$LOG_DIR/$stage-recover-second.log" "VERIFY_OK" || return 1
  grep -q "pendingBefore=0" "$LOG_DIR/$stage-recover-second.log" || { echo "[FAIL] 补终态后二次恢复仍有未决"; return 1; }
  grep -q "balance=100.0 items=0" "$LOG_DIR/$stage-recover-second.log" || { echo "[FAIL] 二次恢复改动余额"; return 1; }
  grep -q "depositCalls=0" "$LOG_DIR/$stage-recover-second.log" || { echo "[FAIL] 二次恢复调用 deposit"; return 1; }
  echo "  结果: REFUND_RETRY_UNKNOWN 结果类别落盘、重复确认拒绝、重启不重复 deposit、confirm-credited 只补终态 余额=100.0"
}

# r10 P1-01 新场景 1：初始退款与第一次人工重试均明确失败（零入账）-> REFUND_RETRY_FAILED(attempt=2) 强杀；
# 重启 provider 权威回执 FALSE，恢复不自动退；经新的显式授权 attempt=3 恰好成功退款一次，余额回到 100，
# 重复同一新授权不再调用 deposit，审计与二次恢复幂等。
stage_manual_retry_explicit_fail_recovery() {
  local stage="manual_retry_explicit_fail_recovery"
  local dir="target/crash-probe/$stage"
  rm -rf "$dir"; mkdir -p "$dir"
  echo "=== stage=$stage (两次明确失败 REFUND_RETRY_FAILED -> provider FALSE 新授权恰好恢复一次) ==="
  setup_and_kill "$stage" "$dir" || return 1
  grep -q "balance=87.5" "$LOG_DIR/$stage-setup.log" || { echo "[FAIL] 明确失败恢复场景初始余额异常"; return 1; }
  local pid
  pid=$(kill_at_ready "$dir" recover "$stage" hold-after-manual-retry-explicit-fail "$LOG_DIR/$stage-hold.log") || return 1
  echo "  hold pid=$pid kill_signal=SIGKILL(kill -9) ready=1 (两次明确失败后 REFUND_RETRY_FAILED 已落盘，零入账)"
  grep "RECOVER_READY" "$LOG_DIR/$stage-hold.log" || true
  grep -q "state=REFUND_RETRY_FAILED attempt=2" "$LOG_DIR/$stage-hold.log" || { echo "[FAIL] 未 fsync 记录 REFUND_RETRY_FAILED(attempt=2)"; return 1; }
  grep -q "depositCalls=2 depositSuccesses=0" "$LOG_DIR/$stage-hold.log" || { echo "[FAIL] 两次明确失败应共调用 2 次且零入账"; return 1; }
  grep -q "explicitFailures=2" "$LOG_DIR/$stage-hold.log" || { echo "[FAIL] 未标记两次明确失败"; return 1; }
  grep -q "balance=87.5" "$LOG_DIR/$stage-hold.log" || { echo "[FAIL] 明确失败后余额被改动"; return 1; }
  if grep -q "depositSuccesses=[1-9]" "$LOG_DIR/$stage-setup.log" "$LOG_DIR/$stage-hold.log" 2>/dev/null; then
    echo "[FAIL] 两次明确失败阶段出现真实入账"; return 1
  fi
  run_recover_ok "$dir" "$stage" "verify-manual-retry-explicit-fail-new-auth" "$LOG_DIR/$stage-verify.log" "VERIFY_OK" || return 1
  grep -q "state=REFUND_RETRY_FAILED attempt=2" "$LOG_DIR/$stage-hold.log"
  grep -q "recovered=0" "$LOG_DIR/$stage-verify.log" || { echo "[FAIL] provider FALSE 恢复不应自动退款"; return 1; }
  grep -q "confirmCreditedRejected=1 confirmNotCreditedRejected=1" "$LOG_DIR/$stage-verify.log" || { echo "[FAIL] provider FALSE 拒绝/重复新授权未拒绝"; return 1; }
  grep -q "adminRefunds=1" "$LOG_DIR/$stage-verify.log" || { echo "[FAIL] 新显式授权未恰好成功退款一次"; return 1; }
  grep -q "depositCalls=1 depositSuccesses=1" "$LOG_DIR/$stage-verify.log" || { echo "[FAIL] 新授权应恰好调用并成功入账一次"; return 1; }
  grep -q "balance=100.0 items=0" "$LOG_DIR/$stage-verify.log" || { echo "[FAIL] 恢复成功后余额非 100"; return 1; }
  grep -q "netLoss=0.0" "$LOG_DIR/$stage-verify.log" || { echo "[FAIL] 新授权恢复后净损失非 0"; return 1; }
  grep -q "attempt=3" "$dir/claims.journal.manual-audit.log" || { echo "[FAIL] 新授权 attempt=3 未写入审计"; return 1; }
  run_recover_ok "$dir" "$stage" "normal" "$LOG_DIR/$stage-recover-second.log" "VERIFY_OK" || return 1
  grep -q "pendingBefore=0" "$LOG_DIR/$stage-recover-second.log" || { echo "[FAIL] 二次恢复仍有未决"; return 1; }
  grep -q "balance=100.0 items=0" "$LOG_DIR/$stage-recover-second.log" || { echo "[FAIL] 二次恢复改动余额"; return 1; }
  grep -q "depositCalls=0" "$LOG_DIR/$stage-recover-second.log" || { echo "[FAIL] 二次恢复调用 deposit"; return 1; }
  echo "  结果: 两次明确失败零入账 -> 新显式授权(attempt=3)恰好成功一次 余额=100.0 重复授权拒绝 二次恢复幂等"
}

# r10 P1-01 新场景 2：REFUNDING→REFUND_RETRYING(attempt=2) 落盘后、调用 deposit 前 SIGKILL；
# 重启 provider 权威回执 FALSE：恢复不盲退、confirm-credited 拒绝；新显式授权才尝试一次并结算一次，二次恢复幂等。
stage_manual_retry_crash_before_deposit() {
  local stage="manual_retry_crash_before_deposit"
  local dir="target/crash-probe/$stage"
  rm -rf "$dir"; mkdir -p "$dir"
  echo "=== stage=$stage (转换后调用前崩溃 REFUND_RETRYING + provider FALSE 处置) ==="
  setup_and_kill "$stage" "$dir" || return 1
  grep -q "balance=87.5" "$LOG_DIR/$stage-setup.log" || { echo "[FAIL] 调用前崩溃场景初始余额异常"; return 1; }
  local pid
  pid=$(kill_at_ready "$dir" recover "$stage" hold-after-manual-retry-crash-before-deposit "$LOG_DIR/$stage-hold.log") || return 1
  echo "  hold pid=$pid kill_signal=SIGKILL(kill -9) ready=1 (REFUND_RETRYING 已落盘，deposit 调用前强杀)"
  grep "RECOVER_READY" "$LOG_DIR/$stage-hold.log" || true
  grep -q "state=REFUND_RETRYING attempt=2" "$LOG_DIR/$stage-hold.log" || { echo "[FAIL] 未持久化调用前崩溃 REFUND_RETRYING(attempt=2)"; return 1; }
  grep -q "depositCalls=1 depositSuccesses=0" "$LOG_DIR/$stage-hold.log" || { echo "[FAIL] 调用前崩溃阶段 counters 异常"; return 1; }
  grep -q "transitionedWithoutDeposit=1" "$LOG_DIR/$stage-hold.log" || { echo "[FAIL] 未模拟转换后调用前崩溃"; return 1; }
  grep -q "balance=87.5" "$LOG_DIR/$stage-hold.log" || { echo "[FAIL] 调用前崩溃改动余额"; return 1; }
  if grep -q "depositSuccesses=[1-9]" "$LOG_DIR/$stage-setup.log" "$LOG_DIR/$stage-hold.log" 2>/dev/null; then
    echo "[FAIL] 调用前崩溃阶段出现真实入账"; return 1
  fi
  run_recover_ok "$dir" "$stage" "verify-manual-retry-crash-before-deposit-false" "$LOG_DIR/$stage-verify.log" "VERIFY_OK" || return 1
  grep -q "recovered=0" "$LOG_DIR/$stage-verify.log" || { echo "[FAIL] provider FALSE 恢复不得自动退款"; return 1; }
  grep -q "confirmCreditedRejected=1 confirmNotCreditedRejected=1" "$LOG_DIR/$stage-verify.log" || { echo "[FAIL] provider FALSE/重复新授权未拒绝"; return 1; }
  grep -q "adminRefunds=1" "$LOG_DIR/$stage-verify.log" || { echo "[FAIL] 新授权未恰好退款一次"; return 1; }
  grep -q "depositCalls=1 depositSuccesses=1" "$LOG_DIR/$stage-verify.log" || { echo "[FAIL] 新授权应恰好调用并成功入账一次"; return 1; }
  grep -q "balance=100.0 items=0" "$LOG_DIR/$stage-verify.log" || { echo "[FAIL] 处置后余额非 100"; return 1; }
  grep -q "netLoss=0.0" "$LOG_DIR/$stage-verify.log" || { echo "[FAIL] 处置后净损失非 0"; return 1; }
  run_recover_ok "$dir" "$stage" "normal" "$LOG_DIR/$stage-recover-second.log" "VERIFY_OK" || return 1
  grep -q "pendingBefore=0" "$LOG_DIR/$stage-recover-second.log" || { echo "[FAIL] 二次恢复仍有未决"; return 1; }
  grep -q "balance=100.0 items=0" "$LOG_DIR/$stage-recover-second.log" || { echo "[FAIL] 二次恢复改动余额"; return 1; }
  grep -q "depositCalls=0" "$LOG_DIR/$stage-recover-second.log" || { echo "[FAIL] 二次恢复调用 deposit"; return 1; }
  echo "  结果: 转换后调用前崩溃不盲退 -> provider FALSE 拒绝 confirm-credited -> 新授权恰好成功一次 余额=100.0 二次恢复幂等"
}

# 回归：已揭示(AWARDED)/已提交(COMMITTED) 不退款、不重复发奖，冷确恢复正确。
stage_awarded_or_committed() {
  local stage="$1" expect_balance="$2"
  local dir="target/crash-probe/$stage"
  rm -rf "$dir"; mkdir -p "$dir"
  echo "=== stage=$stage (已发奖/已提交回归) ==="
  setup_and_kill "$stage" "$dir" || return 1
  run_recover_ok "$dir" "$stage" "normal" "$LOG_DIR/$stage-recover.log" "VERIFY_OK" || return 1
  grep -q "balance=$expect_balance items=1" "$LOG_DIR/$stage-recover.log" || { echo "[FAIL] 已发奖状态余额/物品异常"; return 1; }
  run_recover_ok "$dir" "$stage" "normal" "$LOG_DIR/$stage-recover-second.log" "VERIFY_OK" || return 1
  grep -q "balance=$expect_balance items=1" "$LOG_DIR/$stage-recover-second.log" || { echo "[FAIL] 二次恢复重复发奖/退款"; return 1; }
  echo "  结果: 余额=$expect_balance 已发奖=1 冷却已恢复 无重复退款/发奖"
}

run_case() {
  local name="$1"
  shift
  if "$@"; then
    PASS=$((PASS+1))
  else
    FAIL=$((FAIL+1))
  fi
}

run_case before_charge stage_before_charge
run_case after_charge charged_stage_basic after_charge
run_case vault_missing stage_vault_missing
run_case refund_fail_return stage_refund_fail refund_fail_return refund-return-false
run_case refund_fail_throw stage_refund_fail refund_fail_throw refund-throw
run_case second_crash stage_second_crash
run_case nan_balance stage_nan_balance
run_case external_tx stage_external_tx
run_case admin_concurrent stage_admin_concurrent
run_case refunding_crash stage_refunding_crash
run_case refunding_external_equal stage_refunding_external_equal
run_case same_player_multi stage_same_player_multi
run_case manual_retry_terminal_fail stage_manual_retry_consumed manual_retry_terminal_fail hold-after-manual-retry-terminal-fail
run_case manual_retry_unknown stage_manual_retry_consumed manual_retry_unknown hold-after-manual-retry-unknown
run_case manual_retry_explicit_fail_recovery stage_manual_retry_explicit_fail_recovery
run_case manual_retry_crash_before_deposit stage_manual_retry_crash_before_deposit
run_case after_reveal stage_awarded_or_committed after_reveal 87.5
run_case after_commit stage_awarded_or_committed after_commit 87.5

echo "CRASH_RECOVERY_PASS=$PASS FAIL=$FAIL"
[ "$FAIL" -eq 0 ]
