# 验证记录

本文件只记录仓库内可复核的验证结果；没有落到本仓库的实机结论不写成“已验证”。

## 2026-12-17 1.5.44 剩余验收项闭环复验

- 构建环境：Linux x86_64，Maven 3.9.16，JDK 8（`/home/user/tools/jdk8`）、JDK 17（`/home/user/tools/jdk17`）、JDK 21（`/home/user/tools/jdk-21.0.13+9`）、JDK 25（`/home/user/tools/jdk-25.0.5+8`）。
- 全量测试矩阵：四个 JDK 分别执行 `mvn -B clean verify` 全部 **BUILD SUCCESS**，每个 JDK 均为 **198 tests, 0 failures, 0 errors, 0 skipped**，JaCoCo 门槛通过；日志见 `verification/logs/mvn-verify-1.5.44-jdk{8,17,21,25}.log`。JDK 25 产物 `javap` 主类 major version 52。
- 静态质量与依赖漏洞：`mvn -B -Pquality verify` → BUILD SUCCESS，编译 `-Xlint:all -Werror`、Checkstyle 0 violations、SpotBugs BugInstance size 0、OSV 依赖扫描 4 个组件 0 个已知漏洞（日志 `verification/logs/quality-verify-1.5.44.log`）；`python3 verification/dependency-vuln-scan.py --report target/dependency-vulnerability-report.txt` 退出码 0（日志 `verification/logs/dependency-vuln-1.5.44.log`）。
- 许可证：`bash verification/check-release-licenses.sh` 退出码 0，build.sh 与 Maven 两种 JAR 均包含 LICENSE、THIRD_PARTY_NOTICES、licenses/LICENSE-H2.txt、licenses/LICENSE-MYSQL-CONNECTOR-J.txt（日志 `verification/logs/licenses-1.5.44.log`）。
- 可复现构建：两个干净目录同 `SOURCE_DATE_EPOCH=1797490000` 执行 `./build.sh`，两次 JAR SHA-256 均为 `eb57bd2bcc8561b107006f4fe5bdafcaf1dfd083f1d4a097e6089aa378c42cae`（日志 `verification/logs/reproducible-build-1.5.44.log`）。
- 真实进程崩溃恢复：`bash verification/crash-recovery-test.sh` 退出码 0，5 个阶段（after_charge、after_reveal、before_claim、before_cooldown_commit、after_commit）分别在 SIGKILL（kill -9）后由独立 JVM 两次恢复，`CRASH_RECOVERY_PASS=5 FAIL=0`；PAID 阶段离线退款 12.5 后余额恢复 100、AWARDED 阶段持久冷却并提交、不重复扣费/发奖（日志 `verification/logs/crash-recovery-1.5.44.log`）。
- 定向回归：`AdminThreadAffinityTest`、`GuiFileIoAffinityTest`、`YamlShutdownRaceTest`、`FoliaStartCleanupTest`、`CrashAtomicityTest`、`AutoLinkBudgetTest`、`YamlWriteAmplificationTest`、`DeleteFailureReportingTest`、`JdbcExecutorAffinityTest`、`SearchClaimRecoveryTest`、`ReloadSnapshotTest` 全部随 `mvn -B test` 实际执行通过；新增 `SearchClaimRecoveryTest` 覆盖真实会话 WAL PAID→AWARDED→COMMITTED 与启动退款/补冷却；`CrashRecoveryProbe` 由脚本驱动真实子进程。
- 服务端矩阵：`bash verification/run-server-matrix.sh`（1.5.44 JAR，日志 `verification/logs/server-matrix-1.5.44.txt`）→ Paper 1.8.8（Java 8）、Paper 1.16.5（Java 11）、Folia 26.3（Java 25）、Paper 26.4（Java 25）**PASS=4 FAIL=0**（启动、`xrs reload`、`xrs status`、关服、日志无 ERROR/SEVERE/ThreadAccess）。
- 默认安全：Paper 26.4 干净安装目录默认配置启动，`plugins/XrSearch/config.yml` 生成 `web-editor.enabled: false`；启动后 `ss -ltnp` 仅见 Minecraft 25565（java）与宿主服务，`8765` 监听 0 条（日志 `verification/logs/web-default-port-1.5.44-ss.txt`、`web-default-config-1.5.44.txt`、`web-default-log-1.5.44.txt`）。
- 工作流：`.github/workflows/ci.yml` 与 `release.yml` 已在本地更新为 JDK 8/17/21/25 矩阵、JDK17 矩阵内 `-Pquality verify`、全部 Action 固定 40 位 SHA、CI 顶层 `contents: read`、Release 仅 tag 触发且 `release` job `needs: [test, quality]`、写权限只授予 `release` job、资产上传后下载校验 SHA-256；本地提交 `498613e`（`workflow-updates` 分支）。当前推送 token 只有 `repo` scope、缺少 `workflow` scope，推送被拒（日志 `verification/logs/github-workflow-push-blocked-1.5.44.txt`），无法把 `.github/workflows` 变更推送到远端；远端 master 与 Actions 仍是旧版，**未取得远端 Actions/质量门禁 Release 成功运行证据**。
- 远端实际运行与 Release：旧版 CI run `50072304419`（head `2e773d0a`，JDK 8/17/21 `mvn -B verify`）success；旧版 Release run `50072318404`（tag v1.5.44，无质量门）success 并创建了 Release；随后本地用产物替换为可复现构建 JAR（SHA-256 `eb57bd2b...`），更新 Release 正文记录源提交/版本/构建命令/校验和并下载复核通过（`verification/logs/github-actions-1.5.44.txt`、`release-verify-1.5.44.txt`）。
- 未覆盖/外部限制（如实记录，未宣称满分）：(1) 缺具备 GitHub `workflow` scope 的凭据，无法推送工作流并触发远端 quality/OSV 门禁 Release；(2) 测试环境没有 Minecraft 客户端/机器人、MySQL/MariaDB 实库实例，服务端矩阵未执行真实玩家右键开箱/拾取、`/xrs reset` 玩家链路、Folia 开始期间退出重进与 MySQL 实库日志；这些链路由 FakeBukkit/H2 自动化测试（SearchFlowTest、SearchClaimRecoveryTest、FoliaStartCleanupTest、SqlStorageTest/ConcurrencyTest）覆盖；(3) 新测试未留存“修复前失败”历史日志，只有修复前源码基线 `ed7cc80` 与修复后通过日志。

