# XrSearch

XrSearch 是一个仿三角洲搜刮节奏的 Minecraft 服务端战利品插件：玩家打开绑定的容器后，界面按品质节奏逐格揭示战利品，可配合冷却、权限、花费、全局模式、子奖池与命令/消息奖励使用。

- 编译基准：Spigot API 1.8.8，字节码固定 Java 8（`--release 8`）
- 代码兼容范围（编译/反射层的“声明支持”，**不等于逐版本实机已验证**）：Bukkit API 1.8 ~ 26.4；高版本 API 通过反射与版本探测调用，差异集中在 `Compat` 层
- 实机已验证服务端（仓库内有可复核日志）：Paper 1.8.8、Paper 1.16.5、Paper 1.20.4、Purpur 1.20.4、Folia 1.20.4、Folia 26.3、Paper 26.4（启动、重载、状态、关服；1.20.4 三台已由 r7 本机矩阵实机覆盖，原始日志见 `verification/logs/server-*-r7-console.log`）
- 未逐版本实机验证：Spigot 各版本、Purpur 除 1.20.4 外的组合、1.9 ~ 1.21.x 其余小版本、官方 Mojang 图形客户端；这些环境按“代码声明支持、未实机验证”对待
- Folia：支持区域线程模型，调度统一经 `Scheduler` 适配（仅 Folia 26.3 有实机日志）
- 存储：H2（默认）/ MySQL / MariaDB，失败时显式降级 YAML，可用 `/xrs migrate` 合并回数据库
- 依赖：不引入任何新的运行时依赖；H2 与 MySQL 驱动以独立 jar 内嵌，运行时由隔离 ClassLoader 加载

## 功能概览

