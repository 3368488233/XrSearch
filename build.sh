#!/bin/bash
# 编译并打包 XrSearch（解压到任意目录后均可直接运行）
#
# 依赖 jar 不再提交进 Git：首次构建时自动下载到 lib/ 并做 SHA-256 校验；
# 已存在且校验通过时不再联网，因此内网环境可提前放好 lib/ 后完全离线构建。
# 只准备依赖不编译：./build.sh --libs-only
set -e

BASE="$(cd "$(dirname "$0")" && pwd)"
cd "$BASE"
VERSION="${VERSION:-1.5.44}"

LIB_DIR="$BASE/lib"
SPIGOT_NAME="spigot-api-1.8.8-R0.1-20160221.082514-43-shaded.jar"
SPIGOT_SHA="2e192832b9ddb70d89b376559282969371d9b062110d5b93aa698ae9784f8608"
SPIGOT_URL="https://hub.spigotmc.org/nexus/content/repositories/snapshots/org/spigotmc/spigot-api/1.8.8-R0.1-SNAPSHOT/${SPIGOT_NAME}"
H2_NAME="h2.jar"
H2_SHA="b9d8f19358ada82a4f6eb5b174c6cfe320a375b5a9cb5a4fe456d623e6e55497"
H2_URL="https://repo1.maven.org/maven2/com/h2database/h2/2.2.224/h2-2.2.224.jar https://repo.maven.apache.org/maven2/com/h2database/h2/2.2.224/h2-2.2.224.jar https://maven.aliyun.com/repository/public/com/h2database/h2/2.2.224/h2-2.2.224.jar"
MYSQL_NAME="mysql-connector-j-8.4.0.jar"
MYSQL_SHA="d77962877d010777cff997015da90ee689f0f4bb76848340e1488f2b83332af5"
MYSQL_URL="https://repo1.maven.org/maven2/com/mysql/mysql-connector-j/8.4.0/mysql-connector-j-8.4.0.jar https://repo.maven.apache.org/maven2/com/mysql/mysql-connector-j/8.4.0/mysql-connector-j-8.4.0.jar https://maven.aliyun.com/repository/public/com/mysql/mysql-connector-j/8.4.0/mysql-connector-j-8.4.0.jar"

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
  # 支持空格分隔的多个备用源；遇到 Maven Central 429 限流或网络抖动时自动切换。
  local got=0 candidate
  for candidate in $url; do
    rm -f "$tmp"
    if command -v curl >/dev/null 2>&1; then
      if curl -fsSL --retry 4 --retry-delay 2 --retry-all-errors --connect-timeout 15 --max-time 300 -o "$tmp" "$candidate"; then
        got=1; break
      fi
    elif command -v wget >/dev/null 2>&1; then
      if wget -q --tries=4 --timeout=30 --retry-connrefused -O "$tmp" "$candidate"; then
        got=1; break
      fi
    else
      echo "错误: 缺少 $name，且系统没有 curl/wget 可下载。请手动放到 $target" >&2
      exit 1
    fi
    echo "警告: $name 从 $candidate 下载失败，尝试下一个备用源 ..." >&2
    sleep 1
  done
  if [ "$got" != "1" ]; then
    rm -f "$tmp"
    echo "错误: $name 所有下载源均失败，请稍后重试或手动放到 $target" >&2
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

# 发布环境防呆：CI 构建必须位于目标提交，避免把旧源码打成“新版本”包。
if [ -n "${GITHUB_SHA:-}" ]; then
  HEAD_SHA="$(git rev-parse HEAD 2>/dev/null || echo unknown)"
  if [ "$HEAD_SHA" != "$GITHUB_SHA" ]; then
    echo "错误: 当前源码提交 $HEAD_SHA 与 GITHUB_SHA=$GITHUB_SHA 不一致，拒绝构建发布包" >&2
    exit 1
  fi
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
# P1-11：两种构建均内嵌项目许可证、第三方声明及内嵌驱动许可文本。
cp "$BASE/LICENSE" "$BASE/THIRD_PARTY_NOTICES" "$BASE/.build/stage/"
mkdir -p "$BASE/.build/stage/licenses"
cp "$BASE/licenses/LICENSE-H2.txt" "$BASE/licenses/LICENSE-MYSQL-CONNECTOR-J.txt" "$BASE/.build/stage/licenses/"

# 驱动不展开进主类路径：以独立 jar 内嵌到 lib/，运行时由 JdbcDriverLoader
# 释放到 plugins/XrSearch/lib/ 并用独立 ClassLoader 加载，避免版本冲突。
mkdir -p "$BASE/.build/stage/lib"
for PAIR in "h2.jar:h2.jar" "mysql-connector-j-8.4.0.jar:mysql-connector-j-8.4.0.jar"; do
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

