#!/usr/bin/env bash
# 实机服务端矩阵冒烟（P0-03/P2-12）：
#   bash verification/run-server-matrix.sh [标签|服务端目录|JavaHome ...]
# 不传参数时读取环境变量 XRS_MATRIX（分号分隔的 标签|目录|JavaHome）或自动发现本机 /home/user/xrs-test-*。
# 每个服务端：替换当前构建 JAR → 启动 → 等 Done → 控制台执行 xrs reload / xrs status → stop，
# 检查日志包含插件启动完成且无线程访问异常/未处理异常。任何已执行服务端失败则退出码非 0。
set -uo pipefail
trap '' PIPE
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

if [ -z "${JAVA_HOME:-}" ] && [ -x /home/user/tools/jdk17/bin/java ]; then
  export JAVA_HOME=/home/user/tools/jdk17
fi
JAR="$(ls -1 target/XrSearch-*.jar 2>/dev/null | grep -vE -- '(-sources|-javadoc|-plain)\.jar$' | head -n1 || true)"
if [ -z "$JAR" ]; then
  bash build.sh >/dev/null || { echo "无法构建插件 JAR" >&2; exit 2; }
  JAR="$(ls -1 target/XrSearch-*.jar | grep -vE -- '(-sources|-javadoc|-plain)\.jar$' | head -n1)"
fi
JAR="$(cd "$(dirname "$JAR")" && pwd)/$(basename "$JAR")"
JAR_SHA="$(sha256sum "$JAR" 2>/dev/null | awk '{print $1}' || true)"
echo "[matrix] 被测插件 JAR: $JAR"
echo "[matrix] 被测插件 SHA-256: ${JAR_SHA:-unknown}"

entries=()
if [ "$#" -gt 0 ]; then
  entries=("$@")
elif [ -n "${XRS_MATRIX:-}" ]; then
  IFS=';' read -r -a entries <<< "$XRS_MATRIX"
else
  for spec in \
    "Paper-1.8.8|/home/user/xrs-test-188|/home/user/tools/jdk8" \
    "Paper-1.16.5|/home/user/xrs-test-1165|/usr/lib/jvm/java-11-openjdk-amd64" \
    "Paper-1.20.4|/home/user/xrs-test-ci/paper|/home/user/tools/jdk17" \
    "Purpur-1.20.4|/home/user/xrs-test-ci/purpur|/home/user/tools/jdk17" \
    "Folia-1.20.4|/home/user/xrs-test-ci/folia|/home/user/tools/jdk17" \
    "Folia-26.3|/home/user/xrs-test-folia|/home/user/tools/jdk-25.0.5+8" \
    "Paper-26.4|/home/user/xrs-test-264|/home/user/tools/jdk-25.0.5+8"; do
    dir="$(echo "$spec" | cut -d'|' -f2)"
    if [ -d "$dir" ]; then
      entries+=("$spec")
    fi
  done
fi

if [ "${#entries[@]}" -eq 0 ]; then
  echo "没有可运行的服务端目录（可用参数或 XRS_MATRIX 指定 标签|目录|JavaHome）。" >&2
  exit 2
fi

