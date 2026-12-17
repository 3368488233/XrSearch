#!/usr/bin/env bash
# 检查 release JAR（build.sh 与 Maven 两种构建）都内嵌根 LICENSE、THIRD_PARTY_NOTICES
# 以及 H2 / MySQL Connector/J 许可文本，且文件非空可读。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

required=(
  "LICENSE"
  "THIRD_PARTY_NOTICES"
  "licenses/LICENSE-H2.txt"
  "licenses/LICENSE-MYSQL-CONNECTOR-J.txt"
)

check_jar() {
  local label="$1" jar="$2"
  if [ ! -f "$jar" ]; then
    echo "缺少发布 JAR [$label]: $jar" >&2
    return 1
  fi
  local tmp
  tmp="$(mktemp -d)"
  unzip -qq "$jar" -d "$tmp"
  for entry in "${required[@]}"; do
    if [ ! -s "$tmp/$entry" ]; then
      rm -rf "$tmp"
      echo "JAR [$label] $jar 缺少或为空: $entry" >&2
      return 1
    fi
    if ! grep -qiE "license|许可|copyright|general public" "$tmp/$entry"; then
      rm -rf "$tmp"
      echo "JAR [$label] $jar 的 $entry 不含许可内容" >&2
      return 1
    fi
  done
  # 内嵌驱动本身也必须随发布 JAR 一起存在且可读
  if [ ! -s "$tmp/lib/h2.jar" ] || [ ! -s "$tmp/lib/mysql-connector-j-8.4.0.jar" ]; then
    rm -rf "$tmp"
    echo "JAR [$label] $jar 缺少内嵌驱动 jar" >&2
    return 1
  fi
  echo "OK  [$label] $jar"
  rm -rf "$tmp"
}

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

# 1) build.sh 构建（离线可用的主发布方式）
bash build.sh >/dev/null
BUILD_JAR="$(ls -1 target/XrSearch-*.jar | grep -vE -- '(-sources|-javadoc|-plain)\.jar$' | head -n1)"
cp "$BUILD_JAR" "$WORK/build-sh.jar"
check_jar "build.sh" "$WORK/build-sh.jar"

# 2) Maven 构建（CI/verify 使用的构建方式）；跳过测试以只验证打包内容
mvn -B -q -DskipTests package
MAVEN_JAR="$(ls -1 target/XrSearch-*.jar | grep -vE -- '(-sources|-javadoc|-plain)\.jar$' | head -n1)"
cp "$MAVEN_JAR" "$WORK/maven.jar"
check_jar "maven" "$WORK/maven.jar"

# 两个 JAR 的必要许可文本字节必须一致
for entry in "${required[@]}"; do
  if ! unzip -p "$WORK/build-sh.jar" "$entry" | cmp -s - <(unzip -p "$WORK/maven.jar" "$entry"); then
    echo "两种构建的 $entry 内容不一致" >&2
    exit 1
  fi
done
echo "许可证内嵌检查通过（build.sh 与 Maven 两种构建，共 ${#required[@]} 份许可文本）。"
