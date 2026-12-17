# 安全策略

## 报告漏洞

请不要在公开 Issue 中披露未修复漏洞。优先通过 GitHub 仓库的 Security Advisories（私密漏洞报告）提交，或联系仓库维护者并提供：

- 受影响版本 / 提交；
- 复现步骤与影响范围；
- 如可能，附最小修复建议。

## 支持范围

安全修复只针对 `master` 分支最新版本（当前 `1.5.44`）。旧版本请先升级到最新提交。

## 安全设计要点

- 网页编辑器默认仅绑定 `127.0.0.1`，跨源与 Host 头严格校验；token 使用 `SecureRandom` 生成，日志与状态命令只输出不可逆指纹。
- `/api/reload` 单 IP 每分钟最多 6 次；写入 `/api/table` 前执行 YAML 安全解析、语义校验与周期引用检测，重载失败自动回滚旧文件。
- 备份恢复、公告牌/战利品表编辑等敏感操作重新检查权限；完整访问地址只通过 `/xrs editor` 私聊发送给有权限管理员。
- 关服/落盘失败会写应急恢复文件并明确报告；数据库写入有界队列 + outbox 重试。
- 依赖漏洞扫描在 `mvn -B -Pquality verify` 与 CI 中通过 OSV.dev 检查 Maven 依赖及内嵌驱动；CI 工作流更新稿已包含该步骤，但推送受当前 token 缺少 `workflow` scope 阻塞，远端生效前以本地 `mvn -B -Pquality verify` 退出码与 `target/dependency-vulnerability-report.txt` 为准。

## 不要做的事

请勿在 Issue、日志或截图中公开数据库密码、完整网页 token、服务器 `server.properties` 中的密钥。若怀疑泄露，请立即更换密码/token 并重启。
