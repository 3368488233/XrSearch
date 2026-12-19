# 验证记录

本文件只记录仓库内可复核的验证结果；没有落到本仓库的实机结论不写成“已验证”。

## 2026-12-19 第八轮整改验收（P0-01 fail-closed、P1-01 回滚门禁与迁移、P1-02 重启队列、P2 测试/文档）

- 评审基线：默认分支 `master`，版本 1.5.44，评审归档 SHA-256 `805abdaee622228a6f3df12135e700a2956d7faf3f5e8fbf0a149e55b1c351f9`；本轮开始前 HEAD `1ca662ed8242e2f86cf30692420bfe23602ab6e8`，既有 233 tests；保留 r6/r7 的 per-operation 互斥、持久化 REFUNDING/REFUNDED、Vault 三态与 233 项测试。
- P0-01：移除 `finalizeRefunding` 与 `attemptDepositAndFinalize` 中所有按共享余额推断单笔退款的分支（`balanceMatches` 已删除）。`REFUNDING` 恢复/重试默认 fail-closed：仅使用 `VaultHook.verifyRefunded(operationId)` 的可验证回执（TRUE 只补 `REFUNDED` 终态；FALSE 才重试一次 deposit），无回执时即使余额恰等于“退款前”或“退款前+金额”均保持 `REFUNDING` 未决并入队，不自动加款、不自动写终态。
- 人工核对：新增 `confirmRefundCredited` / `confirmRefundNotCreditedAndRetry`、`/xrs claims confirm-credited|confirm-not-credited` 与消息键；人工核对结果追加到 `claims.journal.manual-audit.log`（含 op/actor/decision/outcome，fsync，写失败则拒绝经济动作）。
- P1-02：恢复结束用 WAL 最新记录重建对账队列，覆盖 NaN 快照、Vault 未就绪、数值不匹配、WAL 写失败等场景；`/xrs claims list` 展示最新状态与退款前余额。
- P1-01：`verification/check-rollback-safe.sh` 对 REFUNDING 与 REFUNDED 均 fail-closed 阻断；新增 `verification/migrate-rollback-safe.sh` 与基于 r4（8b4e6c4）真实 `ClaimJournal` 源码的 `verification/rollback-compat-test.sh`，验证旧版在未迁移日志上会复现 `pending=PAID / depositCalls=1 / 重写 PAID`，显式迁移后旧版真实解析器 `pendingClaims=0 / depositCalls=0`、文件不重写 PAID、原退款审计保留在 sidecar。
- P2-01 先失败后通过：修复前 `JAVA_HOME=/home/user/tools/jdk17 mvn -B -Dtest=ReconciliationConcurrencyTest test` → 18 tests、10 failures、0 errors（新增 6 个探针/队列用例稳定失败，旧余额推断断言被修正为 fail-closed 预期）；日志 `verification/logs/mvn-targeted-1.5.44-r8-prefix-fail.log`。修复后定向命令 `mvn -B -Dtest=ReconciliationConcurrencyTest,PaymentRecoveryAtomicityTest,ClaimJournalIoAffinityTest,LegacySyncApiGuardTest test` → **41 tests（18+14+7+2），0 failures/errors/skips，BUILD SUCCESS**，日志 `verification/logs/mvn-targeted-1.5.44-r8.log`。
- 四 JDK 全量：JDK 8/17/21/25 分别执行 `mvn -B clean verify` 均 **BUILD SUCCESS**，每次 **239 tests，0 failures/errors/skips**（233 项既有测试全部保留且通过，另 6 项为 r8 新增并发/外部交易相等值/同玩家多操作/重启队列/人工核对用例），JaCoCo 门槛通过；日志 `verification/logs/mvn-verify-1.5.44-r8-jdk{8,17,21,25}.log`。
- 质量门：`mvn -B -Pquality verify` → **BUILD SUCCESS**，Checkstyle、SpotBugs、OSV、许可证、JaCoCo 全部通过，239 tests；日志 `verification/logs/mvn-quality-1.5.44-r8.log`。
- 真实进程崩溃恢复：`bash verification/crash-recovery-test.sh` 退出码 0，`CRASH_RECOVERY_PASS=14 FAIL=0`；保留原有 12 场景（before_charge、after_charge、vault_missing、refund_fail_return、refund_fail_throw、second_crash、nan_balance、external_tx、after_reveal、after_commit、admin_concurrent、refunding_crash），其中 `refund_fail_return/throw` 改为“失败保留 REFUNDING → 无回执恢复 fail-closed 不重试 → 显式 `confirm-not-credited` 后重试一次成功”，`refunding_crash` 改为“无回执恢复保持 REFUNDING（recovered=0 depositCalls=0）→ 显式 `confirm-credited` 只补终态”，并新增 `refunding_external_equal`（deposit 成功但终态写失败 + 外部消费恰好 cost=12.5，恢复不二次加款/不写终态，确认已到账后余额保持 87.5、净损失 0.0）与 `same_player_multi`（同玩家两笔同金额一成一败，恢复不串账，人工确认未退后重试一次，adminRefunds=2 depositCalls=3 余额=100 净损失 0.0，二次恢复幂等）；日志 `verification/logs/crash-recovery-1.5.44-r8.log`。
- 回滚兼容：`bash verification/rollback-compat-test.sh` 退出码 0，`ROLLBACK_COMPAT_PASS=11 FAIL=0`；旧版 r4（8b4e6c4）真实解析器在未迁移日志上复现 `LEGACY_PENDING=1 state=PAID`、模拟恢复 `depositCalls=1`、compact 重写 PAID；REFUNDED 与 REFUNDING 日志门禁均退出码 1；REFUNDING 迁移被拒绝且文件哈希不变；显式迁移后门禁退出码 0、活动 WAL 无 REFUNDING/REFUNDED/ROLLED_BACK、原 PAID/REFUNDING/REFUNDED 行进入 `.refunded-audit`、旧版解析 `pendingClaims=0 / depositCalls=0 / FILE_CONTAINS_PAID=false / FILE_CONTAINS_REFUNDED=false` 且二次加载仍为 0；日志 `verification/logs/rollback-compat-1.5.44-r8.log`。
- 许可证/可追溯/文档/权限：`bash verification/check-release-licenses.sh` 退出码 0（build.sh 与 Maven 两种构建均内嵌 LICENSE、THIRD_PARTY_NOTICES、H2 与 MySQL Connector/J 许可文本，内嵌驱动 jar 存在）；`bash verification/check-doc-links.sh` 退出码 0；`plugin.yml` 权限实测 `xrsearch.use=true`，`xrsearch.admin`、`xrsearch.bypass`、`xrsearch.*` 及全部 `xrsearch.command.*`（含 `xrsearch.command.claims`）均 `default=false`；日志 `verification/logs/licenses-1.5.44-r8.log`、`doc-links-1.5.44-r8.log`、`permissions-1.5.44-r8.log`。
- 服务端矩阵、可复现双构建、远端 CI / Release 结果见本轮最终证据提交追加记录。

## 2026-12-18 第七轮整改验收（剩余风险逐项处置）

本轮逐项处置第六轮报告第八节列出的 7 条剩余风险，全部结果如下：

