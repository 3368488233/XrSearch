# XrSearch v1.5.39

纯容器搜刮系统。右键搜刮点打开原版箱子界面，服务端按品质节奏逐格揭示战利品，不需要资源包。

## 1.5.39 当前行为

- 没有物品的格子保持空气，不铺任何玻璃；只有本次真正会出物品的格子才放占位物。
- 占位物不是战利品本体。搜索中的格子显示 `1–99` 的进度数字；到 `100%` 时，该格才替换成真实战利品。
- 已揭示物品右下角的数字是真实堆叠数量，例如 3 个苹果；它不是搜索进度。
- 只有正在被搜索的那一格显示进度数字，其他未揭示格保持静态，不显示数字。
- 默认占位形态是平面玻璃板。实际有战利品的格子铺**白色玻璃板**静态占位；当前搜索格从**浅灰**玻璃板起步，25% 浅蓝、50% 黄色、75% 橙色，共四档；100% 由真实战利品替换。
- `search.placeholder-shape` 可选 `PANE`、`BLOCK`、`AUTO`。默认 `PANE`；填 `BLOCK` 可恢复 1.5.31–1.5.36 的立体玻璃块；填 `AUTO` 按材质名后缀判断。
- 旧配置即使还写着 `GRAY_STAINED_GLASS`，只要没有显式写 `placeholder-shape: BLOCK`，升级后也会按默认 `PANE` 显示为玻璃板。
- 第一格从界面真正打开后开始计时，构造、抽奖和打开界面的耗时不会算进第一件战利品。

## 1.5.39 更新内容

- **先揭示、后刷新**：`tickInternal()` 先判断并揭示战利品，再只刷新新的活动格。同一 tick 不再先把即将被战利品替换的旧格写成 99%，每件战利品至多省一次缓存查找和一次 `setItem`。
- **删除重复刷新**：`revealNext()` 内部不再重复调用 `refreshSlotProgress()`，揭示路径只保留一次统一刷新。
- **取消立即清动作栏**：动作栏模式取消/下线时发送空白替换帧，再关闭进度条，底部“搜索中 xx%”不再残留 2–3 秒；BossBar 关闭时先 `setVisible(false)` 再 `removeAll()`。
- **玩家可见规则不变**：掉落概率、四档阈值、27/45 格布局、数据库、权限、网页编辑器均未改变。
- **1.5.38 的边界缓存继续保留**：稳定搜索期间每 tick 的乘除/钳制降到约每 1% 一次；未完成最高 99%，完成 100%。

## 配置

```yaml
search:
  # PANE = 平面玻璃板（默认）；BLOCK = 立体玻璃块；AUTO = 按材质后缀
  placeholder-shape: PANE
  searching-item:
    material: WHITE_STAINED_GLASS_PANE
    name: '&f搜索中'
    custom-model-data: 0
  slot-progress:
    enabled: true
    background: LIGHT_GRAY_STAINED_GLASS_PANE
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

1. 把 `XrSearch-1.5.39.jar` 放进服务端 `plugins/`，删除旧版 XrSearch jar。
2. 启动服务端，确认日志出现 `XrSearch v1.5.39 启动完成`。
3. 旧配置、旧战利品表、旧数据库可直接升级；旧配置没有 `placeholder-shape` 时按 `PANE` 处理。
4. 想恢复玻璃块，补 `search.placeholder-shape: BLOCK` 后执行 `/xrs reload`。

## 1.5.39 验证

- 26.4 RC2 四档实机：浅灰、浅蓝、黄色、橙色玻璃板；当前格数字随 tick 从 1 走到 99，换格后重新从 1 开始；其他格保持静态。
- `done5`（27 格 5 次抽取）完整流程：打开时只有实际战利品格铺白色玻璃板，空槽保持空气；逐件揭示、逐格取走，`已取` 归零后界面自动关闭，没有复制、卡死或计数残留。
- `/xrs test big45`：45 格 5 行预览正常打开，白色玻璃板只出现在实际战利品格，空槽为空气。
- 取消回归：45 格搜索中按 Escape，界面关闭后底部动作栏立即清空，不再残留“搜索中 xx%”。
- `/xrs compat`：1.5.39、26.4-rc-2.build.48-alpha、1.13+ 扁平化、H2；测试环境 5 张表、42 条目（含临时 `done5`/`big45`），默认安装 3 张表、32 条目。
- `/xrs reload`：测试环境连续 5 次为 183、180、176、192、179ms；TPS 1m/5m/15m 为 20.0/20.0/20.0。均为我方云主机本地测试服空载数据。
- 网页编辑器安全回归：`/` 200、`/api/tables` 200、路径穿越 404、编码穿越 404、跨站 Origin 403、伪造 Host 403。
- 构建：JDK 17 `--release 8`，零 warning、零 error；jar 为 `XrSearch-1.5.39.jar`，5,414,145 字节，SHA256 `755df7bdb930fa9c926048da96cc34e2400c42ac3ec18f537ebb6e47e735c541`，class major version 52。

## 1.5.39 性能与清理

- 保留 1.5.36–1.5.38 的热路径优化：整体进度 long 整数乘除、4 tick 位运算、监听器缓存、点位查找复用世界名、受伤事件单次配置快照、格内百分比边界缓存。
- 1.5.39 再减少揭示同一 tick 的无效旧格写入；取消时只多一次动作栏清屏，不在搜索热路径增加开销。
- 删除旧 1.5.38 根产物、旧截图、旧录像和构建残留；发布包只保留 1.5.39 文档、截图和录像。
- 源码树保留 45 个 Java 文件；发布 jar 不含 `.java`、`.md`、`module-info.class`、`__MACOSX`、`.build/` 或 `target/`。

## 已知限制

- 原版客户端把堆叠数量画在格子右下角，无法真正居中；不安装资源包时这是原版限制。
- 数字颜色固定为原版白色，插件只能改玻璃底色，不能改数字颜色；如果需要改数字颜色，必须使用资源包或客户端模组。
- 1.8–1.12 客户端 65–99 会显示成 64，1% 的“数量 1”会被原版隐藏。
- 原版容器界面的 HUD 表现受客户端版本影响；格内进度数字不依赖 HUD。
- 原版箱子空槽本身带深灰底纹；默认静态占位使用白色玻璃板提高对比度。如果服务器想要更暗的灰色，可改 `search.searching-item.material`，但灰色玻璃板在空槽上可能不明显。

## 文件

- `XrSearch-1.5.39.jar`
- `XrSearch-1.5.39-发布包.zip`（jar、README、四份文档、验收报告、安装教程、截图、实机演示视频）
- `XrSearch-1.5.39-全版本.zip`
- `XrSearch-1.5.39-SHA256.txt`