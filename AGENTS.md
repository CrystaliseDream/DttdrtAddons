# DttdrtAddons 项目规范与架构入口（新对话交接基线）

> 本文档为 `DttdrtAddons` 的常驻开发规范与架构地图。每次开启新对话时，先遵循本文件约定，再按需求定位对应模块文件。

---

## 1. 工作区与编译打包

- **Mod 根目录**：`C:\Users\Mint\Desktop\Workspace\AccarcAddons`
- **父工作区**：`C:\Users\Mint\Desktop\Workspace`（同级目录放置了参考 Mod 源码，如 `Feesh-develop`、`Firmament-mc-26.1`、`SkyHanni-9.0.0` 等，可直接读取参考）
- **Mod 基本信息**：`DttdrtAddons`（`id: dttdrtaddons`，包名 `com.dttdrt.addons`，游戏内前缀 `DA`，当前版本 `1.3.0`）
- **当前支持版本与编译脚本**（**已移除 `26.1.2` 适配**，仅维护 `26.2` 与 `26.3`，均在 `AccarcAddons` 根目录执行）：
  - **MC `26.2`（Fabric `0.20.1`）**：`powershell -ExecutionPolicy Bypass -File .\build-26.2.ps1` -> `build/libs/DttdrtAddons-1.3.0-mc26.2.jar`
  - **MC `26.3`（Fabric `0.20.1`）**：`powershell -ExecutionPolicy Bypass -File .\build-26.3.ps1` -> `build/libs/DttdrtAddons-1.3.0-mc26.3.jar`
  - **一键双版本打包**：`.\build.bat`

---

## 2. 核心架构与文件入口地图

### A. 总入口、配置、网络、权限与自动更新
- **客户端主入口**：`src/main/java/com/dttdrt/addons/DttdrtAddons.java`（初始化、按键绑定、`/da` `/daretry` `/daapply` `/dahw` 指令、Tick 调度、`CLIENT_STOPPING` 与关闭保存钩子）
- **配置与路径**：
  - `src/main/java/com/dttdrt/addons/core/config/ModConfig.java`（持久化于 `config/dttdrtaddons/config.json`）
  - `src/main/java/com/dttdrt/addons/core/config/ConfigPaths.java`
- **白名单与网络**：
  - `src/main/java/com/dttdrt/addons/core/auth/WhitelistManager.java`（启动校验 + 进服 5 秒自动重检）
  - `src/main/java/com/dttdrt/addons/core/net/HttpTransportHelper.java`（直连优先 + Windows 系统 HTTP/SOCKS 代理自动回退）
- **自动更新**：
  - `src/main/java/com/dttdrt/addons/core/update/UpdateChecker.java`（GitHub Releases / Atom / `expanded_assets` 检测与校验，含 `checkManualAsync()` 供 Debug 面板手动触发）
  - `src/main/java/com/dttdrt/addons/core/update/SelfUpdaterMain.java`（通过 `updater-runner.jar` 脱离运行，游戏退出后替换旧 JAR）
- **日志与本地化**：
  - `src/main/java/com/dttdrt/addons/core/log/ModLogManager.java`（400 条内存环形诊断日志）
  - `src/main/java/com/dttdrt/addons/core/lang/ModLang.java`
  - `src/main/resources/assets/dttdrtaddons/lang/en_us.json`、`zh_cn.json`

### B. UI、字体与渲染
- **主设置与 Market 界面**：`src/main/java/com/dttdrt/addons/gui/DttdrtMainScreen.java`（侧边栏固定顺序：`Market -> Mining -> Combat -> QoL -> Custom -> Debug -> Toolbox`；Slider ID `1..15` 已占用，新增请从 `16` 起）
- **UI 渲染与字体**：`OsuUiRenderer.java`、`TorusFontRenderer.java`、`GuiBatchHelper.java`、`BackgroundTextureManager.java`
- **Chroma 动态彩虹着色器（`§z`）**：`src/main/java/com/dttdrt/addons/render/chroma/*`、`src/main/java/com/dttdrt/addons/mixin/chroma/*`

