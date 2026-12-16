# BnB Client (`client/`)

独立于服务端主工程的桌面模拟客户端（LibGDX），用于**本地单机对战**与 **AI 战报回放**，视觉与时序尽量对齐美服原版 `CA.exe`（反编译参考 `reference/CA.exe.c`，美术素材 `resource/fx/`）。

## 隔离与架构原则
- **独立模块**：Maven 坐标 `cc.hazama:bnb-client:1.0-SNAPSHOT`，不修改根 `pom.xml`；直接依赖本地安装的 `cc.hazama:bnb-emu:1.0-SNAPSHOT`（修改主工程代码后须先在根目录执行 `mvn install -DskipTests`）。
- **单一真源**：所有碰撞、水泡引爆、水柱、道具、受困与胜负规则均直接驱动主工程 `bnbemu.server.sim.BattleSimulation`，客户端零复制游戏规则。
- **渲染/仿真解耦**：`BattleScreen` 不关心输入来源，统一通过 `BattleDriver` 推进 `BattleSimulation`，经 `PresentationBridge` 做帧间插值与视觉事件桥接，最后交 `BattleRenderer` 绘制。

## 技术栈与常用命令
- **运行栈**：Java 17 · Kotlin `2.3.20` · LibGDX `1.13.1` (`gdx-backend-lwjgl3`) · `kotlinx-serialization-json 1.10.0` · JUnit 5
- **本地游玩**（默认 `Patrit14` 1v3 `tactical` Bot）：
  ```bash
  mvn -f client/pom.xml compile exec:java
  mvn -f client/pom.xml compile exec:java -Dexec.args="--play --map Patrit14 --bots 1 --brain dummy --seed 42"
  ```
- **战报回放**（`LlmDuelCli.DuelSession` JSON）：
  ```bash
  mvn -f client/pom.xml compile exec:java -Dexec.args="--replay logs/duel-p14-r3.json"
  ```
- **单元测试**：
  ```bash
  mvn -f client/pom.xml test "-Dtest=BnbSpriteDecoderTest,LocalPlayDriverTest"
  ```

## 目录与核心组件 (`client/src/main/kotlin/bnbemu/client/`)
- **入口**：`ClientLauncher.kt`（解析 `--play/--replay/--map/--bots/--brain/--seed`，启动 960×720 LWJGL3 窗口）、`BnbClientGame.kt`（按 `ClientLaunchMode` 组装 `BattleDriver` 与 `NexonBinSpriteRepository`）。
- **驱动层 `driver/`**：
  - `BattleDriver.kt`：统一接口（`sim`、`mapTemplate`、`tickDtMs`、`stepOneTick`、`reset`、`seekToTick`、`isSeekable`）。
  - `LocalPlayDriver.kt`：本地可玩驱动（槽位 0 实时键盘输入 + 放泡/主动道具边沿锁存，槽位 `1..botCount` 由 `BotBrainRegistry` 驱动，默认 3 分钟倒计时，无 LibGDX 依赖便于单测）。
  - `DuelReplayDriver.kt`：确定性战报回放驱动，支持倍速、单步与任意 tick Seek。
- **屏幕与主循环 `screen/BattleScreen.kt`**：
  - 固定步长累加器（对齐 `SimConfig.CLIENT_TICK_MS = 30ms`）+ 高刷帧间插值 `alpha`；
  - 本地模式使用**后按优先方向栈**（方向键 / `WASD`），`Space/Z/J` 放泡，`Ctrl/Shift/X/K` 用道具，`P` 暂停，`R` 重开；
  - 回放模式保留 `Space` 暂停、`,/.` 或 `←/→` 步进、`[/]` 倍速、底部进度条拖拽；`F1–F4` 通用（网格 / 危险热力图 / 判定框 / `.bin` 与几何占位切换）。