- 风险 1/2（Vault 异常但可能已入账、外部交易边界）：r7 当时引入 `depositStatus(UUID, double)` 三态并尝试用退款前余额快照核对（`ReconciliationConcurrencyTest` 扩充至 12 tests）；第八轮评审认定“凭共享余额自动写终态/自动重试”在外部交易恰好等于阈值时会二次入账或漏退错终，该余额推断兜底已在 r8 完整移除（见顶部第八轮小节），改为 fail-closed + provider 回执/显式人工核对。
- 风险 3（回滚旧版本忽略未知状态）：新增 `verification/check-rollback-safe.sh`（默认 `plugins/XrSearch/claims.journal`），按 operationId 取最后状态：存在 `REFUNDING` 退出码 1 并列出记录、提示先处理并备份；无未决 `REFUNDING` 退出码 0，并提示 `REFUNDED`/其他未决数量与备份命令；WAL 不存在退出码 0。README 已写明回滚前必须先运行该脚本。合成日志实测（日志 `verification/logs/rollback-safe-1.5.44-r7.log`）：未决 REFUNDING → `[FAIL] ... exit=1`；终态 REFUNDED → `[OK] exit=0`；缺文件 → `[OK] exit=0`。
- 风险 4（评审归档 SHA-256 不可复现）：多格式、多提交复算记录见 `verification/logs/baseline-archive-sha-1.5.44-r7.log`：`git archive tar | gzip -n`、`tar.gz`、无前缀/带前缀 `zip`、codeload `tar.gz`/`zip` 以及 `00de6e4/0689a65/90c2ef1/92e5cf9/68d7a19/be5e958/0b5265d/8b4e6c4` 均无法得到评审给出的 `bd7eba9c…`。结论：评审原始归档字节未随输入提供，属于外部输入边界，不伪造一致；可复核基线事实为 `b3efd2c` 版本号 1.5.44、修复前 221 tests。
- 风险 5（兼容矩阵覆盖缺口）：本机新增下载并实机运行 Paper 1.20.4、Purpur 1.20.4、Folia 1.20.4（Java 17），服务端矩阵从 4 台扩至 **7 台**（Paper 1.8.8/1.16.5/1.20.4、Purpur 1.20.4、Folia 1.20.4/26.3、Paper 26.4）；README 兼容矩阵已将 1.20.4 三台从“CI 冒烟”升级为“实机已验证”，并保留未验证边界：Spigot 全版本、Purpur 除 1.20.4 外、1.9~1.21.x 其余小版本、官方 Mojang 图形客户端（无头 Linux 环境无法实机验证图形客户端，按代码声明支持、未实机验证标注）。
- 风险 6（本地 Maven 产物与 Release `build.sh` 产物不一致）：逐层定位并修复三处非确定性来源：(a) `META-INF/MANIFEST.MF` 的 `Created-By` 行（本地 JDK `17.0.21`，CI `17.0.21.1`）→ 规范化为 `XrSearch reproducible build`；(b) 同一提交在本地 `master` 与 CI tag detached HEAD 下 `build-info.properties` 的 `git.branch` 分别为 `master`/`HEAD` → 提交恰好命中 tag 时统一写 tag 名（`v1.5.44`），否则写分支名；(c) `zip` 条目 DOS 时间戳无时区，本地 UTC+8 与 CI UTC 相差 8 小时 → Python 重写阶段统一按 `time.gmtime(epoch)` 写 UTC 条目时间。本地连续两次 `SOURCE_DATE_EPOCH=$(git log -1 --format=%ct) ./build.sh` 已得到相同 SHA-256；同一 JDK 17 下本地构建与 GitHub Release 资产的逐字节一致性结果见本节末尾“远端 CI / Release”。不同 JDK 主版本 javac 生成的 185 个 class 字节码本身不同（跨主版本不承诺字节一致；Release 固定使用 JDK 17）。
- 风险 7（Maven Central 偶发 429）：仓库新增 `.mvn/maven.config`（`aether.connector.http.connectionMaxTries=5`、`retryHandler.count=8`、`interval=2000`、`intervalMax=15000`、`requestSentEnabled=true`），对本仓库全部 Maven 命令生效且已通过本轮 4 JDK、quality、定向测试验证不干扰构建。新增可复现探针 `verification/maven-429-retry-probe.py`：本地 HTTP 桩对同一路径前 5 次返回 429、第 6 次返回 200；实测结果 `RESULT=PASS with_config_exit=0 with_config_requests=36 without_config_exit=1 without_config_requests=4`（带配置最多 6 次尝试最终成功，不带配置 4 次尝试后失败），日志 `verification/logs/maven-429-retry-1.5.44-r7.log`。远端 CI 仍保留失败后 `rerun-failed-jobs` 兜底流程（写入 README 之外本轮报告）。
- 新增回归测试与本地验证结果：
  - 定向：`JAVA_HOME=/home/user/tools/jdk17 mvn -B -Dtest=ReconciliationConcurrencyTest,PaymentRecoveryAtomicityTest,ClaimJournalIoAffinityTest,LegacySyncApiGuardTest test` → **35 tests（12+14+7+2），0 failures/errors/skips，BUILD SUCCESS**；日志 `verification/logs/mvn-targeted-1.5.44-r7.log`。
  - 全量矩阵：JDK 8、17、21、25 分别 `mvn -B clean verify` 全部 **BUILD SUCCESS**，各 **233 tests, 0 failures, 0 errors, 0 skipped**，JaCoCo 门槛通过；日志 `verification/logs/mvn-verify-1.5.44-r7-jdk{8,17,21,25}.log`。
  - 静态质量：`JAVA_HOME=/home/user/tools/jdk17 mvn -B -Pquality verify` → BUILD SUCCESS，233 tests，Checkstyle 0 violations，SpotBugs BugInstance size 0，依赖漏洞扫描 4 个组件 0 已知漏洞，JaCoCo 达标；日志 `verification/logs/mvn-quality-1.5.44-r7.log`。
  - 真实进程崩溃恢复：`bash verification/crash-recovery-test.sh` 退出码 0，`CRASH_RECOVERY_PASS=12 FAIL=0`（保留全部 12 场景含 admin_concurrent 与 refunding_crash）；日志 `verification/logs/crash-recovery-1.5.44-r7.log`。
  - 许可证与文档链接：`bash verification/check-release-licenses.sh` 退出码 0（build.sh 与 Maven 两种构建 4 份许可文本一致）；`bash verification/check-doc-links.sh` 退出码 0；日志 `verification/logs/release-licenses-1.5.44-r7.log`、`verification/logs/doc-links-1.5.44-r7.log`。
  - 默认权限：`verification/logs/permissions-1.5.44-r7.txt` → `PERMISSIONS_OK nodes=23`，`xrsearch.admin`、`xrsearch.bypass`、`xrsearch.command.claims` 等管理节点全部 default=false。
  - 服务端矩阵（使用 Release 资产同字节 JAR，SHA-256 `5ab5b490…`）：`bash verification/run-server-matrix.sh` 退出码 0，Paper 1.8.8、Paper 1.16.5、Paper 1.20.4、Purpur 1.20.4、Folia 1.20.4、Folia 26.3、Paper 26.4 共 **PASS=7 FAIL=0**，每行均带 `JAR_SHA256=5ab5b4903d5d98fc4ad5667064aff7d8734b63eece3b70af808c7e43f74b1405`；7 份控制台日志均含 `XrSearch v1.5.44` 启动横幅与重载/状态记录，0 个 `ERROR/SEVERE/ThreadAccess/Ambiguous`。汇总日志 `verification/logs/server-matrix-1.5.44-r7.log`，各控制台日志 `verification/logs/server-{paper-1.8.8,paper-1.16.5,paper-1.20.4,purpur-1.20.4,folia-1.20.4,folia-26.3,paper-26.4}-r7-console.log`。说明：本机容器透明代理环境下，首次运行 1.20.4 时 Paperclip 下载 Mojang 依赖与 Yggdrasil 公钥校验因 JDK 未信任环境代理 CA 失败（非插件错误，日志保留 `server-matrix-1.5.44-r7-pkix-fail.log`、`server-matrix-1.5.44-r7-env-tls-fail.log`）；将环境 CA 导入本机 JDK 17 信任库后，用原命令重跑即得上述 PASS=7 结果。
- 兼容性与回滚：公共 API 保持兼容（`VaultHook.deposit` 旧签名不变，仅新增 `depositStatus` 常量与方法；`Storage`/消息/命令/配置键/权限/WAL 6/7/8 列格式均未变）。回滚方案：`git revert` r7 提交；回滚到旧版本前运行 `bash verification/check-rollback-safe.sh` 确认无 `REFUNDING` 未决并备份 WAL；新增 `.mvn/maven.config` 仅影响构建重试，不改变运行时行为。
- 远端 CI / Release：master 与 `v1.5.44` tag 已推送到 `3e4a93056a97eb1c6305709f4eee4aa6a473d9b6`。CI run `50319536521`（head `3e4a930`）attempt 1 完成，6 个 job（JDK 8/17/21/25、静态检查+OSV+覆盖率、服务端矩阵冒烟）结论均为 success；Release run `50319541089`（head `3e4a930`）attempt 1 完成，6 个 job（JDK 8/17/21/25 门禁、质量/OSV/许可证门禁、发布 GitHub Release）结论均为 success。Release（id 486477591）已由工作流用 `SOURCE_DATE_EPOCH=$(git log -1 --format=%ct) ./build.sh` 重建并覆盖上传资产：`XrSearch-1.5.44.jar` 5,503,359 字节、SHA-256 `5ab5b4903d5d98fc4ad5667064aff7d8734b63eece3b70af808c7e43f74b1405`，下载后 `sha256sum -c XrSearch-1.5.44-SHA256.txt` 得 `OK`；包内 `build-info.properties` 为 `git.commit=3e4a93056a97eb1c6305709f4eee4aa6a473d9b6`、`git.branch=v1.5.44`、`build.epoch=1797605385`，`META-INF/MANIFEST.MF` 为 `Created-By: XrSearch reproducible build`。与本机在提交 `3e4a930` 上用同命令（JDK 17、`SOURCE_DATE_EPOCH=1797605385`）重建的 JAR 做 `cmp`：**逐字节一致（BYTE_IDENTICAL=YES）**，SHA-256 同为 `5ab5b490…`，风险 6 的本地构建/Release 差异已闭环。说明：中间提交 `2f776f2` 的 Release run `50316051971` 首次尝试曾再次遇到 Maven Central HTTP 429（JDK17 job 下载 maven-clean-plugin 失败），通过 `rerun-failed-jobs` 后 attempt 2 success；最终提交 `3e4a930` 的 CI 与 Release 均 attempt 1 一次通过。证据 `verification/logs/github-actions-1.5.44-r7.txt`、`verification/logs/release-verify-1.5.44-r7.txt`。tag 指向代码提交 `3e4a930`，其后仅追加本证据/矩阵日志的文档提交，不改动代码。

