# 验证记录

本文件只记录仓库内可复核的验证结果；没有落到本仓库的实机结论不写成“已验证”。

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

- 2026-12-16 推送 `.github/workflows/ci.yml` 与 `release.yml` 后，`CI` 工作流在 GitHub 上实际运行并成功：
  `build (8)`、`build (17)`、`build (21)` 三个矩阵任务均为 completed/success。
- 运行记录：https://github.com/3368488233/XrSearch/actions/runs/49808518477 （提交 `0b048b3`）。

## 自动化测试与覆盖率

本地使用 JDK 8、17、21 分别执行 `mvn -B verify`，结果均通过；JaCoCo 覆盖率门槛为
`loot` / `search` / `storage` 三包行覆盖率 ≥ 60%。具体用例数与覆盖率以当次构建日志和
`target/site/jacoco/jacoco.csv` 为准（构建产物不入库）。

WebEditorServer 通过真实本机 `HttpServer` 测试覆盖路由、鉴权、限流 429、Host/Origin 校验、
战利品表读写校验与错误分支，不再只测纯工具函数。

## 兼容性声明边界

- 上表四个环境有本仓库日志证据。
- 其他版本（含 1.12.2 ~ 1.21.x、26.4 正式版）仅通过统一兼容层与最小反射接口设计支持，本轮没有留存实机日志，
  因此不写成“回归通过”。
- 测试支撑不依赖 `sun.misc.Unsafe`：测试宿主实现 `XrSearchContext` 接口，不继承 `JavaPlugin`。