# P2-15：统一所有文件时间戳；如提供 SOURCE_DATE_EPOCH 则使用之，否则用固定默认值。
EPOCH="${SOURCE_DATE_EPOCH:-1767225600}"

# 发布包来源指纹：任何一次上传的 JAR 都能反查是哪个提交构建的。
# 无 git 环境（源码 zip 解压）时写 unknown，不影响构建。
GIT_COMMIT="$(git rev-parse HEAD 2>/dev/null || echo unknown)"
GIT_SHORT="$(git rev-parse --short=8 HEAD 2>/dev/null || echo unknown)"
GIT_BRANCH="$(git rev-parse --abbrev-ref HEAD 2>/dev/null || echo unknown)"
# 回滚/发布一致性：CI 在 tag 上处于 detached HEAD（branch=HEAD），本地在 master 构建（branch=master），
# 同一提交会因此产生不同 JAR。提交恰好指向某个 tag 时统一写 tag 名（如 v1.5.44），否则写分支名。
GIT_TAG="$(git describe --tags --exact-match HEAD 2>/dev/null || true)"
if [ -n "$GIT_TAG" ]; then
  GIT_BRANCH="$GIT_TAG"
fi
cat > "$BASE/.build/stage/build-info.properties" <<INFO
version=${VERSION}
git.commit=${GIT_COMMIT}
git.commit.short=${GIT_SHORT}
git.branch=${GIT_BRANCH}
build.epoch=${EPOCH}
INFO
find "$BASE/.build/stage" -exec touch -h -d "@$EPOCH" {} +
cd "$BASE/.build/stage"
"$JAR" cf "$BASE/target/XrSearch-${VERSION}.jar" .
# jar 工具创建的 MANIFEST 条目时间取当前时钟；用固定时间戳重写 zip 条目，保证两次构建字节一致。
if command -v python3 >/dev/null 2>&1; then
python3 - "$BASE/target/XrSearch-${VERSION}.jar" "$EPOCH" <<'PY_REPRO'
import sys, zipfile, os, time, io
path, epoch = sys.argv[1], int(sys.argv[2])
# zip DOS 时间戳无时区信息：统一用 UTC 拆分，避免本地时区（UTC+8）与 CI（UTC）产物字节不同。
t = time.gmtime(epoch)[:6]
t = (max(1980, t[0]), t[1], t[2], t[3], t[4], t[5])
tmp = path + ".repro"
with zipfile.ZipFile(path, "r") as src, zipfile.ZipFile(tmp, "w") as dst:
    names = sorted(src.namelist())
    for name in names:
        data = src.read(name)
        # 抹平 JDK 补丁号差异：jar 工具会把当前 JDK 版本写进 MANIFEST.MF 的 Created-By，
        # 导致同一提交在不同补丁版 JDK（如 17.0.21 与 17.0.21.1）构建出的字节不同。
        if name == "META-INF/MANIFEST.MF":
            text = data.decode("utf-8")
            lines = text.split("\r\n")
            replaced = False
            for idx, line in enumerate(lines):
                if line.startswith("Created-By:"):
                    lines[idx] = "Created-By: XrSearch reproducible build"
                    replaced = True
            if not replaced:
                lines.insert(1, "Created-By: XrSearch reproducible build")
            data = "\r\n".join(lines).encode("utf-8")
        info = zipfile.ZipInfo(name, date_time=t)
        info.compress_type = zipfile.ZIP_DEFLATED
        if name.endswith("/"):
            info.external_attr = (0o40755 << 16) | 0x10
        else:
            info.external_attr = 0o100644 << 16
        info.create_system = 3
        dst.writestr(info, data)
os.replace(tmp, path)
PY_REPRO
fi
touch -d "@$EPOCH" "$BASE/target/XrSearch-${VERSION}.jar"

# 打包自检：包内 build-info 必须指向本次源码提交；不一致宁可失败，也不产出无法追溯的包。
if command -v unzip >/dev/null 2>&1; then
  PACKED_COMMIT="$(unzip -p "$BASE/target/XrSearch-${VERSION}.jar" build-info.properties 2>/dev/null | tr -d '\r' | sed -n 's/^git\.commit=//p')"
  if [ "$PACKED_COMMIT" != "$GIT_COMMIT" ]; then
    echo "错误: 包内 git.commit=$PACKED_COMMIT 与源码提交 $GIT_COMMIT 不一致" >&2
    exit 1
  fi
fi

echo "构建完成: $BASE/target/XrSearch-${VERSION}.jar"
ls -lh "$BASE/target/XrSearch-${VERSION}.jar"