## 2026-12-18 第六轮整改验收（P0-01 人工对账并发互斥与持久化 REFUNDING/REFUNDED 退款状态机）

- 评审基线：默认分支 `master`，版本 1.5.44，评审归档 SHA-256 `bd7eba9c9fa5ee91b5e393dcab9320f3b17826da57c3f3d26ec3c436ec6410e5`；整改前仓库 HEAD 为 `b3efd2cce3aa336863d5d423262e3560b01dea61`（既有 **221 tests**）。
- P0-01 持久化状态机：`ClaimJournal.State` 追加 `REFUNDING`、`REFUNDED`（原 6 个状态声明顺序不变）；`ClaimRecord.balanceBeforeRefund` 为退款前余额快照（WAL 第 8 列，6/7/8 列旧日志都可解析）；`doMarkRefunding` 只允许从 `WITHDRAWING/PAID` 原子转入（唯一退款权门槛），`doMarkRefunded` 只允许从 `REFUNDING` 转入（已是 `REFUNDED` 幂等），`doRollback` 拒绝 `REFUNDING/REFUNDED`，`doCommit`/`doMark` 拒绝退款链状态，`pending()` 与压缩排除 `REFUNDED`；新增同步/异步 `markRefunding(Async)`、`markRefunded(Async)` 与 `Storage/YamlStorage/SqlStorage` 的 `markClaimRefundingNow/Async`、`markClaimRefundedNow/Async`。
- P0-01 并发互斥与状态机：`SearchManagerDataLayer` 新增 `reconciliationInFlight` per-operation 原子集合，`resolveReconciliation` 与 `recoverPendingClaims` 均先抢占再重读 WAL 最新记录（`findLatestClaimRecord`），管理员命令与启动恢复共用同一抢占机制；人工/自动退款一律 `markClaimRefundingNow(op, 退款前余额)` 落盘后再 `VaultHook.deposit`，成功后 `markClaimRefundedNow` 写终态；r6 当时 `REFUNDING` 重试/恢复按 `VaultHook.verifyRefunded` 或余额快照核对（此余额推断已于 r8 移除并改为 fail-closed + 人工核对）；对 `REFUNDING` 的 writeoff 一律拒绝；`Vault` 未启用保持原状态。
- 先失败后通过证据：新增 `ReconciliationConcurrencyTest` 后在修复前基线运行 `mvn -B -Dtest=ReconciliationConcurrencyTest test` → **4 tests, 4 failures**：`concurrentRefundDepositsExactlyOnce`（同一 operationId 6 个线程同时退款成功，期望 1）、`concurrentRefundAndWriteoffOnlyOneWins`（4 个线程并发成功，期望 1）、`terminalStateWriteFailureRetriesWithoutSecondDeposit`（REFUNDED 写失败仍返回 true）、`crashAfterDepositBeforeTerminalStateDoesNotRefundAgainOnRestart`（无 REFUNDING 中间态，首次即返回 true）；日志 `verification/logs/reconciliation-concurrency-before-1.5.44.log`。修复后同一测试类 **8 tests, 0 failures**（新增 4 个边界：REFUNDING 意图写失败不调用 deposit、deposit 失败保留 REFUNDING 且恢复只重试一次、NaN 快照等待 provider 回执、provider 回执 FALSE 允许恰好一次重试）。
- 定向回归：`JAVA_HOME=/home/user/tools/jdk17 mvn -B -Dtest=ReconciliationConcurrencyTest,PaymentRecoveryAtomicityTest,ClaimJournalIoAffinityTest,LegacySyncApiGuardTest test` → **31 tests（8+14+7+2），0 failures/errors/skips，BUILD SUCCESS**；日志 `verification/logs/targeted-r6-tests-1.5.44.log`。
- 全量测试矩阵：JDK 8、17、21、25 分别执行 `mvn -B clean verify`，全部 **BUILD SUCCESS**，每个 JDK 均 **229 tests, 0 failures, 0 errors, 0 skipped**，JaCoCo 门槛通过；日志 `verification/logs/mvn-verify-1.5.44-r6-jdk{8,17,21,25}.log`。
- 静态质量与依赖漏洞：`JAVA_HOME=/home/user/tools/jdk17 mvn -B -Pquality verify` → BUILD SUCCESS，229 tests、Checkstyle 0 violations、SpotBugs BugInstance size 0、依赖漏洞扫描 0 已知漏洞、JaCoCo “All coverage checks have been met.”；日志 `verification/logs/quality-verify-1.5.44-r6.log`。
- 许可证：`bash verification/check-release-licenses.sh` 退出码 0，build.sh 与 Maven 两种构建 JAR 均含 GPLv3 LICENSE、THIRD_PARTY_NOTICES、H2/MySQL 驱动许可且文本一致；日志 `verification/logs/licenses-1.5.44-r6.log`。
- 真实进程 kill -9 崩溃恢复：`bash verification/crash-recovery-test.sh` 退出码 0，`CRASH_RECOVERY_PASS=12 FAIL=0`；保留 10 个既有场景（before_charge、after_charge、vault_missing、refund_fail_return、refund_fail_throw、second_crash、nan_balance、external_tx、after_reveal、after_commit）并新增：`admin_concurrent`（真实扣费后 SIGKILL，16 线程并发 `resolveReconciliation(refund=true)`，`concurrentWins=1 depositCalls=1 adminRefunds=1`，余额 100、netLoss=0，二次恢复 depositCalls=0）与 `refunding_crash`（r6 当时重启自动补写终态；r8 起改为 fail-closed 保持未决并由人工确认只补终态，见第八轮小节）；日志 `verification/logs/crash-recovery-1.5.44-r6.log`。
- 服务端矩阵：`bash verification/run-server-matrix.sh` 退出码 0，Paper 1.8.8（Java 8/H2）、Paper 1.16.5（Java 11/MariaDB MYSQL）、Folia 26.3（Java 25/H2）、Paper 26.4（Java 25/MariaDB MYSQL）**PASS=4 FAIL=0**；四份控制台日志 0 个 `ERROR/SEVERE/ThreadAccess/Ambiguous`、均打印 `XrSearch v1.5.44 启动完成`，且四个测试目录内加载的 `XrSearch-1.5.44.jar` SHA-256 均为 `7119ac9f0de9568032509b4539585873eadaabe053bcabece9514f6912802c94`（与本轮构建产物一致）；汇总日志 `verification/logs/server-matrix-1.5.44-r6.log`，四份控制台日志 `verification/logs/server-{1.8.8,1.16.5,folia-26.3,26.4}-r6-console.log`。本轮同时修复矩阵脚本两处证据盲区：旧命名 `plugins/XrSearch.jar` 与新包并存时 1.8.8 会报 `Ambiguous plugin name` 并加载旧包，脚本现会一并清理旧命名文件；1.8.8~26.x 控制台错误格式为 `[HH:MM:SS ERROR]:`，原正则漏检，现同时匹配并已在修正后重跑。
- 文档与默认权限：`bash verification/check-doc-links.sh` 退出码 0（版本一致、本地链接有效、Actions 固定完整 SHA，日志 `verification/logs/check-doc-links-1.5.44-r6.log`）；默认权限核对输出 `verification/logs/permissions-1.5.44-r6.txt`：`xrsearch.use` default=true，`xrsearch.admin`、`xrsearch.bypass`、`xrsearch.command.*`（含 `xrsearch.command.claims`）与 `xrsearch.speed.*` 全部 default=false（`PERMISSIONS_OK`）。
- 远端 CI / Release：master 与 `v1.5.44` tag 已推送到 `92e5cf9c37067865a1702d18a2092fe1ec53273f`。第 1 次尝试（attempt 1）中 CI 的 JDK 17 quality job 与 Release 的 JDK 25 门禁 job 因 Maven Central 返回 HTTP 429（插件 pom 下载失败）而失败，非代码/测试失败；通过 GitHub API `rerun-failed-jobs` 重跑（attempt 2）后：CI run `50306703445` 六个 job（JDK 8/17/21/25、静态检查+OSV+覆盖率、服务端矩阵冒烟）结论均为 success（见 `verification/logs/github-actions-1.5.44-r6.txt`）；Release run `50306708370` 六个 job（四个 JDK 门禁、质量/OSV/许可证、发布 GitHub Release）结论均为 success。Release 资产由工作流重新构建并覆盖上传：`XrSearch-1.5.44.jar` 5,503,047 字节 SHA-256 `06f8e6df02a449c574fc9b429d8fda26db8ed6ab8f355384748538488236a4b8`，下载后 `sha256sum -c XrSearch-1.5.44-SHA256.txt` 得 `OK`，包内 `build-info.properties` 的 `git.commit=92e5cf9c37067865a1702d18a2092fe1ec53273f` 与 tag 解引用一致，Release 正文源提交同为该提交。证据 `verification/logs/github-actions-1.5.44-r6.txt`、`verification/logs/release-verify-1.5.44-r6.txt`。说明：服务端矩阵实机日志使用本地 Maven 构建产物（SHA-256 `7119ac9f…`），Release 资产由 Release 工作流在该 tag 提交上用 `build.sh` 重新构建并覆盖上传（包内 `build-info.properties` 记录源提交 `92e5cf9`，下载复核 SHA-256 通过；两种构建入口的许可检查均由 `check-release-licenses.sh` 验证）。tag 指向代码提交 `92e5cf9`，其后仅追加本证据日志的文档提交，不改动代码。
- 兼容性与剩余风险：公共 API 未删除；`Storage`/`VaultHook` 只做新增（`RefundVerifier`、`markClaimRefunding*/markClaimRefunded*`），WAL 解析兼容 6/7/8 列，旧 6/7 列日志可直接读取；`messages.yml` 仅调整 `claims.refund-ok` 文案（键与 `%op%` 占位符不变）；命令名、别名、配置键、权限均未变。Vault 标准 `EconomyResponse` 不含交易号：未安装 `RefundVerifier` 时，`REFUNDING` 恢复依赖“退款前余额快照”比对，若崩溃后同一玩家在外部系统发生恰好等于退款金额的余额变化，会落入“不匹配 → 保持未决等待人工核对”，不会盲目退款；`REFUNDING` 缺快照（NaN）且无回执时只能保持未决，由管理员核对后重试。回滚方案：`git revert` 本轮提交；`REFUNDING/REFUNDED` 是新增枚举名，回滚到旧版本后旧代码解析这些状态时 `State.valueOf` 会失败并跳过该行（旧版本不认识退款链记录），因此回滚前应先确认没有未决 `REFUNDING` 记录。

