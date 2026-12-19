# 更新日志

本项目遵循“只记录可复核事实”的原则；版本号与 `pom.xml`、`plugin.yml`、`build.sh` 保持一致。

## 1.5.44 — 2026-12-19 第十轮整改（P1-01 退款尝试代次状态机、P2-01 对称回执守卫、P3-01 幂等审计）

- P1-01 退款可达性：`ClaimJournal.State` 末尾追加 `REFUND_RETRY_FAILED`、`REFUND_RETRY_UNKNOWN`；退款链第 9 列持久化 `refundAttempt`（兼容旧 6/7/8 列，旧 8 列退款链 attempt=1）。明确 `DEPOSIT_FAILED` 先 fsync 记录 FAILED；UNKNOWN/异常/入账后终态写失败 fsync 记录 UNKNOWN；转换后调用前崩溃保持 `REFUND_RETRYING(attempt+1)`。管理员每次新显式授权先固定审计 ID 与 CAS fsync `REFUND_RETRYING(attempt+1)` 再最多调用一次 deposit；FAILED 或 provider FALSE 的 RETRYING/UNKNOWN 可再新授权，无回执需先执行新增 `/xrs claims confirm-attempt-failed <op> <理由>` 独立核对；恢复线程对所有已入账/重试消费路径不重复 deposit，仅 provider TRUE 补终态。
- P2-01 对称回执：`confirm-credited` 先查询 provider 回执；明确 FALSE 直接 REJECTED 且不改 WAL/余额/审计，TRUE 只补终态不调 deposit，仅 null 允许人工核对；`REFUND_RETRY_FAILED` 无 TRUE 拒绝。
- P3-01 审计可靠：新增 `ManualAuditLog`（循环写完全部字节、失败截断并 force、写前裁半行、固定 `id`/幂等 `key`、outcome `.pending` sidecar 重启幂等补写）；审计写失败返回 UNKNOWN 并通过重启补写，不静默丢行或重复加款；`/xrs claims list` 显示 `#attempt`，消息与帮助同步。
- 回归与证据：新增 `RefundRetryLivenessAndAuditTest` 8 项，先失败日志 `verification/logs/mvn-targeted-1.5.44-r10-prefix-fail.log`（5 tests / 4 failures）；定向 58 tests 全过（`mvn-targeted-1.5.44-r10-final.log`）；四 JDK 全量 256 tests 全过；quality 256 tests、Checkstyle 0、SpotBugs 0、OSV 4 组件 0 漏洞；真实进程崩溃 `CRASH_RECOVERY_PASS=18 FAIL=0`；回滚兼容 `ROLLBACK_COMPAT_PASS=22 FAIL=0`。详细证据见 `VERIFICATION.md` 第十轮小节。

## 1.5.44 — 2026-12-19 第八轮整改（P0-01 fail-closed、人工核对可审计、回滚双阻断与显式迁移）

- P0-01 阻断关闭：`SearchManagerDataLayer` 移除按共享余额推断单笔退款的兜底。`REFUNDING` 恢复/重试默认 fail-closed：仅当 `VaultHook.verifyRefunded(operationId)` 提供 provider 可验证回执时才决策（TRUE 只补 REFUNDED 终态、FALSE 才重试一次 deposit）；无回执时即使余额恰好等于退款前或退款前+金额，也不自动再次加款、不自动写终态，保持持久化 REFUNDING 未决并进入人工对账队列。
- 人工核对可审计：新增 `confirmRefundCredited(op, actor)` 与 `confirmRefundNotCreditedAndRetry(op, actor)`（及 `/xrs claims confirm-credited|confirm-not-credited`、对应消息键），人工决定写入 `claims.journal.manual-audit.log`；若 provider 回执已确认到账则拒绝“确认未退”以免重复加款。
- P1-02 重启队列：`recoverPendingClaims` 结束后以 WAL 最新记录重建人工对账队列（覆盖 NaN 快照、Vault 未就绪、余额不匹配、WAL 写失败），队列记录保留最新 `state` 与 `balanceBeforeRefund`；`/xrs claims list` 展示状态与退款前余额。
- P1-01 回滚门禁：`verification/check-rollback-safe.sh` 对 REFUNDING 与 REFUNDED 均 fail-closed 退出码 1，删除与旧版实测相反的保证；新增 `verification/migrate-rollback-safe.sh` 显式迁移（拒绝未决 REFUNDING，归档 REFUNDED 操作全部原始行到 `.refunded-audit`，不伪造 ROLLED_BACK）；新增 `verification/legacy-r4/` 旧版 r4（8b4e6c4）真实 `ClaimJournal` 源码与 `verification/rollback-compat-test.sh` 可执行回滚兼容测试。
- P2-01/P2-02：`ReconciliationConcurrencyTest` 增加外部交易恰好等于 cost/阈值、同玩家两笔同金额一成一败、重启 NaN/不匹配/Vault 缺失队列、人工核对审计等回归（先失败日志 `verification/logs/mvn-targeted-1.5.44-r8-prefix-fail.log`）；README/VERIFICATION/CHANGELOG/脚本帮助同步 fail-closed 与回滚迁移说明。
- 验证结果与命令日志见 `VERIFICATION.md` 第八轮小节与 `verification/logs/*-r8*`。