## 2026-12-17 整改复验

- 全量测试：`mvn -B clean verify` → **169 tests, 0 failures, 0 errors, 0 skipped**，BUILD SUCCESS
  （基线 `124c152` 为 132 tests / 24 个测试类；附件所称“既有 406 个测试”与仓库实际不符，本轮未删除或跳过任何既有测试，新增 13 个测试类共 37 tests）。
- 静态质量与依赖漏洞：`mvn -B -Pquality verify` → BUILD SUCCESS，Checkstyle 0 violations、SpotBugs BugInstance size 0、
  编译 `-Xlint:all -Werror` 零告警；OSV 依赖扫描 4 个组件（spigot-api 1.8.8、junit-jupiter 5.10.2、h2 2.2.224、mysql-connector-j 8.4.0）0 个已知漏洞。
- JaCoCo 行覆盖率（`target/site/jacoco/jacoco.csv`）：loot 76.6%（1270/1659）、search 66.3%（2055/3100）、storage 69.1%（1003/1452），均超过 60% 门槛。
- 服务端矩阵（`bash verification/run-server-matrix.sh`，日志摘录见 `verification/logs/server-matrix-2026-12-17.txt`）：
  Paper 1.8.8（Java 8）、Paper 1.16.5（Java 11）、Folia 26.3（Java 25）、Paper 26.4 RC2（Java 25）
  全部通过启动、`xrs reload`、`xrs status`、停服与日志扫描（无 ERROR/SEVERE、无线程访问/调度异常）。
  未在本机执行：Spigot 单独服务端与 Purpur 实机；1.12.2～1.21.x 其他小版本仍不作为已验证声明。
- 许可证：`bash verification/check-release-licenses.sh` 检查 build.sh 与 Maven 两种构建 JAR，均含 `LICENSE`、`THIRD_PARTY_NOTICES`、
  `licenses/LICENSE-H2.txt`、`licenses/LICENSE-MYSQL-CONNECTOR-J.txt` 且两种构建对应文本字节一致。
- 可复现构建：两个干净目录同源码同 `SOURCE_DATE_EPOCH=1767225600`，build.sh 两次构建 JAR SHA-256 均为
  `da52da2a09e4d973cb71021161c2ed27839e578fc9e177ad6d8152f62c983ce7`；Maven 两次构建均为
  `8030695a483e61d2cc39b2d447e7794e6e8fa743201fd8e842f8649922c7d18e`（两种工具链产物字节不同，各自内部可复现）。