## 2026-12-18 发布包来源校验补强（每次更新强制重建上传）

- 问题：版本号固定为 1.5.44，文件名与体积在两轮构建间可能完全相同，光看 Release 页面或文件大小无法判断 JAR 是否由最新提交重新构建。
- 修复：`build.sh` 在包内写入 `build-info.properties`（`version`、`git.commit`、`git.commit.short`、`git.branch`、`build.epoch`）；CI 中若 `GITHUB_SHA` 与当前源码提交不一致则直接失败，打包后再读取包内 `git.commit` 与源码提交比对，不一致同样失败。Release 仍由 tag 推送触发 `build.sh` 重新构建并覆盖上传，因此每次更新后都会产出并上传对应该提交的新包。
- 本地核验：`SOURCE_DATE_EPOCH=$(git log -1 --format=%ct) ./build.sh` 后 `unzip -p target/XrSearch-1.5.44.jar build-info.properties` 其中 `git.commit` 等于构建时 `git rev-parse HEAD`；故意传入不匹配的 `GITHUB_SHA` 时 `build.sh` 以退出码 1 拒绝构建；`bash verification/check-release-licenses.sh` 仍退出码 0；Paper 1.8.8 加载该包启动正常（`XrSearch v1.5.44 启动完成`）。
- 使用方式：`unzip -p XrSearch-1.5.44.jar build-info.properties` 与 `git rev-parse v1.5.44^{}` 对比，即可确认手上的包是否对应当前 tag。

## 2026-12-18 第五轮整改验收（P1-01 未知余额 fail-closed + 人工对账；P2-01 兼容范围拆分）

- 基线：master `8b4e6c4d623d98c96f92511d310d923eafc1d3c9`（第四轮 r4 发布提交），版本 1.5.44；本轮完成后发布提交以 `git rev-parse HEAD` 与 `v1.5.44` tag 解引用一致为准。
- P1-01 代码：`SearchManager` 扣费入口 fail-closed（NaN 快照不写 WITHDRAWING、不扣费）；`SearchManagerDataLayer.recoverPendingClaims` 只把“provider 回执确认未扣费”和“余额与扣费前完全一致”当作可自动回滚的证据，其余（含余额差恰等于 cost、NaN、外部交易）保留未决进人工对账队列；`VaultHook` 新增 `DebitVerifier` 回执 SPI；新增 `/xrs claims list|refund|writeoff`（权限 `xrsearch.command.claims` default=false）。
- P1-01 回归测试：`PaymentRecoveryAtomicityTest` 9→14 tests（新增 fail-closed、NaN 快照、外部交易、恢复期余额不可读、provider 回执 5 个用例，既有 WITHDRAWING 用例改为“自动不退款 + 人工确认一次”）；全量由 216 增至 **221 tests**。
- 定向回归：`JAVA_HOME=/home/user/tools/jdk17 mvn -B -Dtest=ClaimJournalIoAffinityTest,PaymentRecoveryAtomicityTest,LegacySyncApiGuardTest test` → **23 tests（7+14+2），0 failures/errors/skips，BUILD SUCCESS**；日志 `verification/logs/targeted-r5-tests-1.5.44.log`。
- 全量测试矩阵：JDK 8、17、21、25 分别执行 `mvn -B clean verify`，全部 **BUILD SUCCESS**，每个 JDK 均 **221 tests, 0 failures, 0 errors, 0 skipped**，JaCoCo 门槛通过；日志 `verification/logs/mvn-verify-1.5.44-r5-jdk{8,17,21,25}.log`。
- 静态质量与依赖漏洞：`mvn -B -Pquality verify` → BUILD SUCCESS，Checkstyle 0 violations、SpotBugs BugInstance size 0、依赖漏洞扫描 4 组件 0 已知漏洞、JaCoCo “All coverage checks have been met.”；日志 `verification/logs/quality-verify-1.5.44-r5.log`。
- 许可证：`bash verification/check-release-licenses.sh` 退出码 0，build.sh 与 Maven 两种构建 JAR 均含 GPLv3 LICENSE、THIRD_PARTY_NOTICES、H2/MySQL 驱动许可且文本一致；日志 `verification/logs/licenses-1.5.44-r5.log`。
- 真实进程 kill -9 崩溃恢复：`bash verification/crash-recovery-test.sh` 退出码 0，`CRASH_RECOVERY_PASS=10 FAIL=0`；场景 before_charge（余额未动自动回滚）、after_charge/second_crash（真实扣费 100→87.5 后 PAID 前 SIGKILL，自动恢复 0 退款 -> 管理员确认退款一次 -> 100，netLoss=0）、vault_missing（无 Vault 保留未决且不删记录，装回后人工确认退款）、refund_fail_return/refund_fail_throw（人工对账退款失败保留未决，重试成功一次）、nan_balance（getBalance 抛异常的 NaN 快照不调用 deposit、余额 100 不变、未决保留 -> 管理员核销）、external_tx（余额 70 与 100/87.5 都不匹配时不自动退款 -> 管理员核销，余额仍 70）、after_reveal/after_commit（不重复发奖、冷却恢复）；日志 `verification/logs/crash-recovery-1.5.44-r5.log`。
- 服务端矩阵：`bash verification/run-server-matrix.sh` 退出码 0，Paper 1.8.8（Java 8/H2）、Paper 1.16.5（Java 11/MariaDB MYSQL）、Folia 26.3（Java 25/H2）、Paper 26.4（Java 25/MariaDB MYSQL）**PASS=4 FAIL=0**，四份日志均 0 个 ERROR/SEVERE/ThreadAccess；汇总日志 `verification/logs/server-matrix-1.5.44-r5.log`。
- P2-01 文档范围：README 首页拆成“代码兼容范围（声明支持，非逐版本验证）/实机已验证（附日志）/未逐版本实机验证/未验证”四条；兼容矩阵新增状态与证据列，Paper 1.8.8、Paper 1.16.5、Folia 26.3、Paper 26.4 标“实机已验证”，Paper/Purpur/Folia 1.20.4 标“CI 冒烟已验证（仅启动/重载/状态/关服）”，Spigot 全版本、Purpur 其余版本、1.9~1.21.x 其余小版本标“代码声明支持，未实机验证”，官方 Mojang 图形客户端标“未验证”；`bash verification/check-doc-links.sh` 退出码 0（版本一致、本地链接有效、Actions 完整 SHA、未声明未核实 CI 结论），日志 `verification/logs/check-doc-links-1.5.44-r5.log`。
- 远端 CI / Release（代码提交 `0689a65f6a913ff415c49001f0bc59ebc606fc41`）：CI run `50292859764` 六个 job（JDK 8/17/21/25、静态检查+OSV+覆盖率、Paper/Purpur/Folia 1.20.4 矩阵冒烟）均通过；Release run `50292871573` 六个 job（四个 JDK 门禁、质量/许可证门禁、发布）均通过，发布资产 `XrSearch-1.5.44.jar` 5,493,484 字节 SHA-256 `8aa2a70aae9ae2fde0ce2451dc0f78ca8f66b914e40820edd58a627cd3986d59`；Maven 侧 JAR 与 Release JAR 逐类 `javap -p -c` 反汇编一致（字节差异只来自构建入口的调试信息与 Maven 元数据），证据 `verification/logs/github-actions-1.5.44-r5.txt`。
- 实机命令验证（Paper 1.8.8，Java 8）：`/xrs claims list` 输出“当前没有待人工对账的领奖记录。”，`/xrs claims refund does-not-exist` 输出“对账未完成（记录保持未决，可重试）: does-not-exist”，日志 0 个 ERROR/SEVERE；日志 `verification/logs/claims-command-1.8.8-1.5.44-r5.log`。
- 默认权限：`plugin.yml` 保持 `xrsearch.use: default=true`，`xrsearch.admin`/`xrsearch.bypass` 与全部 `xrsearch.command.*`（新增 claims）default=false，输出 `verification/logs/permissions-1.5.44-r5.txt`。
- 兼容性与剩余风险：公共 API 未删除；`Storage`/`VaultHook` 只做新增（`DebitVerifier`、`resolveReconciliation` 等），WAL 仍兼容 6/7 列；行为变化是“WITHDRAWING 不再凭余额差自动退款”，需要管理员用 `/xrs claims` 确认，升级前请先处理完未决记录。Vault 标准 `EconomyResponse` 不含交易号，因此未安装 `DebitVerifier` 时无法自动区分“已扣费但余额恰好被外部交易抵消”的极端情况，只能人工对账。回滚方案：`git revert` 本轮提交；WAL 与数据库结构无变化，旧版本可直接读取现有日志。

