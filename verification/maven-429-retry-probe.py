#!/usr/bin/env python3
"""验证 .mvn/maven.config 的 429 重试配置：本地 HTTP 桩对同一路径前 5 次返回 429，第 6 次返回 200。

用法: python3 verification/maven-429-retry-probe.py
"""
import http.server
import io
import os
import shutil
import socketserver
import subprocess
import sys
import threading
import zipfile

PORT = 8899
FAIL_TIMES = 5
REQUESTS = {}
LOG = []
LOCK = threading.Lock()

POM_DEP = b"""<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>probe</groupId><artifactId>probe-retry</artifactId><version>1.0</version>
</project>
"""
PROJECT_POM = b"""<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>probe</groupId><artifactId>probe-consumer</artifactId><version>1.0</version>
  <repositories>
    <repository><id>mock</id><url>http://127.0.0.1:%d/repo</url></repository>
  </repositories>
  <dependencies>
    <dependency><groupId>probe</groupId><artifactId>probe-retry</artifactId><version>1.0</version></dependency>
  </dependencies>
</project>
""" % PORT


def jar_bytes():
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as z:
        z.writestr("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\n\r\n")
    return buf.getvalue()


JAR = jar_bytes()


class Handler(http.server.BaseHTTPRequestHandler):
    def _serve(self, with_body=True):
        path = self.path
        with LOCK:
            n = REQUESTS.get(path, 0) + 1
            REQUESTS[path] = n
            LOG.append((n, path))
        if n <= FAIL_TIMES:
            self.send_response(429)
            self.send_header("Retry-After", "1")
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        if path.endswith(".pom"):
            body, ctype = POM_DEP, "application/xml"
        elif path.endswith(".jar"):
            body, ctype = JAR, "application/java-archive"
        else:
            self.send_response(404)
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        self.send_response(200)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        if with_body:
            self.wfile.write(body)

    def do_GET(self):  # noqa: N802
        self._serve(True)

    def do_HEAD(self):  # noqa: N802
        self._serve(False)

    def log_message(self, fmt, *args):  # noqa: A003
        pass


class Server(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True


def make_project(path, with_config):
    os.makedirs(path, exist_ok=True)
    with open(path + "/pom.xml", "wb") as f:
        f.write(PROJECT_POM)
    if with_config:
        os.makedirs(path + "/.mvn", exist_ok=True)
        repo_root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
        shutil.copy(os.path.join(repo_root, ".mvn", "maven.config"), path + "/.mvn/maven.config")


def run_case(name, cwd):
    REQUESTS.clear()
    del LOG[:]
    shutil.rmtree(os.path.expanduser("~/.m2/repository/probe"), ignore_errors=True)
    srv = Server(("127.0.0.1", PORT), Handler)
    t = threading.Thread(target=srv.serve_forever, daemon=True)
    t.start()
    mvn = os.environ.get("MVN") or shutil.which("mvn") or "/home/user/tools/apache-maven-3.9.16/bin/mvn"
    cmd = [mvn, "-B", "-U",
           "org.apache.maven.plugins:maven-dependency-plugin:3.6.1:resolve",
           "-DincludeArtifactIds=probe-retry"]
    env = dict(os.environ)
    if not env.get("JAVA_HOME") and os.path.isdir("/home/user/tools/jdk17"):
        env["JAVA_HOME"] = "/home/user/tools/jdk17"
    p = subprocess.run(cmd, cwd=cwd, env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                       text=True, timeout=300)
    srv.shutdown()
    srv.server_close()
    total = len(LOG)
    got429 = sum(1 for n, _ in LOG if n <= FAIL_TIMES)
    print(f"[{name}] exit={p.returncode} requests={total} 429_responses={got429} "
          f"max_attempts_per_path={max(REQUESTS.values()) if REQUESTS else 0}")
    lines = [l for l in p.stdout.splitlines() if ("probe-retry" in l or "BUILD" in l or "429" in l)]
    print("  " + "\n  ".join(lines[:8]))
    return p.returncode, total, got429, p.stdout


def main():
    base = "/tmp/xrs-429-probe"
    shutil.rmtree(base, ignore_errors=True)
    make_project(base + "/proj-with", True)
    make_project(base + "/proj-without", False)
    print("== 有 .mvn/maven.config（count=8, interval=2000ms）==")
    rc1, total1, got1, out1 = run_case("with-config", base + "/proj-with")
    print("== 无 .mvn/maven.config（Maven 默认重试）==")
    rc2, total2, got2, out2 = run_case("without-config", base + "/proj-without")
    with open(base + "/with-config.log", "w") as f:
        f.write(out1)
    with open(base + "/without-config.log", "w") as f:
        f.write(out2)
    verdict = "PASS" if (rc1 == 0 and total1 > FAIL_TIMES and rc2 != 0) else "FAIL"
    print(f"RESULT={verdict} with_config_exit={rc1} with_config_requests={total1} "
          f"without_config_exit={rc2} without_config_requests={total2}")
    return 0 if verdict == "PASS" else 1


if __name__ == "__main__":
    sys.exit(main())