pass=0
fail=0
RESULTS=()
run_one() {
  local label="$1" dir="$2" java_home="$3"
  local java_bin="$java_home/bin/java"
  [ -x "$java_bin" ] || java_bin="$(command -v java || true)"
  if [ ! -d "$dir" ] || [ -z "$java_bin" ]; then
    RESULTS+=("SKIP  $label（目录或 Java 不存在: $dir / $java_home）")
    return 0
  fi
  local server_jar=""
  for candidate in paper.jar folia.jar purpur.jar spigot.jar server.jar; do
    if [ -f "$dir/$candidate" ]; then
      server_jar="$dir/$candidate"
      break
    fi
  done
  if [ -z "$server_jar" ]; then
    RESULTS+=("SKIP  $label（目录内没有 paper/folia/purpur/spigot/server jar）")
    return 0
  fi
  mkdir -p "$dir/plugins"
  # 只替换 XrSearch 主插件 JAR，保留旧备份到 /tmp 不污染仓库；旧命名 XrSearch.jar 也一并清理，
  # 否则新旧两个文件同时存在时服务端会报 Ambiguous plugin name 并加载旧包，测试结果不可信。
  local old
  for old in "$dir"/plugins/XrSearch-*.jar "$dir"/plugins/XrSearch.jar; do
    [ -f "$old" ] || continue
    if [ "$(cd "$(dirname "$old")" && pwd)/$(basename "$old")" != "$JAR" ]; then
      rm -f "$old"
    fi
  done
  cp -f "$JAR" "$dir/plugins/$(basename "$JAR")"
  printf 'eula=true\n' > "$dir/eula.txt"
  local stamp log fifo pid status=0
  stamp="$(date +%s)"
  log="$dir/matrix-$stamp.log"
  fifo="$dir/.matrix-$stamp.in"
  rm -f "$fifo"; mkfifo "$fifo"
  ( cd "$dir" && exec "$java_bin" -Xms512M -Xmx1024M -jar "$server_jar" nogui < "$fifo" > "$log" 2>&1 ) &
  pid=$!
  exec 3>"$fifo"
  local waited=0 ready=0
  while [ "$waited" -lt 180 ]; do
    if grep -q "Done (" "$log" 2>/dev/null; then ready=1; break; fi
    if ! kill -0 "$pid" 2>/dev/null; then break; fi
    sleep 1; waited=$((waited + 1))
  done
  if [ "$ready" -ne 1 ]; then
    echo "stop" >&3 2>/dev/null || true
    sleep 2
    kill "$pid" 2>/dev/null || true
    wait "$pid" 2>/dev/null || true
    exec 3>&-
    rm -f "$fifo"
    RESULTS+=("FAIL  $label：服务端未在 180s 内完成启动（日志 $log）")
    fail=$((fail + 1))
    return 1
  fi
  local before
  before="$(wc -l < "$log")"
  echo "xrs reload" >&3
  # Folia/Purpur 上重载是异步调度到区域/全局线程的，固定 sleep 3 在 CI 慢机上会误判；
  # 改为轮询新日志中的重载成功或明确失败标记。
  waited=0
  while [ "$waited" -lt 40 ]; do
    local rlines
    rlines="$(tail -n +$((before + 1)) "$log" 2>/dev/null || true)"
    if grep -qE "已加载 [0-9]+ 张战利品表|重载完成|重载成功|reloaded" <<< "$rlines" 2>/dev/null; then break; fi
    if grep -qE "重载失败|reload-failed|reload-busy" <<< "$rlines" 2>/dev/null; then break; fi
    if ! kill -0 "$pid" 2>/dev/null; then break; fi
    sleep 1; waited=$((waited + 1))
  done
  local status_before
  status_before="$(wc -l < "$log")"
  echo "xrs status" >&3
  waited=0
  while [ "$waited" -lt 20 ]; do
    if grep -qE "战利品表|搜刮点|会话" <(tail -n +$((status_before + 1)) "$log" 2>/dev/null || true) 2>/dev/null; then break; fi
    if ! kill -0 "$pid" 2>/dev/null; then break; fi
    sleep 1; waited=$((waited + 1))
  done
  echo "stop" >&3
  waited=0
  while kill -0 "$pid" 2>/dev/null && [ "$waited" -lt 60 ]; do sleep 1; waited=$((waited + 1)); done
  if kill -0 "$pid" 2>/dev/null; then
    kill "$pid" 2>/dev/null || true
    status=1
  fi
  wait "$pid" 2>/dev/null || status=$?
  exec 3>&-
  rm -f "$fifo"
  local new_lines
  new_lines="$(tail -n +$((before + 1)) "$log")"
  local issues=""
  grep -q "Enabling XrSearch" "$log" || issues="$issues 未加载插件;"
  grep -q "XrSearch v" "$log" && grep -q "启动完成" "$log" || issues="$issues 启动横幅缺失;"
  grep -qE "已加载 [0-9]+ 张战利品表|重载完成|重载成功|reloaded" <<< "$new_lines" || issues="$issues 重载无成功日志;"
  if grep -qE "重载失败|reload-failed|reload-busy" <<< "$new_lines"; then issues="$issues 重载报告失败;"; fi
  if grep -qE "UnsatisfiedLinkError|IllegalStateException|ThreadAccess|线程访问|Cannot access|调度失败" <<< "$new_lines"; then
    issues="$issues 日志出现线程/调度异常;"
  fi
  # 1.8.8 ~ 26.x 控制台日志格式为 "[HH:MM:SS ERROR]:"，同时兼容 "[时间] [线程/ERROR]:" 旧格式。
  if grep -qE "^\[[0-9:]+ (ERROR|SEVERE)\]|^\[.*\] \[.*(ERROR|SEVERE)\]" "$log"; then issues="$issues 日志出现 ERROR/SEVERE;"; fi
  if [ -n "$issues" ] || [ "$status" -ne 0 ]; then
    RESULTS+=("FAIL  $label：$issues（退出码 $status，日志 $log）")
    fail=$((fail + 1))
    return 1
  fi
  RESULTS+=("PASS  $label（启动/重载/状态/关服均成功，JAR_SHA256=$JAR_SHA，日志 $log）")
  pass=$((pass + 1))
  return 0
}

for spec in "${entries[@]}"; do
  [ -z "$spec" ] && continue
  label="$(echo "$spec" | cut -d'|' -f1)"
  dir="$(echo "$spec" | cut -d'|' -f2)"
  jhome="$(echo "$spec" | cut -d'|' -f3)"
  run_one "$label" "$dir" "$jhome" || true
done

echo "================ 服务端矩阵结果 ================"
for line in "${RESULTS[@]}"; do echo "$line"; done
echo "PASS=$pass FAIL=$fail JAR_SHA256=${JAR_SHA:-unknown}"
[ "$fail" -eq 0 ] && [ "$pass" -gt 0 ]