## 2026-12-18 第四轮 r4 补齐闭环验收

- 基线：master `0b5265d8c9767d159ec0c6856fdcc7c34426de9d`（1.5.44 第三轮整改发布提交），版本 1.5.44；本轮完成后发布提交以 `git rev-parse HEAD` 与 `v1.5.44` tag 解引用一致为准。
- 测试补强（P0-01 字面缺口）：`ClaimJournalIoAffinityTest` 由 3 增至 7 tests，在注入 1000ms 文件延迟与 BEGIN/AWARDED/COMMITTED/ROLLED_BACK 写失败下分别覆盖开箱、首次揭示、正常完成、取消四条路径，断言所有 ClaimJournal 文件操作只发生在 `XrSearch-ClaimJournal-IO-*`、主线程/区域线程 tick ≤50ms、未落盘前奖励保持隐藏、失败保留未决并正确回滚/提交。`PaymentRecoveryAtomicityTest` 由 7 增至 9 tests，新增 WITHDRAWING 余额快照判定未扣费直接回滚不退款、余额未知保留未决重试。
- operationId 余额快照经济账本（P0-02 最后窗口）：`ClaimJournal.ClaimRecord` 新增 `balanceBefore`（旧 6 列日志或未知余额为 `NaN`），WAL 第 7 列持久化 `WITHDRAWING` 前 Vault 余额快照；`VaultHook.balanceOrNaN` 读取余额，`Storage/YamlStorage/SqlStorage` 新增带快照的同步/异步重载（旧签名保留并委托 `NaN`）；`SearchManager` 进入 WITHDRAWING 前记录快照；`SearchManagerDataLayer.recoverPendingClaims` 对 WITHDRAWING 且余额已知记录先读当前余额：等于 `balanceBefore` 判定未扣费直接回滚不退款，等于 `balanceBefore - cost` 判定已扣费走确认退款，不匹配或读取失败保留未决重试；PAID 与旧 6 列日志沿用确认退款。
- 定向回归：`JAVA_HOME=/home/user/tools/jdk17 mvn -B -Dtest=ClaimJournalIoAffinityTest,PaymentRecoveryAtomicityTest,LegacySyncApiGuardTest test` → **18 tests（7+9+2），0 failures/errors/skips，BUILD SUCCESS**；日志 `verification/logs/targeted-r4-tests-1.5.44.log`（连续运行两次均通过，日志 `targeted-r4-tests-repeat-1.5.44.log`）。
- 全量测试矩阵：JDK 8、17、21、25 分别执行 `mvn -B clean verify`，全部 **BUILD SUCCESS**，每个 JDK 均 **216 tests, 0 failures, 0 errors, 0 skipped**，JaCoCo 门槛通过；日志 `verification/logs/mvn-verify-1.5.44-r4-jdk{8,17,21,25}.log`。
- 静态质量与依赖漏洞：`mvn -B -Pquality verify` → BUILD SUCCESS，Checkstyle 0 violations、SpotBugs BugInstance size 0、OSV 4 组件 0 漏洞、JaCoCo “All coverage checks have been met.”；日志 `verification/logs/quality-verify-1.5.44-r4.log`。
- 许可证：`bash verification/check-release-licenses.sh` 退出码 0，build.sh 与 Maven 两种构建 JAR 均含 GPLv3 LICENSE、THIRD_PARTY_NOTICES、H2/MySQL 驱动许可且文本一致；日志 `verification/logs/licenses-1.5.44-r4.log`。
- 真实进程 kill -9 崩溃恢复：`bash verification/crash-recovery-test.sh` 退出码 0，`CRASH_RECOVERY_PASS=8 FAIL=0`；新增 `before_charge`（WITHDRAWING 落盘未调用扣费即 SIGKILL，恢复回滚不退款，余额保持 100、netLoss=0、无重复退款/发奖），既有 after_charge（真实扣费 100→87.5 后 PAID 前 SIGKILL，恢复退款一次回 100、净损失 0）、vault_missing（保留未决 87.5，安装 Vault 后重试回 100）、refund_fail_return/refund_fail_throw（保留未决可重试）、second_crash（恢复中二次 SIGKILL 仍只退一次）、after_reveal/after_commit（已发奖净扣费 12.5、无重复发奖）全部通过；日志 `verification/logs/crash-recovery-1.5.44-r4.log`。
- 真实协议客户端重跑（mineflayer，XrBot）：Paper 1.8.8 1.8.8 协议打开“民用物资箱”点击领取 `arrowx4/iron_swordx1` 进背包、冷却拒绝，BOT_RC=0；日志 `verification/logs/real-player-1.8.8-h2-bot-r4-1.5.44.log`。Paper 1.16.5 1.16.5 协议领取 `leatherx5/stringx6/arrowx6/breadx10/applex6/coalx10`、冷却拒绝，BOT_RC=0；日志 `verification/logs/real-player-1.16.5-h2-bot-r4-1.5.44.log`。Folia 26.3（ViaVersion）开始期间退出重进，REJOIN 打开 GUI 领取 `applex6/arrowx30/breadx1`、冷却拒绝，BOT_RC=0，服务端无 ERROR/SEVERE/ThreadAccess；日志 `verification/logs/real-player-folia-26.3-quit-rejoin-r4-1.5.44.log`。
- 服务端矩阵：`bash verification/run-server-matrix.sh` 退出码 0，Paper 1.8.8（Java 8/H2）、Paper 1.16.5（Java 11/MariaDB MYSQL）、Folia 26.3（Java 25/H2）、Paper 26.4（Java 25/MariaDB MYSQL）**PASS=4 FAIL=0**，四个服务端日志均 0 个 ERROR/SEVERE/ThreadAccess；汇总日志 `verification/logs/server-matrix-1.5.44-r4.log`。
- 权限与文档检查：`plugin.yml` 保持 `xrsearch.use: default=true`，`xrsearch.admin`/`xrsearch.bypass`/全部管理子命令 default=false，输出 `verification/logs/permissions-1.5.44-r4.txt`；`bash verification/check-doc-links.sh` 退出码 0，日志 `verification/logs/check-doc-links-1.5.44-r4.log`。
- 评审归档 SHA-256 审计：提示词目标 `dda113ad...`，原始归档字节未提供；实际下载 GitHub codeload 多个候选提交 zip/tar.gz、对仓库全部 45 个提交穷举 zip/tar/gzip 多格式 × 6 种前缀共 1080 份字节流，均不匹配。审计与可复核命令见 `verification/logs/baseline-archive-sha-audit-1.5.44-r4.log`。仓库版本/基线提交可由 `pom.xml`、`plugin.yml`、`git log` 复核；本项不伪造归档哈希，如实记录为外部证据边界。
- 兼容性与回滚：公共命令、配置键、占位符、YAML/SQL 表结构保持兼容；WAL 第 7 列可选，旧 6 列日志解析为未知余额并沿用保守确认退款；`Storage` 新重载均为 default 或向后兼容签名，旧自定义存储实现无需修改。回滚可 `git revert` 本轮提交；WAL 与 SQL 新增可选列/字段向后兼容，旧版本会忽略第 7 列，回滚前建议停服备份 `claims.journal`/数据库并等待未决记录完成。剩余风险：Vault/Economy 在扣费抛异常但实际已扣款且余额读取失败时只能保留 WITHDRAWING 重试；评审原始归档字节缺失导致无法复现其指定 SHA-256。

