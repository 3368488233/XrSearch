# XrSearch v1.5.42

纯容器搜刮系统。右键搜刮点打开原版箱子界面，服务端按品质节奏逐格揭示战利品，不需要资源包。

## 1.5.42 当前行为

- 玩法与视觉保持 1.5.41：空槽空气、有物品的格子白色玻璃板、当前格四档绿/浅蓝/黄/橙、100% 替换真实战利品。
- `web-editor.token` 留空时随机 token 在本次进程内复用；`/xrs reload` 不再让已打开的网页编辑器立刻失效。
- Folia 调度器初始化失败会明确回滚，不再退回不存在的 `BukkitScheduler`；玩家任务拿不到 EntityScheduler 时拒绝启动，避免错误线程。
- Folia 全局线程重载不再等待玩家区域任务：有未结束搜刮会话时只投递关闭并立即取消本次重载，避免看门狗；编辑器关闭同样不阻塞，旧界面点击由 `isCurrent` 拒绝。
- JDBC 驱动改为子优先类加载器，`org.h2.*`、`com.mysql.*` 与驱动资源只从内嵌 `lib/` 读取，避免服务端同包驱动串版本。
- H2 关服时显式 `SHUTDOWN`，释放 `DB_CLOSE_DELAY=-1` 留下的文件锁；MySQL 索引创建失败不再完全静默。
- 自动保存、会话关闭、网页停止等关键异常补日志；删除确认无调用的容器方法。JUnit 25 项全部通过。
- 实机通过：Folia 26.3 全流程并录像、Paper 1.8.8、1.16.5、1.21.11、26.4；26.4 完成 MariaDB 10.11.5 MySQL 建表与连接，Web 50 并发读取与保存回读通过。上游未提供 Folia 26.4 构建，无法实测。
- jar 5,222,815 字节，SHA256 `db3b1b6afbd431ddb81d941615e077a632f86f40bc5bc70410b6c191740d2a24`。

## 1.5.40 更新摘要（历史）

- **没有物品的格子保持空气，不铺任何玻璃。**
- **只有本次真正会出物品的格子**才铺静态占位：默认白色玻璃板，一眼能看出“这一格有东西”。
- 当前搜索格显示 `1–99` 的进度数字；到 `100%` 时该格替换成真实战利品。
- 已揭示物品右下角的数字是真实堆叠数量，例如 3 个苹果；它不是搜索进度。
- 当前搜索格默认四档底色：**绿色（1–24）→ 浅蓝（25–49）→ 黄色（50–74）→ 橙色（75–99）**；100% 由真实战利品替换。
- 空槽、静态白色玻璃板、绿色/浅蓝/黄/橙四档能明显区分，不会再出现“只有两种玻璃”的观感。
- 默认占位形态是平面玻璃板。`search.placeholder-shape` 可选 `PANE`、`BLOCK`、`AUTO`；默认 `PANE`，填 `BLOCK` 可恢复 1.5.31–1.5.36 的立体玻璃块。
- 旧配置即使还写着 `GRAY_STAINED_GLASS`，只要没有显式写 `placeholder-shape: BLOCK`，升级后也会按默认 `PANE` 显示为玻璃板。
- 第一格从界面真正打开后开始计时，构造、抽奖和打开界面的耗时不会算进第一件战利品。

## 1.5.40 更新内容

### 稳定性与兼容

- **JDBC 驱动隔离**：H2 与 MySQL 驱动改为 `lib/h2.jar`、`lib/mysql-connector-j-8.0.33.jar` 内嵌，由独立 `URLClassLoader` 加载；主类路径不再展开 `org/h2`、`com/mysql`，避免和服务端自带驱动冲突。
- **调度热路径去锁**：`Scheduler.resolveEntityScheduler()` / `resolveOwnedByCurrentRegion()` 改为双重检查缓存，首次解析后热路径只读 volatile 标志。
- **启动回滚**：`onEnable()` 拆为组件启动 + 任一步失败统一回滚；`onDisable()` 与回滚共用幂等关闭流程。
- **不污染线程中断标记**：关服、等待连接、重载网页表格时不再调用 `Thread.currentThread().interrupt()`，避免影响共享主线程/区域线程。
- **Web 默认安全**：token 为空时自动生成 192 位随机 token；保留 loopback 默认、Host/Origin 校验、常量时间比较、`no-store`、`nosniff`、CSP、2 线程池。
- **存储降级显式化**：数据库连接失败明确记录“已降级为 YAML、数据库与 YAML 可能分离、恢复后执行 `/xrs migrate`”；新增 `/xrs status` 与 `/xrs migrate`。
- **配置版本**：`config-version: 3`。旧配置缺少该键时按 v1 兼容读取，不回写文件，避免丢注释；旧默认浅灰进度底色会一次性迁移为绿色。

### 发布工程

