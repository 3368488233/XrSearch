# 更新日志

## 1.5.42

### 网页与运行期

- `web-editor.token` 留空时生成的随机 token 改为进程内复用；`/xrs reload` 重建网页服务后沿用同一 token，首次生成才打印含 token 的本机地址。
- Folia 调度器初始化失败改为显式抛错并由 `onEnable` 回滚，不再退回 `BukkitScheduler`；EntityScheduler 缺失时拒绝启动，区域/异步调度缺失记录原因，异步写入退回当前线程同步执行。

### 驱动与存储

- `JdbcDriverLoader` 改为子优先 `URLClassLoader`，驱动类与资源优先从内嵌 `lib/*.jar` 读取，避免与服务端或其他插件的同包驱动冲突。
- H2 关服时显式执行 `SHUTDOWN`，释放 `DB_CLOSE_DELAY=-1` 保留的数据库文件锁；MySQL 索引创建失败仅在非重复索引错误时告警。

### 重载安全

- Folia 下 `/xrs reload` 遇到未结束的搜刮会话时，只投递关闭任务并立即放弃本次重载；全局 tick 线程不再用 `CountDownLatch` 等待玩家区域任务，避免玩家位于全局区域时自锁并触发看门狗。
- `closeEditorViews()` 删除 Folia 的 3 秒 latch 等待，只投递关闭任务；旧编辑器点击由 `lootManager.isCurrent(table)` 拒绝，不会写回旧配置。空载重载由 3050 ms 降至 74 ms（内部计时）。

### 质量与清理

- 自动保存、Folia 会话结束、离线会话关闭、网页服务停止等关键异常补可操作日志，不再静默。
- 删除 `SessionRegistry`、`PointRepository` 中确认无调用的容器方法；保留测试实际使用的语义。
- JUnit 25 项全部通过；Folia 26.3 开始→23% 进度→揭示→取走→自动关闭全流程录像；Paper 1.8.8、1.16.5、1.21.11、26.4 启动；26.4 + MariaDB 10.11.5 MySQL 建表与连接；Web 无 token/Host 伪造/跨站 Origin 均 403，读取/保存回读一致，50 并发 GET 全部 200。
- jar 5,222,815 字节，SHA256 `db3b1b6afbd431ddb81d941615e077a632f86f40bc5bc70410b6c191740d2a24`。

## 1.5.41

### 可维护性

- 新增不可变配置快照 `SettingsSnapshot`：字段全部 final、集合只读包装、reload 原子替换；旧会话持有旧快照，不会读到半新半旧配置。
- `SearchManager` 拆分为 `SearchPersistence`、`SessionRegistry`、`PointLockRegistry`、`PointRepository`、`FallbackCooldownStore`，原 public 方法保留为门面，行为与签名不变。

### 性能

- Folia 调度改为启动时缓存归一化 `MethodHandle`，`run`/`runLater`/`runTimer`/`runFor`/`runLaterFor`/`runTimerFor`/`runAt`/`runAsync` 全部 `invokeExact`；热路径不再 `Method.invoke`。
- `isOwnedByCurrentRegion` 使用精确签名 `(Entity)boolean` 的 MethodHandle，解析只做一次双重检查，不再每次进锁。
- `SearchManager` 的会话、点位锁、兜底冷却、点位索引分离，减少单对象锁竞争与职责耦合。

### 可靠性

- 关服等待 points.yml 异步写入最多 5 秒，超时明确告警，避免最后一批点位丢失。
- 新增 `StorageHealth` 状态机：降级原因、状态文本、恢复清理集中管理；新增降级→恢复单元测试。
- 现代 Paper/Folia 注册 `AsyncChatEvent` 后不再注册经典聊天事件，避免一次输入两次回调。

### 验证

- JUnit 25 项全部通过（新增状态容器 4 项、存储健康 2 项、命令 Tab 2 项）。
- Folia 26.3 实机完成开始→进度→揭示→完成；Paper 1.16.5、1.21.11、26.4、1.8.8 启动与核心命令通过。
- jar 5,217,484 字节，SHA256 `6d477b4b7a6f5115c7070e9d08a33e1faef2b4a144b10acf557b975fda8a72cb`。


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