## 2026-12-18 第三轮整改验收（P0-01/P0-02/P2-01）

- 基线：master `be5e958276995ec1c626f0d7613624940ebfb9d8`，版本 1.5.44。修复前先写回归测试并在基线源码上真实运行失败，日志：`verification/logs/prefix-11-claim-journal-io-affinity-before-1.5.44.log`（3 tests / 3 failures）、`prefix-12-payment-recovery-atomicity-before-1.5.44.log`（5 tests / 5 failures）、`prefix-13-legacy-sync-guard-before-1.5.44.log`（2 tests / 1 failure + 1 error）；未伪造历史日志。
- 定向回归（修复后）：`JAVA_HOME=/home/user/tools/jdk17 mvn -B -Dtest=ClaimJournalIoAffinityTest,PaymentRecoveryAtomicityTest,LegacySyncApiGuardTest test` → **12 tests（3+7+2），0 failures/errors/skips，BUILD SUCCESS**；日志 `verification/logs/targeted-r3-tests-1.5.44.log`。`ClaimJournalIoAffinityTest` 注入 1000ms 文件延迟与 AWARDED 写失败，验证开箱/首次揭示 tick ≤50ms、回调线程无 ClaimJournal 文件操作、文件操作全部在 `XrSearch-ClaimJournal-IO-1`、AWARDED 落盘前奖励隐藏、写失败隐藏收尾并保留 PAID；`PaymentRecoveryAtomicityTest` 覆盖真实扣费后崩溃净损失 0、Vault 缺失保留未决、退款 false/异常仅保留未决、退款成功回滚、扣费结果未知保留 WITHDRAWING、在线会话不被恢复线程抢占、重复恢复不重复退款；`LegacySyncApiGuardTest` 覆盖服务器线程调用 `reloadAll`/`reloadAllChecked` 无调度无 IO 且拒绝，`LootTable.save(File)` 立即抛异常且不建文件，非服务器线程仍可保存。
- 全量测试矩阵：JDK 8、17、21、25 分别执行 `mvn -B clean verify`，全部 **BUILD SUCCESS**，每个 JDK 均 **210 tests, 0 failures, 0 errors, 0 skipped**，JaCoCo 门槛通过；日志 `verification/logs/mvn-verify-1.5.44-r3-jdk{8,17,21,25}.log`。
- 静态质量与依赖漏洞：`mvn -B -Pquality verify` → BUILD SUCCESS，编译 `-Xlint:all -Werror` 通过、Checkstyle 0 violations、依赖漏洞扫描 4 个组件 0 个已知漏洞、SpotBugs BugInstance size 0、JaCoCo “All coverage checks have been met.”；日志 `verification/logs/quality-verify-1.5.44-r3.log`。
- 许可证：`bash verification/check-release-licenses.sh` 退出码 0，build.sh 与 Maven 两种构建 JAR 均含 LICENSE、THIRD_PARTY_NOTICES、`licenses/LICENSE-H2.txt`、`licenses/LICENSE-MYSQL-CONNECTOR-J.txt` 及内嵌驱动且文本一致；日志 `verification/logs/licenses-1.5.44-r3.log`。
- 真实进程 kill -9 崩溃恢复：`bash verification/crash-recovery-test.sh` 退出码 0，`CRASH_RECOVERY_PASS=7 FAIL=0`；场景 after_charge（真实 Vault 扣费 100→87.5 后 WAL 停在 WITHDRAWING，PAID 前 SIGKILL，新 JVM 退款一次回 100，二次恢复不再退款）、vault_missing（无 Vault 恢复保留 WITHDRAWING 未决且余额不动 87.5，安装 Vault 后重试退款回 100）、refund_fail_return/refund_fail_throw（退款 false/抛异常均保留未决，重试成功且只退一次）、second_crash（恢复进程加载未决后尚未退款即第二次 SIGKILL，第三次启动仍只退款一次）、after_reveal/after_commit（已发奖/已提交保留扣费 87.5、物品 1 件、冷却恢复且不重复发奖）；详情日志 `verification/logs/crash-recovery-1.5.44-r3.log`。
- 服务端矩阵：`bash verification/run-server-matrix.sh` 退出码 0，Paper 1.8.8（Java 8）、Paper 1.16.5（Java 11）、Folia 26.3（Java 25）、Paper 26.4（Java 25）**PASS=4 FAIL=0**（启动、`xrs reload`、`xrs status`、关服，日志无 ERROR/SEVERE/ThreadAccess）；汇总日志 `verification/logs/server-matrix-1.5.44-r3.txt`。
- 默认权限：`src/main/resources/plugin.yml` 检查通过（`xrsearch.use: default=true`，`xrsearch.admin`、`xrsearch.bypass` 与全部 `xrsearch.command.*` default=false）；输出 `verification/logs/permissions-1.5.44-r3.txt`。
- 文档链接与版本一致性：`bash verification/check-doc-links.sh` 退出码 0（版本 1.5.44、本地链接、Action 40 位 SHA、CI/Release 门槛文本检查通过）。
- 兼容性：公共命令、配置键、消息占位符、YAML/SQL 表结构保持兼容；WAL 仅追加新状态 `WITHDRAWING`，旧 `BEGIN/PAID/AWARDED/COMMITTED/ROLLED_BACK` 记录仍可读取与恢复；`Storage` 新增方法均有 default 实现，旧自定义存储实现无需修改；未引入新运行时依赖。
- 环境边界/剩余风险：本轮在真实 Paper/Folia 服务端完成启动、重载、状态、关服与线程扫描，但未重新运行官方图形客户端或 mineflayer 协议客户端逐键开箱；真实玩家链路沿用 2026-12-17 记录。`ClaimJournal` 采用保守 WITHDRAWING 语义：若进程在写入 WITHDRAWING 之后、Vault 真正扣费之前崩溃，恢复阶段会按“可能已扣费”退款（Vault API 不提供交易幂等账本，无法在无经济插件账本能力下区分该窗口）；真实 Vault/Economy 实现若在扣费抛异常时既已扣款，`withdrawStatus` 返回 UNKNOWN 会保留 WITHDRAWING 等恢复，不直接回滚。回滚方案：`git revert` 本轮提交即可恢复旧行为，WAL 文件向后兼容（旧版本会忽略未知 `WITHDRAWING` 行，但为安全建议回滚前清理/完成未决记录并备份 `claims.journal` 与数据库）。

## 2026-12-17 1.5.44 剩余项远端与实机闭环复验（第二轮）

