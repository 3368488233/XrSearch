# 验证记录

本文件只记录仓库内可复核的验证结果；没有落到本仓库的实机结论不写成“已验证”。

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

- 远端 `.github/workflows` 当前仍为旧版；本次整改的工作流更新稿（JDK 8/17/21 矩阵、quality 静态检查与 OSV 依赖扫描、Paper/Purpur/Folia 冒烟、Release 验证门槛）
  因推送凭据缺少 `workflow` scope 无法推送，保留在本地整改提交中。未取得 Actions 页面运行结论前，本文件不声明任何远端运行结果。
- 本地等价验证已在“2026-12-17 整改复验”记录。

## 自动化测试与覆盖率

本地实际执行的完整测试、静态检查、依赖漏洞扫描与覆盖率结果记录在下方“2026-12-17 整改复验”章节；
JaCoCo 覆盖率门槛为 `loot` / `search` / `storage` 三包行覆盖率 ≥ 60%，构建产物不入库。

WebEditorServer 通过真实本机 `HttpServer` 测试覆盖路由、鉴权、限流 429、Host/Origin 校验、
战利品表读写校验与错误分支，不再只测纯工具函数。

## 兼容性声明边界

- 上表四个环境有本仓库日志证据。
- 其他版本（含 1.12.2 ~ 1.21.x、26.4 正式版）仅通过统一兼容层与最小反射接口设计支持，本轮没有留存实机日志，
  因此不写成“回归通过”。
- 测试支撑不依赖 `sun.misc.Unsafe`：测试宿主实现 `XrSearchContext` 接口，不继承 `JavaPlugin`。
