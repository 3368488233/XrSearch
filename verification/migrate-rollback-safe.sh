#!/usr/bin/env bash
# 显式回滚迁移（r8/r9/r10）：仅当 WAL 中不存在未决 REFUNDING/REFUND_RETRYING/REFUND_RETRY_FAILED/REFUND_RETRY_UNKNOWN、
# 不存在需保留的 9 列记录、且存在最终状态为 REFUNDED 的记录时，
# 将这些 operationId 的全部原始 WAL 行原样归档到 <journal>.refunded-audit，并从活动 WAL 移除，
# 避免旧版本解析器忽略 REFUNDED 行后保留/重写历史 PAID 行并再次自动退款。
# 不把 REFUNDED 伪造成 ROLLED_BACK 或其他状态；原退款审计保留在 sidecar 中可追溯。
# 用法: bash verification/migrate-rollback-safe.sh [claims.journal 路径]
set -euo pipefail
JOURNAL="${1:-plugins/XrSearch/claims.journal}"

if [ ! -f "$JOURNAL" ]; then
  echo "[OK] 未找到领奖 WAL（$JOURNAL），无需迁移。"
  exit 0
fi

python3 - "$JOURNAL" <<'PY'
import os
import shutil
import sys
import tempfile
import time

journal = sys.argv[1]
with open(journal, "r", encoding="utf-8") as handle:
    raw_lines = handle.read().splitlines(keepends=True)

latest = {}
seen_refund = {}
wide_ops = {}
REFUND_STATES = ("REFUNDING", "REFUND_RETRYING", "REFUND_RETRY_FAILED", "REFUND_RETRY_UNKNOWN", "REFUNDED")
PENDING_REFUND_STATES = ("REFUNDING", "REFUND_RETRYING", "REFUND_RETRY_FAILED", "REFUND_RETRY_UNKNOWN")
for line in raw_lines:
    parts = line.rstrip("\r\n").split("\t")
    if len(parts) > 8:
        wide_ops[parts[0]] = len(parts)
    if len(parts) < 6:
        continue
    op, state = parts[0], parts[5]
    if state in REFUND_STATES:
        seen_refund[op] = state
    latest[op] = state

pending_refund = sorted(op for op, state in seen_refund.items()
                       if state in PENDING_REFUND_STATES)
if pending_refund:
    print("[FAIL] 仍存在未决 REFUNDING/REFUND_RETRYING/REFUND_RETRY_FAILED/REFUND_RETRY_UNKNOWN，禁止迁移/回滚；请先在当前版本完成退款核对、provider 回执或显式新授权/独立人工核对：")
    for op in pending_refund:
        print("  op=" + op + " state=" + seen_refund[op])
    sys.exit(1)

# 任何出现退款链状态但最终不是 REFUNDED 的操作也保守拒绝迁移。
unexpected = sorted(op for op, state in seen_refund.items() if latest.get(op) != "REFUNDED")
if unexpected:
    print("[FAIL] 存在无法安全归档的退款链记录：")
    for op in unexpected:
        print("  op=" + op + " latest=" + str(latest.get(op)))
    sys.exit(1)

migrate_ops = set(seen_refund)
blocking_wide = sorted(op for op in wide_ops if op not in migrate_ops)
if blocking_wide:
    print("[FAIL] 存在不属于待归档 REFUNDED 记录的 9+ 列记录，旧版本二进制无法解析，禁止迁移/回滚：")
    for op in blocking_wide:
        print("  op=" + op + " columns=" + str(wide_ops[op]))
    sys.exit(1)
if not migrate_ops:
    print("[OK] 没有需要迁移的 REFUNDED 操作；当前 WAL 无需改动。")
    sys.exit(0)

stamp = time.strftime("%Y%m%dT%H%M%S", time.gmtime())
backup = journal + ".rollback-backup-" + stamp
if os.path.exists(backup):
    backup = backup + "-" + str(int(time.time() * 1000) % 100000)
shutil.copy2(journal, backup)

kept = []
archived = []
for line in raw_lines:
    parts = line.rstrip("\r\n").split("\t")
    op = parts[0] if parts else ""
    if op in migrate_ops:
        archived.append(line if line.endswith("\n") else line + "\n")
    else:
        kept.append(line)

audit = journal + ".refunded-audit"
with open(audit, "a", encoding="utf-8") as handle:
    handle.write("# XrSearch rollback migration %s ops=%s backup=%s\n"
                 % (stamp, ",".join(sorted(migrate_ops)), os.path.basename(backup)))
    for line in archived:
        handle.write(line)

parent = os.path.dirname(os.path.abspath(journal))
fd, temp_path = tempfile.mkstemp(prefix=os.path.basename(journal) + ".migrate-", dir=parent)
try:
    with os.fdopen(fd, "w", encoding="utf-8") as handle:
        handle.writelines(kept)
        handle.flush()
        os.fsync(handle.fileno())
    os.replace(temp_path, journal)
finally:
    if os.path.exists(temp_path):
        os.unlink(temp_path)

print("[OK] 已显式迁移 %d 个 REFUNDED 操作（移除活动 WAL %d 行，归档 %d 行）。"
      % (len(migrate_ops), len(archived), len(archived)))
print("  backup=%s" % backup)
print("  audit=%s" % audit)
print("  active_wal_lines=%d (未写入 ROLLED_BACK，不伪造终态)" % len(kept))
PY