- 容器搜刮点绑定：`/xrs link`、`/xrs auto`，支持箱子、陷阱箱、木桶、潜影盒、熔炉、漏斗等容器
- 搜刮节奏：按品质（COMMON ~ MYTHIC）控制逐件耗时，支持权限加速、逐格百分比与四档底色提示
- 战利品表：权重抽取、概率、数量区间、子奖池、自动附魔、品质算法、条件检查
- 奖励类型：物品（原版 / CraftEngine / ItemsAdder）、金钱（Vault）、经验、命令、消息
- 冷却：个人 / 全局模式、整点取整、按表重置、玩家重置、过期清理
- 可选挂钩：Vault、PlaceholderAPI、ItemsAdder、CraftEngine、WorldGuard、WorldEdit
- 管理工具：游戏内可视化编辑器、网页编辑器、备份/恢复、配置诊断 `/xrs compat`、状态 `/xrs status`
- 热重载：整体配置快照原子替换，进行中的会话继续使用旧快照
- 领奖 WAL 与崩溃恢复：BEGIN → WITHDRAWING → PAID → AWARDED → COMMITTED/ROLLED_BACK，以及退款链 WITHDRAWING/PAID → REFUNDING → REFUND_RETRYING → REFUND_RETRY_FAILED/REFUND_RETRY_UNKNOWN → REFUNDED 写前日志；`ClaimJournal` 全部文件操作固定在单线程 `XrSearch-ClaimJournal-IO-1`，主线程/区域线程通过异步 WAL fence 开箱与揭示；WAL 在进入 WITHDRAWING 前记录 operationId 与 Vault 余额快照（第 7 列，兼容旧 6 列日志），进入 REFUNDING / REFUND_RETRYING 时记录退款前余额快照（第 8 列，兼容旧 6/7 列日志）；r10 起退款链记录第 9 列持久化 refundAttempt 尝试代次（旧 8 列退款链解析为 attempt=1，旧版 6/7 列仍兼容）。扣费前读不到余额时 **fail-closed**：不写 WITHDRAWING、不调用扣费、回滚 BEGIN。**WITHDRAWING 恢复与人工核对（r9 P1-01）**：无 provider 按 operationId 的可验证扣费回执时，不再把“当前余额等于扣费前快照”当作未扣费证据（外部等额入账可掩盖真实扣费），记录一律保持 WITHDRAWING 未决并由重启恢复重建人工对账队列；只有 provider 明确回执 FALSE 或管理员用 `/xrs claims writeoff` 确认未扣费才核销，provider 明确 TRUE 或管理员用 `/xrs claims refund` 确认已扣费才进入退款一次。PAID（本次扣费的同步成功回执）与 provider 幂等回执确认已扣费的记录才会自动退款一次。所有退款（自动/人工/重试）都必须先持久化退款链状态再调用 `Vault.deposit`：先原子落盘 REFUNDING 意图，只有 `depositStatus` 明确返回 `DEPOSIT_SUCCESS` 才写 REFUNDED 终态；REFUNDING 表示“已发起、结果未知”，恢复默认 **fail-closed**：仅当安装按 operationId 提供可验证回执的 `VaultHook.RefundVerifier`（TRUE 只补终态、FALSE 才重试一次）时才自动决策；标准 Vault 无回执时，不因共享余额等于“退款前”而自动再次加款，也不因共享余额等于“退款前+金额”自动写终态，记录保持 REFUNDING 未决并由重启恢复重建人工对账队列
- 人工退款尝试代次与人工对账（r10 P1-01/P2-01/P3-01）：`/xrs claims list` 列出无法自动判定经济状态的未决记录（含最新状态、扣费前余额、退款前余额与尝试代次 `#attempt`；重启恢复结束后从 WAL 磁盘重建队列），`/xrs claims refund <operationId>` 对 WITHDRAWING/PAID 确认已扣费并退款一次（也允许对未决退款链记录发起新的显式授权），`/xrs claims writeoff <operationId>` 仅对未进入退款链的记录核销不退款，`/xrs claims confirm-credited <operationId>` 对未决退款链记录确认退款已到账（只补 REFUNDED 终态、不再加款）：先查询 provider 按 operationId 的权威回执，明确 TRUE 只补终态，明确 FALSE 直接 REJECTED 且不改 WAL/余额，只有 null/无结论才允许人工补终态；`REFUND_RETRY_FAILED` 无 provider TRUE 不得被普通 confirm-credited 覆盖，`/xrs claims confirm-not-credited <operationId>` 发起一次**新的显式授权**：允许 REFUNDING、REFUND_RETRY_FAILED，或 provider 明确 FALSE 的 REFUND_RETRYING/REFUND_RETRY_UNKNOWN；provider TRUE 或结果未知且无 FALSE 回执时拒绝。每次授权先写固定审计 ID 的 start、再把未决状态原子 CAS 落盘为 **REFUND_RETRYING 且 attempt+1** 并 fsync，落盘成功后才且仅调用一次 `Vault.deposit`；同一授权重复调用绝不再次 deposit。明确 `DEPOSIT_FAILED` 会先 fsync 记录 **REFUND_RETRY_FAILED**（保持该 attempt），管理员可再次显式授权生成 attempt+1；结果 `UNKNOWN`/异常/入账成功但 REFUNDED 终态写失败先 fsync 记录 **REFUND_RETRY_UNKNOWN**，恢复线程一律不自动 deposit，仅 provider TRUE 补终态、provider FALSE 可走新的显式授权，无回执时必须先独立人工核对并执行 `/xrs claims confirm-attempt-failed <operationId> <理由>`（非空理由、不调用 Vault、把 REFUND_RETRYING/UNKNOWN 落盘为 REFUND_RETRY_FAILED 且 attempt 不变，再经 confirm-not-credited 新授权推进）；转换后调用前崩溃保持 `REFUND_RETRYING`（attempt 已递增），启动恢复不盲退，provider TRUE 可补终态，provider FALSE 或独立核对后可完成收口。任何未决退款链状态均禁止 writeoff/rollback/commit，且任何入账路径每个 operationId 最多真实退款一次。命令三态反馈区分“结算成功”“未发起已拒绝”“结果未知需核对”，三态与 WAL/审计一致。人工审计写入 `claims.journal.manual-audit.log`：每次决定固定唯一 `auditId`（`<op>|<decision>|attempt-<n>|inv-<epochMillis>-<seq>`），行内含 `id=` 与幂等键 `key=<auditId>#<phase>`；写入循环写完全部字节并 force，失败截断回原长度并裁半行；outcome 先落 `.pending` sidecar 再幂等追加主日志，主日志写失败时命令返回 UNKNOWN，重启 `recoverPendingClaims` 会幂等补写并清理 pending，不重复审计行。同一 operationId 的管理员命令、人工核对与启动恢复线程共用 per-operation 原子互斥 `reconciliationInFlight`。**线程约定**：`confirmRefundCredited(Result)` / `confirmRefundNotCreditedAndRetry(Result)` / `confirmRefundAttemptFailedResult` 含文件 fsync、WAL 与 Vault 调用，服务器主线程/Folia 区域线程在最开头立即返回 `REJECTED` 且无任何 IO/余额/WAL/Vault 副作用；服务器线程应使用对应 `*Async` 包装。回滚到旧版本前运行 `bash verification/check-rollback-safe.sh [claims.journal]`：当前 WAL 含任一 REFUNDING、REFUND_RETRYING、REFUND_RETRY_FAILED、REFUND_RETRY_UNKNOWN、REFUNDED 记录或任意 9+ 列记录时均 fail-closed 退出码 1 并阻止直接回滚（旧版解析器会跳过未知状态、保留并重写历史 PAID，恢复时可能再次退款）；停服备份并在当前版本处置所有未决退款链记录后执行 `bash verification/migrate-rollback-safe.sh [claims.journal]` 将 REFUNDED 操作的全部原始行归档到 `.refunded-audit`（未决状态与非 REFUNDED 的 9+ 列记录拒绝迁移），再以旧版真实解析器验证 pendingClaims 为空且不自动 deposit（`bash verification/rollback-compat-test.sh`）。
- 同步 API 守卫：`XrSearch.reloadAll()`/`reloadAllChecked()`、`LootTable.save(File)` 在服务器主线程/区域线程立即拒绝且不执行文件 IO，热重载统一使用 `reloadAllAsync`
- 多语言消息：`messages.yml` 支持颜色与占位符

