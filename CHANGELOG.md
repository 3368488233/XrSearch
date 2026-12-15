# 更新日志

## 1.5.40

### 可移植性与并发

- H2 2.2.224 / MySQL Connector/J 8.0.33 改为独立内嵌 jar（`lib/`），运行时由 `JdbcDriverLoader` 释放到 `plugins/XrSearch/lib/` 并用独立 `URLClassLoader` 加载；主类路径不再出现 `org/h2`、`com/mysql`，避免跨插件驱动版本冲突。
- JDBC 连接统一走 `Driver#connect`，不注册全局 `DriverManager`，不依赖调用方类加载器可见性。
- `Scheduler` 的实体调度器与 `isOwnedByCurrentRegion` 解析改为双重检查缓存：首次解析后热路径只读 volatile 标志，不再每次进入类监视器。
- 移除关服/重载/连接池等待路径对共享线程的 `Thread.currentThread().interrupt()` 回写；中断后清理标记并明确记录。
- `onEnable` 改为分阶段启动，任一步失败统一回滚已启动组件后再抛出，避免半初始化状态。

### 存储与安全

- 数据库初始化失败时明确记录原因，`/xrs status` 显示“已降级：原因”，并明确提示数据库与 YAML 可能分离。
- 新增 `/xrs migrate`：数据库恢复后把 `data.yml` 显式合并回 SQL 库；降级状态下拒绝执行，避免误操作。
- 网页编辑器 `token` 留空时自动生成 192 位随机临时 token；远程监听仍要求至少 16 字符，启动后打印带 token 的临时地址。
- 保留回环绑定、Host/Origin 校验、常量时间 token 比较、2 线程池、`Cache-Control: no-store`、`X-Content-Type-Options: nosniff` 与 CSP。
- 新增 `config-version: 3`；旧配置缺少该键时按 v1 兼容读取，不强制回写；旧默认浅灰进度底色一次性迁移为绿色。

### 视觉

- 空槽保持空气；只有实际会出物品的格子铺白色玻璃板。
- 当前搜索格四档改为绿色（1–24）、浅蓝（25–49）、黄色（50–74）、橙色（75–99），100% 替换为真实战利品。

### API 与发布工程

- 新增 `XrSearchAPI.API_VERSION = "1.5.40"`。
- `XrLootEvent#getItems()` 保持历史可变契约，补充明确的 Javadoc；事件仍为 `Cancellable`。
- 新增 JUnit 5 测试（条件解析、品质评分、奖励上限、原子写、备份路径安全、Web Host/Origin）。
- 新增 `LICENSE`、`CHANGELOG.md`、Maven `sources/javadoc` 附件与 `pom.properties` 构建信息。
- 示例战利品表头同步为 1.5.40。

### 保留行为

- 搜刮规则、默认权限节点、命令用法、配置项名称与现有 YAML/H2/MySQL 数据格式不变。
- `SearchSession` 仍使用每 tick 任务：格内百分比需要 20 次/秒的平滑推进，改为纯事件调度会改变揭示手感；本轮只消除调度解析锁与每 tick 的重复取值。
- `SearchManager` 大类拆分与 `Settings` 全量不可变改造未在本轮执行（改动面覆盖 70+ 方法与全部调用点，风险高于收益）；`/xrs reload` 仍采用“旁路构建完整快照 + 一次性替换”的原子发布方式。

## 1.5.39

- 修复 `LootRoller` 复制失败仍扣减剩余数量、数量写入异常兜底。
- 修复 `SearchManager` 旧会话同点位误释放点位锁。
- 修复 GUI 编辑器槽 45 并发添加未检查上限。
- 优化方块保护监听器热路径配置读取。
- 修复 65–99 格内进度缓存校验。

## 1.5.38

- 兼容矩阵扩展与稳定性修复；详见历史发布包验收报告。