- **表现桥接 `bridge/PresentationBridge.kt`**：
  - 实现 `BattleEventSink`，维护角色 `prevPos -> curPos` 插值快照、箱子滑动偏移、方向水柱波次动画 `FlameCellAnim`（按 `CA.exe CGOFlame sub_56371B/sub_46CE44` 距离延迟）、以及箱子爆出道具的 5 tick（150ms）缩放特效 `VisualEffect.ItemPopIn`。
- **渲染器 `render/BattleRenderer.kt`**：
  - 虚拟分辨率 `800×600` + `FitViewport` + **Y-Down** 正交相机（`boardX=20, boardY=40, cellPx=40`，与 `CA.exe` 格底锚点 `(40*col, 40*row+39)` 零换算误差）。
  - 窗口底色与 10px 圆角斜切地图边框按 `resource/fx/Game/CAStage.bin` 像素截面程序化生成并缓存纹理；边框与顶部状态文字画在 **Layer 0** 且不做裁切，保证最上行角色头部可自然伸出上边框。
  - **渲染分层**：
    1. `Layer 0`：钴蓝清屏 `RGB(10,96,183)` + 圆角边框 + 顶部状态文字 + 地板贴图
    2. `Layer 1`：方块左/底半透明阴影（`Shadow.bin` Frame 2）+ 可选 Debug 危险图/网格
    3. `Layer 2a`：定向水柱（`Flame/Flame`，始终位于角色之下）
    4. `Layer 2a.5`：道具（Frame 7/8）/ 水泡（Frame 4/5/6，与 6 tick 帧同步）/ 角色脚底（Frame 0）半透明阴影
    5. `Layer 2b`：**按行分桶 Y-Sort**（对齐 `CA.exe CPlayMap`）：`sortRow = floor((worldY - boardY) / 40)` → 同行固定层级 `0=方块 < 1=道具 < 2=水泡 < 3=角色` → 同行同层按像素 `sortY` 与 `tieBreaker` 细排（确保同行内角色永远盖在水泡之上）
    6. `Layer 3–4`：受火判定框/头顶标签 + 右侧蓝系面板与底部栏
- **资产解码 `assets/`**：
  - `BnbSpriteDecoder.kt`：纯 Kotlin 解析 Nexon `CDataI16` `.bin`（含 RLE/原始像素与 pivot 偏移），以及 `convertShadowMaskToAlpha`（将 `Shadow.bin` 24-bit BGR 灰度遮罩 `v ∈ [0..121]` 转为黑色半透明 Alpha `(128 - v) / 256`）。
  - `FlameAnimTable.kt`：从 `resource/fx/ObjectTable/ObjectTable.bin` 头部索引表解析 `"Flame/Flame"` 76 个方向动作序列（注意勿用朴素子串搜索，必须按头部的 `entryCount` 索引表解析）。
  - `SpriteRepository.kt` / `NexonBinSpriteRepository.kt`：加载并缓存地图块、`Bomb00`/`Bubble00`/`Fire00`、道具、双层换色角色（`LayerStatic` + `LayerAdjust`）与 `Shadow.bin`。

## 维护注意事项
- **OpenGL 混合状态**：`SpriteBatch.end()` 后可能关闭 `GL_BLEND`，每次调用 `ShapeRenderer.begin()` 绘制半透明图元前须显式重新开启 `GL_BLEND` + `GL_SRC_ALPHA / GL_ONE_MINUS_SRC_ALPHA`。
- **道具动画细节**（对齐 `CGOItem sub_4716D3 / sub_47192D`）：箱子爆出前 5 tick 从极小缩放到正常尺寸且不画阴影；之后按 60 tick（1.8s）做 `[-3, +3]px` 三角波浮动，阴影在 `bobY > 0` 时切换至放大帧（Frame 8）；吃道具无额外扩散圆环。
- **单测注意**：`DuelReplayDriverTest` 若引用旧回放路径可能因 `logs/` 下样本变更而失败，核心回归验证以 `BnbSpriteDecoderTest` 与 `LocalPlayDriverTest` 为准。
