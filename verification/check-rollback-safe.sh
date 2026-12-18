#!/usr/bin/env bash
# 回滚前安全检查（r7）：旧版本不认识 REFUNDING / REFUNDED 状态，解析到未知状态会跳过该行。
# 用法: bash verification/check-rollback-safe.sh [claims.journal 路径]
# 默认路径: plugins/XrSearch/claims.journal（YAML 与 SQL 模式都使用该领奖 WAL 文件）。
# 退出码: 0 可安全回滚（不存在最新状态为 REFUNDING 的记录）；1 存在未决 REFUNDING，禁止回滚。
set -euo pipefail
JOURNAL="${1:-plugins/XrSearch/claims.journal}"

if [ ! -f "$JOURNAL" ]; then
  echo "[OK] 未找到领奖 WAL（$JOURNAL），没有 REFUNDING/REFUNDED 记录，可以回滚。"
  exit 0
fi

# WAL 为追加式：同一 operationId 可能出现多行，只取每个 operationId 的最后一条状态。
# 列格式: 1=operationId 2=owner 3=pointKey 4=lootTime 5=cost 6=state 7=balanceBefore 8=balanceBeforeRefund
RESULT="$(awk -F'\t' '
  NF >= 6 {
    op = $1; st = $6;
    if (st ~ /^(BEGIN|WITHDRAWING|PAID|AWARDED|COMMITTED|ROLLED_BACK|REFUNDING|REFUNDED)$/) {
      latest[op] = st;
    }
  }
  END {
    refunding = 0; refunded = 0; pending = 0;
    for (op in latest) {
      if (latest[op] == "REFUNDING") { refunding++; print op > "/dev/stderr" }
      else if (latest[op] == "REFUNDED") refunded++;
      else if (latest[op] != "COMMITTED" && latest[op] != "ROLLED_BACK") pending++;
    }
    printf "%d %d %d\n", refunding, refunded, pending;
  }
' "$JOURNAL" 2>/tmp/xrs-rollback-refunding.$$)"
read -r REFUNDING REFUNDED PENDING <<< "$RESULT"

if [ "${REFUNDING:-0}" -gt 0 ]; then
  echo "[FAIL] 发现 $REFUNDING 条最新状态为 REFUNDING 的记录，禁止直接回滚到旧版本："
  sed 's/^/  op=/' /tmp/xrs-rollback-refunding.$$ || true
  rm -f /tmp/xrs-rollback-refunding.$$
  echo "请先在当前版本用 /xrs claims list 查看，并以 /xrs claims refund <operationId> 或人工核对处理（REFUNDING 只能核对，不可 writeoff）。"
  echo "并先备份: cp '$JOURNAL' '$JOURNAL.bak'"
  exit 1
fi
rm -f /tmp/xrs-rollback-refunding.$$

echo "[OK] 最新状态中无 REFUNDING（REFUNDED=$REFUNDED，其他未决=$PENDING）。"
if [ "${REFUNDED:-0}" -gt 0 ]; then
  echo "[NOTE] 存在 $REFUNDED 条已终态 REFUNDED：回滚后旧版本会忽略这些行（不会再次退款）；回滚前请先备份 WAL。"
fi
if [ "${PENDING:-0}" -gt 0 ]; then
  echo "[NOTE] 仍有 $PENDING 条其他未决领奖记录（WITHDRAWING/PAID/AWARDED 等）：建议先在当前版本完成恢复/对账，再回滚。"
fi
echo "备份命令: cp '$JOURNAL' '$JOURNAL.bak'"
exit 0