## 兼容矩阵

“实机已验证”= 仓库内有对应日志；“代码声明支持”= 走兼容层但仓库内没有逐版本实机日志，**不得当作已验证**。
完整记录与日志见 [VERIFICATION.md](VERIFICATION.md) 与 `verification/logs/`。

| 服务端 | 版本 | 状态 | 仓库内证据 |
| --- | --- | --- | --- |
| Paper（Spigot API 1.8.8 编译基准） | 1.8.8 | 实机已验证 | 启动、`/xrs version/status/compat/points`、H2、网页编辑器；`verification/logs/server-matrix-1.5.44-r4.log`、`verification/logs/real-player-1.8.8-h2-bot-r4-1.5.44.log` |
| Paper | 1.16.5 | 实机已验证 | 启动、4 条命令、1.13+ 扁平化模式、真实协议客户端开箱；`verification/logs/server-matrix-1.5.44-r4.log`、`verification/logs/real-player-1.16.5-h2-bot-r4-1.5.44.log` |
| Folia | 26.3 | 实机已验证 | 启动、区域线程执行命令、H2 与点位加载、退出重进开箱；`verification/logs/server-matrix-1.5.44-r4.log`、`verification/logs/real-player-folia-26.3-quit-rejoin-r4-1.5.44.log` |
| Paper | 26.4 RC2 | 实机已验证 | 启动、4 条命令与网页编辑器启动、重载与关服；`verification/logs/server-matrix-1.5.44-r4.log` |
| Paper | 1.20.4 | 实机已验证 | 启动、重载、状态、关服；`verification/logs/server-matrix-1.5.44-r7.log`、`verification/logs/server-paper-1.20.4-r7-console.log` |
| Purpur | 1.20.4 | 实机已验证 | 启动、重载、状态、关服；`verification/logs/server-matrix-1.5.44-r7.log`、`verification/logs/server-purpur-1.20.4-r7-console.log` |
| Folia | 1.20.4 | 实机已验证 | 启动、重载、状态、关服；`verification/logs/server-matrix-1.5.44-r7.log`、`verification/logs/server-folia-1.20.4-r7-console.log` |
| Spigot | 1.8.8 ~ 26.4 各版本 | 代码声明支持，未实机验证 | 无（同类 Paper 已验证，Spigot 未逐版本跑） |
| Purpur | 除 1.20.4 外各版本 | 代码声明支持，未实机验证 | 无 |
| Paper / Folia | 1.9 ~ 1.21.x 其余小版本 | 代码声明支持，未实机验证 | 无 |
| 官方 Mojang 图形客户端 | 全部版本 | 未验证 | 仓库内只有协议客户端（mineflayer）与命令级实机记录 |