- 回归测试类：CommandPermissionTest、GuiPermissionTest、ThreadAffinityTest、CrossServerCooldownConcurrencyTest、
  StorageFailureRecoveryTest、MigrationMonotonicityTest、PointsShutdownFailureTest、WebTokenRedactionTest、
  BackupRestoreAtomicityTest、WebSaveRollbackTest、CommandInputValidationTest、SqlStorageConcurrencyTest、LicenseComplianceTest。

## 2026-12-17 1.5.43 二次整改复验

- 全量测试：`mvn -B clean verify` → **183 tests, 0 failures, 0 errors, 0 skipped**，BUILD SUCCESS。
  在基线 169 tests 上保留全部既有测试，新增 12 个测试类（`AdminThreadAffinityTest`、`GuiFileIoAffinityTest`、
  `YamlCloseRaceTest`、`CrashAtomicityTest`、`FoliaStartFailureCleanupTest`、`YamlIoBudgetTest`、`AutoLinkBudgetTest`、
  `WebSecurityRegressionTest`、`GuiStateConcurrencyTest`、`BackupRestoreFileIoTest`、`CancelReloadRaceTest`、
  `RecoveryOrderTest`）及 14 个新测试方法；`CommandTabTest` 继续覆盖 Tab 权限过滤，`AdminThreadAffinityTest` 另覆盖重置失败保留兜底与恢复 globalResetAt。
- 静态质量与依赖漏洞：`mvn -B -Pquality verify` → BUILD SUCCESS，编译 `-Xlint:all -Werror`、Checkstyle、SpotBugs、
  OSV 依赖扫描均通过（详细结果见本地日志 `verification/logs/mvn-verify-1.5.43.log`）。
- JDK 25 编译验证：`JAVA_HOME=/home/user/tools/jdk-25.0.5+8 mvn -B test` 或 `mvn -B verify` 使用 JaCoCo 0.8.14，
  `--release 8` 产出字节码 major 52；JDK 8/17/25 矩阵在本地执行。
- JaCoCo 行覆盖率（`target/site/jacoco/jacoco.csv`，1.5.43）：loot 76.7%（1294/1688）、search 63.0%（2279/3619）、storage 66.2%（1223/1847），三包合计 67.0%（4796/7154），均 ≥ 60%。
- 主线程采样：`verification/logs/jstack-main-10samples-1.5.43.txt`，Paper 26.4 + 1.5.43 JAR 启动后对 Server thread 采样 10 次（200ms 间隔），主线程栈均不含 SqlStorage / PreparedStatement / SocketInputStream。
- 运行限制记录（P0-02/P0-03）：`/xrs reload` 的文件 IO 已移出主线程，但当前 `reloadAllAsync` 在异步线程调用完整 `reloadAllChecked`（含快照替换），尚未拆成“异步构建快照 + 主线程一次性替换”；YAML 运行路径未逐步写入 ClaimJournal，启动时自动退款/重放恢复仍需后续接入。
- 工作流更新稿：`.github/workflows/ci.yml`（JDK 8/17/25 矩阵、quality/OSV、构建日志 artifact、Folia/Purpur/Paper 冒烟）与
  `release.yml`（完整验证 + 许可证检查门槛、JAR/SHA-256/构建日志资产）保存在本地分支 `workflow-updates`（commit `1185cb1`）；
  当前推送凭据缺少 `workflow` scope，远端 `master` 仍是旧版工作流，需具备权限的账号执行
  `git push origin workflow-updates:master` 后才会生效。本文件不提前声明远端已执行。
- 安全/线程验证证据：
  - `AdminThreadAffinityTest`：服务器线程调用同步 SQL Storage 快速失败且无 JDBC；异步 API 只入队。
  - `GuiFileIoAffinityTest` / `BackupRestoreFileIoTest`：GUI 保存与备份命令 tick < 50ms，文件 IO 在异步任务执行。
  - `YamlCloseRaceTest`：close 最终快照先落盘、旧排队 writer 无副作用跳过、closed 后 saveNow 拒绝。
  - `CrashAtomicityTest` / `RecoveryOrderTest`：WAL `BEGIN→PAID→AWARDED→COMMITTED` 恢复、回滚与幂等重放（SQL `commitLootAsync` 运行路径已写 BEGIN→PAID→AWARDED→COMMITTED，并与冷却/占位删除同事务提交；YAML 运行路径尚未逐步写入 WAL，启动自动退款/重放恢复仍为剩余风险）。
  - `AutoLinkBudgetTest`：分片扫描单 tick < 50ms，25 个容器完整绑定；`FoliaStartFailureCleanupTest`：超时租约释放锁。