### C. 功能模块（`src/main/java/com/dttdrt/addons/features/` & `api/`）
- **Market（AH / BZ）**：
  - `api/ItemDatabase.java` & `features/market/model/SkyblockItem.java`（全量物品库同步、Soulbound 标记与 `findBestByDisplayName` 名称/附魔书解析）
  - `api/CoflnetAhApi.java`（`/api/auctions/active/filter` 实时 BIN、Hypixel `auctions_ended` 已成交过滤、`getLowestBinBatchAsync` 60s Moulberry 缓存）
  - `api/HypixelBazaarApi.java`（Hypixel 官方 BZ 盘口一档最优价 + gzip）
  - `api/PriceHistoryApi.java`（Coflnet 历史曲线，UTC 转本地时区）
  - `features/market/MarketState.java`、`MarketAlertService.java`、`MarketMonitorFeature.java`
- **Mining（挖矿与收益追踪）**：
  - `features/mining/MiningProfitFeature.java`、`ScathaProfitFeature.java`、`NucleusProfitFeature.java`、`profit/MiningItemTable.java`
  - `features/mining/GemstoneEspFeature.java`、`CorpseEspFeature.java`、`LittleFootEspFeature.java`、`CrystalHollowsFeature.java`、`TempleWaypointFeature.java`
- **Combat（战斗辅助）**：
  - `features/combat/DamageTrackerFeature.java`（扫描 `ArmorStand` 伤害跳字输出到本地聊天）
  - `features/combat/MuteGhastSoundsFeature.java` + `mixin/SoundManagerMixin.java`（纯客户端屏蔽恶魂叫声）
  - `features/combat/T5WolfSolverFeature.java`（T5 狼 Slayer 真身高亮、准星引导线、假身隐藏与 `Force Nearest Boss`）
  - `features/combat/BlazeSlayerFeature.java`（Blaze Slayer 零延迟属性变色 3D Box 与 Skytils 风格悬浮 HUD）
- **Toolbox（最底部工具箱）**：
  - `features/toolbox/SifengSoundFeature.java` + `audio/OsuSoundEngine.java`（OGG/WAV 音效库、软件 PCM 放大至 `500%`、单通道防重叠播放）
  - `features/toolbox/ArchfiendProfitFeature.java`（强制静默统计 Double / Delete、独立核算 Top 10 分段 HUD、`archfiend-profit.json` v2 持久化；复用 `MiningProfitHudEditScreen` `HudMode.ARCHFIEND`）
- **Custom / Storage / Nametag / FreeCam / Party**：
  - `features/storage/StorageOverlayManager.java`、`StorageData.java`、`VirtualInventory.java`、`StorageOverlayScreen.java`（Ender Chest / Backpack 持久化预览覆盖层）
  - `features/nametag/NametagFeature.java`（`LevelRenderEvents.COLLECT_SUBMITS` 透明立体名牌）
  - `features/custom/HideArmorFeature.java`、`CustomNameFeature.java`
  - `features/freecam/FreeCamFeature.java`（纯客户端分离相机，零移动改包）
  - `features/party/PartyVoteFeature.java`
- **Mixin 与 Mod 元数据**：
  - `src/main/resources/dttdrtaddons.mixins.json`
  - `src/main/resources/fabric.mod.json`

---

## 3. 必须严格遵守的工程约束

1. **双版本同源编译机制（`26.2` 与 `26.3`）**：
   - `src/main/java` 保持公共源码写法；`build-26.2.ps1` 与 `build-26.3.ps1` 会将其复制到 `build/src-26.2` / `build/src-26.3` 后执行版本适配替换。编写新代码时必须遵守：
     - 保持 `InputConstants.Type.KEYSYM`（`26.3` 脚本自动替换为 `KEYBOARD`）。
     - 保持 `mc.options.hideGui`、`mc.gameRenderer.getMainCamera()`、`mc.screen`、`mc.setScreen(`（两个脚本自动改写为对应版本 API）。
     - **目标为 `Minecraft.class` 的 Mixin 必须写成 `@Mixin(value = Minecraft.class)`**，绝不能写成 `@Mixin(Minecraft.class)`，否则会被脚本误替换为 `Gui.class`。
2. **无 Refmap 直接运行（Mojang 映射）**：
   - 本项目使用 `javac` 直接编译，不生成 `refmap`。所有 Mixin 目标方法名、完整 JVM 描述符、Accessor 字段名必须在 `26.2` 与 `26.3` 原版 JAR 中用 `javap` 核对一致；存在合成桥接重载的方法必须写完整 JVM 描述符，并加上 `remap = false`。
   - 两个打包脚本必须继续使用 `sponge-mixin-0.17.3+mixin.0.8.7.jar`（兼容 Fabric Loader `0.20.1` / MixinExtras）。
