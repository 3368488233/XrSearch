#!/bin/bash
# 把 lib/ 中的 Spigot API 与 H2 安装到本机 Maven 仓库，供 pom.xml 的普通依赖解析。
# 这样 pom 不再使用 system scope（不可移植、不会被打包/发布工具正确处理）。
set -e
BASE="$(cd "$(dirname "$0")/.." && pwd)"
cd "$BASE"
bash build.sh --libs-only
MVN="${MVN:-mvn}"
"$MVN" -q org.apache.maven.plugins:maven-install-plugin:3.1.2:install-file \
  -Dfile="$BASE/lib/spigot-api-1.8.8-R0.1-20160221.082514-43-shaded.jar" \
  -DgroupId=org.spigotmc -DartifactId=spigot-api -Dversion=1.8.8-R0.1 -Dpackaging=jar -DgeneratePom=true
"$MVN" -q org.apache.maven.plugins:maven-install-plugin:3.1.2:install-file \
  -Dfile="$BASE/lib/h2.jar" \
  -DgroupId=com.h2database -DartifactId=h2 -Dversion=2.2.224 -Dpackaging=jar
echo "Maven 本地依赖已安装：org.spigotmc:spigot-api:1.8.8-R0.1、com.h2database:h2:2.2.224"
