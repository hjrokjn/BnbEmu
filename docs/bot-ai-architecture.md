# BnBEmu 服务端 Bot AI 架构与算法设计

> 本文档优先描述当前主线采用的新一代服务端 PvP Bot AI 架构（`tactical`，双频分层 + 1ms 连续时间 SIPP + 近场运动学 MPC + 零信任安全护盾）。旧版基于 100ms×82 桶 `BotSpaceTimeGrid` 的架构已冻结迁移至 `src/main/kotlin/bnbemu/server/bot/legacy/`（注册为 `basic` 与 `tactical_legacy` 作为回归与 A/B 对照基线），其原始设计说明完整归档于文末「[附录 A：旧版架构设计归档](#附录-a旧版架构设计归档serverbotlegacy)」。

---

## 1. 新版总体架构与模块边界

新一代战术大脑（`id = "tactical"`）延续「**决策与协议解耦、在线与无头同源、线程隔离、全路径零堆分配**」原则，并在此基础上完成**三阶段结构性重构**：将低频宏观战术规划（默认 15Hz）与高频像素闭环控制/安全护盾（30Hz）彻底分离，下沉复用与权威仿真内核完全一致的像素运动学函数 `SimKinematics`。

```text
┌─────────────────────────────────────────────────────────────────────────┐
│ 运行宿主层（在线 / 离线双端复用同一份 Brain 实现）                         │
│   在线 PvP:  BattleSession ──► BotBattleRunner (BotDriver.kt)           │
│   无头评测:  HeadlessMatchRunner / BattleGymEnv (utils/headless/)       │
└───────────────────────────────┬─────────────────────────────────────────┘
                                │ obs = sim.observationView(slotId)
                                │ intent = brain.decideBattle(obs)
┌───────────────────────────────▼─────────────────────────────────────────┐
│ 契约与注册表层 (server/bot/BotContracts.kt)                              │
│   BattleObservationView (零分配只读视图)                                 │
│   BotBattleIntent(move, placeBomb, useActiveItem, activeItemDir)        │
│   BotBrainRegistry: "dummy" | "basic" | "tactical_legacy" | "tactical"  │
└───────────────┬─────────────────────────────────────────┬───────────────┘
                │ 默认主线 ("tactical")                    │ 冻结基线
┌───────────────▼───────────────────────────────────┐ ┌───▼───────────────┐
│ 新版双频分层大脑 (server/bot/TacticalBotBrain.kt)  │ │ legacy/ (只读归档) │
│                                                   │ │  basic            │
│  [15Hz 事件驱动战术规划层 (replanIntervalMs=60ms)] │ │  tactical_legacy  │
│   ├── model/BotHazardModel   1ms 连续安全时间窗    │ │  (详见附录 A)      │
│   ├── nav/BotSippNavigator   运动学桥接 + SIPP     │ └───────────────────┘
│   ├── planner/TacticalBoxPushPlanner    推箱规划   │
│   └── planner/TacticalActiveItemPlanner 主动道具   │
│                  │ 产出结构化 MacroPlan            │
│                  ▼ (RAIL / TOUCH_RECT / PUSH_BOX)  │
│  [30Hz 每帧必跑执行与安全层]                        │
│   ├── control/RailMotionController   格心轨道追踪  │
│   ├── control/NearFieldMpcController 近场微树 MPC  │
│   ├── 巡航防抖阻尼（仅非紧迫安全态生效）             │
│   └── control/KinematicSafetyShield  零信任护盾    │
└───────────────────────────────▲───────────────────┘
                                │ 零装箱读取数组 + 同源像素步进
┌───────────────────────────────┴─────────────────────────────────────────┐
│ 权威仿真与共用运动学内核 (server/sim/)                                    │
│   BattleSimulation ──► SimBoard (地形/多耐久箱/火焰/道具/陷阱/铁丝网)     │
│   SimKinematics + SimKinematicCursor (inline 纯函数，与 Bot 像素级同源)   │
└─────────────────────────────────────────────────────────────────────────┘
```

### 1.1 目录与核心文件清单

| 模块 | 职责概要 |
|---|---|
| `SimKinematics` | `BattleSimulation` 与新版 Bot 共用的权威像素运动学纯函数与游标 `SimKinematicCursor` |
| `BotContracts` | `BotBrain`、`BattleObservationView`、`BotBattleIntent`、`BotMoveDirection` 与 `BotBrainRegistry` |
| `BotDriver` | 在线房间与对局调度桥接 `BotBattleRunner` |
| `DummyBotBrain` | `dummy`：协议冒烟与基础靶子极简大脑 |
| `TacticalBotBrain` | `tactical`：双频分层编排器、势场构建、放泡/连环泡/移动放泡评估与参数类 `TacticalParams` |
| `model/BotHazardModel` | 1ms 连续时间危险模型、两阶段同波次连锁模拟、安全时间窗表与临界时刻 `32×15` 受火判定 |
| `nav/BotSippNavigator` | 近场同源运动学桥接 + 远场连续时间安全时间窗寻路（SIPP）统一查询引擎 |
| `planner/TacticalActiveItemPlanner` | 自救针、护盾、飞镖狙爆与弹簧鞋（绝境跳逃 / 战略跨网）规划器 |
| `planner/TacticalBoxPushPlanner` | 可移动箱子破局/救援/避险推箱规划器，输出结构化推箱站位与方向 |
| `control/MacroPlan` | 15Hz 规划层与 30Hz 执行层之间的复用宏动作契约 |
| `control/RailMotionController` | 30Hz 格心轨道追踪器、跨航点衔接、推箱精确对正与亚格碰触框收敛 |
| `control/NearFieldMpcController` | Phase 3 事件驱动近场滚动时域运动学树搜索控制器（Kinematic MPC） |
| `control/KinematicSafetyShield` | 每帧最终不可绕过的零信任前向运动学安全护盾与绝境护盾兜底 |
| `legacy/` | 冻结的历史实现（`basic`、`tactical_legacy` 及其依赖的 `BotSpaceTimeGrid` 等 6 个文件），禁止改动逻辑 |

### 1.2 新旧架构核心差异

| 维度 | 旧版架构（`legacy/`） | 新版架构（`tactical`） |
|---|---|---|
| **时间与受火精度** | 100ms × 82 桶离散前缀和，存在分桶量化误差与跨桶误叠加 | 1ms 连续半开安全时间窗 + 临界时刻定理 `32×15` 多格面积精确叠加 |
| **同波次连锁模拟** | 单趟按引爆时刻贪心展开 | 两阶段同波次引爆，对齐 `SimBoard` `WAVE_BLOCKED`，避免重复扣箱血 |
| **运动学建模** | 曼哈顿像素近似估算，忽略亚像素余数与拐角辅助滑移 | 直接复用 `SimKinematics`，逐帧像素等价（含余数进位与 `tryAlignOrNudge`） |
| **寻路引擎** | 分散的多套静态/桶化 BFS | 统一收口至 `BotSippNavigator`（近场运动学桥接 + 远场非对称边 SIPP） |
| **规划与执行耦合** | 规划层直接输出裸方向并跨节流帧复用，易过冲进入假安全带 | 15Hz 产出 `MacroPlan`，30Hz 独立执行轨道追踪、近场 MPC 与安全护盾 |
| **近场微操** | 基于静态像素目标 helper，难处理火线边缘探身救援 | 深度 3 事件驱动 `NearFieldMpcController`，支持隔火线 `32px` 安全探手救人/补刀 |
| **最终安全保障** | 依赖规划期检查，抖动或节流帧可能擦火进泡 | `KinematicSafetyShield` 33ms/45ms 抖动前瞻 + 10 帧滚动择优 + 原地 `NONE` / 自动开盾兜底 |

### 1.3 核心工程约束
1. **线程安全**：`HeadlessMatchRunner.runBatch` 按局并发执行，每个 `TacticalBotBrain` 独占私有的 `hazard`、`simHazard`、`navigator`、`pushPlanner`、`activePlanner`、`macroPlan` 与控制器缓冲，零全局可变状态。
2. **虚拟时钟确定性**：全部节流、防卡死、防抖与冷却计时均基于 `obs.nowMs` / `obs.elapsedMs`，无墙钟依赖。
3. **零堆分配与免清零**：热路径 `decideBattle` 全部采用定长原语数组、预缓存 `BotBattleIntent` 实例与输出字段槽；`BotSippNavigator` 通过递增 `searchEpoch` 免去每次搜索的 `Arrays.fill` 开销。
4. **物理像素同源**：`BattleSimulation` 与 `BotHazardModel.stepKinematics` 共用 `SimKinematics.step`（`inline` 零闭包装箱），由单元测试验证在墙体、拐角与水泡间跨多档速度（`1..12`）与变步长（`17 / 30 / 33 / 45ms`）下 1,000 步逐像素一致。

---

## 2. 观测视图与意图契约（`BotContracts.kt`）

`BotContracts.kt` 统一承载在线与离线两端契约：

- **注册表 `BotBrainRegistry`**：默认 ID 为 `"dummy"`，同时注册冻结基线 `"basic"`、`"tactical_legacy"` 与新版主线 `"tactical"`（大小写不敏感）。
- **输出意图 `BotBattleIntent`**：扩展为主动道具闭环所需的四字段不可变数据类（大脑内部预缓存复用实例，避免逐帧分配）：
  - `move: BotMoveDirection`（`NONE / LEFT / UP / RIGHT / DOWN`）
  - `placeBomb: Boolean`
  - `useActiveItem: Boolean`
  - `activeItemDir: BotMoveDirection`（飞镖/弹簧鞋等方向型道具的目标方向；`NONE` 时回退至 `move` 或当前朝向）
- **核心只读观测视图 `BattleObservationView`**：
  - **时序配置**：`bombFuseMs`、`flameWindowMs`、`minBombCooldownMs` 透传 `SimConfig`，消除硬编码。
  - **火焰与危险**：`dangerAt(r, c)`、`flameRemainingMsAt(r, c)`（`> 0 ⇔ isCellOnFlame`）与 `selfIsPoseOnFlame`。
  - **地形与交互物**：`tileKindAt`、`tileHpAt`、`obstacleTypeAt`（地雷/香蕉皮/图钉等）、`isPassableForSlot`、可移动箱子与铁丝网障碍状态。
  - **槽位属性与上限**：`slotBombCapacity/Max`、`slotBombPower/Max`、`slotSpeedLevel/Max`、`slotCanPassBox`、`slotCannotEatItem`、`slotCanKick/Punch/HasShield/NeedleCount` 与装备中的主动道具类型/数量。
  - **实时计时与动作可用态**：`selfMoveRemainderSubPx`、`slotInvulnRemainingMs`、`slotTrappedRemainingMs`、`slotBombCooldownRemainingMs`、`selfIsSpringJumping`、`selfRideAnimLockRemainingMs`、`selfCanPlaceBombNow`，以及 `selfCanUseNeedleNow`、`selfCanUseShieldNow`、`selfCanUseDartNow`。
  - **水泡扩展态**：`bombIsMovingAt`（滑行泡按 `remainingMs + landingFuseMs` 估算）、`bombLandingFuseMsAt`、`bombIsRemoteAt`（遥控泡保守按 `min(rem, 500ms)` 估算）。

---

## 3. 核心模块与算法设计

### 3.1 同源像素运动学内核：`SimKinematics`

与客户端更新逻辑（`CLIENT_TICK_MS = 30L`，最大单子步 `MAX_SUBSTEP_PX = 16`，`MIN_POS_X = 0`，`MIN_POS_Y = 39`）保持逐像素一致：
- **亚像素余数累积**：`stepPx = (moveRemainderSubPx + effectiveSpeedLevel * clampedDt) / 30`，余数写回 `SimKinematicCursor.moveRemainderSubPx`；输出 `NONE` 时余数清零。
- **碰撞与 `alreadyInCell` 语义**：基于 `40×40` 包围盒，在角色尚未完全脱离当前所踩水泡或可毁块前允许继续移出。
- **贴墙与拐角辅助**：受阻时缩短步长，单侧通畅时触发垂直轴拐角辅助滑移（`tryAlignOrNudge`），顶住可推动箱子时支持垂直轴自动滑齐（`tryAlignTowardMovableBox`）。

### 3.2 1ms 连续时间危险模型：`BotHazardModel`

关键常量：`MAX_HORIZON_MS = 8_000`、`MAX_BOMBS = 64`、`MAX_SAFE_INTERVALS_PER_CELL = 8`、`INF_TIME = 0x3FFFFFFF`、`REMOTE_ASSUMED_MS = 500L`；地形编码覆盖 `TERRAIN_EMPTY`、`TERRAIN_WALL`、`TERRAIN_BOX`、`TERRAIN_BARBED_WIRE`。

1. **两阶段同波次连锁引爆**：支持注入反事实假想泡；将同一毫秒引爆的水泡归入同一 `waveBatch`，通过 `boxLastHitWaveMs` 防止同波次多道水柱重复扣减同一多耐久箱血量，同时向更晚引爆的泡传导连锁提前引爆，并记录箱子摧毁时刻 `boxDestroyMs`。
2. **紧凑安全时间窗（SafeIntervals）**：每格合并当前活跃火焰与 `cellBombMask` 对应的危险区间，生成不相交半开安全区间 `[safeStartMs, safeEndMs)`（大多数安全格仅 1 段 `[0, INF_TIME)`），单格安全查询与最早不安全时刻均为近似 O(1) 且无 100ms 量化误差。
3. **临界时刻定理（`32×15` 精确受火查询）**：角色受火框为 `[posX + 4, posX + 36) × [posY - 15, posY)`（总面积 `480 px²`，命中阈值 `FLAME_HIT_MIN_AREA = 320 px²`）。格心对齐时直接走单格 O(1) 快路径；亚格偏移时展开重叠的 `1..4` 格，仅在 `t = t0Ms` 与覆盖格水泡集合 `cellBombMask` 的阶跃起爆点 `bombExplodeMs[b] ∈ (t0Ms, t1Ms]` 上累计燃烧面积，彻底消除相邻不重叠火焰被分桶误叠加及短暂同时重叠被漏判的问题。
4. **动态通行运动学桥接**：`stepKinematics` 直接调用 `SimKinematics.step`，查询通行性时自动计入目标时刻已消失的水泡与已被炸毁的箱子。

### 3.3 连续时间安全时间窗导航器：`BotSippNavigator`

统一取代旧版分散的 6 套静态/桶化 BFS：
1. **近场同源运动学桥接（Entry Bridges）**：从任意亚格位姿 `(startPosX, startPosY, remSubPx)` 出发，以 `30ms` 步长调用 `stepKinematics` 推演「先归心再出格」「先出格再归心」「归心待机」等微机动，逐帧校验 1ms 精确 `32×15` 受火阈值，并准确区分非对齐跨轨需求 `needCrossRailAlign`。
2. **等待哨兵与起始禁行隔离**：用 `WAIT_DIR_SENTINEL = -2` 显式标记必须在起点等待的路径（仅在 `firstDir == -1` 时写入，避免被第 2 跳覆盖，输出时映射回 `-1`）；同时将返回 `startCell` 的子像素重对齐跳也纳入 `startBlockedMask` 判定，防止绕过防卡死/防抖掩码。
3. **远场连续时间 SIPP**：在 `(cell, safeIntervalIdx)` 状态空间上用零分配二叉最小堆按最早到达毫秒扩展，边转移采用非对称 `32×15` 轨道脱离/踏入偏移（`UP 30/34px`、`DOWN 7/11px`、`L/R 15/26px`）及双格同时燃烧跨界保护。
4. **四大统一查询接口**：
   - `searchTacticalOrEscape`：主战术评分寻路 / 危险逃生寻路，输出首步方向、前两站格心航点、安全出路数与可达格数；
   - `countReachableSafeArea`：评估敌方在给定战术视界内的安全逃生空间（供压缩收益与二连泡封杀评分）；
   - `searchUrgentTrappedTarget`：结合 `trappedRemainingMs`，支持同格与**隔格边缘 `32px` 探身碰触**的紧急救队友/补刀；
   - `computeSafeStandReachability`：输出安全可达站位表，供移动-再放泡、推箱与战略弹簧鞋复用。

### 3.4 双频分层编排：`TacticalBotBrain` 与 `MacroPlan`

每帧入口先处理非活跃/特殊态：死亡直接返回 `IDLE_INTENT`；**受困时**不再盲目跳过，而是立即查询 `activePlanner.shouldUseNeedle(obs)` 决定是否扎自救针；弹簧跳跃或骑乘动画锁定期返回 `IDLE_INTENT`。随后每帧构建 `hazard`，计算当前位姿最早不安全时刻 `curFirstHitboxUnsafeMs` 与危险标志 `selfDangerNow`。

**1) 15Hz 战术规划层（`params.replanIntervalMs = 60L`）**