3. **禁止 Java 源码出现中文字符**：
   - `src/main/java` 下所有 `.java` 文件**禁止出现直接的中文字符**（包括注释；字符串若需中文必须使用 `\uXXXX` 转义），写文件严禁带 UTF-8 BOM。
4. **隐私与安全红线**：
   - 所有功能通过 `WhitelistManager.isAuthorized()` 静默门控，**严禁**在 UI、聊天栏、Debug 面板或导出日志中暴露任何白名单状态、开关、按钮或搜索词。
   - 坚持纯客户端只读与本地渲染，**严禁**修改真实玩家位置/速度/`onGround` 或发送异常数据包。
5. **每次代码修改后的必做校验**：
   - 执行零中文扫描（`src/main/java` 内匹配 `[\u4e00-\u9fff]` 必须为空）。
   - 同时运行 `.\build-26.2.ps1` 与 `.\build-26.3.ps1`，确认均退出码为 `0` 且生成对应 JAR。
6. **大范围检索优先使用子代理**：
   - 涉及跨 Mod 参考源码排查（如 `Feesh-develop`、`Firmament-mc-26.1`、`skbProfiTracker-main`、`NotEnoughUpdates-2.6.0` 等）、JAR 反编译或大范围代码搜寻时，**必须开启 `research`（`flash` 模型）只读子代理**处理，避免在主对话直接读取大量无关文件污染上下文。

---

## 4. 已踩坑排除方案（避免重复尝试）

1. **排除 Mixin `NameTagFeatureRenderer$Storage` / `Font.drawInBatch(...)` / `LevelRenderEvents.END_MAIN`**：`26.3` 已移除相关 API；统一使用 `LevelRenderEvents.COLLECT_SUBMITS` + `OrderedSubmitNodeCollector.submitText(...)`。
2. **排除 `PoseStack.mulPose(Quaternionfc)` 与 `Entity.getBoundingBoxForCulling()`**：`26.3` 中前者改名为 `rotate`、后者跨包 `protected` 不可访问；统一使用 `PoseStack.mulPose(Matrix4fc)` 与 `player.getBoundingBox()`。
3. **排除 `org.lwjgl.glfw.GLFW` 与 `RegistryOps$RegistryInfo`**：`26.3` 已迁移至 SDL3（`lwjgl-sdl`）且移除了 `RegistryOps$RegistryInfo`；输入兼容使用 `InputConstants` + 反射，NBT 序列化统一使用 `access.createSerializationContext(NbtOps.INSTANCE)`。
4. **排除在 `DttdrtMainScreen` 子控件内使用不配对的嵌套 `enableScissor` / `disableScissor`**：会误关闭外层抽屉面板裁剪区。
5. **排除用 `Blocks.BLACK_STAINED_GLASS` 等方块常量或改写 `ChestEquipment` 实现颜色/隐藏**：前者在 `26.2`/`26.3` 随 `Blocks.STAINED_GLASS.black()` 变化，后者会破坏披风与第三方披风 Mod。
6. **排除在公共源码中使用 `ChatFormatting.isColor()` / `ChatFormatting.getColor()`**：MC `26.2` 不存在这两个方法；`§` 颜色码应直接映射十六进制字符 `'0'..'f'`，且 HUD 文本颜色需微调避开 Hypixel 服务器资源包 `modify_vanilla_color.glsl` 的重写（参见 `MiningItemTable.LEGACY_*`）。
7. **排除依赖 OpenAL `AL_GAIN > 1.0f` 或设置 `AL_MAX_GAIN = 4.0f`**：OpenAL 1.1 将 `AL_MAX_GAIN` 限制在 `[0.0, 1.0]`，超过 100% 的音量增益必须在写入缓冲区前做软件 PCM 放大（参见 `OsuSoundEngine`）。
8. **排除直接用聊天原文物品名查询 `ItemDatabase`（未剥离前置图标符号）**：Hypixel 掉落与 Glacite Mineshaft Corpse 消息中的 Gemstone 等物品名前常带有装饰符号（如 `⸕ `、`✖ `、`❈ `、`✧ `），必须先用 `^[^\p{L}\p{N}\[(]+` 剥离前置符号并同步推进颜色索引，再进行物品匹配与计价（同时需兼容可选 `a`/`an` 与前置 `Nx ` 数量格式，参见 `ArchfiendProfitFeature` / `ItemDatabase.findBestByDisplayName`）。