## 1.5.44 — 2026-12-18 第七轮整改（剩余风险闭环：Vault 三态、回滚检查、7 台矩阵、构建规范化与 429 重试）

- Vault 异常/入账未知边界：`VaultHook` 新增 `depositStatus(UUID,double)` 与常量 `DEPOSIT_FAILED/DEPOSIT_SUCCESS/DEPOSIT_UNKNOWN`，旧 `deposit(UUID,double)` 保持兼容；`SearchManagerDataLayer.attemptDepositAndFinalize` 收到 UNKNOWN 时先查 `RefundVerifier` 回执，再按退款前余额快照核对（已到账只补写 `REFUNDED` 不再加款；外部交易改动余额或 NaN 保持 `REFUNDING` 待人工核对）；`ReconciliationConcurrencyTest` 新增 4 个边界测试（全量 229→233 tests）。
- 回滚安全：新增 `verification/check-rollback-safe.sh`，按 operationId 取 WAL 最后状态，存在未决 `REFUNDING` 时退出码 1 阻止回滚，否则退出码 0 并提示备份；README 已补回滚前检查步骤。
- 服务端矩阵：本机新增 Paper/Purpur/Folia 1.20.4（Java 17）实机验证，矩阵 4→7 台；`run-server-matrix.sh` 输出并记录被测 JAR SHA-256，确保实机日志与 Release 资产同一哈希。
- 构建与稳定性：`build.sh` 将 MANIFEST `Created-By` 规范化为 `XrSearch reproducible build`，把 `build-info.properties` 的 `git.branch` 在提交命中 tag 时统一写 tag 名（消除本地 master 与 CI detached HEAD 的差异），并把 zip 条目时间统一按 UTC 拆分（消除本地 UTC+8 与 CI UTC 的 DOS 时间戳差异；同 JDK 17 下本地与 Release 构建字节一致，跨 JDK 主版本字节码不同，不作跨主版本字节一致承诺）；新增 `.mvn/maven.config` 429 重试参数与 `verification/maven-429-retry-probe.py` 可复现探针（带配置成功/不带配置失败）。
- 外部边界：评审基线归档 SHA-256 `bd7eba9c…` 多格式多提交复算仍不可复现，记录于 `verification/logs/baseline-archive-sha-1.5.44-r7.log`；Spigot 全版本、Purpur 其余版本、1.9~1.21.x 其余小版本与官方 Mojang 图形客户端仍按“代码声明支持、未实机验证”标注。
- 验证结果见 `VERIFICATION.md` 第七轮小节与 `verification/logs/*-r7*`；公共 API/命令/配置键/权限/WAL 格式保持兼容。

## 1.5.44 — 2026-12-18 第六轮整改（P0-01 人工对账并发互斥与持久化 REFUNDING/REFUNDED 退款状态机）