说明：不同服务端版本的材质名、附魔名、音效与事件签名差异由 `Compat` 统一处理；1.8 服务端不支持的特性会自动跳过或使用等价实现。Java 8/17/21/25 的构建与 `mvn -B verify` 已在本地矩阵验证（233 tests；JDK 25 使用 JaCoCo 0.8.14，`--release 8` 锁定 Java 8 API）；26.x 实机使用 Java 25，1.16.5 实机使用 Java 11，1.20.4 实机使用 Java 17。

## 构建

### 方式一：离线脚本（推荐）

```bash
./build.sh
```

- 首次运行时，如果 `lib/` 缺少依赖 jar，会自动下载并校验 SHA-256；校验值写死在 `build.sh` 中
- 已有且校验通过的 `lib/` 不会联网，因此可以提前拷贝 `lib/` 后完全离线构建
- 只准备依赖不编译：`./build.sh --libs-only`
- 产物：`target/XrSearch-<version>.jar`
- 来源可追溯：JAR 内 `build-info.properties` 记录 `version`/`git.commit`/`git.branch`/`build.epoch`，可反查该包由哪个提交构建；`build.sh` 在 CI 中会校验源码提交与 `GITHUB_SHA` 一致，并在打包后自检包内指纹，不一致直接失败，不会产出无法追溯的包
- 依赖 jar 不再提交进 Git，`lib/` 已加入 `.gitignore`

### 方式二：Maven

```bash
./scripts/bootstrap-maven.sh
mvn clean package
```

`bootstrap-maven.sh` 会调用 `build.sh --libs-only` 准备依赖，然后用 `install:install-file` 把 Spigot API 与 H2 安装到本地 Maven 仓库；`pom.xml` 不再使用 `system` scope 依赖。

- 运行测试与覆盖率门槛：`mvn -B verify`
- 生成 jar 同时附带 sources / javadoc（配置见 `pom.xml`）

### CI 与发布

`.github/workflows/ci.yml` 与 `release.yml` 已提交到远端 `master`（工作流提交 `12560ae` → `6110186` → `cc8b2bf` → `1d696f0`），包含：

- `.github/workflows/ci.yml`：JDK 8 / 17 / 21 / 25 构建与 `mvn -B verify` 测试矩阵，JDK 17 矩阵任务运行 `mvn -B -Pquality verify`（编译 lint / Checkstyle / SpotBugs / OSV 漏洞扫描 / JaCoCo 覆盖率门槛），并保留 Paper / Purpur / Folia 服务端冒烟；顶层 `permissions: contents: read`，所有 Action 固定 40 位 commit SHA。
- `.github/workflows/release.yml`：仅由 `v*` tag 触发；`test`（JDK 8/17/21/25）与 `quality`（Checkstyle/SpotBugs/OSV/JaCoCo/许可证）两个门禁 job 均通过后，`release` job（`needs: [test, quality]`）才获得 `contents: write`，用 `SOURCE_DATE_EPOCH=$(git log -1 --format=%ct) ./build.sh` 构建并上传 JAR、SHA-256、构建日志、源提交/版本/构建命令元数据，再下载远端资产核对校验和。

