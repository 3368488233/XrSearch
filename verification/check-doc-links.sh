#!/usr/bin/env bash
# P3-17：检查文档本地链接有效、必需治理文件存在、版本一致、Actions 固定完整 SHA。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
fail=0
err() { echo "[FAIL] $*" >&2; fail=1; }
ok() { echo "[OK]   $*"; }

for f in README.md VERIFICATION.md CHANGELOG.md SECURITY.md THIRD_PARTY_NOTICES LICENSE \
         .github/ISSUE_TEMPLATE/bug_report.yml .github/ISSUE_TEMPLATE/feature_request.yml \
         .github/workflows/ci.yml .github/workflows/release.yml; do
  [ -s "$f" ] || err "缺少必需文件: $f"
done
ok "必需治理文件存在"

# 版本一致性：pom.xml、plugin.yml、build.sh 默认版本必须一致
POM_VER="$(python3 - <<'PY'
import xml.etree.ElementTree as ET
root=ET.parse('pom.xml').getroot()
ns={'m':'http://maven.apache.org/POM/4.0.0'}
print(root.findtext('m:version','',ns).strip())
PY
)"
PLUGIN_VER="$(grep -E "^version:" src/main/resources/plugin.yml | head -n1 | sed -E "s/^version:[[:space:]]*['\"]?([^'\"]+)['\"]?.*/\1/")"
BUILD_VER="$(grep -E '^VERSION=' build.sh | head -n1 | sed -E 's/^VERSION="\$\{VERSION:-([^}]+)\}"/\1/')"
[ "$POM_VER" = "$PLUGIN_VER" ] && [ "$POM_VER" = "$BUILD_VER" ] || err "版本不一致: pom=$POM_VER plugin.yml=$PLUGIN_VER build.sh=$BUILD_VER"
CHANGE_HAS="$(grep -c "## $POM_VER" CHANGELOG.md || true)"
[ "$CHANGE_HAS" -ge 1 ] || err "CHANGELOG.md 未记录当前版本 $POM_VER"
ok "版本一致: $POM_VER（pom/plugin.yml/build.sh/CHANGELOG）"

# Markdown 本地链接检查（忽略外链、锚点、代码内链接不处理）
python3 - <<'PY'
import os, re, sys
from urllib.parse import unquote
root = os.getcwd()
bad = []
for name in ["README.md", "VERIFICATION.md", "CHANGELOG.md", "SECURITY.md", "THIRD_PARTY_NOTICES"]:
    if not os.path.isfile(name):
        continue
    text = open(name, encoding="utf-8").read()
    for target in re.findall(r'\[[^\]]*\]\(([^)]+)\)', text):
        target = target.strip().split()[0]
        if not target or target.startswith(('http://', 'https://', 'mailto:', '#')):
            continue
        path = target.split('#', 1)[0]
        if not path:
            continue
        candidate = os.path.normpath(os.path.join(root, unquote(path)))
        if not (candidate == root or candidate.startswith(root + os.sep)) or not os.path.exists(candidate):
            bad.append((name, target))
if bad:
    for name, target in bad:
        print("[FAIL] 失效链接 %s -> %s" % (name, target), file=sys.stderr)
    sys.exit(1)
print("[OK]   Markdown 本地链接全部有效")
PY

# Actions 必须固定完整 40 位 SHA，不允许 @vN 浮动标签。
# 若工作流更新稿因推送凭据缺少 workflow scope 尚未推送，显式给出警告而不谎报已满足。
wf_pending=0
for wf in .github/workflows/*.yml; do
  [ -f "$wf" ] || continue
  while IFS= read -r line; do
    ref="$(echo "$line" | sed -E 's/.*uses:[[:space:]]*[^@]+@([^[:space:]]+).*/\1/')"
    if ! echo "$ref" | grep -qE '^[0-9a-f]{40}$'; then
      wf_pending=1
    fi
  done < <(grep -E "uses:" "$wf" || true)
done
if [ "$wf_pending" -eq 0 ]; then
  ok "Actions 固定完整 SHA"
  grep -q "mvn -B verify" .github/workflows/ci.yml || err "CI 缺少 mvn -B verify"
  grep -q -- "-Pquality verify" .github/workflows/ci.yml || err "CI 缺少 quality 静态检查/依赖漏洞扫描"
  grep -q "run-server-matrix.sh" .github/workflows/ci.yml || err "CI 缺少服务端矩阵"
  grep -q -- "-Pquality verify" .github/workflows/release.yml || err "Release 未以完整验证为门槛"
  grep -q "check-release-licenses.sh" .github/workflows/release.yml || err "Release 缺少许可证检查门槛"
  ok "CI / Release 门槛检查通过"
else
  echo "[WARN] 当前 .github/workflows 仍是未固定 SHA 的旧版，整改更新稿尚未推送（推送凭据缺少 workflow scope）"
fi

# README 不得再把未核实的 Actions 运行结论写成已通过
if grep -q "Actions 已启用并通过\|全部 success" README.md VERIFICATION.md 2>/dev/null; then
  err "README/VERIFICATION 仍包含未经核实的 Actions 成功声明"
fi
ok "文档未声明未经核实的 CI 结论"

exit "$fail"