- P0-01 持久化退款状态机：`ClaimJournal.State` 追加 `REFUNDING`、`REFUNDED`（原 6 个状态声明顺序不变）；`ClaimRecord` 新增 `balanceBeforeRefund` 退款前余额快照（WAL 第 8 列，6/7/8 列旧日志全部可读）；`doMarkRefunding` 只允许从 `WITHDRAWING/PAID` 原子转入并作为唯一退款权门槛，`doMarkRefunded` 只允许从 `REFUNDING` 转入（已是 `REFUNDED` 幂等成功），`doRollback` 拒绝 `REFUNDING/REFUNDED`，`doCommit`/`doMark` 拒绝退款链状态，`pending()` 与压缩排除 `REFUNDED`。新增同步/异步 `markRefunding(Async)`、`markRefunded(Async)` 以及 `Storage/YamlStorage/SqlStorage` 的 `markClaimRefundingNow/Async`、`markClaimRefundedNow/Async`（默认方法兼容外部 Storage）。
- P0-01 per-operation 互斥与恢复/命令统一抢占：`SearchManagerDataLayer` 新增 `reconciliationInFlight` 原子集合；`resolveReconciliation` 必须先抢占成功才读取/推进记录，`recoverPendingClaims` 对每条记录同样先抢占再重读 WAL 最新状态，管理员命令与启动恢复线程共用同一把锁；`findLatestClaimRecord` 始终以 WAL 最新记录为准，不再使用队列里的旧快照。
- P0-01 退款流程：任何退款（自动/人工）都先 `markClaimRefundingNow(op, 退款前余额)` 落盘再调用 `VaultHook.deposit`，成功后才 `markClaimRefundedNow(op)` 写终态；r6 当时 `REFUNDING` 记录重试/恢复按 `VaultHook.verifyRefunded` 或退款前余额快照核对（该共享余额推断在 r8 评审中被证实可导致二次入账/漏退错终，已完整移除并改为 fail-closed + provider 回执/显式人工核对）；对 `REFUNDING` 的核销一律拒绝；`Vault` 未启用时保持原 `PAID/WITHDRAWING` 状态不写 `REFUNDING`；退款成功后 `REFUNDED` 终态写入失败返回 false 且记录保持 `REFUNDING`（r8 起该路径的余额推断已移除，改为 fail-closed + provider 回执/显式人工核对）。
- P0-01 回归测试：新增 `ReconciliationConcurrencyTest`（8 tests）——16 线程并发 `resolveReconciliation(refund=true)` deposit 恰好 1 次、REFUNDED 终态写失败重试不二次 deposit、deposit 成功后终态落盘前崩溃重启不重复加款、并发 refund/writeoff 仅一方成功、REFUNDING 意图写失败不调用 deposit、deposit 失败保留 REFUNDING 且恢复只重试一次、NaN 快照等待 provider 回执、回执 FALSE 允许恰好一次重试。修复前基线运行 4/4 失败（6 个线程同时退款成功、4 个线程并发成功、终态写失败仍报告成功、无 REFUNDING 状态），日志 `verification/logs/reconciliation-concurrency-before-1.5.44.log`。全量测试 221→229。
- P0-01 崩溃探针与脚本：`CrashRecoveryProbe` 新增 `admin_concurrent`（真实扣费后 SIGKILL + 16 线程并发人工退款只退一次）与 `refunding_crash`（REFUNDING 落盘 + deposit 成功一次 + REFUNDED 终态写入失败后 SIGKILL，重启在 r8 起改为 fail-closed 保持未决并等待人工核对/回执）两个阶段；`verification/crash-recovery-test.sh` 由 10 场景增至 12 场景，`CRASH_RECOVERY_PASS=12 FAIL=0`。
- 文案与文档：`messages.yml` 的 `claims.refund-ok` 改为“WAL 已写入 REFUNDED 终态”（键与 `%op%` 占位符不变）；README 更新 WAL 状态机、人工对账互斥说明与测试数；公共 API、命令名与别名、配置键、权限均未变（`xrsearch.command.claims` 仍 default=false）。
- 验证结果见 `VERIFICATION.md` 2026-12-18 第六轮小节与 `verification/logs/*-r6*`、`verification/logs/reconciliation-concurrency-before-1.5.44.log`。

## 1.5.44 — 2026-12-18 第五轮整改（P1-01 未知余额 fail-closed 与人工对账、P2-01 兼容范围与实机证据分离）

