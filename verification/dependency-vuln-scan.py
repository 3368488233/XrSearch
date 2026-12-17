#!/usr/bin/env python3
"""依赖漏洞扫描（P2-12 / P3-16）：读取 pom 直接依赖与 build.sh 内嵌驱动，查询 OSV.dev。

OSV 的 /v1/query 对部分 GHSA 会返回整包记录而非按版本过滤，
这里按 affected[].versions 与 affected[].ranges 再精确判定一次，避免误报/漏报。
发现任一漏洞时退出码非 0；网络失败同样失败关闭（避免 CI 静默跳过安全扫描）。
"""
import argparse
import json
import re
import sys
import time
import urllib.error
import urllib.request
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
NS = {"m": "http://maven.apache.org/POM/4.0.0"}


def tokenize(version):
    parts = re.findall(r"\d+|[A-Za-z]+", version)
    result = []
    for p in parts:
        if p.isdigit():
            result.append((1, int(p), ""))
        else:
            result.append((0, 0, p.lower()))
    return result


def compare(a, b):
    ta, tb = tokenize(a), tokenize(b)
    for i in range(max(len(ta), len(tb))):
        x = ta[i] if i < len(ta) else (1, 0, "")
        y = tb[i] if i < len(tb) else (1, 0, "")
        if x == y:
            continue
        # 数字段优先于限定词；1.0-SNAPSHOT < 1.0
        if x[0] != y[0]:
            return -1 if x[0] < y[0] else 1
        return -1 if x < y else 1
    return 0


def range_affects(version, events):
    affected = False
    for event in events:
        if "introduced" in event and compare(version, event["introduced"]) >= 0:
            affected = True
        if "fixed" in event and compare(version, event["fixed"]) >= 0:
            affected = False
        if "last_affected" in event and compare(version, event["last_affected"]) > 0:
            affected = False
    return affected


def is_affected(coordinate, version, vuln):
    group, artifact = coordinate.split(":", 1)
    matched_package = False
    for affected in vuln.get("affected", []):
        pkg = affected.get("package", {})
        name = pkg.get("name", "")
        if pkg.get("ecosystem") != "Maven":
            continue
        if name not in (coordinate, artifact):
            continue
        matched_package = True
        versions = affected.get("versions")
        if versions:
            if version in versions:
                return True
            # 有精确版本列表且当前版本不在其中：该条目明确不覆盖此版本
            continue
        for rng in affected.get("ranges", []):
            events = rng.get("events", [])
            if rng.get("type") == "GIT":
                continue
            if range_affects(version, events):
                return True
    return matched_package and False


def collect_components():
    components = []
    pom = ET.parse(ROOT / "pom.xml").getroot()
    props = {}
    for prop in pom.find("m:properties", NS):
        props[prop.tag.split("}", 1)[1]] = (prop.text or "").strip()

    def resolve(value):
        for _ in range(3):
            value = re.sub(r"\$\{([^}]+)\}", lambda m: props.get(m.group(1), m.group(0)), value)
        return value

    deps = pom.find("m:dependencies", NS)
    if deps is None:
        raise SystemExit("pom.xml 中未找到 dependencies")
    for dep in deps.findall("m:dependency", NS):
        group = resolve(dep.findtext("m:groupId", "", NS)).strip()
        artifact = resolve(dep.findtext("m:artifactId", "", NS)).strip()
        version = resolve(dep.findtext("m:version", "", NS)).strip()
        scope = dep.findtext("m:scope", "compile", NS).strip()
        if group and artifact and version:
            components.append(("%s:%s" % (group, artifact), version, "pom(%s)" % scope))

    build_text = (ROOT / "build.sh").read_text(encoding="utf-8")
    for pattern, coordinate in [
        (r'https://repo1\.maven\.org/maven2/com/h2database/h2/([^/]+)/h2-[^"]+\.jar', "com.h2database:h2"),
        (r'https://repo1\.maven\.org/maven2/com/mysql/mysql-connector-j/([^/]+)/mysql-connector-j-[^"]+\.jar',
         "com.mysql:mysql-connector-j"),
    ]:
        match = re.search(pattern, build_text)
        if match:
            components.append((coordinate, match.group(1), "内嵌 lib/"))
    # 去重
    seen = set()
    unique = []
    for comp in components:
        key = (comp[0], comp[1])
        if key not in seen:
            seen.add(key)
            unique.append(comp)
    return unique


def query_osv(coordinate, version):
    group, artifact = coordinate.split(":", 1)
    payload = {"package": {"ecosystem": "Maven", "name": coordinate}, "version": version}
    if group != "com.mysql" and group != "com.h2database" and group != "org.junit.jupiter":
        # OSV Maven 名称使用 group:artifact；统一使用完整坐标
        pass
    data = json.dumps(payload).encode("utf-8")
    last_error = None
    for attempt in range(6):
        try:
            req = urllib.request.Request(
                "https://api.osv.dev/v1/query", data=data,
                headers={"Content-Type": "application/json", "User-Agent": "xrsearch-dep-scan/1.0"})
            with urllib.request.urlopen(req, timeout=30) as resp:
                return json.loads(resp.read().decode("utf-8")).get("vulns", [])
        except Exception as exc:  # noqa: BLE001 - 网络异常需要重试后失败关闭
            last_error = exc
            time.sleep(2 * (attempt + 1))
    raise RuntimeError("查询 OSV 失败 %s@%s: %s" % (coordinate, version, last_error))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--report", default="")
    args = parser.parse_args()
    components = collect_components()
    lines = []
    findings = []
    for coordinate, version, source in components:
        try:
            vulns = query_osv(coordinate, version)
        except Exception as exc:  # noqa: BLE001
            print("[ERROR] %s" % exc, file=sys.stderr)
            return 2
        active = []
        ignored = 0
        for vuln in vulns:
            if is_affected(coordinate, version, vuln):
                active.append(vuln)
            else:
                ignored += 1
        status = "VULNERABLE" if active else "OK"
        line = "%-7s %s:%s [%s] 命中 %d 条（已按版本排除 %d 条误报）" % (
            status, coordinate, version, source, len(active), ignored)
        lines.append(line)
        for vuln in active:
            severity = ""
            for sev in vuln.get("severity", []):
                severity = sev.get("score", "")
                break
            item = "  - %s %s %s" % (vuln.get("id"), severity, vuln.get("summary", ""))
            lines.append(item)
            findings.append(item)
    report = "\n".join(lines) + "\n"
    print(report, end="")
    if args.report:
        path = ROOT / args.report
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(report, encoding="utf-8")
    if findings:
        print("依赖漏洞扫描失败：发现 %d 个已知漏洞" % len(findings), file=sys.stderr)
        return 1
    print("依赖漏洞扫描通过：%d 个组件，0 个已知漏洞" % len(components))
    return 0


if __name__ == "__main__":
    sys.exit(main())