除周期到期外，满足任一高敏条件会立即唤醒重规划：跨逻辑格、场上水泡数变化、受困槽位掩码变化、当前处于 `TOUCH_RECT` 模式、`obs.selfIsPoseOnFlame`、`curFirstHitboxUnsafeMs <= 950`、按 45ms 抖动步长迈出 `plannedMove` 会进入 950ms 危险带，或已踩上 `RAIL_WAYPOINTS` 的终站航点。

规划结果写入复用的 `MacroPlan`，包含四种模式：`IDLE`、`RAIL_WAYPOINTS`（携带 `firstWaypointCell` / `secondWaypointCell`）、`TOUCH_RECT`（携带接近格与目标像素矩形）与 `PUSH_BOX`（携带推箱站位格与推动方向）；`pendingPlaceBomb`、`pendingUseActiveItem` 与 `pendingActiveItemDirIdx` 均为单帧消费字段，派发后立即清零以防节流帧重复触发。

`runTacticalPlanner` 按优先级执行：
1. **势场构建**：敌方空地距离 BFS、穿箱加权 Dijkstra（被屏障隔断且持有弹簧鞋时二次开启铁丝网通行以引导破局）、属性边际道具价值 SPFA、安全距离场 `safeDist`、多箱发育场 `boxYield`、敌方逃生走廊与咽喉封口场，以及非危险期综合静态格分。
2. **SIPP 基准寻路**：调用 `searchTacticalOrEscape` 产出基准移动或逃生方案（危险期自动清除防抖/防卡死 `blockMask` 限制）。
3. **绝境主动道具 / 推箱逃生兜底**：常规路径无解时尝试保命护盾、绝境弹簧鞋跳逃或紧急推箱开路。
4. **紧急受困交互**：优先冲刺安全营救受困队友，其次补刀受困敌人（写入 `TOUCH_RECT`，支持隔格 `32px` 探身碰触）。
5. **脚下放泡反事实前瞻**：在 `simHazard` 上模拟落泡，先校验全部队友可安全逃生，再校验自身从**当前真实像素位姿**经 SIPP 运动学桥接 100% 可脱身；结合封死奖励、压角与二连泡前瞻、连锁瞬爆与按 `farmNeed` 缩放的多箱/多耐久箱削血收益判断是否放泡（放泡时同步写入逃生航点并置 `urgent = true`）。
6. **扩展战术动作（非紧迫安全且未落泡时）**：
   - `5.5` 移动-再放泡（`planMoveToBombSite`）：被封锁或发育期无更好即时落泡点时主动前往高价值放泡位；
   - `5.6` 主动推箱（`pushPlanner.planPushBox`）：未骑穿箱载具且存在可推箱时用于破局、清障或创造救援/补刀通道；
   - `5.7` 主动道具进攻与战略跨网：无误伤前提下触发飞镖狙爆，或在满足隔断条件时规划战略弹簧鞋跨网。