- P1-01 扣费入口 fail-closed：`SearchManager` 在 `cost > 0` 且扣费前 `VaultHook.balanceOrNaN` 为 NaN（含 Vault 未启用、`getBalance` 抛异常）时 **不写 WITHDRAWING、不调用 `withdrawStatus`**，回滚 BEGIN、释放点位锁并提示 `general.no-economy`；异步 WAL fence 与同步兼容路径都加了这道闸门，杜绝把 NaN 快照写进 WAL。
- P1-01 恢复不再用余额差当退款凭证：`SearchManagerDataLayer.recoverPendingClaims` 重构为“证据优先”——WITHDRAWING 只在 (a) provider 幂等回执明确回答未扣费，或 (b) 当前余额与 `balanceBefore` 完全一致（余额未动）时自动回滚且**不退款**；余额差恰好等于 cost、余额未知/NaN、外部交易造成不匹配一律保留未决并进入人工对账队列。PAID（本次扣费同步成功回执）与 provider 回执确认已扣费的记录仍自动退款一次；零成本记录直接回滚。
- P1-01 人工对账队列与命令：新增 `pendingReconciliations()/isPendingReconciliation()/resolveReconciliation(op, refund, actor)`，无法判定经济状态的 WITHDRAWING 在启动恢复时以 warning 列出并排队；新增 `/xrs claims list`、`/xrs claims refund <operationId>`、`/xrs claims writeoff <operationId>`（权限 `xrsearch.command.claims`，default=false，纳入 `xrsearch.*` 与 `xrsearch.admin` 子权限），退款 false/异常或 Vault 未启用时记录保持未决可重试，已处理的 operationId 重复对账会被拒绝。消息新增 `claims.*` 段。
- P1-01 provider 回执 SPI：`VaultHook.DebitVerifier`（`Boolean debited(String operationId)`，TRUE/FALSE/未知）+ `setDebitVerifier/verifyDebited`，为支持交易号/幂等回执的经济实现提供明确证据入口；未安装时返回 `null`，恢复逻辑按“未知”处理，绝不据此退款。
- P1-01 回归测试：`PaymentRecoveryAtomicityTest` 9→14 tests，新增“getBalance 抛异常 -> 不写 WITHDRAWING/不扣费”、“NaN 快照不退款并排队 + 管理员核销一次”、“外部交易余额不匹配不退款”、“恢复期余额不可读保留未决”、“provider 回执 TRUE/FALSE 分别退款/不退款”；既有 WITHDRAWING 用例改为断言“自动恢复 0 退款 + 人工确认后只退一次”。全量测试 216→221。
- P1-01 崩溃探针与脚本：`CrashRecoveryProbe` 新增 `nan_balance`（`getBalance` 抛异常得到的 NaN 快照，未扣费即 SIGKILL）与 `external_tx`（崩溃窗口内外部交易使余额 70）两个阶段，恢复流程改为“自动恢复不退款 -> 模拟管理员 `/xrs claims` 决策 -> 幂等重跑”；`verification/crash-recovery-test.sh` 由 8 场景增至 10 场景，`CRASH_RECOVERY_PASS=10 FAIL=0`。
- P2-01 兼容范围与实机证据分离：README 首页把“代码兼容范围（声明支持）”与“实机已验证”拆成两条，并显式列出未验证边界；兼容矩阵增加“状态/仓库内证据”两列，逐行标注实机已验证（Paper 1.8.8/1.16.5、Folia 26.3、Paper 26.4，附日志路径）、CI 冒烟已验证（Paper/Purpur/Folia 1.20.4，仅启动/重载/状态/关服）、代码声明支持未实机验证（Spigot 全版本、Purpur 其余版本、1.9~1.21.x 其余小版本）、未验证（官方 Mojang 图形客户端）；VERIFICATION.md 同步该边界。
- 验证结果见 `VERIFICATION.md` 2026-12-18 第五轮小节与 `verification/logs/*-r5*`；公共 API、配置键、命令名与别名、消息占位符、WAL 6/7 列数据格式均保持兼容。

## 1.5.44 — 2026-12-18 第四轮 r4 补齐闭环（operationId 余额账本与真实客户端复验）