r10 最新远端实测（2026-12-19，提交 `d5be6d2a`，tag `v1.5.44`）：CI run `50489945163` 的 6 个 job（JDK 8/17/21/25、quality、server-matrix）与 Release run `50489947564` 的 6 个 job（JDK 矩阵 8/17/21/25、质量/OSV/许可证、发布）结论均为 success；Release id `486477591` 资产 `XrSearch-1.5.44.jar` 为 5,537,207 字节、SHA-256 `09987f3326c237c7e2b915191c7dbccd12fa5c31adaea077d98f4cdee4919309`，下载 `sha256sum -c` 通过且与本机同提交 `build.sh` 产物逐字节一致，证据 `verification/logs/github-actions-1.5.44-r10.txt`、`verification/logs/release-verify-1.5.44-r10.txt`。

历史记录：远端 Actions 实测：CI run `50078279068`（head `1d696f0`）已完成，JDK 8/17/21/25、quality、server-matrix 共 6 个 job 的 conclusion 均为 success；此前暴露的 `release.yml` 步骤名冒号 YAML 解析错误与 PaperMC API 缺 `User-Agent` 导致的 403 已分别修复并纳入该通过 run。Release 工作流首次门禁发布已通过：当时 `v1.5.44` tag（解引用 `cb8ca65`）触发 Release run `50081236375`，`test`（JDK 8/17/21/25）、`quality`（Checkstyle/SpotBugs/OSV/JaCoCo/许可证）与 `release` 共 6 个 job 的 conclusion 均为 success，`release` job 自动更新 Release 正文源提交为 `cb8ca65` 并覆盖上传 `XrSearch-1.5.44.jar`（首次资产 SHA-256 `86cd42baed449ce07c8ad17d4350e5ee84ec235f4ab9fbb29f1394daef437dc9`）；下载后 `sha256sum -c` 通过。随后 `v1.5.44` tag 已与最终 `master` 对齐（包含全部文档与 CI 健壮性提交）并重新触发 Release 工作流；当前 Release 正文源提交、run ID 与资产 SHA-256 以 GitHub Release / Actions 页面为准，首次记录见 `verification/logs/release-verify-1.5.44.txt` 与 `verification/logs/github-actions-1.5.44.txt`。

2026-12-18 第三轮（P0-01/P0-02/P2-01）与第四轮 r4 补齐闭环的本地验收结果见 [VERIFICATION.md](VERIFICATION.md) 顶部“2026-12-18 第四轮 r4 补齐闭环验收”小节与 `verification/logs/*-r4*`（4 JDK 矩阵 216 tests、quality/OSV、许可证、崩溃恢复 8 场景、四服务端矩阵与真实 mineflayer 客户端开箱拾取重跑）。

本地等价验证命令：

```bash
./build.sh
./scripts/bootstrap-maven.sh
mvn -B verify
bash verification/check-rollback-safe.sh
```

## 命令与权限

主命令：`/xrs`（别名 `/xrsearch`、`/loot`）。

常用命令：

