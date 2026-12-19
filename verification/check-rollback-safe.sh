#!/usr/bin/env bash
# 回滚前安全检查（r8/r9/r10 fail-closed）：旧版本二进制不认识 REFUNDING / REFUND_RETRYING /
# REFUND_RETRY_FAILED / REFUND_RETRY_UNKNOWN / REFUNDED 状态，也不认识 r10 第 9 列 refundAttempt。
# 旧版解析器遇到未知状态会跳过该行并保留此前同 operationId 的 PAID，随后 compact 将 PAID
# 重写回文件，恢复时可能再次调用 Vault.deposit。因此当前 WAL 只要含任一
# REFUNDING/REFUND_RETRYING/REFUNDED 状态，均禁止直接回滚；必须停服备份、在当前版本处置
# 未决记录（REFUND_RETRY_FAILED/UNKNOWN/RETRYING 只能按 provider 回执或带审计的新授权/独立人工核对推进，
# 不得直接回滚/迁移）并执行显式迁移后再回滚。含任何 9 列（>8 列）记录也一律阻断。
# 用法: bash verification/check-rollback-safe.sh [claims.journal 路径]
# 默认路径: plugins/XrSearch/claims.journal（YAML 与 SQL 模式都使用该领奖 WAL 文件）。
# 退出码: 0 不含任一退款链状态且无 9 列记录；1 含任一退款链状态或 >8 列记录，fail-closed 禁止直接回滚。
set -euo pipefail
JOURNAL="${1:-plugins/XrSearch/claims.journal}"

if [ ! -f "$JOURNAL" ]; then
  echo "[OK] 未找到领奖 WAL（$JOURNAL），没有 REFUNDING/REFUND_RETRYING/REFUND_RETRY_FAILED/REFUND_RETRY_UNKNOWN/REFUNDED 或 9 列记录，可以回滚。"
  exit 0
fi

TMP_LIST="$(mktemp "${TMPDIR:-/tmp}/xrs-rollback-safe.XXXXXX")"
trap 'rm -f "$TMP_LIST"' EXIT

# WAL 为追加式：同一 operationId 可能出现多行。只要出现退款链状态，就无法保证旧二进制
# 解析结果与当前语义一致，因此按 operationId 汇总是否出现 REFUNDING/REFUND_RETRYING/REFUNDED
# 并 fail-closed。
RESULT="$(awk -F'\t' '
  NF > 8 {
    wide[$1] = NF;
  }
  NF >= 6 {
    op = $1; st = $6;
    if (st == "REFUNDING" || st == "REFUND_RETRYING" || st == "REFUND_RETRY_FAILED" || st == "REFUND_RETRY_UNKNOWN" || st == "REFUNDED") {
      seen[op] = st;
    } else if (!(op in seen)) {
      other[op] = st;
    }
  }
  END {
    refunding = 0; retrying = 0; retryFailed = 0; retryUnknown = 0; refunded = 0;
    pending = 0; wideCount = 0;
    for (op in seen) {
      if (seen[op] == "REFUNDING") refunding++;
      else if (seen[op] == "REFUND_RETRYING") retrying++;
      else if (seen[op] == "REFUND_RETRY_FAILED") retryFailed++;
      else if (seen[op] == "REFUND_RETRY_UNKNOWN") retryUnknown++;
      else refunded++;
      print op "\t" seen[op] > "/dev/stderr";
    }
    for (op in wide) {
      wideCount++;
      print op "\tWIDE_COLUMNS=" wide[op] > "/dev/stderr";
    }
    for (op in other) {
      if (other[op] != "COMMITTED" && other[op] != "ROLLED_BACK") pending++;
    }
    printf "%d %d %d %d %d %d %d\n", refunding, retrying, retryFailed, retryUnknown, refunded, wideCount, pending;
  }
' "$JOURNAL" 2>"$TMP_LIST")"
read -r REFUNDING RETRYING RETRY_FAILED RETRY_UNKNOWN REFUNDED WIDE PENDING <<< "$RESULT"

if [ "${REFUNDING:-0}" -gt 0 ] || [ "${RETRYING:-0}" -gt 0 ] || [ "${RETRY_FAILED:-0}" -gt 0 ] \
    || [ "${RETRY_UNKNOWN:-0}" -gt 0 ] || [ "${REFUNDED:-0}" -gt 0 ] || [ "${WIDE:-0}" -gt 0 ]; then
  echo "[FAIL] 当前 WAL 含 REFUNDING=${REFUNDING:-0} / REFUND_RETRYING=${RETRYING:-0} / REFUND_RETRY_FAILED=${RETRY_FAILED:-0} / REFUND_RETRY_UNKNOWN=${RETRY_UNKNOWN:-0} / REFUNDED=${REFUNDED:-0} 条退款链记录，以及超出旧版 8 列解析范围的 9+ 列记录=${WIDE:-0} 条，超出旧版本二进制解析范围："
  sed 's/^/  op=/' "$TMP_LIST" || true
  echo "  旧版解析器（State.valueOf / 6..8 列校验）会忽略未知状态/9 列行并可能保留先前 PAID 行，compact 后重写 PAID，恢复时可能再次调用 Vault.deposit。"
  echo "  禁止直接回滚。处置步骤："
  echo "  1) 先停服并备份: cp '$JOURNAL' '$JOURNAL.bak'"
  echo "  2) 在当前版本运行 /xrs claims list 处置所有未决 REFUNDING/REFUND_RETRYING/REFUND_RETRY_FAILED/REFUND_RETRY_UNKNOWN"
  echo "     （REFUND_RETRY_FAILED 可经新的显式授权 confirm-not-credited；REFUND_RETRYING/UNKNOWN 需 provider 回执或独立核对 confirm-attempt-failed 后再新授权；已入账只能 confirm-credited 补终态）。"
  echo "  3) 确认无未决退款链状态且无其他 9 列记录后执行显式迁移（仅归档 REFUNDED 退款链，不伪造 ROLLED_BACK）:"
  echo "     bash verification/migrate-rollback-safe.sh '$JOURNAL'"
  echo "  4) 用旧版真实解析器验证 pendingClaims 为空、恢复不调用 deposit、文件不再出现 PAID；可执行:"
  echo "     bash verification/rollback-compat-test.sh"
  exit 1
fi

echo "[OK] 当前 WAL 不含 REFUNDING/REFUND_RETRYING/REFUND_RETRY_FAILED/REFUND_RETRY_UNKNOWN/REFUNDED 状态及 9 列记录（其他未决=$PENDING），旧版本二进制可解析这些记录。"
if [ "${PENDING:-0}" -gt 0 ]; then
  echo "[NOTE] 仍有 $PENDING 条其他未决领奖记录（WITHDRAWING/PAID/AWARDED 等）：建议先在当前版本完成恢复/对账，再回滚。"
fi
echo "备份命令: cp '$JOURNAL' '$JOURNAL.bak'"
exit 0