可进化调优参数保留在 `TacticalParams`（含 `replanIntervalMs`、`itemDecayPerStep`、`enemyChaseBase/StepDecay`、`interceptBonus`、`chokepointBonus`、`linePressureBonus`、`boxFarmWeightPct`、放泡各项权重、`obstaclePenalty` 与 `dirInertiaBonus`）。

### 3.5 主动道具与推箱规划器

- **`TacticalActiveItemPlanner`**：护盾直接依据真实像素 `firstHitboxUnsafeMs(selfPosX, selfPosY)` 而非粗糙单格危险值触发；飞镖狙爆同时校验自身与全部队友的 `32×15` 脚底框不因提前引爆受击；弹簧鞋绝境跳逃按精确毫秒滞空/落地窗口验安全，战略跨网复用 `BotSippNavigator` 安全站位表且以 `!separatedByBarrier` 约束 `entersEnemyOpen` 与 `validWireBreak` 判定。
- **`TacticalBoxPushPlanner`**：复用 `BotSippNavigator` 安全站位表筛选并排序候选推箱点（支持躲避压毁高价值道具与防反复来回推同一箱子），输出结构化 `(standCell, pushDirIdx, firstDir, firstWaypointCell)`。

### 3.6 30Hz 闭环运动控制与巡航防抖