| 命令 | 说明 | 权限 |
| --- | --- | --- |
| `/xrs help [页码]` | 查看帮助 | 无 |
| `/xrs list` | 列出战利品表 | `xrsearch.command.list` |
| `/xrs info <表>` | 查看表详情 | `xrsearch.command.info` |
| `/xrs create <表>` | 创建战利品表 | `xrsearch.command.create` |
| `/xrs delete <表>` | 删除战利品表 | `xrsearch.command.delete` |
| `/xrs rename <旧名> <新名>` | 重命名表 | `xrsearch.command.manage` |
| `/xrs copy <源表> <目标表>` | 复制表 | `xrsearch.command.manage` |
| `/xrs edit <表>` | 打开游戏内编辑器 | `xrsearch.command.edit` |
| `/xrs editor` | 查看网页编辑器地址 | `xrsearch.command.edit` |
| `/xrs link <表> [分级]` | 绑定看向的方块 | `xrsearch.command.link` |
| `/xrs unlink` | 解除看向方块的绑定 | `xrsearch.command.unlink` |
| `/xrs auto <表> [半径]` | 扫描附近容器并绑定 | `xrsearch.command.link` |
| `/xrs add <表> ...` | 添加条目/物品/CE 物品/金钱/经验/命令/消息 | `xrsearch.command.manage` |
| `/xrs remove <表> <序号>` | 删除条目 | `xrsearch.command.manage` |
| `/xrs time <表> <时间>` | 设置冷却（`300`/`5m`/`1h`/`-1`） | `xrsearch.command.manage` |
| `/xrs global\|autoloot\|break\|round <表> [true\|false]` | 切换表行为 | `xrsearch.command.manage` |
| `/xrs cost <表> <金额>`、`rolls`、`searchtime`、`permission` | 设置表属性 | `xrsearch.command.manage` |
| `/xrs condition\|command\|message\|collection <表> add\|remove ...` | 管理条件、命令、消息、子奖池 | `xrsearch.command.manage` |
| `/xrs give <玩家> <表> [次数]` | 直接发奖 | `xrsearch.command.give` |
| `/xrs aniget <表>`、`/xrs anigive <玩家> <表>` | 动画界面预览/发奖 | `xrsearch.command.give` |
| `/xrs spill <表> <x> <y> <z> [世界]` | 在指定位置洒出战利品 | `xrsearch.command.spill` |
| `/xrs reset <表\|all> [玩家]` | 重置冷却 | `xrsearch.command.reset` |
| `/xrs points [表]` | 查看已绑定搜刮点 | `xrsearch.command.list` |
| `/xrs compat [report]` | 诊断报告 | `xrsearch.command.info` |
| `/xrs backup [list\|restore <名称>]` | 备份/恢复配置 | `xrsearch.command.backup` |
| `/xrs status` | 存储、会话、网页状态 | `xrsearch.command.info` |
| `/xrs migrate` | 把 `data.yml` 合并到当前数据库 | `xrsearch.command.migrate` |
| `/xrs clean` | 清理过期数据 | `xrsearch.command.clean` |
| `/xrs claims list` | 列出待人工对账的领奖记录（含状态、尝试代次、扣费前/退款前余额） | `xrsearch.command.claims` |
| `/xrs claims refund <operationId>` | 人工对账：对 WITHDRAWING/PAID 确认已扣费并退款一次 | `xrsearch.command.claims` |
| `/xrs claims writeoff <operationId>` | 人工对账：核销（确认未扣费，不退款） | `xrsearch.command.claims` |
| `/xrs claims confirm-credited <operationId>` | 人工核对：provider 回执 FALSE 拒绝；TRUE/null 对未决退款链确认到账，仅补 REFUNDED 终态不再加款（FAILED 无 TRUE 拒绝） | `xrsearch.command.claims` |
| `/xrs claims confirm-not-credited <operationId>` | 人工核对：发起新显式授权（attempt+1，先审计与落盘 REFUND_RETRYING 再最多 deposit 一次）；允许 REFUNDING/REFUND_RETRY_FAILED 或 provider FALSE 的 RETRYING/UNKNOWN，同一授权重复调用不增 deposit | `xrsearch.command.claims` |
| `/xrs claims confirm-attempt-failed <operationId> <理由>` | 独立人工核对：无回执时把 RETRYING/UNKNOWN 记为 REFUND_RETRY_FAILED（attempt 不变、非空理由、不调 Vault），之后可再新授权 | `xrsearch.command.claims` |
| `/xrs test <表>`、`/xrs touch` | 调试预览 | `xrsearch.command.debug` |
| `/xrs reload` | 重载配置与战利品表 | `xrsearch.command.reload` |
| `/xrs version` | 版本与兼容信息 | 无 |

