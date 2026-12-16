#!/bin/bash
# 编译并打包 XrSearch（解压到任意目录后均可直接运行）
#
# 依赖 jar 不再提交进 Git：首次构建时自动下载到 lib/ 并做 SHA-256 校验；
# 已存在且校验通过时不再联网，因此内网环境可提前放好 lib/ 后完全离线构建。
# 只准备依赖不编译：./build.sh --libs-only
set -e

BASE="$(cd "$(dirname "$0")" && pwd)"
cd "$BASE"
VERSION="${VERSION:-1.5.42}"

LIB_DIR="$BASE/lib"
SPIGOT_NAME="spigot-api-1.8.8-R0.1-20160221.082514-43-shaded.jar"
SPIGOT_SHA="2e192832b9ddb70d89b376559282969371d9b062110d5b93aa698ae9784f8608"
SPIGOT_URL="https://hub.spigotmc.org/nexus/content/repositories/snapshots/org/spigotmc/spigot-api/1.8.8-R0.1-SNAPSHOT/${SPIGOT_NAME}"
H2_NAME="h2.jar"
H2_SHA="b9d8f19358ada82a4f6eb5b174c6cfe320a375b5a9cb5a4fe456d623e6e55497"
H2_URL="https://repo1.maven.org/maven2/com/h2database/h2/2.2.224/h2-2.2.224.jar"
MYSQL_NAME="mysql-connector-j-8.0.33.jar"
MYSQL_SHA="e2a3b2fc726a1ac64e998585db86b30fa8bf3f706195b78bb77c5f99bf877bd9"
MYSQL_URL="https://repo1.maven.org/maven2/com/mysql/mysql-connector-j/8.0.33/mysql-connector-j-8.0.33.jar"

sha256_of() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | awk '{print $1}'
  elif command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | awk '{print $1}'
  else
    openssl dgst -sha256 "$1" | awk '{print $NF}'
  fi
}

# 文件存在但哈希不对时，说明下载损坏或被替换；删除后重新下载，避免带病编译。
verify_or_fetch() {
  local name="$1" url="$2" expected="$3"
  local target="$LIB_DIR/$name"
  if [ -f "$target" ] && [ "$(sha256_of "$target")" = "$expected" ]; then
    return 0
  fi
  mkdir -p "$LIB_DIR"
  echo "下载依赖 $name ..."
  local tmp="$LIB_DIR/.${name}.download.$$"
  rm -f "$tmp"
  if command -v curl >/dev/null 2>&1; then
    curl -fsSL --retry 3 --connect-timeout 15 --max-time 300 -o "$tmp" "$url"
  elif command -v wget >/dev/null 2>&1; then
    wget -q --tries=3 --timeout=30 -O "$tmp" "$url"
  else
    echo "错误: 缺少 $name，且系统没有 curl/wget 可下载。请手动放到 $target" >&2
    exit 1
  fi
  local actual
  actual="$(sha256_of "$tmp")"
  if [ "$actual" != "$expected" ]; then
    rm -f "$tmp"
    echo "错误: $name SHA-256 校验失败（期望 $expected，实际 $actual）" >&2
    exit 1
  fi
  mv -f "$tmp" "$target"
  echo "已校验 $name ($expected)"
}

ensure_libs() {
  verify_or_fetch "$SPIGOT_NAME" "$SPIGOT_URL" "$SPIGOT_SHA"
  verify_or_fetch "$H2_NAME" "$H2_URL" "$H2_SHA"
  verify_or_fetch "$MYSQL_NAME" "$MYSQL_URL" "$MYSQL_SHA"
}

ensure_libs
if [ "${1:-}" = "--libs-only" ]; then
  exit 0
fi

CP="$LIB_DIR/$SPIGOT_NAME"

if [ -n "$JAVA_HOME" ] && [ -x "$JAVA_HOME/bin/javac" ]; then
  JAVAC="$JAVA_HOME/bin/javac"
  JAR="$JAVA_HOME/bin/jar"
else
  JAVAC="javac"
  JAR="jar"
fi

rm -rf "$BASE/.build" "$BASE/target"
mkdir -p "$BASE/.build/classes" "$BASE/.build/stage" "$BASE/target"

# 优先用 --release 8：既保证字节码兼容 Java 8，又能阻止误用 JDK 9+ 才有的 API。
# JDK 8 自带的 javac 不支持 --release，退回 -source/-target，构建结果一致。
if "$JAVAC" -version 2>&1 | grep -q "javac 1\.8"; then
  RELEASE_FLAGS="-source 8 -target 8"
else
  RELEASE_FLAGS="--release 8"
fi

"$JAVAC" -encoding UTF-8 $RELEASE_FLAGS -Xlint:all -cp "$CP" \
  -d "$BASE/.build/classes" $(find src/main/java -name "*.java")

cp -r "$BASE/.build/classes/." "$BASE/.build/stage/"
cp src/main/resources/plugin.yml src/main/resources/config.yml src/main/resources/messages.yml "$BASE/.build/stage/"
mkdir -p "$BASE/.build/stage/loot" "$BASE/.build/stage/web"
cp src/main/resources/loot/*.yml "$BASE/.build/stage/loot/"
cp src/main/resources/web/*.html "$BASE/.build/stage/web/"

# 驱动不展开进主类路径：以独立 jar 内嵌到 lib/，运行时由 JdbcDriverLoader
# 释放到 plugins/XrSearch/lib/ 并用独立 ClassLoader 加载，避免版本冲突。
mkdir -p "$BASE/.build/stage/lib"
for PAIR in "h2.jar:h2.jar" "mysql-connector-j-8.0.33.jar:mysql-connector-j-8.0.33.jar"; do
  SRC_NAME="${PAIR%%:*}"
  DEST_NAME="${PAIR##*:}"
  cp "$LIB_DIR/${SRC_NAME}" "$BASE/.build/stage/lib/${DEST_NAME}"
done

# 写入可追溯的构建信息；Maven 构建也会自动带 pom.properties。
mkdir -p "$BASE/.build/stage/META-INF/maven/com.xrsearch/XrSearch"
cat > "$BASE/.build/stage/META-INF/maven/com.xrsearch/XrSearch/pom.properties" <<PROPS
groupId=com.xrsearch
artifactId=XrSearch
version=${VERSION}
PROPS

cd "$BASE/.build/stage"
"$JAR" cf "$BASE/target/XrSearch-${VERSION}.jar" .
echo "构建完成: $BASE/target/XrSearch-${VERSION}.jar"
ls -lh "$BASE/target/XrSearch-${VERSION}.jar"