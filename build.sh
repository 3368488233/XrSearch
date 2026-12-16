#!/bin/bash
# 编译并打包 XrSearch（解压到任意目录后均可直接运行）
set -e

BASE="$(cd "$(dirname "$0")" && pwd)"
cd "$BASE"
VERSION="${VERSION:-1.5.42}"
CP="$BASE/lib/spigot-api-1.8.8-R0.1-20160221.082514-43-shaded.jar"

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
  SRC="$BASE/lib/${SRC_NAME}"
  if [ -f "$SRC" ]; then
    cp "$SRC" "$BASE/.build/stage/lib/${DEST_NAME}"
  else
    echo "警告: 缺少驱动 $SRC"
  fi
done

# 写入可追溯的构建信息；Maven 构建也会自动带 pom.properties。
mkdir -p "$BASE/.build/stage/META-INF/maven/com.xrsearch/XrSearch"
cat > "$BASE/.build/stage/META-INF/maven/com.xrsearch/XrSearch/pom.properties" <<EOF
groupId=com.xrsearch
artifactId=XrSearch
version=${VERSION}
EOF

cd "$BASE/.build/stage"
"$JAR" cf "$BASE/target/XrSearch-${VERSION}.jar" .
echo "构建完成: $BASE/target/XrSearch-${VERSION}.jar"
ls -lh "$BASE/target/XrSearch-${VERSION}.jar"