权限节点：

- `xrsearch.*`：全部权限（`plugin.yml` 默认 `false`，需服主/权限插件授予）
- `xrsearch.admin`：管理总权限（默认 `false`，需显式授予）
- `xrsearch.use`：允许搜刮（默认所有玩家，`true`）
- `xrsearch.bypass`：无视搜刮冷却（默认 `false`）
- `xrsearch.speed.10` / `xrsearch.speed.50`：搜刮速度 +10% / +50%
- `xrsearch.command.*`：各子命令权限，见 `plugin.yml`

## 配置说明

主配置位于 `plugins/XrSearch/config.yml`，修改后执行 `/xrs reload`。重载采用整体快照替换：新配置完整构建成功后才生效，旧会话继续使用旧快照。

- `general`：调试开关、自动保存间隔
- `search`：默认搜刮时长、品质倍率、权限加速、格子摆放/揭示顺序、占位物品、格内进度与四档底色、空手/潜行要求、移动/受伤取消、自动拾取、关闭处理、进度条样式、允许绑定的方块
- `protection`：爆炸、活塞、漏斗、液体、火焰、方块放置保护开关
- `storage`：存储类型（H2 / MySQL / YAML）、H2 文件路径、MySQL 地址/端口/库名/账号/密码/前缀/连接池大小/SSL/时区（`server-timezone`，默认 `Asia/Shanghai`）
- `web-editor`：默认 `enabled: false`（需显式开启）；监听地址（默认 `127.0.0.1`）、端口（默认 `8765`）、访问 token、是否允许远程访问、对外展示地址
- `messages.yml`：所有提示文本与占位符
- `loot/*.yml`：战利品表；也可以全部通过命令与编辑器管理

存储行为：

- H2 为默认存储，数据文件位于插件目录下
- MySQL/MariaDB 适合群组服共享冷却
- 数据库初始化失败时插件不会崩溃，会显式降级到 YAML 并在 `/xrs status` 与日志中给出原因
- 数据库恢复后执行 `/xrs migrate` 可把 `data.yml` 合并回数据库
- MySQL 连接取用前会校验有效性，失效后自动丢弃并重连，不再依赖已废弃的 `autoReconnect`
- 关服等待落盘超过 5 秒时，未写完的点位会应急写入插件目录的 `points-recovery.yml`；下次启动会在日志提示，确认内容后手动替换或合并 `points.yml` 并执行 `/xrs reload`

## Web 编辑器安全须知

网页编辑器用于在浏览器里可视化编辑战利品表：

- 默认只监听 `127.0.0.1:8765`，`allow-remote: false`，不要直接暴露到公网
- `token` 留空时会自动生成随机 token；可用 `/xrs editor` 查看带 token 的本机地址
- 优先使用 `X-Token` 请求头传递 token，避免 token 进入访问日志与浏览器历史；浏览器页面通过地址栏参数打开属于本机便利用法
- token 校验失败会触发限流与临时锁定，请勿将其当作公网认证使用
- 如需远程访问：修改 `bind` 并在反向代理（Nginx / Caddy）后启用 HTTPS、来源 IP 白名单与基础认证；只开放必要端口，代理层不要记录带 token 的 URL
- 网页服务按 Host / Origin 做跨站防护，但不应替代网络层访问控制
- 不使用时建议直接关闭网页编辑器配置并重启/重载

## 测试

```bash
./scripts/bootstrap-maven.sh
mvn test
```

测试覆盖纯函数（条件检查、品质计算、掉落边界、Web 安全、备份路径、状态容器等）以及存储、并发、状态机与 WebEditorServer 真实本机 HTTP 路由/鉴权/限流/错误分支逻辑。测试宿主实现 `XrSearchContext`，不依赖 `JavaPlugin` 或 `sun.misc.Unsafe`。实机冒烟范围与日志见 [VERIFICATION.md](VERIFICATION.md)。

## 许可证

GPL-3.0，详见 [LICENSE](LICENSE)。