每帧高频执行层严格按顺序运行：**`RailMotionController` → `NearFieldMpcController` → 巡航防抖阻尼 → `KinematicSafetyShield`**。

- **`RailMotionController`**：
  - **格心轨道不变量**：常规换轴前先沿原轴收敛到当前格心轨道（横移锁 `posY = 40r + 39`，纵移锁 `posX = 40c`），从源头避免在逻辑格边界附近过早转向而滑入 `posY ∈ [40r+50, 40r+58]` 垂直假安全带；
  - **跨节流帧航点衔接**：在 60ms 节流窗内踩上 `firstWaypointCell` 格心时当帧切向 `secondWaypointCell`；
  - **推箱对正与碰触框追踪**：`PUSH_BOX` 到达 `standCell` 后以 `30L` 步长校验向精确 `cx`/`cy` 单调收敛且 `[max(0, invulnEndMs), 100]` 安全；`TOUCH_RECT` 负责将像素坐标精确收敛至目标碰触矩形。
- **`NearFieldMpcController`**（[NearFieldMpcController.kt](../src/main/kotlin/bnbemu/server/bot/control/NearFieldMpcController.kt)）：
  - 定长扁平树节点池 `MAX_NODES = 96`、深度 `MAX_DEPTH = 3`、宏步上限 `MACRO_TICKS = 3`（每宏步 `1..3` 帧即 `30..90ms`），常规赶路零开销跳过，`PUSH_BOX` 模式禁用；
  - 仅在两类高微操敏感区激活：① 与受困队友/敌人曼哈顿距离 `<= 72px`（`NEAR_TOUCH_ENGAGE_PX`），用于自然涌现隔火线安全探身 `32px` 救队友与最快补刀；② 尚未落入安全轨道带且周围 `3×3` 格存在活跃火焰或 `<= 600ms` 即将引爆的水柱（`IMMINENT_ENGAGE_MS = 600`，避免短视界 MPC 在 `2,000ms+` 远期水泡上干扰 SIPP 的多跳撤离）；
  - 非危险期（`!selfDangerNow`）禁止 MPC 把 `chosenDir` 覆盖回仍处于生效期的 `blockedDir` 或同水泡数下的 `oscBlockedDir`。