- 服务端矩阵（1.5.43 JAR，`bash verification/run-server-matrix.sh`，日志 [verification/logs/server-matrix-2026-12-17-1.5.43.txt](verification/logs/server-matrix-2026-12-17-1.5.43.txt)）：Paper 1.8.8（Java 8）、Paper 1.16.5（Java 11）、Folia 26.3（Java 25）、Paper 26.4（Java 25）4/4 PASS（启动、`xrs reload`、`xrs status`、关服、日志扫描）。
- 未在本轮重新声明的结论：未在本地执行 GitHub Actions 真实运行、未单独实机 Spigot/Purpur 全部组合、未覆盖全部
  1.12.2～1.21.x 小版本；`/xrs auto` 分片与 SQL WAL 恢复目前仅有自动化测试证据，未提供实机 kill -9 脚本或日志。

## 2026-12-16 实机启动与命令冒烟

被测产物：`target/XrSearch-1.5.42.jar`（本轮最终源码构建）。
每个服务端均替换 `plugins/XrSearch-1.5.42.jar` 后启动，等待 `Done (...)`，依次执行控制台命令
`xrs version`、`xrs status`、`xrs compat`、`xrs points`，采集输出后停服。
完整摘录见 `verification/logs/`（已把临时 web-editor token 替换为 `<redacted>`）。

| 环境 | 实际服务端构建 | Java | 结果 | 日志 |
| --- | --- | --- | --- | --- |
| Paper 1.8.8 | CraftBukkit git-PaperSpigot-445 (MC: 1.8.8) | 1.8.0_514 | 插件启用成功，H2 就绪，3 张表，4 条命令正常输出 | `verification/logs/paper-1.8.8.txt` |
| Paper 1.16.5 | Paper git-Paper-794 (MC: 1.16.5) | 11.0.33.1 | 插件启用成功，1.13+ 扁平化模式，4 条命令正常输出 | `verification/logs/paper-1.16.5.txt` |
| Folia 26.3 | Folia 26.3-8-ver/26.3.x@7337820 | 25.0.5+8 | 插件启用成功，命令在 Folia Region Scheduler 线程执行 | `verification/logs/folia-26.3.txt` |
| Paper 26.4 RC2 | Paper 26.4-rc-2-48-dev/26.4@2c63d3d | 25.0.5+8 | 插件启用成功，26.4 API 下命令正常输出 | `verification/logs/paper-26.4-rc2.txt` |

冒烟覆盖范围：插件加载/启用/停服、H2 存储初始化、默认战利品表加载、`/xrs version`、`/xrs status`、
`/xrs compat`、`/xrs points`、网页编辑器启动。未覆盖：玩家进服后的完整开箱点击链路、MySQL/MariaDB 实库、1.12.2 与 1.21.x 实机。

## GitHub Actions 持续集成

- 远端 `master` 当前仍是旧版工作流；1.5.43 的工作流更新稿在本地分支 `workflow-updates`（commit `1185cb1`）中，包含
  `.github/workflows/ci.yml`（JDK 8/17/25 测试矩阵、quality 静态检查与 OSV 依赖漏洞扫描、Paper/Purpur/Folia 冒烟）
  与 `.github/workflows/release.yml`（完整验证与许可证检查通过后才发布），需具备 `workflow` scope 的账号推送。
- Actions 是否在远端启用并实际执行取决于仓库 Settings → Actions 及推送凭据权限；未取得 Actions 页面运行结论前，
  本文件不声明任何远端运行结果。本地等价命令见 README“CI 与发布”。

## 自动化测试与覆盖率

本地实际执行的完整测试、静态检查、依赖漏洞扫描与覆盖率结果记录在下方“2026-12-17 1.5.43 二次整改复验”章节；
JaCoCo 覆盖率门槛为 `loot` / `search` / `storage` 三包行覆盖率 ≥ 60%，构建产物不入库。

WebEditorServer 通过真实本机 `HttpServer` 测试覆盖路由、鉴权、限流 429、Host/Origin 校验、
战利品表读写校验与错误分支，不再只测纯工具函数。

## 兼容性声明边界

- 上表四个环境有本仓库日志证据。
- 其他版本（含 1.12.2 ~ 1.21.x、26.4 正式版）仅通过统一兼容层与最小反射接口设计支持，本轮没有留存实机日志，
  因此不写成“回归通过”。
- 测试支撑不依赖 `sun.misc.Unsafe`：测试宿主实现 `XrSearchContext` 接口，不继承 `JavaPlugin`。