- P0-02 operationId 余额快照账本：`ClaimJournal.ClaimRecord` 新增 `balanceBefore`，WAL `WITHDRAWING` 可选第 7 列持久化扣费前 Vault 余额快照；`VaultHook.balanceOrNaN(Player/UUID)` 提供余额读取；`Storage/YamlStorage/SqlStorage` 新增带快照同步/异步重载并保留旧签名兼容；`SearchManager` 在 WITHDRAWING 前记录快照；`SearchManagerDataLayer.recoverPendingClaims` 比对当前余额与快照/扣除成本：未扣费直接回滚不退款，已扣费走确认退款，未知保留未决重试，彻底消除“WITHDRAWING 落盘但尚未扣费”被错误退款窗口。
- P0-01 测试按验收条文逐条补强：`ClaimJournalIoAffinityTest` 3→7 tests，覆盖 1000ms 延迟与 BEGIN/AWARDED/COMMITTED/ROLLED_BACK 写失败下开箱、首次揭示、正常完成、取消四条路径；`PaymentRecoveryAtomicityTest` 7→9 tests，新增余额快照判定与未知余额保留未决；`CrashRecoveryProbe`/`crash-recovery-test.sh` 新增 `before_charge` 场景，共 8 场景（`CRASH_RECOVERY_PASS=8 FAIL=0`）。
- 真实协议客户端复验：重跑 mineflayer `XrBot` 连接 Paper 1.8.8、Paper 1.16.5、Folia 26.3（开始期间退出重进），均成功打开“民用物资箱”点击拾取进入背包且冷却拒绝、BOT_RC=0、服务端无 ERROR/SEVERE/ThreadAccess；日志 `verification/logs/*-r4-1.5.44.log`。
- 全量验证：JDK 8/17/21/25 各自 `mvn -B clean verify` 均 **216 tests, 0 failures/errors/skips**、JaCoCo 通过；`mvn -B -Pquality verify` Checkstyle 0/SpotBugs 0/OSV 0 漏洞；许可证脚本退出码 0；修正后崩溃脚本 8/8 PASS；服务端矩阵 Paper 1.8.8/1.16.5、Folia 26.3、Paper 26.4 全部 PASS（4 份日志 0 ERROR/SEVERE/ThreadAccess）。日志 `verification/logs/*-r4*`。
- 评审源码归档 SHA-256 审计：实际下载 codeload 候选归档并对全部 45 个提交穷举 git archive 多格式/多前缀共 1080 份字节流均不匹配目标 `dda113ad...`；因原始归档字节未提供无法伪造复现，完整审计见 `verification/logs/baseline-archive-sha-audit-1.5.44-r4.log`。

## 1.5.44 — 2026-12-18 第三轮整改（P0-01/P0-02/P2-01 阻断项清零）

- P0-01 ClaimJournal IO 亲和：`ClaimJournal` 改为独占单线程 daemon 执行器 `XrSearch-ClaimJournal-IO-1`，加载/读取/追加/force/512 条压缩/临时文件原子 move 全部只在该线程执行；构造器仅投递异步加载，不在调用线程读盘；同步公开方法在服务器主线程/区域线程立即抛 `IllegalStateException`，存储层 `*ClaimNow` 返回 false 且 `pendingClaims()` 返回空；新增 `beginAsync/markAsync/commitAsync/rollbackAsync` 与包级测试构造器 `(File, Logger, Consumer<String>)` 可注入磁盘延迟/失败。`SearchManager` 在服务器线程开箱改走异步 WAL fence（BEGIN → WITHDRAWING → Vault 扣费 → PAID）全部落盘后才创建/打开会话；首件揭示前异步写 AWARDED，失败保持隐藏、关界面并保留 PAID 未决等待恢复；完成时异步 COMMITTED，成功后才发额外奖励；同时修复异步失败路径点位锁泄漏与启动恢复重试误抢在线会话 operationId（`activeClaimOperations`）。
- P0-02 扣费/WAL 原子性：WAL 新增 `WITHDRAWING` 状态（`BEGIN → WITHDRAWING → PAID → AWARDED → COMMITTED/ROLLED_BACK`）；`VaultHook.withdrawStatus` 区分明确失败/成功/调用异常未知，未知时保留 WITHDRAWING 不误回滚；`markClaimPaidNow` 失败仅在退款回执明确成功时回滚，退款 false/异常/未启用保留未决；启动恢复线程移动到 `VaultHook.init()` 之后，按 30 秒重试且跳过活跃会话；恢复逻辑对 BEGIN 回滚、WITHDRAWING/PAID 仅在 Vault 启用且 `deposit` 回执 true 后回滚，否则保留未决。`CrashRecoveryProbe` 与 `verification/crash-recovery-test.sh` 重写：真实 Vault 扣费到 WITHDRAWING 后 SIGKILL（PAID 前），覆盖 Vault 缺失、退款返回 false、退款抛异常、恢复前二次 SIGKILL、AWARDED/COMMITTED 回归，跨 7 个场景验证净损失 0、不重复退款/发奖。
- P2-01 旧同步 API 守卫：`XrSearch.reloadAll()`/`reloadAllChecked()` 在服务器主线程/区域线程立即拒绝（记录警告，不读配置/不写盘，后者返回 false），异步入口 `reloadAllAsync(Consumer<Boolean>)` 写入 Javadoc；`LootTable.save(File)` 在服务器线程立即抛 `IllegalStateException` 且不触碰文件，Javadoc 指向 `LootManager.saveAsync`；`LootManager.save(table)` 既有服务器线程拒绝保持。
- 回归测试：新增 `ClaimJournalIoAffinityTest`（3）、`PaymentRecoveryAtomicityTest`（7）、`LegacySyncApiGuardTest`（2），全量测试从 198 增至 210；先运行新增测试得到修复前真实失败日志 `prefix-11..13-*-before-1.5.44.log`，修复后同一命令 12/12 通过。
- 验证结果（2026-12-18，JDK 8/17/21/25 各自 `mvn -B clean verify` 均 210 tests 0 failures/errors/skips 且 JaCoCo 通过；`mvn -B -Pquality verify` Checkstyle 0、SpotBugs 0、OSV 4 组件 0 漏洞、许可证通过；崩溃脚本 `CRASH_RECOVERY_PASS=7 FAIL=0`；许可证脚本退出码 0；服务端矩阵 Paper 1.8.8/1.16.5、Folia 26.3、Paper 26.4 `PASS=4 FAIL=0`）。证据日志见 `verification/logs/*-r3*` 与 `VERIFICATION.md` 2026-12-18 小节。