- **巡航防抖阻尼**：仅在 `!macroPlan.isUrgentOrDanger && !selfDangerNow` 且无放泡/主动道具动作时生效，检测小半径短窗口内连续反向翻转并将 `(selfCell, chosenDir)` 临时封锁（绑定 `oscBlockedBombCount`）；不再要求 `onCurrentRail` 以消除非对齐轨道上的巡航抖动。

### 3.7 30Hz 零信任安全护盾：`KinematicSafetyShield`

核心参数：`NOMINAL_TICK_MS = 33L`、`JITTER_TICK_MS = 45L`、`IMMINENT_VETO_MS = 210`、`PULLBACK_TRIGGER_MS = 900`、`ROLLOUT_TICKS = 10`（`330ms`）。作为不可绕过的最终闸门，依次执行：

1. **自杀落泡硬拦截**：严禁在固定钉子格（无敌 `< 650ms`）或当前活跃火焰格（无敌未覆盖残余火焰）落泡。
2. **提出方向前瞻放行（`isDirectionSafeOnRollout`）**：先验证 45ms 抖动上界单步在 `[max(0, invulnEndMs), 210]` 内不踩火，再以 33ms 步长连续推演 `3` 帧（当 `curFirstUnsafeMs < 900` 时扩展至 `8` 帧并附加 `+90ms` 安全裕量，要求 `afterUnsafe > curFirstUnsafeMs`）。由于直接调用 `stepKinematics`，朝墙推摇杆导致的拐角辅助滑入火区会被同步拦截。
3. **五动作 10 帧滚动择优（`evaluateActionRolloutScore`）**：原方向未通过校验或待机时脚底存在未来受火隐患，对 `{-1(NONE), 0, 1, 2, 3}` 执行 10 帧推演择优：
   - 仅当 45ms 单步命中时刻 `jHitMs < curFirstUnsafeMs` 或推演命中时刻 `hitMs < curFirstUnsafeMs`（即**比原地更早**撞火）时给予严厉淘汰惩罚（`-10_000_000L` / `hitMs * 100L - 500_000L`）；
   - 若当前位姿已在 `330ms` 内必爆且候选方向在 `[0, curFirstUnsafeMs)` 未提前踩火（`hitMs >= curFirstUnsafeMs`），跳出循环并按实际命中时刻参与比较，防止单方向直线推演无法表达多格 L 形转弯时把有效逃生方向误杀并钉死原地 `NONE`；
   - `remUnsafe == INF_TIME` 的提前截断要求同时满足 `hitboxFlameAreaAtMs == 0 && tick >= 3`，避免仍在 `< 320 px²` 擦边带时靠第 1 帧早停反超；
   - 近端撤离期（`curFirstUnsafeMs <= 900`）若 `act == preferredDirIdx` 不缩短存活时长且第一步火焰擦边面积未加重（`firstStepArea == 0 || firstStepArea <= curArea`），偏好加分设为 `300L`（高于最大格内中心偏移惩罚 `40 * 5 = 200L`），并对移动动作的未脱险分支对称扣除 `firstStepArea * 10L`；
   - 当 `curFirstUnsafeMs > 900` 时原地 `NONE` 享有 `+50L` 稳定加分，避免安全等待期无意义扭动；当所有回拉方向均会提前踩火时回落至 `NONE (-1)` 原地急停。