- `XrSearchAPI.API_VERSION = "1.5.40"`；`XrLootEvent#getItems()` 保留历史可变契约并补充 Javadoc，事件仍 `Cancellable`。
- 新增 JUnit 5 测试：ConditionChecker、TierCalculator、RollResult 上限、FileUtil 原子写、BackupUtil 路径安全、Web Host/Origin、API 版本与事件取消，共 17 项。
- 新增 `LICENSE`（MIT）、`CHANGELOG.md`；Maven 生成 `sources` 与 `javadoc` 附件。
- 版本号已同步：`pom.xml`、`build.sh`、`plugin.yml`、示例 `loot/*.yml` 表头均为 `1.5.40`。

## 配置

```yaml
config-version: 3

search:
  # PANE = 平面玻璃板（默认）；BLOCK = 立体玻璃块；AUTO = 按材质后缀
  placeholder-shape: PANE
  searching-item:
    material: WHITE_STAINED_GLASS_PANE
    name: '&f搜索中'
    custom-model-data: 0
  slot-progress:
    enabled: true
    background: GREEN_STAINED_GLASS_PANE
    thresholds:
      - percent: 25
        background: LIGHT_BLUE_STAINED_GLASS_PANE
      - percent: 50
        background: YELLOW_STAINED_GLASS_PANE
      - percent: 75
        background: ORANGE_STAINED_GLASS_PANE
```

`thresholds` 必须使用 `- percent: 数字` 列表写法，最多 8 档。`placeholder-shape` 只对可识别的玻璃材质生效；非玻璃材质保持原样。`enabled: false` 可关闭格内数字；`search.progress-display: NONE` 可关闭 BossBar/动作栏/经验条，只保留格内进度。

如果服务器想保留旧版立体玻璃块视觉，只改一行：

```yaml
search:
  placeholder-shape: BLOCK
```

## 安装

1. 把 `XrSearch-1.5.40.jar` 放进服务端 `plugins/`，删除旧版 XrSearch jar。
2. 启动服务端，确认日志出现 `XrSearch v1.5.40 启动完成`。
3. 旧配置、旧战利品表、旧数据库可直接升级；旧配置没有 `placeholder-shape` 时按 `PANE` 处理。
4. 想恢复玻璃块，补 `search.placeholder-shape: BLOCK` 后执行 `/xrs reload`。
5. 数据库不可用时插件会降级到 YAML；恢复数据库并重启后执行 `/xrs migrate` 合并 `data.yml`。

## 1.5.40 验证

- **26.4 RC2 四档实机**：绿色、浅蓝、黄色、橙色玻璃板；当前格数字随 tick 连续变化，换格后重新从低位开始；空槽无玻璃，只有实际物品格有白色玻璃板。
- **27 格完整流程**：`done5` 打开时只有实际战利品格铺白色玻璃板，空槽保持空气；逐件揭示，最后一件自动拾取后界面自动关闭，提示“搜索完成，共找到 5 件物品”。
- **45 格预览**：`big45` 成功打开 5 行 45 格界面；白色玻璃板只出现在实际物品格，空槽空气；当前格 57% 黄色。
- **取消清屏**：搜索中按 Escape，界面关闭后底部动作栏立即清空，不残留“搜索中 xx%”。
- **存储**：H2 正常启动；MySQL 8 驱动实际连接 `127.0.0.1:3306/xrs_test` 成功并建表；把端口改为不可用后启动，日志明确降级 YAML，`/xrs status` 显示降级原因，`/xrs migrate` 在降级状态拒绝执行。
- **兼容启动**：Paper 1.8.8、Paper 1.21.11、Paper 26.4 RC2 均成功加载并启用；26.4 实测完整流程。
- **测试**：JUnit 17 项全部通过；Maven `clean package` 生成 jar、sources、javadoc。
- **性能**：26.4 测试服 `/xrs reload` 96ms；TPS 1m/5m/15m 为 20.0/20.0/20.0。均为我方云主机本地测试服空载数据，不代表正式服多人负载。
- **构建**：JDK 17 `--release 8`，零 warning、零 error；jar 为 `XrSearch-1.5.40.jar`，5,205,084 字节，SHA256 `b6915413d4cdfaa0a2fa4511a3451924b0d9af2544c539ba959f2dd1be7220c2`，class major version 52。

## 已知限制

- 原版客户端把堆叠数量画在格子右下角，无法真正居中；不安装资源包时这是原版限制。
- 数字颜色固定为原版白色，插件只能改玻璃底色，不能改数字颜色；如果需要改数字颜色，必须使用资源包或客户端模组。
- 1.8–1.12 客户端 65–99 会显示成 64，1% 的“数量 1”会被原版隐藏。
- 原版容器界面的 HUD 表现受客户端版本影响；格内进度数字不依赖 HUD。
- Folia 调度路径已保留并带双重检查缓存，但本轮实机矩阵未跑 Folia；正式使用前建议在目标 Folia 版本做一次开箱回归。

## 文件

- `XrSearch-1.5.40.jar`
- `XrSearch-1.5.40-发布包.zip`（jar、README、四份文档、验收报告、安装教程、截图、实机演示视频）
- `XrSearch-1.5.40-全版本.zip`（另含 `src/`、`pom.xml`、`build.sh`、`lib/`、测试）
- `XrSearch-1.5.40-SHA256.txt`