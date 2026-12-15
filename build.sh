#!/bin/bash
# 编译并打包 XrSearch（解压到任意目录后均可直接运行）
set -e

BASE="$(cd "$(dirname "$0")" && pwd)"
cd "$BASE"
VERSION="${VERSION:-1.5.39}"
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

for DRIVER in "$BASE/lib/h2.jar" "$BASE/lib/mysql-connector-j-8.0.33.jar"; do
  if [ -f "$DRIVER" ]; then
    unzip -q -o "$DRIVER" -d "$BASE/.build/stage" -x "META-INF/*"
    # 驱动自带的 module-info.class 是 Java 9+ 模块描述，插件用不到，删掉保持 jar 干净。
    rm -f "$BASE/.build/stage/module-info.class"
  else
    echo "警告: 缺少驱动 $DRIVER"
  fi
done

# 驱动 jar 自带的说明/许可证/构建信息与插件运行无关，删掉以保持发布 jar 干净。
rm -f "$BASE/.build/stage/INFO_BIN" "$BASE/.build/stage/INFO_SRC" \
      "$BASE/.build/stage/LICENSE" "$BASE/.build/stage/README" \
      "$BASE/.build/stage/CHANGELOG" "$BASE/.build/stage/NOTICE"

cd "$BASE/.build/stage"
"$JAR" cf "$BASE/target/XrSearch-${VERSION}.jar" .
echo "构建完成: $BASE/target/XrSearch-${VERSION}.jar"
ls -lh "$BASE/target/XrSearch-${VERSION}.jar"