## 1.5.44 — 2026-12-17 剩余验收项闭环（P0-01~P0-06 深化）

- P0-01：SqlStorage 的公开同步 API、init/flush/删除/查询以及 close/关服清理全部路由到专用 `XrSearch-JDBC-*` 执行器；主线程/区域线程不再执行 JDBC（含关服 H2 SHUTDOWN 与连接 close）。新增 `JdbcExecutorAffinityTest`。
- P0-02：重载改为“异步构建独立快照（config/messages/loot/points）+ 主线程一次性应用”；GUI/战利品表异步保存使用深拷贝快照并校验表对象版本；补充 config.yml 缺失时的默认资源快照回退；扩展 `GuiFileIoAffinityTest` 覆盖备份恢复与 `/xrs reload` 异步入口，新增 `ReloadSnapshotTest`。
- P0-03：ClaimJournal 的 BEGIN/PAID/AWARDED/COMMITTED/ROLLED_BACK WAL 接入真实 `SearchManager`/`SearchSession` 领取流程：扣费前持久化占位、首件奖励可见前推进 AWARDED、冷却落盘后 COMMITTED；失败补偿退款并回滚；启动恢复线程处理未决记录（PAID 通过 Vault 离线 UUID 退款，AWARDED 幂等补写冷却，全局点恢复 resetAt）；新增 `SearchClaimRecoveryTest` 与真实进程 `verification/crash-recovery-test.sh`（5 个 kill -9 窗口 × 两次重启）。
- P0-04/P1-02：YAML 关服状态机与防抖合并写盘加固；新增 `YamlShutdownRaceTest`（10000 次双线程交错）与 `YamlWriteAmplificationTest`（1000 次写入落盘 ≤20 次）。
- P0-05/P1-01：Folia 异步开始失败/退出清理与 AutoLink 分片预算加固；新增 `FoliaStartCleanupTest` 并扩展 `AutoLinkBudgetTest`。
- P1-05：删除失败显式回报与冷却恢复；新增 `DeleteFailureReportingTest`。
- P3-01：新增 `ExceptionLog` 限流告警，将全部 209 处 `catch (Throwable ignored)` 改为保留原容错行为并记录带上下文 warning；重复/未使用导入清理与质量检查（Checkstyle 0、SpotBugs 0）。
- 版本号升至 1.5.44；本地完整验证与远端发布状态以 `VERIFICATION.md` 和 GitHub Release 为准。
- 远端闭环（第二轮）：通过已登录 GitHub 网页会话将新版 `ci.yml`/`release.yml` 提交到 `master`（`12560ae`→`6110186`→`cc8b2bf`→`1d696f0`，修复 YAML 冒号与 PaperMC API User-Agent 403）；GitHub Actions CI run `50078279068` 的 JDK 8/17/21/25、quality、server-matrix 共 6 个 job 均为 success；首次门禁 Release run `50081236375`（当时 tag `cb8ca65`，JDK 8/17/21/25 测试、质量/OSV/许可证、发布 job 均为 success），自动更新 Release 正文源提交并上传 JAR（首次资产 SHA-256 `86cd42ba...`），下载 `sha256sum -c` 通过。
- 发布对齐：`v1.5.44` annotated tag 重指到最终 `master` HEAD（含全部文档与 CI 健壮性提交），master、tag 解引用、Release 正文源提交三者对齐；Release 工作流重新构建并覆盖资产，当前资产 SHA-256/run ID 以 GitHub Release 与 Actions 为准。
- 实机与实库：mineflayer 协议客户端 `XrBot` 连接 Paper 1.16.5（H2 与 MySQL 各一轮）实测右键开箱、GUI 搜刮拾取、冷却拒绝、`/xrs reset` 后再次拾取；另以 1.8.8 协议连接 Paper 1.8.8 实测开箱拾取 iron_sword/apple/breadx3 与冷却拒绝（`real-player-1.8.8-h2-bot-1.5.44.log`）；并接入本机 MariaDB 10.11.20 实库验证 MySQL 写入冷却行、冷却读取、重置删除 1 行与再次写入；Paper 26.4 + MariaDB 实库完成启动、`/xrs reload`、`/xrs points`、`/xrs reset all`。通过 ViaVersion/ViaBackwards/ViaRewind 协议翻译让 1.16.5 协议客户端接入 Folia 26.3：实测正常开箱拾取（apple/arrow）与“开始期间退出 60ms 后同账号重进”立即开箱拾取成功（applex6、arrowx10、breadx1），会话:0、无 ThreadAccess；Paper 26.4 RC2 因 ViaVersion 5.13.2 兼容报错未能接入协议客户端，已如实留档。日志见 `verification/logs/real-player-*`、`mysql-real-*`、`paper-26.4-viaversion-client-incompat-1.5.44.log`。
- CI 稳定性：`build.sh` 依赖下载增加 429 重试与备用 Maven 源；服务端矩阵改为轮询异步重载/状态日志；新增 `verification/download-ci-servers.py`（JSON 指数退避重试、服务端 jar curl 重试与 zip 完整性校验）并由 `ci.yml` 调用；CI run `50090045564`（head `36f5984`）6 个 job conclusion 均为 success。
- 修复前失败证据：保留 `ed7cc80` 基线编译失败日志，并新增 10 份定向代码回退（变异）日志（`verification/logs/prefix-01..10-*.log`），每份均记录真实 `AssertionFailedError` 与 `BUILD FAILURE`。