4. **MPC 拦截回退与绝境开盾**：在 `TacticalBotBrain` 中，当 `curFirstHitboxUnsafeMs <= 900` 且 MPC 覆盖了有效 `railDirBeforeMpc` 却被护盾拦截为 `NONE` 时，会以 `railDirBeforeMpc` 再过滤一次，避免撤离窗口白白停帧。若最终最优动作在 `0..110ms` 内仍必然受火且持有可用护盾，立即置位 `outForceShield = true` 自动开盾保命。

---

## 4. 新版测试覆盖与实测 A/B 基准

核心测试位于 TacticalBotRefactorAbTest.kt（10 项测试），配合 `BotAiComparisonTest`（12）、`BattleSimulationTest`（22）、`NormalPvpBotTest`（13）、`BotActiveItemTest`（11）、`BotPushMovableBoxTest`（9）、`BotWorldInteractionTest`（6）与 `HeadlessAndGymTest`（3），8 个套件共 **86/86** 通过。


### 4.1 关键机制回归测试（`TacticalBotRefactorAbTest`）
- 注册表同时暴露 `tactical` 与冻结基线 `tactical_legacy`。
- `Patrit14` `(261, 57)` 垂直假安全带横擦进泡：`tactical_legacy` 复现进泡，新版主动拉回安全轨道（`posY <= 49`）。
- 假安全带回拉受阻：仅 `LEFT` 安全时强制回拉 `LEFT (0)`；全部方向受阻且当前安全时输出 `NONE (-1)` 原地急停。
- 拐角辅助滑入活跃火焰否决。
- `SimKinematics` 与 `BattleSimulation` 1,000 步逐像素等价校验（速度 `1..12`，步长 `17 / 30 / 33 / 45ms`）。
- `BotHazardModel` 临界时刻定理 1ms 区分不重叠与重叠双格 L 形火焰。
- Phase 3 MPC 站在安全邻格边缘隔火线探身 `32px` 营救火中队友。
- `KinematicSafetyShield` 同泡近端引爆（`880ms` / `316ms`）保留 L 形逃生 `LEFT (0)`，且存在更早活跃火焰时拦截输出 `-1`。
- `Patrit14` `slot=2` 开局双泡 L 形逃生跨步长稳定性：覆盖固定步长 `25..36ms`（12 组）、抖动 `29..32ms`（20 组）与 `24..36ms`（20 组），共 52 组在前 `6,500ms` 内零被困。

### 4.2 新版 `tactical` vs 冻结旧版 `tactical_legacy`

测试地图：`Patrit14`、`Village10`、`Bula00`、`Cemetery04`、`Camp04`（正反换边，`matchTimeoutMs = 90,000ms`，`gameOverDelayMs = 0ms`，`maxTicks = 2,400`）。

| 样本与模式 | 总局数 | 新版胜 : 旧版胜 : 平局 | 击杀比（新:旧） | 受困比（新:旧） | 吞吐 |
|---|---:|---|---:|---:|---:|
| 内置单测 1v1（4 种子） | 40 | `11 : 8 : 21` | `11 : 8` | `8 : 11` | 22,120 ticks/s |
| 内置单测 2v2（4 种子） | 40 | `6 : 1 : 33` | `19 : 7` | `8 : 25` | 18,702 ticks/s |
| 扩展对照 1v1（6 种子） | 60 | `16 : 11 : 33` | `16 : 11` | `11 : 16` | 50,102 ticks/s |
| 扩展对照 2v2（6 种子） | 60 | `7 : 1 : 52` | `30 : 9` | `10 : 39` | 25,445 ticks/s |

> 单测 1v1 的 8 场负局中有 4 场集中在 `Bula00`（`0:4:4`），为开局进入 `(4,1)` 死胡同放泡后被对手从 `(4,3)` 封口的确定性战术分支，属后续宏观开局评估优化项。

## 5. 新版演进中的关键踩坑总结

1. **`WAIT_DIR_SENTINEL` 被后续跳覆写与掩码绕过**：`BotSippNavigator` 必须用 `firstDir == -1`（而非 `firstDir < 0`）写入 `-2`，否则第 2 跳会覆盖“原地等待”语义；子像素归位回 `startCell` 的边也必须检查 `startBlockedMask`，否则防抖/防卡死禁行会被绕过。
2. **入口桥接跨轨对齐条件**：`seedEntryStates` 需按主轴正交关系计算 `needCrossRailAlign = (!mainIsVertical && !onSelfRowRail) || (mainIsVertical && !onSelfColRail)`，否则会在特定地形触发 `Camp02` 活锁。
3. **短视界 MPC 与远场 SIPP 拉扯**：`NearFieldMpcController` 推演窗口上限约 270ms；若对 `2,000ms+` 的自家水泡无差别介入，会在 `Camp04` 1v1 反复反向拉扯引发自困。收窄至活跃火焰或 `<= 600ms` 即爆水柱后消除。
4. **单方向安全护盾误杀多格 L 形撤离**：在 `curFirstUnsafeMs <= 900` 且需要“先同火线横移一格再拐弯脱险”时，旧版护盾有两个叠加缺陷：① 10 帧终态因拐角微调产生 `distToCenter` 扣分，且未对 `NONE` 对称计分，导致 `preferredDirIdx` 输给原地等待；② `curFirstUnsafeMs <= 330ms` 时，任何单方向直线推演命中脚下同一颗泡都被直接罚 `-500,000`，把还有转弯空间的 Bot 钉死在原地。改为仅重罚 `hitMs < curFirstUnsafeMs` 并提高同存活时长 `prefBonus` 至 `300L` 后根治。
5. **MPC 拦截回退的生效窗口**：将“MPC 方向被护盾拦截为 `NONE` 后回退 `railDirBeforeMpc`”严格限定在 `curFirstHitboxUnsafeMs <= 900`；放宽到 `2,500ms+` 远端待机期会破坏安全等待稳定性并诱发高频反向抽搐。
6. **勿在 `isDirectionSafeOnRollout` 硬拒 `!cursor.moved`**：顶住可移动箱子触发推动的当帧 `SimKinematics` 会返回 `moved = false`，因此 `!cursor.moved` 仅在滚动重选评分阶段淘汰，不能在直通放行阶段一刀切否决。