- 工作流已上远端：使用浏览器中已登录的 GitHub 会话在网页编辑器提交 `.github/workflows/ci.yml` 与 `release.yml` 到 `master`（`12560ae`→`6110186`→`cc8b2bf`→`1d696f0`）；期间发现并修复两个真实 CI 失败：`release.yml` 步骤名冒号未加引号导致 YAML 解析失败（run `50077720257`）、PaperMC API 下载因 Python urllib 缺少 `User-Agent` 返回 403（run `50077885190`/`50077723777` 的 server-matrix job），最终 `get(url)` 增加 `User-Agent: XrSearch-CI/1.0`，三个步骤名加双引号。
- 远端 CI 真实通过：run `50078279068`（head `1d696f0`）已完成，作业 JDK 8 / 17 / 21 / 25 构建与 verify、quality（静态检查/OSV/JaCoCo）、server-matrix（Paper/Purpur/Folia）共 6 个 job 的 conclusion 均为 success；记录见 `verification/logs/github-actions-1.5.44.txt`。
- 真实玩家协议客户端（Paper 1.8.8）：mineflayer `XrBot` 以 1.8.8 协议连接 Paper 1.8.8 测试服，右键点位 `world:-2157:4:-323 → civilian` 打开“民用物资箱”63 格 GUI，点击揭晓并领取 `iron_sword`×1、`apple`×1、`bread`×3 到背包；再次右键收到“这个容器已经被搜刮过了，4分56秒 后可以再次搜刮。”；`/xrs status` 显示 `战利品表: 3 | 搜刮点: 1 | 会话: 0`，日志无 ERROR/SEVERE。日志 `verification/logs/real-player-1.8.8-h2-bot-1.5.44.log`。
- 真实玩家协议客户端（Paper 1.16.5）：mineflayer Node.js 客户端（离线账号 `XrBot`）连接 Paper 1.16.5 测试服，预绑定 `points.yml` 点位 `world:0:70:-2 → civilian`。实测右键箱子打开 `民用物资箱` 63 格搜刮 GUI，点击揭示并跨两轮领取 leather/string/arrow/bread/apple，物品进入背包；冷却期内再次右键收到“这个容器已经被搜刮过了，4分57秒 后可以再次搜刮。”；控制台执行 `xrs reset civilian XrBot` 输出“已重置 XrBot 的 civilian 冷却 / 已清理 1 条过期记录”后，客户端再次打开 GUI 并领取 apple。日志 `verification/logs/real-player-1.16.5-h2-bot-1.5.44.log`。
- MySQL/MariaDB 实库：本机启动 MariaDB 10.11.20（`127.0.0.1:3307/xrsearch`）。Paper 26.4 以 `storage.type=MYSQL` 启动，日志“MySQL 存储已连接：127.0.0.1:3307/xrsearch”，状态显示存储 MYSQL；`xrs reload`（104 ms）、`xrs points`、`xrs reset all`、`xrs status`、停服均正常，实库创建 `xrsearch_loot`、`xrsearch_loot_reservations`、`xrsearch_loot_migration_batches` 表（日志 `verification/logs/mysql-real-paper-26.4-console-1.5.44.log`、`mysql-real-mariadb-schema-and-row-1.5.44.txt`）。
- 真实玩家 + 真实 MySQL 端到端：Paper 1.16.5 切换 `storage.type=MYSQL` 指向同一 MariaDB，mineflayer `XrBot` 首次开箱拾取 coal 后 `xrsearch_loot` 写入 1 行（point_key=`world:0:70:-2`）；再次右键读取 MySQL 冷却并被拒绝（4分57秒）；`xrs reset civilian XrBot` 从 MySQL 删除 1 行后再次开箱拾取 bread/apple，实库重新写入 1 行。日志 `verification/logs/real-player-1.16.5-mysql-bot-and-server-1.5.44.log` 与实库查询 `mysql-real-mariadb-schema-and-row-1.5.44.txt`。
- 工作流稳定性加固与最终 CI：推送文档期间先后暴露三处真实 CI 问题并全部修复——`build.sh` 下载 Maven Central 依赖遇 429 限流（run `50082039201`）、服务端矩阵对 Folia 异步重载固定 sleep 3 秒误判（run `50084642904`）、workflow 内联 urllib 下载 Purpur 返回 `IncompleteRead`（run `50085762894`）。对应修复为 `ecc6917`（curl `--retry-all-errors` + 多备用 Maven 源）、`6ffb668`（轮询重载/状态日志最长 40s/20s）、`86fb473` 与 `36f5984`（新增 `verification/download-ci-servers.py` 对 JSON 指数退避重试、对 40MB+ 服务端 jar 用 curl 重试并校验 zip 结构，workflow 改为调用该脚本）。CI run `50090045564`（head `36f5984`）6 个 job（JDK 8/17/21/25、quality、server-matrix Paper/Purpur/Folia）的 conclusion 均为 success；本地 `bash verification/check-doc-links.sh` 通过。
- 修复前失败证据：`prefix-00-baseline-ed7cc80-compile-failure-1.5.44.log` 为修复前源码基线 `ed7cc80` 拷入最终测试后的真实编译失败日志（缺少 ClaimJournal/StagedLoad/recoverPendingClaims 等新 API）；另在临时 worktree 对最终代码 `1d696f0` 逐项定向回退行为后运行对应定向测试，得到 10 份真实断言失败日志 `verification/logs/prefix-01..10-*.log`（覆盖删除失败伪成功、Folia 退出 starting 清理、重载 stage 快照、领取 WAL 恢复、主线程禁 JDBC、YAML 写放大合并、关服 saveNow 拒绝、GUI 主线程写盘、重载旧表引用拒绝、auto 取消回滚）。
- Folia 26.3 真实协议客户端实机（开始期间退出重进）：通过 ViaVersion 5.13.2 + ViaBackwards 5.13.2 + ViaRewind 4.2.1 协议翻译，使 mineflayer 1.16.5 协议客户端接入 Folia 26.3 测试服（服务端日志显示 XrSearch 1.5.44 正常启用）。实测①正常开箱：右键 `world:0:70:-2` 打开“民用物资箱”63 格 GUI，点击揭示并领取 apple/arrow 到背包，随后再次右键收到冷却提示“4分54秒”；日志 `verification/logs/real-player-folia-26.3-open-pickup-1.5.44.log`。②开始期间退出重进：FIRST 客户端右键后 60ms 立即断开（异步 starting 租约阶段退出），1.5s 后同账号 REJOIN 重连，立即再次右键成功打开 GUI 并领取 apple/arrow/bread，随后冷却拒绝，服务端 `/xrs status` 显示会话:0；日志 `verification/logs/real-player-folia-26.3-quit-rejoin-1.5.44.log`。两份 Folia 服务端日志无 ERROR/SEVERE/ThreadAccess（仅缺可选依赖/旧粒子名的 WARN）。
- 仍存在的环境边界（如实记录）：未使用官方 Mojang 图形客户端，真实玩家链路由独立协议客户端 mineflayer 完成；Paper 26.4 RC2 上 ViaVersion 5.13.2 启用时报“Server version has not been loaded yet, cannot register additional listeners”，无法用 1.16.5 协议客户端接入 26.4（记录 `verification/logs/paper-26.4-viaversion-client-incompat-1.5.44.log`），因此 Paper 26.4 玩家开箱仍由自动化测试/控制台矩阵与 MySQL 实库覆盖；MySQL 实库读写/删除由 Paper 1.16.5 真实 bot（H2 与 MySQL 各一轮）与 Paper 26.4 控制台共同验证，MariaDB 测试实例使用本地 `--skip-grant-tables` 无密码模式（仅测试用途）。

- 首次门禁 Release 实际通过（历史记录，当时 tag 指向 `cb8ca659107c184fc0a83eab23f17e28a294ad5b`）：移动 tag `v1.5.44` → `cb8ca659107c184fc0a83eab23f17e28a294ad5b` 后触发 Release run `50081236375`（https://github.com/3368488233/XrSearch/actions/runs/50081236375）；JDK 8/17/21/25 矩阵测试、质量/OSV/许可证、发布 GitHub Release 共 6 个 job 的 conclusion 均为 success。Release 正文源提交更新为 `cb8ca65`；资产 `XrSearch-1.5.44.jar`（5,449,894 字节，SHA-256 `86cd42baed449ce07c8ad17d4350e5ee84ec235f4ab9fbb29f1394daef437dc9`）、`XrSearch-1.5.44-SHA256.txt`、`XrSearch-1.5.44-build.log` 由工作流用 `SOURCE_DATE_EPOCH=$(git log -1 --format=%ct) ./build.sh` 生成并覆盖上传；从 Release 下载 JAR 与清单执行 `sha256sum -c` 得 `XrSearch-1.5.44.jar: OK`。详见 `verification/logs/release-verify-1.5.44.txt`。
- 最终对齐发布：`v1.5.44` annotated tag 已重指到包含全部文档与 CI 健壮性修复的最终 `master` HEAD（tag 解引用与 master HEAD 完全一致）并重新触发 Release 工作流；工作流校验 tag/源提交后重新构建并覆盖 `XrSearch-1.5.44.jar`、`XrSearch-1.5.44-SHA256.txt`、`XrSearch-1.5.44-build.log`，Release 正文源提交自动写为该最终提交并下载复核 SHA-256。最新 run ID 与资产 SHA-256 以 GitHub Actions / Release 为准。
## 2026-12-17 1.5.44 剩余验收项闭环复验