## 1.5.43 — 2026-12-17 二次整改（并发/IO/原子性）

### P0 阻断项

- P0-01 线程隔离：SqlStorage 在服务器主线程/区域线程拒绝 JDBC；`/xrs link`、`/xrs unlink`、`/xrs auto`、`/xrs reset`、`/xrs clean`、`/xrs reload` 等命令路径改为异步编排；启动数据库初始化与关服落盘移至 IO 线程并有界等待。
- P0-02 文件 IO：GUI 保存改为异步原子写并校验表对象版本；`/xrs reload`、备份恢复重载与关服落盘不在主线程执行文件读写。
- P0-03 崩溃原子性：新增 `ClaimJournal` 写前日志（BEGIN/PAID/AWARDED/COMMITTED）与恢复接口；SQL `commitLootAsync` 将冷却与跨服占位删除合并为单事务；YAML/SQL 暴露统一 WAL 异步方法。
- P0-04 YAML 关闭竞态：`YamlStorage` 使用生命周期状态机 + `fileWriteLock` 排空在途 writer，最终快照落盘后才清内存；旧 writer 按代数失效，close 幂等、closed 后 save 拒绝。
- P0-05 Folia 开始失败清理：`SessionRegistry` 引入 starting 租约、世代号与超时；`Scheduler.runFor` 返回空/未调度句柄、玩家退出/被踢与超时都会释放点位锁与跨服占位，迟到回调不能清新生代。
- P0-06 权限默认关闭：`plugin.yml` 所有 `xrsearch.command.*`、`xrsearch.admin`、`xrsearch.bypass` 等管理/绕过权限默认 `false`；仅 `xrsearch.use` 保持 `true`。

### P1/P2/P3