---

## 6. 后续演进方向

原文档规划的 **P1 主动道具闭环（受困自救针/护盾/飞镖/弹簧鞋）、移动-再放泡（Move-Then-Bomb）与可移动箱子主动推箱** 已在当前版本落地。下一阶段高价值方向集中在：

1. **死胡同封口风险感知**：补强放泡反事实前瞻对对手反封唯一出口的评估，优先解决 `Bula00` 1v1 开局 `(4,1)` 被对手从 `(4,3)` 封死的问题。
2. **基于 `TacticalParams` 的自动化进化调优**：依托无头批跑高吞吐（2v2 镜像 ~9.7 万 ticks/s）与 `SimMetricsSink`，采用 CMA-ES / `(μ+λ)-ES` 多图联调权重，在维持低自损下限的同时压低高水平规则 AI 互搏的超时平局率。
3. **动态敌方意图预测（Lead-Targeting）**：由静态假设对手停在当前格升级为预测其最快逃生路径与高价值道具争夺点，提前在咽喉节点落泡截杀。
4. **2v2 团队协同**：引入轻量同队共享黑板或确定性分工哈希，减少双人挤占同一发育通道，支持双人夹击封口与协同掩护救援。
5. **草丛藏泡伏击**：主动利用 `PASSABLE_HIDE` 地形隐藏水泡与进攻走位。
6. **混合架构（规则安全护盾 + 轻量学习策略）**：复用 BattleGymEnv，以 `BotHazardModel` + `KinematicSafetyShield` 作为硬安全 Action Mask，上层接入轻量策略网络或搜索树提升中后期博弈上限。

---

## 附录 A：旧版架构设计归档（`server/bot/legacy/`）

> 本附录完整保留 2026-12-07 重构前的初版架构说明，供排查差异与理解演进背景使用。对应源码已冻结迁移至 `src/main/kotlin/bnbemu/server/bot/legacy/`（其中旧版 `BasicBotBrain` 仍注册为 `"basic"`，旧版 `TacticalBotBrain` 现注册为 `"tactical_legacy"`）。

### A.1 旧版总体架构与模块边界

旧版同样遵循「决策与协议解耦、在线与无头同源、全路径零堆分配」原则：

```text
┌─────────────────────────────────────────────────────────────────────────┐
│ 运行宿主层（在线 / 离线双端复用同一份 Brain 实现）                         │
│   在线 PvP:  BattleSession ──► BotBattleRunner (BotDriver.kt)           │
│   无头评测:  HeadlessMatchRunner / BattleGymEnv (utils/headless/)       │
└───────────────────────────────┬─────────────────────────────────────────┘
                                │ obs = sim.observationView(slotId)
                                │ intent = brain.decideBattle(obs)
┌───────────────────────────────▼─────────────────────────────────────────┐
│ 契约与注册表层 (server/bot/BotContracts.kt)                              │
│   BattleObservationView (零分配只读视图)                                 │
│   BotBattleIntent(move, placeBomb)                                      │
│   BotBrainRegistry: "dummy" | "basic" | "tactical" (现冻结为 legacy)     │
└───────────────────────────────┬─────────────────────────────────────────┘
                                │ 每实例独享复用工作区（无全局可变状态）
┌───────────────────────────────▼─────────────────────────────────────────┐
│ 算法实现层 (原 server/bot/，现已冻结迁至 server/bot/legacy/)              │
│   BotSpaceTimeGrid   —— 共享零分配 82 桶时空危险图 + 双假想泡反事实模拟   │
│   ├── DummyBotBrain     ("dummy")          协议冒烟极简脚本              │
│   ├── BasicBotBrain     ("basic")          基准靶子                     │
│   └── TacticalBotBrain  ("tactical_legacy")进阶可参数化战术大脑          │
└───────────────────────────────▲─────────────────────────────────────────┘
                                │ 零装箱读取原语数组
┌───────────────────────────────┴─────────────────────────────────────────┐
│ 权威仿真内核 (server/sim/)                                               │
│   BattleSimulation ──► SimBoard (地形/耐久/火焰/道具/陷阱)               │
│                     ──► SimSlotState / SimBomb / 像素碰撞与拐角滑动      │
└─────────────────────────────────────────────────────────────────────────┘
```

旧版核心假设是「物理执行完全下沉」：认为 `BattleSimulation.applyMovement` + `tryAlignOrNudgeInPlace` 已统一处理 40×40 碰撞与拐角辅助，因此大脑只需按节流间隔输出离散方向与放泡意图。后续线上实战暴露出在 `32×15` 非对称受火框与 tick 抖动下，缺少同源运动学前瞻与 30Hz 轨道/护盾闭环会导致垂直假安全带横擦入火与拐角滑死，从而催生了主文所述的新版三阶段重构。