- 构建环境：Linux x86_64，Maven 3.9.16，JDK 8（`/home/user/tools/jdk8`）、JDK 17（`/home/user/tools/jdk17`）、JDK 21（`/home/user/tools/jdk-21.0.13+9`）、JDK 25（`/home/user/tools/jdk-25.0.5+8`）。
- 全量测试矩阵：四个 JDK 分别执行 `mvn -B clean verify` 全部 **BUILD SUCCESS**，每个 JDK 均为 **198 tests, 0 failures, 0 errors, 0 skipped**，JaCoCo 门槛通过；日志见 `verification/logs/mvn-verify-1.5.44-jdk{8,17,21,25}.log`。JDK 25 产物 `javap` 主类 major version 52。
- 静态质量与依赖漏洞：`mvn -B -Pquality verify` → BUILD SUCCESS，编译 `-Xlint:all -Werror`、Checkstyle 0 violations、SpotBugs BugInstance size 0、OSV 依赖扫描 4 个组件 0 个已知漏洞（日志 `verification/logs/quality-verify-1.5.44.log`）；`python3 verification/dependency-vuln-scan.py --report target/dependency-vulnerability-report.txt` 退出码 0（日志 `verification/logs/dependency-vuln-1.5.44.log`）。
- 许可证：`bash verification/check-release-licenses.sh` 退出码 0，build.sh 与 Maven 两种 JAR 均包含 LICENSE、THIRD_PARTY_NOTICES、licenses/LICENSE-H2.txt、licenses/LICENSE-MYSQL-CONNECTOR-J.txt（日志 `verification/logs/licenses-1.5.44.log`）。
- 可复现构建：两个干净目录同 `SOURCE_DATE_EPOCH=1797490000` 执行 `./build.sh`，两次 JAR SHA-256 均为 `84acade20a521a5c81eb384dfa327440de96274ecd810ba6a82587b62731f48e`（日志 `verification/logs/reproducible-build-1.5.44.log`）。
- 真实进程崩溃恢复：`bash verification/crash-recovery-test.sh` 退出码 0，5 个阶段（after_charge、after_reveal、before_claim、before_cooldown_commit、after_commit）分别在 SIGKILL（kill -9）后由独立 JVM 两次恢复，`CRASH_RECOVERY_PASS=5 FAIL=0`；PAID 阶段离线退款 12.5 后余额恢复 100、AWARDED 阶段持久冷却并提交、不重复扣费/发奖（日志 `verification/logs/crash-recovery-1.5.44.log`）。
- 定向回归：`AdminThreadAffinityTest`、`GuiFileIoAffinityTest`、`YamlShutdownRaceTest`、`FoliaStartCleanupTest`、`CrashAtomicityTest`、`AutoLinkBudgetTest`、`YamlWriteAmplificationTest`、`DeleteFailureReportingTest`、`JdbcExecutorAffinityTest`、`SearchClaimRecoveryTest`、`ReloadSnapshotTest` 全部随 `mvn -B test` 实际执行通过；新增 `SearchClaimRecoveryTest` 覆盖真实会话 WAL PAID→AWARDED→COMMITTED 与启动退款/补冷却；`CrashRecoveryProbe` 由脚本驱动真实子进程。
- 服务端矩阵：`bash verification/run-server-matrix.sh`（1.5.44 JAR，日志 `verification/logs/server-matrix-1.5.44.txt`）→ Paper 1.8.8（Java 8）、Paper 1.16.5（Java 11）、Folia 26.3（Java 25）、Paper 26.4（Java 25）**PASS=4 FAIL=0**（启动、`xrs reload`、`xrs status`、关服、日志无 ERROR/SEVERE/ThreadAccess）。
- 默认安全：Paper 26.4 干净安装目录默认配置启动，`plugins/XrSearch/config.yml` 生成 `web-editor.enabled: false`；启动后 `ss -ltnp` 仅见 Minecraft 25565（java）与宿主服务，`8765` 监听 0 条（日志 `verification/logs/web-default-port-1.5.44-ss.txt`、`web-default-config-1.5.44.txt`、`web-default-log-1.5.44.txt`）。
- 工作流：`.github/workflows/ci.yml` 与 `release.yml` 已在本地更新为 JDK 8/17/21/25 矩阵、JDK17 矩阵内 `-Pquality verify`、全部 Action 固定 40 位 SHA、CI 顶层 `contents: read`、Release 仅 tag 触发且 `release` job `needs: [test, quality]`、写权限只授予 `release` job、资产上传后下载校验 SHA-256；本地提交 `498613e`（`workflow-updates` 分支）。当前推送 token 只有 `repo` scope、缺少 `workflow` scope，推送被拒（日志 `verification/logs/github-workflow-push-blocked-1.5.44.txt`），无法把 `.github/workflows` 变更推送到远端；远端 master 与 Actions 仍是旧版，**未取得远端 Actions/质量门禁 Release 成功运行证据**。
- 远端实际运行与 Release：旧版 CI run `50072304419`（head `2e773d0a`，JDK 8/17/21 `mvn -B verify`）success；旧版 Release run `50072318404`（tag v1.5.44，无质量门）success 并创建了 Release；随后本地用产物替换为可复现构建 JAR（SHA-256 `84acade2...`），更新 Release 正文记录源提交/版本/构建命令/校验和并下载复核通过（`verification/logs/github-actions-1.5.44.txt`、`release-verify-1.5.44.txt`）。
- 未覆盖/外部限制（如实记录，未宣称满分）：(1) 缺具备 GitHub `workflow` scope 的凭据，无法推送工作流并触发远端 quality/OSV 门禁 Release；(2) 测试环境没有 Minecraft 客户端/机器人、MySQL/MariaDB 实库实例，服务端矩阵未执行真实玩家右键开箱/拾取、`/xrs reset` 玩家链路、Folia 开始期间退出重进与 MySQL 实库日志；这些链路由 FakeBukkit/H2 自动化测试（SearchFlowTest、SearchClaimRecoveryTest、FoliaStartCleanupTest、SqlStorageTest/ConcurrencyTest）覆盖；(3) 新测试未留存“修复前失败”历史日志，只有修复前源码基线 `ed7cc80` 与修复后通过日志。
- 上述 (1)(2) 项及 (3) 的本地证据已在下一节“第二轮”更新：工作流已通过 GitHub 网页提交并取得远端 CI 成功运行，真实协议客户端 + MariaDB 实库验证完成，并补充基线编译失败与 10 份定向回退断言失败日志；Folia 26.3 真实协议客户端已由 ViaVersion 验证（含开始期间退出重进），仅 Paper 26.4 真实协议客户端受 ViaVersion 5.13.2 与 Paper 26.4 RC2 兼容性限制，未使用官方 Mojang 图形客户端。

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

- 历史记录（1.5.43 阶段）：当时 `master` 仍为旧版工作流，更新稿保存在本地分支 `workflow-updates`（commit `1185cb1`）。
- 最新状态（1.5.44 第二轮）：新版 `.github/workflows/ci.yml` 与 `.github/workflows/release.yml` 已通过网页提交到远端 `master` 并在 GitHub Actions 实际执行；最终 CI run `50090045564`（head `36f5984`）的 JDK 8/17/21/25、quality、server-matrix 共 6 个 job 的 conclusion 均为 success；首次门禁 Release run `50081236375` 的 6 个 job conclusion 均为 success；最终 tag 对齐 master 后由 Release 工作流重新构建（最新记录以 GitHub Release/Actions 为准）。CI 稳定性修复：`ecc6917` 给 `build.sh` 依赖下载增加 429 重试与备用 Maven 源；`6ffb668` 让服务端矩阵轮询异步重载/状态日志；`86fb473`+`36f5984` 新增 `verification/download-ci-servers.py`（重试 + jar 完整性校验）并由工作流调用。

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