- P1-01 `/xrs auto` 异步分片：按时间（8ms）与方块数（384）预算让出区域线程，取消/退出回滚未落盘点位并停止写盘。
- P1-02 YAML 写合并：`setLastLootAsync` 50ms 合并窗口 + mutationVersion 代数，1000 次突发写入合并为一次快照并逐个回调真实结果。
- P1-03 版本与发布：版本号统一升至 1.5.43；v1.5.43 Release 已发布 JAR、SHA-256、构建日志与 verify 日志。Release 工作流更新稿（先过 quality/许可证门槛并上传日志）在本地 `workflow-updates` 分支，待具备 `workflow` scope 的账号推送。
- P1-04 CI：更新稿（JDK 8/17/25 矩阵、质量/OSV/文档链接检查、构建日志 artifact、Action 固定完整 SHA 与最小权限）已提交到本地 `workflow-updates` 分支；因当前凭据缺 `workflow` scope 尚未推送远端。
- P1-05 删除结果：Storage 新增 `*Checked()` 返回 `DeleteResult`；重置/清理命令只有全量成功才提示成功，失败恢复内存 globalResetAt 并保留兜底，禁止部分计数伪装成功。
- P2-01 工具链：JaCoCo 升级 0.8.14 支持 JDK 25，JDK 9+ 启用 `--release 8`。
- P2-02 Web 编辑器默认 `enabled: false`。
- P2-03 回归测试：新增 12 个测试类、14 个测试方法，总数 183；覆盖线程亲和、YAML 关闭竞态、WAL 恢复、Folia 清理、分片预算、GUI/备份 IO、权限默认与 Reload 竞态。
- P3-01/02 清理：移除调度失败在当前线程执行回调的兜底；质量工作流固定 SHA 与日志归档更新稿在本地 `workflow-updates` 分支待推送。

## 1.5.42 — 2026-12-17 安全与可靠性整改

### 修复（P0 阻断项）

- P0-01 权限：`compat backup-list` / `rollback` 独立校验备份管理权限；`status` 仅输出脱敏地址；完整编辑地址要求 `edit` 权限并通过私聊发送。
- P0-02 GUI/聊天：点击与聊天回调重新校验在线状态、edit 权限与表对象身份（防撤权、离线、重载后越权修改）。
- P0-03 线程亲和：异步调度失败时失败关闭，不在调用线程执行任务；持久化写盘统一走异步合并写，关服/故障才同步落盘。
- P0-04 跨服占位：SQL 存储新增事务化 `_reservations` 原子占位表，同玩家同点位并发只有一方进入发奖流程，崩溃残留按 TTL 接管清理。
- P0-05 持久化先于发奖：领奖记录写入成功后才在玩家线程发奖；失败批次回滚重试并写 outbox，重启恢复；YAML 写盘失败如实回调 false。
- P0-06 迁移：YAML → SQL 迁移单事务执行，同键仅保留较新时间（旧值不覆盖新值），失败全量回滚，记录迁移批次且幂等。
- P0-07 关服：`points.yml` 保存返回真实结果，检查脏状态与最后错误，失败时写 `points-recovery.yml` 紧急文件并报告失败。

### 修复（P1/P2/P3）

- P1-08 Web token 脱敏：公开 URL/日志仅输出基地址与 SHA-256 前 12 位指纹；完整地址只在游戏内私聊命令返回。
- P1-09 备份恢复：预校验、暂存、隐藏回滚副本、逐文件原子替换，任一失败回滚已替换文件并清理新增目标。
- P1-10 Web 保存：保存前校验悬空/循环 `collections` 引用；重载失败时恢复旧文件并返回 500。
- P1-11 许可证：发布 JAR 内嵌根 `LICENSE`（GPLv3）、`THIRD_PARTY_NOTICES`、H2 与 MySQL Connector/J 许可文本；两种构建方式均检查。
- P2-12 CI/Release：测试矩阵、静态检查、OSV 依赖漏洞扫描、服务端矩阵；Release 以完整验证为前置门槛，Action 固定完整 SHA。
- P2-13 参数校验：命令数值参数严格解析，拒绝 NaN/Infinity/非法进制/尾随字符/越界值且不产生物品。
- P2-14 连接池与写队列：连接有效性校验移出池锁；冷却写入队列固定容量 100000、原子计数，满时失败关闭。
- P2-15 可复现构建：固定 `maven-install-plugin` 版本、统一 `outputTimestamp`、支持 `SOURCE_DATE_EPOCH`，`build.sh` 重写 zip 条目时间戳。
- P3-16 质量：编译 lint `-Werror`、Checkstyle 与 SpotBugs（quality profile），清理空块与重复告警。
- P3-17 文档：新增本文件、`SECURITY.md`、Issue 模板、许可证声明与文档链接/版本一致性检查脚本。

### 数据兼容与升级说明

- 配置文件、命令与既有数据格式保持兼容；SQL 首次启动自动创建 `_reservations`、`_migration_batches` 辅助表。
- 内嵌 MySQL Connector/J 升级至 8.4.0（修复 8.0.33 已知高危漏洞，字节码 Java 8 兼容）；`lib/` 由构建脚本按 SHA-256 下载，不入 Git。
- `Storage` 新增的异步/占位方法均带 `default` 实现（Java 8 兼容），外部存储实现无需强制修改。