### A.2 旧版共享底座：`BotSpaceTimeGrid`（时空危险图）

1. **连锁引爆与多耐久模拟**：
   - 将场上所有活跃泡 + 可选的 1~2 颗假想泡（`extraCell1` / `extraCell2`）装入紧凑槽位池（上限 64 颗）；
   - 按预计引爆时刻从小到大贪心展开：水柱遇墙停、遇箱扣减模拟耐久 `simBoxHp`（归零记录 `boxDestroyMs`）后截断、命中更晚引爆的泡则将其引爆时刻提前（连锁传导）；
   - 后续更晚引爆的水柱可以穿透已被先前水泡炸毁的箱子格。
2. **82 桶 100ms 前缀和（O(1) 区间安全查询）**：
   - 每格记录 64-bit `cellBombMask` 与当前活跃火焰 `cellFlameRemMs`；
   - **安全格 fast-path**：`mask == 0L && fRem == 0` 直接整段清零跳过，大幅提速；
   - 其余格按 100ms 切片生成单调前缀和 `dangerPrefix[cell * 82 + b]`，查询任意区间 `[b0, b1]` 是否安全只需比对 `prefix[b1 + 1] != prefix[b0]`；
   - 配合 `isPassableAt(cell, timeMs, ...)`，时空 BFS 能识别“走到该格时，原来的箱子/水泡刚好已经炸掉可以穿过”。
3. **开发期关键物理修正**：
   - **原地等待免对齐虫洞**：时空 BFS 中如果只在 `mark == START_MARK` 时计入首步对齐时间，会导致“先原地等 1 桶变成 `WAIT_MARK` 再移动”比“立刻移动”耗时更短，令角色走出半格即原地卡死；改为按 `isOriginStart = (cell == startCell && firstDir < 0)` 判定，确保未迈出起始格前等待任意桶数都按首步规则计费。
   - **像素偏移反增耗时**：原生 `basic` 将 `|posX - centerX| + |posY - centerY|` 作为正向惩罚叠加到所有方向的移动耗时上，导致朝目标格走过 14px 后反而被算成“离目标更远”；改为 `firstStepTimeMs(posX, posY, targetRow, targetCol, speedPx)`，按到目标邻格格心的真实剩余曼哈顿像素距离计算耗时。

### A.3 基准靶子：`BasicBotBrain`（`"basic"`）

忠实复现原生 `basic` 的核心决策流程并移除客户端私服硬编码：
1. **势场计算**：多源 BFS 求到地面良性道具距离（`distToItem`）、到敌人空地距离（`distToEnemy`）、穿箱加权 Dijkstra（`walkCost`：空地 1 / 未炸箱 4 / 将炸箱 1）、安全距离场（`safeDist`：以“逃生方向 ≥3 且 300ms 安全”格为种子 BFS）。
2. **时空评分 BFS**：逃生模式强化安全自由度与逃生速度；正常模式融合追敌、补刀、吃道具、直线瞄准、过近避险、炸箱倾向与方向惯性。
3. **救队友专项 BFS**：安全状态下优先 3 秒内安全营救受困队友。
4. **脚下放泡反事实前瞻**：模拟脚下放 1 颗泡，同时校验“不坑死队友 + 自身有逃生路”，按 `200 * 新炸箱 + 12 * 压缩敌人可达格(+40 封死) + 40 * 直接覆盖敌人` 决定是否放泡，附带 `WalkCost` 无效炸箱剪枝。
5. **防卡死**：持续移动超时且像素位移 `< 2px` 时，将 `(cell, dir)` 拉入 1200ms 临时禁行表。

### A.4 旧版战术大脑：`legacy.TacticalBotBrain`（`"tactical_legacy"`）

在 `basic` 之上引入并被新版沿用/升级的六项核心战术思想：
1. **属性感知的道具边际估值 + 环形 SPFA 价值扩散**：按容量/速度/威力当前值与上限动态算分（如第 1→2 颗泡 `2500`、满编 `0`，快被烧毁的道具价值折减），通过带 `bfsInQueue` 位图的环形 SPFA 扩散势场。
2. **多箱发育势场（`buildBoxYieldField`）**：对 1/2/3/4 箱呈非线性梯度赋分（`460 / 960 / 1420 / 1820`），按 `farmNeed ∈ [0..1]` 动态缩放。
3. **敌方逃生走廊预测与咽喉封口（`buildEnemyInterceptField`）+ 控中逼角**：对未受困敌人做 5 格安全走廊 BFS，对出路 `<= 2` 的咽喉格叠加封口分，并加入中心控制与 L 型夹击加分。
4. **1.8s 战术封锁视界 + 双泡连环封杀前瞻**：相对 `basic` 的 ~3.4s 视界改用 1.8s 衡量即时压缩效果；手握 `>= 2` 颗空余泡且单泡压窄敌人至 `<= 8` 格时，利用 `extraCell1 + extraCell2` 前瞻二连泡封死与提前连锁瞬爆收益。
5. **受困交互**：结合 `slotTrappedRemainingMs`，在 `arrivalMs + 250ms < trappedRemainingMs` 且路径安全时优先救队友，其次补刀受困敌人。
6. **P0 观测利用**：避开地面陷阱、利用下马无敌窗口跳过火焰拦截、骑乘穿箱载具时解锁穿箱路径。