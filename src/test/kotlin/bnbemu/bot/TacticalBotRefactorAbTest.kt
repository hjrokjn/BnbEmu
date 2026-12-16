package bnbemu.bot

import bnbemu.data.BattleAttrCatalog
import bnbemu.data.InitialCellTile
import bnbemu.data.MapCatalog
import bnbemu.data.TileKind
import bnbemu.server.bot.BotBrain
import bnbemu.server.bot.BotBrainRegistry
import bnbemu.server.bot.BotMoveDirection
import bnbemu.server.bot.TacticalBotBrain
import bnbemu.server.bot.control.KinematicSafetyShield
import bnbemu.server.bot.model.BotHazardModel
import bnbemu.server.bot.nav.BotSippNavigator
import bnbemu.server.sim.BattleSimulation
import bnbemu.server.sim.SimConfig
import bnbemu.server.sim.SimKinematicCursor
import bnbemu.server.sim.SimKinematics
import bnbemu.server.sim.SimMatchOutcome
import bnbemu.server.sim.SimSlotSpec
import bnbemu.utils.headless.HeadlessMatchRunner
import bnbemu.utils.headless.HeadlessMatchSpec
import bnbemu.utils.headless.HeadlessSlotConfig
import kotlin.random.Random
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TacticalBotRefactorAbTest {

    private fun px(row: Int, col: Int): Pair<Int, Int> = (col * 40) to (row * 40 + 39)

    @Test
    fun `registry exposes both refactored tactical and frozen tactical_legacy`() {
        assertTrue(BotBrainRegistry.exists("tactical"))
        assertTrue(BotBrainRegistry.exists("tactical_legacy"))
        assertEquals("tactical", BotBrainRegistry.create("tactical").id)
        assertEquals("tactical_legacy", BotBrainRegistry.create("tactical_legacy").id)
    }

    @Test
    fun `Patrit14 fake-safe band grazing suicide is reproduced in legacy and eliminated in new TacticalBotBrain`() {
        // 复现 logs/bnbemu-2026-12-12.log: (1,10) power=3 点燃 (1,7..10)，角色在 (261,57) (grid=(0,7), 255 px² < 320)，右侧 (0,9) 有道具吸引右移
        fun runScenario(brain: BotBrain): BattleSimulation {
            val tiles = Array(5 * 12) { InitialCellTile.EMPTY }
            val sim = BattleSimulation(
                width = 12,
                height = 5,
                config = SimConfig(flameWindowMs = 570L, gameOverDelayMs = 0L, enableAutoOutcome = false),
            )
            sim.reset(
                initialTiles = tiles,
                slotSpecs = listOf(
                    SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = 261, spawnPosY = 57),
                    SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = px(0, 11).first, spawnPosY = px(0, 11).second),
                ),
            )
            sim.board.addGroundItem(itemSeq = 1, row = 0, col = 9, itemType = 1, nowMs = 0L)
            // 点燃 (1,10) power=3 -> 水柱向左延伸至 (1,7) [x in 280..319, y in 40..79]
            sim.explodeAt(centerRow = 1, centerCol = 10, power = 3, ownerSlotId = 1)
            brain.reset()
            repeat(12) {
                val intent = brain.decideBattle(sim.observationView(0))
                sim.setIntent(0, intent)
                sim.step(33L)
            }
            return sim
        }

        val legacySim = runScenario(bnbemu.server.bot.legacy.TacticalBotBrain())
        assertTrue(
            legacySim.slots[0].isTrapped || !legacySim.slots[0].isAlive,
            "冻结旧版 tactical_legacy 应复现 (261,57) 假安全带横擦进泡基线 (pos=(${legacySim.slots[0].posX},${legacySim.slots[0].posY}))",
        )

        val newSim = runScenario(TacticalBotBrain())
        assertTrue(newSim.slots[0].isAlive && !newSim.slots[0].isTrapped, "新版 TacticalBotBrain 绝不能在 (261,57) 横擦跨入 (1,7) 水柱进泡")
        assertTrue(newSim.slots[0].posY <= 49, "新版 TacticalBotBrain 应主动将脚底拉回安全轨道 (posY=${newSim.slots[0].posY})")
    }

    @Test
    fun `Patrit14 fake-safe band halts in place when pullback directions are blocked`() {
        val shield = KinematicSafetyShield()

        // 1) (261, 57) 上/下两行均燃起活跃火焰且 (1,7) 燃烧（当前重叠 17×15=255 px² < 320）：
        //    禁止上/下/右时，护盾必须否决 RIGHT 并仅向唯一安全的 LEFT (0) 回拉
        val simSide = BattleSimulation(
            width = 12,
            height = 5,
            config = SimConfig(flameWindowMs = 570L, gameOverDelayMs = 0L, enableAutoOutcome = false),
        )
        simSide.reset(
            initialTiles = Array(5 * 12) { InitialCellTile.EMPTY },
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = 261, spawnPosY = 57),
                SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = px(4, 11).first, spawnPosY = px(4, 11).second),
            ),
        )
        simSide.explodeAt(centerRow = 1, centerCol = 10, power = 3, ownerSlotId = 1)
        simSide.explodeAt(centerRow = 0, centerCol = 4, power = 3, ownerSlotId = 1)
        simSide.explodeAt(centerRow = 2, centerCol = 4, power = 3, ownerSlotId = 1)
        val obsSide = simSide.observationView(0)
        val hazSide = BotHazardModel().also { assertTrue(it.build(obsSide)) }
        assertEquals(255, hazSide.hitboxFlameAreaAtMs(261, 57, 0))
        shield.filter(
            obs = obsSide,
            hazard = hazSide,
            selfRow = obsSide.selfGridRow,
            selfCol = obsSide.selfGridCol,
            selfPosX = 261,
            selfPosY = 57,
            selfRemSubPx = 0L,
            speedLevel = obsSide.selfSpeedLevel,
            canPassBox = false,
            invulnEndMs = 0,
            proposedDirIdx = 2, // RIGHT（会跨过 320 px² 进泡）
            proposedPlaceBomb = false,
            alreadyUsingActiveItem = false,
        )
        assertEquals(0, shield.outDirIdx, "在 (261,57) 上/下均被火焰封死时，护盾必须否决 RIGHT 并向唯一安全的 LEFT (0) 回拉")

        // 2) 合法无嵌墙站位 (240, 39)：上方贴棋盘顶边、左侧 (0,5) 封墙，右侧 (0,7) 与下方 (1,6) 均为活跃火焰；
        //    提出向右步入火线时，全部回拉方向均被阻断，护盾必须输出 NONE (-1) 原地急停
        val tiles = Array(5 * 12) { InitialCellTile.EMPTY }.apply {
            this[0 * 12 + 5] = InitialCellTile(TileKind.WALL)
        }
        val simHalt = BattleSimulation(
            width = 12,
            height = 5,
            config = SimConfig(flameWindowMs = 570L, gameOverDelayMs = 0L, enableAutoOutcome = false),
        )
        simHalt.reset(
            initialTiles = tiles,
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = 240, spawnPosY = 39),
                SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = px(4, 11).first, spawnPosY = px(4, 11).second),
            ),
        )
        simHalt.explodeAt(centerRow = 0, centerCol = 10, power = 3, ownerSlotId = 1)
        simHalt.explodeAt(centerRow = 1, centerCol = 9, power = 3, ownerSlotId = 1)
        val obsHalt = simHalt.observationView(0)
        val hazHalt = BotHazardModel().also { assertTrue(it.build(obsHalt)) }
        val probe = SimKinematicCursor().apply { set(240, 39, 0L) }
        hazHalt.stepKinematics(probe, BotMoveDirection.RIGHT, 10, 33L, 0, false)
        assertTrue(probe.moved, "测试前提：RIGHT 方向必须是合法可迈步方向而非嵌墙卡死")
        shield.filter(
            obs = obsHalt,
            hazard = hazHalt,
            selfRow = obsHalt.selfGridRow,
            selfCol = obsHalt.selfGridCol,
            selfPosX = 240,
            selfPosY = 39,
            selfRemSubPx = 0L,
            speedLevel = 10,
            canPassBox = false,
            invulnEndMs = 0,
            proposedDirIdx = 2, // RIGHT（前瞻步入 (0,7) 活跃火焰）
            proposedPlaceBomb = false,
            alreadyUsingActiveItem = false,
        )
        assertEquals(-1, shield.outDirIdx, "回拉方向全部受阻且当前位姿安全时，安全护盾必须输出 NONE (-1) 原地急停")
    }

    @Test
    fun `KinematicSafetyShield vetoes corner-assist slide into active flame`() {
        val tiles = Array(4 * 10) { InitialCellTile.EMPTY }.apply {
            this[0 * 10 + 7] = InitialCellTile(TileKind.WALL)
        }
        val sim = BattleSimulation(
            width = 10,
            height = 4,
            config = SimConfig(flameWindowMs = 570L, gameOverDelayMs = 0L, enableAutoOutcome = false),
        )
        sim.reset(
            initialTiles = tiles,
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = 240, spawnPosY = 45),
                SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = px(3, 9).first, spawnPosY = px(3, 9).second),
            ),
        )
        // 点燃 (1,6) 与 (1,7)，保持 (0,6) 安全；在 (240,45) 重叠 (1,6) 仅 5*32 = 160 px² < 320
        sim.explodeAt(centerRow = 1, centerCol = 8, power = 2, ownerSlotId = 1)
        assertTrue(sim.board.isCellOnFlame(1, 6, sim.nowMs))
        assertTrue(sim.board.isCellOnFlame(1, 7, sim.nowMs))
        assertFalse(sim.board.isCellOnFlame(0, 6, sim.nowMs))

        val obs = sim.observationView(0)
        val hazard = BotHazardModel().also { assertTrue(it.build(obs)) }
        val shield = KinematicSafetyShield()
        shield.filter(
            obs = obs,
            hazard = hazard,
            selfRow = obs.selfGridRow,
            selfCol = obs.selfGridCol,
            selfPosX = 240,
            selfPosY = 45,
            selfRemSubPx = 0L,
            speedLevel = obs.selfSpeedLevel,
            canPassBox = false,
            invulnEndMs = 0,
            proposedDirIdx = 2, // RIGHT -> 撞 (0,7) 墙会被 tryAlignOrNudge 向下滑入 (1,6) 火区
            proposedPlaceBomb = false,
            alreadyUsingActiveItem = false,
        )
        assertNotEquals(2, shield.outDirIdx, "安全护盾必须拦截会触发拐角辅助向下滑入 (1,6) 火区的 RIGHT 指令")
        assertNotEquals(3, shield.outDirIdx, "安全护盾绝不能直接输出 DOWN 进入 (1,6) 火区")

        val chosenMove = if (shield.outDirIdx in 0..3) BotHazardModel.DIR_ENUMS[shield.outDirIdx] else BotMoveDirection.NONE
        sim.setIntent(0, move = chosenMove, placeBomb = false)
        sim.step(33L)
        assertTrue(sim.slots[0].isAlive && !sim.slots[0].isTrapped, "执行护盾修正后的动作必须存活且不进泡")
    }

    @Test
    fun `SimKinematics matches BattleSimulation pixel-for-pixel across walls, corners and bombs`() {
        val tpl = MapCatalog.byName.getValue("Village10")
        val sim = BattleSimulation(
            width = tpl.width,
            height = tpl.height,
            config = SimConfig(enableAutoOutcome = false),
        )
        sim.reset(
            initialTiles = tpl.copyInitialTileGrid(),
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = px(1, 1).first, spawnPosY = px(1, 1).second),
                SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = px(11, 13).first, spawnPosY = px(11, 13).second),
            ),
        )
        val rng = Random(20261213)
        val cursor = SimKinematicCursor()
        val dirs = BotMoveDirection.entries.toTypedArray()
        val dts = longArrayOf(17L, 30L, 33L, 45L)

        repeat(1_000) { stepIdx ->
            val slot = sim.slots[0]
            slot.stats.speedLevel = rng.nextInt(1, 13)
            val dir = dirs[rng.nextInt(dirs.size)]
            val dt = dts[rng.nextInt(dts.size)]
            if (stepIdx % 45 == 0 && !sim.hasActiveBombAt(slot.gridRow, slot.gridCol)) {
                sim.registerBomb(bombId = 2000 + stepIdx, ownerSlotId = 0, row = slot.gridRow, col = slot.gridCol, power = 1, fuseMs = 5_000L)
            }

            cursor.set(slot.posX, slot.posY, slot.moveRemainderSubPx)
            SimKinematics.step(
                cursor = cursor,
                dir = dir,
                effectiveSpeedLevel = slot.stats.effectiveSpeedLevel,
                dtMs = dt,
                width = sim.width,
                height = sim.height,
                canPassBox = slot.stats.canPassBox,
                isWalkable = { r, c -> sim.board.isWalkable(r, c) },
                isDestructible = { r, c -> sim.board.isDestructible(r, c) },
                hasActiveBomb = { r, c -> sim.hasActiveBombAt(r, c) },
                canAlignMovableBox = { boxRow, boxCol, pushDir -> sim.canPushMovableBox(0, boxRow, boxCol, pushDir) },
            )

            sim.setIntent(0, move = dir, placeBomb = false)
            sim.stepSingleActorIntent(0, dt)

            assertEquals(slot.posX, cursor.posX, "step=$stepIdx posX 不一致")
            assertEquals(slot.posY, cursor.posY, "step=$stepIdx posY 不一致")
            assertEquals(slot.moveRemainderSubPx, cursor.moveRemainderSubPx, "step=$stepIdx moveRemainderSubPx 不一致")
        }
    }

    @Test
    fun `BotHazardModel critical-timestamp theorem distinguishes disjoint vs overlapping L-flames to 1ms`() {
        val sim = BattleSimulation(width = 5, height = 5, config = SimConfig(flameWindowMs = 200L))
        // 位姿 (56, 50)：脚底框 x in [60, 92) (col 1 占 20px, col 2 占 12px), y in [35, 50) (row 0 占 5px, row 1 占 10px)
        // 单格面积：(0,1)=100, (0,2)=60, (1,1)=200, (1,2)=120 -> 任意单格均 < 320，但 (1,1)+(1,2) 同时燃烧 = 320!
        sim.reset(
            initialTiles = Array(25) { InitialCellTile.EMPTY }.apply {
                // 用墙隔断使两颗泡互不连锁，分别独立控制 (1,1) 与 (1,2) 的燃烧时刻
                this[2 * 5 + 1] = InitialCellTile(TileKind.WALL)
                this[2 * 5 + 2] = InitialCellTile(TileKind.WALL)
            },
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = 56, spawnPosY = 50),
                SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = px(4, 4).first, spawnPosY = px(4, 4).second),
            ),
        )
        // 情况 A：泡 1 @ (1,0) 在 100ms 爆（烧 [100,300]），泡 2 @ (1,3) 在 320ms 爆（烧 [320,520]）—— 虽同在 300ms 桶附近但不重叠！
        sim.registerBomb(bombId = 1, ownerSlotId = 1, row = 1, col = 0, power = 1, fuseMs = 100L)
        sim.registerBomb(bombId = 2, ownerSlotId = 1, row = 1, col = 3, power = 1, fuseMs = 320L)
        val hazard = BotHazardModel()
        assertTrue(hazard.build(sim.observationView(0)))
        assertEquals(BotHazardModel.INF_TIME, hazard.firstHitboxUnsafeMs(56, 50, 0, 1_000), "不重叠的双格水柱不得误判累加致死")

        // 情况 B：泡 2 提前到 250ms 爆（[100,300] 与 [250,450] 在 250ms 重叠达 200+120=320 px²）
        sim.clearBombs()
        sim.registerBomb(bombId = 3, ownerSlotId = 1, row = 1, col = 0, power = 1, fuseMs = 100L)
        sim.registerBomb(bombId = 4, ownerSlotId = 1, row = 1, col = 3, power = 1, fuseMs = 250L)
        assertTrue(hazard.build(sim.observationView(0)))
        assertEquals(250, hazard.firstHitboxUnsafeMs(56, 50, 0, 1_000), "双格水柱重叠瞬间应精确到 250ms 检出")
    }

    @Test
    fun `Phase 3 MPC rescues trapped ally standing inside active flame via safe cross-cell 32px reach-in`() {
        val sim = BattleSimulation(
            width = 6,
            height = 4,
            config = SimConfig(flameWindowMs = 1_500L, bubbleTouchLockMs = 0L, trappedTimeoutMs = 4_000L, gameOverDelayMs = 0L),
        )
        sim.reset(
            initialTiles = Array(24) { InitialCellTile.EMPTY },
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = px(1, 1).first, spawnPosY = px(1, 1).second),
                SimSlotSpec(slotId = 1, teamId = 0, isSimulated = false, spawnPosX = px(1, 2).first, spawnPosY = px(1, 2).second),
                SimSlotSpec(slotId = 2, teamId = 1, isSimulated = false, spawnPosX = px(3, 5).first, spawnPosY = px(3, 5).second),
            ),
        )
        // 在 (1,3) 爆 power=1，使 (1,2) 着火而 (1,1) 安全
        sim.explodeAt(centerRow = 1, centerCol = 3, power = 1, ownerSlotId = 2)
        assertTrue(sim.board.isCellOnFlame(1, 2, sim.nowMs))
        assertFalse(sim.board.isCellOnFlame(1, 1, sim.nowMs))
        assertTrue(sim.trapActor(1))

        val brain = TacticalBotBrain().also { it.reset() }
        repeat(15) {
            if (!sim.slots[1].isTrapped) return@repeat
            sim.setIntent(0, brain.decideBattle(sim.observationView(0)))
            sim.step(30L)
        }
        assertFalse(sim.slots[1].isTrapped, "新版 TacticalBotBrain 应站在安全格 (1,1) 边缘隔火线探手 32px 救出火中队友")
        assertTrue(sim.slots[0].isAlive && !sim.slots[0].isTrapped, "隔火救人自身受火面积必须 < 320 px² 不得进泡")
    }

    @Test
    fun `KinematicSafetyShield preserves preferred L-turn escape when same-fuse blast falls inside rollout`() {
        val tiles = Array(5 * 5) { InitialCellTile.EMPTY }.apply {
            this[2 * 5 + 1] = InitialCellTile(TileKind.WALL)
            this[3 * 5 + 3] = InitialCellTile(TileKind.WALL)
            this[2 * 5 + 4] = InitialCellTile(TileKind.WALL)
        }
        val shield = KinematicSafetyShield()

        fun evalAt(fuseMs: Long, igniteLeftCell: Boolean): Int {
            val sim = BattleSimulation(
                width = 5,
                height = 5,
                config = SimConfig(flameWindowMs = 570L, gameOverDelayMs = 0L, enableAutoOutcome = false),
            )
            sim.reset(
                initialTiles = tiles,
                slotSpecs = listOf(
                    SimSlotSpec(slotId = 0, teamId = 0, bomberId = 10, spawnPosX = 120, spawnPosY = 115),
                    SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = px(4, 4).first, spawnPosY = px(4, 4).second),
                ),
            )
            // 点燃上方 (1,3) 保持 (120,115) 碰撞体无嵌墙且禁止直走 UP，还原 Patrit14 slot=2 现场
            sim.explodeAt(centerRow = 0, centerCol = 3, power = 1, ownerSlotId = 1)
            sim.registerBomb(bombId = 101, ownerSlotId = 0, row = 2, col = 3, power = 1, fuseMs = fuseMs)
            if (igniteLeftCell) {
                sim.explodeAt(centerRow = 0, centerCol = 2, power = 2, ownerSlotId = 1)
                assertTrue(sim.board.isCellOnFlame(2, 2, sim.nowMs))
                assertFalse(sim.board.isCellOnFlame(2, 3, sim.nowMs))
            }
            val obs = sim.observationView(0)
            val hazard = BotHazardModel().also { assertTrue(it.build(obs)) }
            shield.filter(
                obs = obs,
                hazard = hazard,
                selfRow = obs.selfGridRow,
                selfCol = obs.selfGridCol,
                selfPosX = 120,
                selfPosY = 115,
                selfRemSubPx = 0L,
                speedLevel = obs.selfSpeedLevel,
                canPassBox = false,
                invulnEndMs = 0,
                proposedDirIdx = 0, // LEFT：沿 L 形逃生先进入同泡火线格 (2,2)，再转入安全格 (1,2)/(3,2)
                proposedPlaceBomb = false,
                alreadyUsingActiveItem = false,
            )
            return shield.outDirIdx
        }

        assertEquals(0, evalAt(fuseMs = 880L, igniteLeftCell = false), "引爆剩余 880ms (<900ms) 且终态受拐角微调偏移时，护盾不应让同泡 L 形逃生 LEFT 输给原地 NONE")
        assertEquals(0, evalAt(fuseMs = 316L, igniteLeftCell = false), "引爆剩余 316ms (<330ms) 时，未提前踩火的同泡 L 形逃生 LEFT 不应因 -500_000 惩罚被钉死原地")
        assertEquals(-1, evalAt(fuseMs = 316L, igniteLeftCell = true), "若 LEFT 会比当前 316ms 引爆更早踩入 (2,2) 活跃火焰，护盾仍必须拦截并输出 NONE")
    }

    @Test
    fun `Patrit14 slot 2 opening double-bomb L-turn escape survives across tick dt and jitter`() {
        // 复现 logs/bnbemu-2026-12-13.log 16:26 Patrit14 开局 slot=2 (bomberId=10, spawn=(400,319)) 双泡 L 形撤离
        val tpl = MapCatalog.byName.getValue("Patrit14")
        val mapId = MapCatalog.refByName("Patrit14")?.mapId ?: 311

        fun runWithStepper(label: String, nextDt: (Int) -> Long) {
            val sim = BattleSimulation(
                width = tpl.width,
                height = tpl.height,
                config = SimConfig(flameWindowMs = 570L, gameOverDelayMs = 0L, enableAutoOutcome = false),
                mapId = mapId,
            )
            sim.reset(
                initialTiles = tpl.copyInitialTileGrid(),
                slotSpecs = listOf(
                    SimSlotSpec(slotId = 0, teamId = 0, isSimulated = false, spawnPosX = 520, spawnPosY = 239),
                    SimSlotSpec(slotId = 1, teamId = 3, bomberId = 10, spawnPosX = 200, spawnPosY = 39),
                    SimSlotSpec(slotId = 2, teamId = 3, bomberId = 10, spawnPosX = 400, spawnPosY = 319),
                    SimSlotSpec(slotId = 3, teamId = 3, bomberId = 10, spawnPosX = 80, spawnPosY = 519),
                ),
            )
            val brains = mapOf(
                1 to TacticalBotBrain().apply { reset() },
                2 to TacticalBotBrain().apply { reset() },
                3 to TacticalBotBrain().apply { reset() },
            )
            var tick = 0
            while (sim.nowMs < 6_500L) {
                for ((slotId, brain) in brains) {
                    sim.setIntent(slotId, brain.decideBattle(sim.observationView(slotId)))
                }
                sim.step(nextDt(tick++))
                val s2 = sim.slots[2]
                assertTrue(
                    s2.isAlive && !s2.isTrapped,
                    "Patrit14 开局 slot=2 不应自杀 ($label, tick=$tick, nowMs=${sim.nowMs}, pos=(${s2.posX},${s2.posY}))",
                )
            }
        }

        for (dt in 25L..36L) {
            runWithStepper("fixedDt=${dt}ms") { dt }
        }
        val rngNarrow = Random(42)
        repeat(20) { trial ->
            runWithStepper("jitter29_32#$trial") { rngNarrow.nextLong(29L, 33L) }
        }
        val rngWide = Random(20261213)
        repeat(20) { trial ->
            runWithStepper("jitter24_36#$trial") { rngWide.nextLong(24L, 37L) }
        }
    }

    @Test
    fun `early-game Tactical picks up nearby needle instead of bypassing it to chase distant enemy`() {
        val needleType = BattleAttrCatalog.findItemType("Item/ItemNiddle")
        val sim = BattleSimulation(
            width = 13,
            height = 5,
            config = SimConfig(flameWindowMs = 570L, gameOverDelayMs = 0L, enableAutoOutcome = false),
        )
        // Bot 在 (2,3)，自救针在身后 1 格 (2,2)，敌人在右侧空地 7 格外的 (2,10)
        sim.reset(
            initialTiles = Array(5 * 13) { InitialCellTile.EMPTY },
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = px(2, 3).first, spawnPosY = px(2, 3).second),
                SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = px(2, 10).first, spawnPosY = px(2, 10).second),
            ),
        )
        sim.board.addGroundItem(itemSeq = 901, row = 2, col = 2, itemType = needleType, nowMs = 0L)
        val brain = TacticalBotBrain().also { it.reset() }
        repeat(25) {
            if (sim.slots[0].stats.needleCount > 0) return@repeat
            sim.setIntent(0, brain.decideBattle(sim.observationView(0)))
            sim.step(30L)
        }
        assertTrue(sim.slots[0].stats.needleCount >= 1, "前期空槽遇到脚边 1 格安全自救针应先折返拾取而非直接追击远端敌人")
    }

    @Test
    fun `non-combat farming bomb is deferred so bot picks up adjacent needle instead of burning it`() {
        val needleType = BattleAttrCatalog.findItemType("Item/ItemNiddle")
        val tiles = Array(5 * 13) { InitialCellTile.EMPTY }.apply {
            // Bot 在 (2,3)，上方 (1,3) 有普通箱可炸，左侧 (2,2) 有刚露出的自救针；敌人远在 (2,11)
            this[1 * 13 + 3] = InitialCellTile(TileKind.BOX)
            this[3 * 13 + 3] = InitialCellTile(TileKind.BOX)
        }
        val sim = BattleSimulation(
            width = 13,
            height = 5,
            config = SimConfig(flameWindowMs = 570L, gameOverDelayMs = 0L, enableAutoOutcome = false),
        )
        sim.reset(
            initialTiles = tiles,
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, spawnPosX = px(2, 3).first, spawnPosY = px(2, 3).second),
                SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = px(2, 11).first, spawnPosY = px(2, 11).second),
            ),
        )
        sim.board.addGroundItem(itemSeq = 902, row = 2, col = 2, itemType = needleType, nowMs = 0L)
        val brain = TacticalBotBrain().also { it.reset() }
        var bombPlacedBeforePickup = false
        repeat(25) {
            if (sim.slots[0].stats.needleCount > 0) return@repeat
            val intent = brain.decideBattle(sim.observationView(0))
            if (intent.placeBomb) bombPlacedBeforePickup = true
            sim.setIntent(0, intent)
            sim.step(30L)
        }
        assertTrue(sim.slots[0].stats.needleCount >= 1, "无即时击杀收益时应先安全拾取相邻自救针")
        assertFalse(bombPlacedBeforePickup, "不应在拾取相邻安全自救针前放发育泡打断路线或烧毁自救针")
    }

    @Test
    fun `symmetric head-to-head AB benchmark new TacticalBotBrain vs frozen legacy TacticalBotBrain`() {
        val maps = listOf("Patrit14", "Village10", "Bula00", "Cemetery04", "Camp04")
        val cfg = SimConfig(matchTimeoutMs = 90_000L, gameOverDelayMs = 0L)

        fun runMode(label: String, teamSize: Int): Pair<Int, Int> {
            val specs = ArrayList<HeadlessMatchSpec>()
            val newTeamByIdx = ArrayList<Int>()
            val mapByIdx = ArrayList<String>()

            for (mapName in maps) {
                val tpl = MapCatalog.byName.getValue(mapName)
                val mapId = MapCatalog.refByName(mapName)?.mapId ?: 0
                for (p in 0 until 4) {
                    val seed = 2026 + p * 53
                    for (newTeam in 0..1) {
                        val slots = ArrayList<HeadlessSlotConfig>(teamSize * 2)
                        for (i in 0 until teamSize) {
                            slots += HeadlessSlotConfig(
                                slotId = i * 2,
                                teamId = 0,
                                brainFactory = if (newTeam == 0) ({ TacticalBotBrain() }) else ({ bnbemu.server.bot.legacy.TacticalBotBrain() }),
                            )
                            slots += HeadlessSlotConfig(
                                slotId = i * 2 + 1,
                                teamId = 1,
                                brainFactory = if (newTeam == 1) ({ TacticalBotBrain() }) else ({ bnbemu.server.bot.legacy.TacticalBotBrain() }),
                            )
                        }
                        specs += HeadlessMatchSpec(
                            template = tpl,
                            mapId = mapId,
                            slots = slots,
                            seed = seed,
                            config = cfg,
                            maxTicks = 2_400,
                        )
                        newTeamByIdx += newTeam
                        mapByIdx += mapName
                    }
                }
            }

            val summary = HeadlessMatchRunner.runBatch(specs)
            var newWins = 0
            var legacyWins = 0
            var draws = 0
            var newKills = 0
            var legacyKills = 0
            var newTrapsSuffered = 0
            var legacyTrapsSuffered = 0

            val perMap = LinkedHashMap<String, IntArray>() // [newW, legW, draw, newK, legK, newT, legT]
            for (m in maps) perMap[m] = IntArray(7)

            for (i in summary.results.indices) {
                val res = summary.results[i]
                val newTeam = newTeamByIdx[i]
                val row = perMap.getValue(mapByIdx[i])
                when (val o = res.outcome) {
                    is SimMatchOutcome.TeamWin -> if (o.teamId == newTeam) {
                        newWins++; row[0]++
                    } else {
                        legacyWins++; row[1]++
                    }
                    SimMatchOutcome.Draw -> {
                        draws++; row[2]++
                    }
                }
                for (m in res.slotMetrics.values) {
                    if (m.teamId == newTeam) {
                        newKills += m.kills; row[3] += m.kills
                        newTrapsSuffered += m.trapsSuffered; row[5] += m.trapsSuffered
                    } else {
                        legacyKills += m.kills; row[4] += m.kills
                        legacyTrapsSuffered += m.trapsSuffered; row[6] += m.trapsSuffered
                    }
                }
            }

            println(
                "[A/B Benchmark $label] matches=${summary.totalMatches} | newWins=$newWins legacyWins=$legacyWins draws=$draws | " +
                    "kills=$newKills vs $legacyKills | trapsSuffered=$newTrapsSuffered vs $legacyTrapsSuffered | " +
                    "speed=${"%.0f".format(summary.ticksPerSec)} ticks/s"
            )
            for ((mapName, r) in perMap) {
                println(
                    "  - $mapName: newWins=${r[0]} legacyWins=${r[1]} draws=${r[2]} | " +
                        "kills=${r[3]} vs ${r[4]} | trapsSuffered=${r[5]} vs ${r[6]}"
                )
            }
            assertEquals(specs.size, summary.totalMatches)
            return newTrapsSuffered to legacyTrapsSuffered
        }

        val (newTraps1v1, legacyTraps1v1) = runMode("1v1", 1)
        runMode("2v2", 2)
        assertTrue(
            newTraps1v1 <= legacyTraps1v1,
            "新版 1v1 进泡受困总次数 ($newTraps1v1) 应不高于旧版 ($legacyTraps1v1)",
        )
    }

    @Test
    fun `SIPP timed wait escape seeds exact cell center consistently with off-center offsets`() {
        val w = 5
        val h = 3
        val tiles = Array(h * w) { InitialCellTile(TileKind.WALL) }.apply {
            this[1 * w + 1] = InitialCellTile.EMPTY
            this[1 * w + 2] = InitialCellTile.EMPTY
            this[1 * w + 3] = InitialCellTile.EMPTY
        }
        val (cx, cy) = px(1, 1) // (40, 79)
        val sim = BattleSimulation(
            width = w,
            height = h,
            config = SimConfig(flameWindowMs = 570L, gameOverDelayMs = 0L, enableAutoOutcome = false),
        )
        sim.reset(
            initialTiles = tiles,
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, bomberId = 10, spawnPosX = cx, spawnPosY = cy),
            ),
        )
        val obs = sim.observationView(0)
        val startCell = 1 * w + 1
        val goalCell = 1 * w + 3
        val hazard = BotHazardModel()
        assertTrue(
            hazard.build(
                obs = obs,
                extraCell1 = startCell,
                extraPower1 = 1,
                extraFuseMs1 = 2_000,
                extraOwner1 = 0,
                extraCell2 = goalCell,
                extraPower2 = 1,
                extraFuseMs2 = 800,
                extraOwner2 = 1,
            ),
        )
        val nav = BotSippNavigator()
        fun query(posX: Int): Boolean = nav.searchTacticalOrEscape(
            hazard = hazard,
            startCell = startCell,
            startMs = 0,
            startPosX = posX,
            startPosY = cy,
            startRemSubPx = 0L,
            speedLevel = 5,
            minEvalMs = 0,
            maxSearchMs = BotHazardModel.MAX_HORIZON_MS,
            requireEscapeAtEnd = true,
            scoringMode = true,
            inDangerMode = true,
            invulnEndMs = 0,
            canPassBox = false,
            avoidObstacles = false,
            cellStaticScore = null,
            safeDist = null,
            distToEnemy = null,
            localThreatDist = 6,
            prevDirIdx = -1,
            dirInertiaBonus = 0,
            startBlockedMask = 0,
        )

        // 严格格心与偏心 1px 均应注入原地等待种子，一致算出可等旧泡熄火后撤离的时间差逃生路线
        var centerGoal = -1
        for (posX in listOf(cx, cx + 1)) {
            assertTrue(query(posX), "posX=$posX 应允许原地等旧泡熄火后撤离")
            assertEquals(-1, nav.outBestDir, "posX=$posX 当前帧应先原地等待")
            assertTrue(
                nav.outGoalCell == 1 * w + 2 || nav.outGoalCell == goalCell,
                "posX=$posX 终态应落在安全后的 (1,2) 或 (1,3)，实际=${nav.outGoalCell}",
            )
            if (centerGoal < 0) centerGoal = nav.outGoalCell else assertEquals(centerGoal, nav.outGoalCell)
        }
        // 轨道带外亚格偏移 (+5px) 经桥接归心后同样能找到安全终态
        assertTrue(query(cx + 5), "posX=${cx + 5} 应能经归心等待找到安全逃生路线")
        assertTrue(
            nav.outGoalCell == 1 * w + 2 || nav.outGoalCell == goalCell,
            "posX=${cx + 5} 终态应落在安全后的 (1,2) 或 (1,3)，实际=${nav.outGoalCell}",
        )
    }

    @Test
    fun `Patrit14 opening tight pockets safely plant staggered second bomb without self-trapping`() {
        val tpl = MapCatalog.byName.getValue("Patrit14")
        val mapId = MapCatalog.refByName("Patrit14")?.mapId ?: 311
        val sim = BattleSimulation(
            width = tpl.width,
            height = tpl.height,
            config = SimConfig(flameWindowMs = 570L, gameOverDelayMs = 0L, enableAutoOutcome = false),
            mapId = mapId,
        )
        sim.reset(
            initialTiles = tpl.copyInitialTileGrid(),
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, isSimulated = false, spawnPosX = 480, spawnPosY = 519),
                SimSlotSpec(slotId = 1, teamId = 3, bomberId = 10, spawnPosX = 160, spawnPosY = 319), // (7,4) 推箱 3 格 L 口袋
                SimSlotSpec(slotId = 2, teamId = 3, bomberId = 10, spawnPosX = 80, spawnPosY = 519),  // (12,2) 4 格 L 口袋
                SimSlotSpec(slotId = 3, teamId = 3, bomberId = 10, spawnPosX = 400, spawnPosY = 319), // (7,10) 推箱 3 格 L 口袋
                SimSlotSpec(slotId = 4, teamId = 3, bomberId = 10, spawnPosX = 200, spawnPosY = 39),  // (0,5) 3 格横廊
            ),
        )
        val brains = (1..4).associateWith { TacticalBotBrain().apply { reset() } }
        val prevActive = IntArray(5)
        val firstExploded = BooleanArray(5)
        val maxActiveBeforeExplode = IntArray(5)
        val totalPlaced = IntArray(5)

        while (sim.nowMs < 6_000L) {
            for ((sid, brain) in brains) {
                val obs = sim.observationView(sid)
                if (obs.selfActiveBombs < prevActive[sid]) {
                    firstExploded[sid] = true
                }
                if (!firstExploded[sid] && obs.selfActiveBombs > maxActiveBeforeExplode[sid]) {
                    maxActiveBeforeExplode[sid] = obs.selfActiveBombs
                }
                val intent = brain.decideBattle(obs)
                if (intent.placeBomb && obs.selfCanPlaceBombNow) {
                    totalPlaced[sid]++
                }
                prevActive[sid] = obs.selfActiveBombs
                sim.setIntent(sid, intent)
            }
            sim.step(30L)
            for (sid in 1..4) {
                val s = sim.slots[sid]
                assertTrue(s.isAlive && !s.isTrapped, "slot=$sid 开局不应受困 (nowMs=${sim.nowMs})")
            }
        }
        for (sid in 1..4) {
            assertTrue(firstExploded[sid], "slot=$sid 首泡应正常引爆")
            assertTrue(totalPlaced[sid] >= 2, "slot=$sid 开局发育应至少放置 2 颗泡 (placed=${totalPlaced[sid]})")
            assertTrue(
                maxActiveBeforeExplode[sid] >= 2,
                "slot=$sid 修复格心漏种并放开时间差泡后，应在首泡熄火前安全落第二泡 (maxActive=${maxActiveBeforeExplode[sid]})",
            )
        }
    }

    @Test
    fun `diagonal corner beside open bomb crosses long-fuse ray and waits on short-fuse ray without oscillating`() {
        val needleType = BattleAttrCatalog.findItemType("Item/ItemNiddle")
        fun isOpposite(a: BotMoveDirection, b: BotMoveDirection): Boolean =
            (a == BotMoveDirection.LEFT && b == BotMoveDirection.RIGHT) ||
                (a == BotMoveDirection.RIGHT && b == BotMoveDirection.LEFT) ||
                (a == BotMoveDirection.UP && b == BotMoveDirection.DOWN) ||
                (a == BotMoveDirection.DOWN && b == BotMoveDirection.UP)

        // 1) 左下斜角 (5,3) 横穿 (5,4) 吃 (5,6) 针：长引信 (1800ms) 与刚越过阈值 (1450ms) 均应零折返直接穿过
        for (fuseMs in listOf(1_800L, 1_450L)) {
            val sim = BattleSimulation(
                width = 9,
                height = 9,
                config = SimConfig(flameWindowMs = 570L, gameOverDelayMs = 0L, enableAutoOutcome = false),
            )
            val (sx, sy) = px(5, 3)
            val (ex, ey) = px(0, 8)
            sim.reset(
                initialTiles = Array(9 * 9) { InitialCellTile.EMPTY },
                slotSpecs = listOf(
                    SimSlotSpec(slotId = 0, teamId = 0, bomberId = 10, spawnPosX = sx, spawnPosY = sy),
                    SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = ex, spawnPosY = ey),
                ),
            )
            sim.registerBomb(bombId = 201, ownerSlotId = 1, row = 4, col = 4, power = 3, fuseMs = fuseMs)
            sim.board.addGroundItem(itemSeq = 1, row = 5, col = 6, itemType = needleType, nowMs = 0L)
            val brain = TacticalBotBrain().apply { reset() }
            var prevMove = BotMoveDirection.NONE
            var reversals = 0
            var pickedAtMs = -1L
            while (sim.nowMs < fuseMs) {
                val intent = brain.decideBattle(sim.observationView(0))
                if (intent.move != BotMoveDirection.NONE) {
                    if (prevMove != BotMoveDirection.NONE && isOpposite(prevMove, intent.move)) {
                        reversals++
                    }
                    prevMove = intent.move
                }
                sim.setIntent(0, intent)
                sim.step(30L)
                val s = sim.slots[0]
                assertTrue(s.isAlive && !s.isTrapped, "fuse=$fuseMs 横穿长引信水柱不应受困")
                if (s.stats.needleCount >= 1) {
                    pickedAtMs = sim.nowMs
                    break
                }
            }
            assertTrue(pickedAtMs in 1L until fuseMs, "fuse=$fuseMs 应在引爆前直接穿过水柱拾取针 (pickedAtMs=$pickedAtMs)")
            assertEquals(0, reversals, "fuse=$fuseMs 横穿长引信水柱期间不应在斜角边界反复折返 (reversals=$reversals)")
        }

        // 2) 左上斜角 (3,3) 向下穿过 (4,3) 吃 (6,3) 针：验证脚底 32×15 下探 11px（posY=170）不会提前拉回抽搐
        run {
            val sim = BattleSimulation(
                width = 9,
                height = 9,
                config = SimConfig(flameWindowMs = 570L, gameOverDelayMs = 0L, enableAutoOutcome = false),
            )
            val (sx, sy) = px(3, 3)
            val (ex, ey) = px(8, 8)
            sim.reset(
                initialTiles = Array(9 * 9) { InitialCellTile.EMPTY },
                slotSpecs = listOf(
                    SimSlotSpec(slotId = 0, teamId = 0, bomberId = 10, spawnPosX = sx, spawnPosY = sy),
                    SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = ex, spawnPosY = ey),
                ),
            )
            sim.registerBomb(bombId = 202, ownerSlotId = 1, row = 4, col = 4, power = 3, fuseMs = 1_800L)
            sim.board.addGroundItem(itemSeq = 2, row = 6, col = 3, itemType = needleType, nowMs = 0L)
            val brain = TacticalBotBrain().apply { reset() }
            var prevMove = BotMoveDirection.NONE
            var reversals = 0
            var pickedAtMs = -1L
            while (sim.nowMs < 1_800L) {
                val intent = brain.decideBattle(sim.observationView(0))
                if (intent.move != BotMoveDirection.NONE) {
                    if (prevMove != BotMoveDirection.NONE && isOpposite(prevMove, intent.move)) {
                        reversals++
                    }
                    prevMove = intent.move
                }
                sim.setIntent(0, intent)
                sim.step(30L)
                val s = sim.slots[0]
                assertTrue(s.isAlive && !s.isTrapped, "左上斜角下穿长引信水柱不应受困")
                if (s.stats.needleCount >= 1) {
                    pickedAtMs = sim.nowMs
                    break
                }
            }
            assertTrue(pickedAtMs in 1L until 1_800L, "左上斜角应在引爆前直接下穿拾取针 (pickedAtMs=$pickedAtMs)")
            assertEquals(0, reversals, "左上斜角下穿长引信水柱不应在 posY=170 处反复抽搐 (reversals=$reversals)")
        }

        // 3) 短引信临界区 (1050ms，处于巡航跨线余量之下且高于 400ms 旧阈值)：封住绕路后应在 (5,3) 安静等熄火，绝不探头抽搐
        run {
            val tiles = Array(7 * 7) { InitialCellTile.EMPTY }.apply {
                for (c in 0 until 7) {
                    this[3 * 7 + c] = InitialCellTile(TileKind.WALL)
                    this[6 * 7 + c] = InitialCellTile(TileKind.WALL)
                }
                this[4 * 7 + 3] = InitialCellTile(TileKind.WALL)
                this[4 * 7 + 5] = InitialCellTile(TileKind.WALL)
                this[5 * 7 + 2] = InitialCellTile(TileKind.WALL)
            }
            val sim = BattleSimulation(
                width = 7,
                height = 7,
                config = SimConfig(flameWindowMs = 570L, gameOverDelayMs = 0L, enableAutoOutcome = false),
            )
            val (sx, sy) = px(5, 3)
            val (ex, ey) = px(0, 6)
            sim.reset(
                initialTiles = tiles,
                slotSpecs = listOf(
                    SimSlotSpec(slotId = 0, teamId = 0, bomberId = 10, spawnPosX = sx, spawnPosY = sy),
                    SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = ex, spawnPosY = ey),
                ),
            )
            sim.registerBomb(bombId = 203, ownerSlotId = 1, row = 4, col = 4, power = 2, fuseMs = 1_050L)
            sim.board.addGroundItem(itemSeq = 3, row = 5, col = 5, itemType = needleType, nowMs = 0L)
            val brain = TacticalBotBrain().apply { reset() }
            var enteredRayEarly = false
            var movedDuringFuseWait = false
            var prevMove = BotMoveDirection.NONE
            var fuseWaitReversals = 0
            var oppRun = 0
            var maxOppRun = 0
            while (sim.nowMs < 2_600L) {
                val intent = brain.decideBattle(sim.observationView(0))
                if (sim.nowMs < 1_050L && intent.move != BotMoveDirection.NONE) {
                    movedDuringFuseWait = true
                }
                if (intent.move != BotMoveDirection.NONE) {
                    if (prevMove != BotMoveDirection.NONE && isOpposite(prevMove, intent.move)) {
                        if (sim.nowMs < 1_050L) fuseWaitReversals++
                        oppRun++
                        if (oppRun > maxOppRun) maxOppRun = oppRun
                    } else {
                        oppRun = 0
                    }
                    prevMove = intent.move
                } else {
                    oppRun = 0
                }
                sim.setIntent(0, intent)
                sim.step(30L)
                val s = sim.slots[0]
                assertTrue(s.isAlive && !s.isTrapped, "短引信等待熄火期间不应受困")
                if (sim.nowMs < 1_050L && SimConfig.pixelToGridCol(s.posX, 7) == 4) {
                    enteredRayEarly = true
                }
                if (s.stats.needleCount >= 1) break
            }
            assertFalse(enteredRayEarly, "引信低于巡航跨线余量时不应提前探头踏入水柱格 (5,4)")
            assertFalse(movedDuringFuseWait, "短引信等待引爆期间应在安全格 (5,3) 保持静止，不应反复探头")
            assertEquals(0, fuseWaitReversals, "短引信引爆前等待期间不应发生反向折返 (fuseWaitReversals=$fuseWaitReversals)")
            assertTrue(maxOppRun <= 2, "火焰熄灭跨线阶段不应出现连续往复抽搐 (maxOppRun=$maxOppRun)")
            assertTrue(sim.slots[0].stats.needleCount >= 1, "火焰熄灭后应顺利跨过并拾取 (5,5) 针")
        }
    }

    @Test
    fun `cruise anti-sandwich guard avoids bomb-anchored one-tile corridor chase and relaxes when boxed in`() {
        val w = 11
        val h = 7
        val needleType = BattleAttrCatalog.findItemType("Item/ItemNiddle")
        fun buildCorridor(openEntrySide: Boolean = false, blockLeftExit: Boolean = false): Array<InitialCellTile> =
            Array(h * w) { InitialCellTile.EMPTY }.apply {
                for (c in 0 until w) {
                    if (c != 3 && c != 7) {
                        this[2 * w + c] = InitialCellTile(TileKind.WALL)
                        this[4 * w + c] = InitialCellTile(TileKind.WALL)
                    }
                }
                if (openEntrySide) {
                    this[2 * w + 6] = InitialCellTile.EMPTY
                }
                if (blockLeftExit) {
                    this[3 * w + 4] = InitialCellTile(TileKind.WALL)
                }
            }

        val (_, sy) = px(3, 5)
        val (ex, ey) = px(3, 7)

        // 1) 三种水泡重叠相对位（偏左未过泡 176 / 正踩泡心 200 / 偏右仍重叠 224，对齐 CA.exe 内缩 15px 水泡盒）：右侧 (3,6) 为无侧口单行道且 (3,7) 有待命放泡敌人，应一律撤向左侧
        for (startX in listOf(176, 200, 224)) {
            val sim = BattleSimulation(
                width = w,
                height = h,
                config = SimConfig(flameWindowMs = 570L, gameOverDelayMs = 0L, enableAutoOutcome = false),
            )
            sim.reset(
                initialTiles = buildCorridor(),
                slotSpecs = listOf(
                    SimSlotSpec(slotId = 0, teamId = 0, bomberId = 10, spawnPosX = startX, spawnPosY = sy),
                    SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = ex, spawnPosY = ey),
                ),
            )
            sim.registerBomb(bombId = 301, ownerSlotId = 0, row = 3, col = 5, power = 2, fuseMs = 2_800L)
            val brain = TacticalBotBrain().apply { reset() }
            var clearedRight = false
            repeat(25) {
                val intent = brain.decideBattle(sim.observationView(0))
                sim.setIntent(0, intent)
                sim.step(30L)
                if (sim.slots[0].posX >= 240) clearedRight = true
            }
            assertFalse(clearedRight, "startX=$startX 不应越过 (3,5) 水泡钻入受 (3,7) 敌人封口的单行道 (3,6)")
            assertTrue(
                sim.slots[0].posX <= 160,
                "startX=$startX 应主动向左侧安全口撤离 (posX=${sim.slots[0].posX})",
            )
        }

        // 2) 对照：出口格 (3,6) 具备侧向岔口 (2,6) 时不构成单行道夹杀，允许正常右跨拾取 (3,6) 针
        run {
            val sim = BattleSimulation(
                width = w,
                height = h,
                config = SimConfig(flameWindowMs = 570L, gameOverDelayMs = 0L, enableAutoOutcome = false),
            )
            sim.reset(
                initialTiles = buildCorridor(openEntrySide = true),
                slotSpecs = listOf(
                    SimSlotSpec(slotId = 0, teamId = 0, bomberId = 10, spawnPosX = 200, spawnPosY = sy),
                    SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = ex, spawnPosY = ey),
                ),
            )
            sim.registerBomb(bombId = 302, ownerSlotId = 0, row = 3, col = 5, power = 1, fuseMs = 2_800L)
            sim.board.addGroundItem(itemSeq = 302, row = 3, col = 6, itemType = needleType, nowMs = 0L)
            val brain = TacticalBotBrain().apply { reset() }
            repeat(20) {
                sim.setIntent(0, brain.decideBattle(sim.observationView(0)))
                sim.step(30L)
                if (sim.slots[0].stats.needleCount >= 1) return@repeat
            }
            assertTrue(sim.slots[0].stats.needleCount >= 1, "(3,6) 存在侧口 (2,6) 时不应误拦右移拾取自救针")
        }

        // 3) 对照：左侧唯一退路 (3,4) 被墙封死时，反夹杀软屏蔽应自动放开并向右脱离水泡
        run {
            val sim = BattleSimulation(
                width = w,
                height = h,
                config = SimConfig(flameWindowMs = 570L, gameOverDelayMs = 0L, enableAutoOutcome = false),
            )
            sim.reset(
                initialTiles = buildCorridor(blockLeftExit = true),
                slotSpecs = listOf(
                    SimSlotSpec(slotId = 0, teamId = 0, bomberId = 10, spawnPosX = 200, spawnPosY = sy),
                    SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = ex, spawnPosY = ey),
                ),
            )
            sim.registerBomb(bombId = 303, ownerSlotId = 0, row = 3, col = 5, power = 1, fuseMs = 2_800L)
            val brain = TacticalBotBrain().apply { reset() }
            repeat(25) {
                sim.setIntent(0, brain.decideBattle(sim.observationView(0)))
                sim.step(30L)
            }
            assertTrue(sim.slots[0].posX >= 240, "左侧无退路时应自动放开软屏蔽并向右离开 (3,5) 水泡 (posX=${sim.slots[0].posX})")
        }
    }

    @Test
    fun `safety shield blocks one-step entry into imminent hazard when straight rollout cannot escape`() {
        val shield = KinematicSafetyShield()
        val w = 7
        val h = 7

        // 1) 角色在 (2,1) 下边缘 (40,128)：当前脚底框未碰 (3,1)（hitMs = INF），但 (3,1) 有 750ms 待爆水柱且 (4,1) 是墙；
        //    下一步 DOWN 会踏入 (3,1) 触发下帧 <900ms 回拉，护盾必须在门外直接拦截 DOWN，避免 DOWN<->UP 高频抽搐
        run {
            val tiles = Array(h * w) { InitialCellTile.EMPTY }.apply {
                this[4 * w + 1] = InitialCellTile(TileKind.WALL)
            }
            val sim = BattleSimulation(
                width = w,
                height = h,
                config = SimConfig(flameWindowMs = 570L, gameOverDelayMs = 0L, enableAutoOutcome = false),
            )
            sim.reset(
                initialTiles = tiles,
                slotSpecs = listOf(
                    SimSlotSpec(slotId = 0, teamId = 0, bomberId = 10, spawnPosX = 40, spawnPosY = 128),
                    SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = px(0, 6).first, spawnPosY = px(0, 6).second),
                ),
            )
            // (3,3) power=2 -> 水平覆盖 (3,1..5)，不波及 (2,1)
            sim.registerBomb(bombId = 401, ownerSlotId = 1, row = 3, col = 3, power = 2, fuseMs = 750L)
            val obs = sim.observationView(0)
            val haz = BotHazardModel().also { assertTrue(it.build(obs)) }
            assertEquals(BotHazardModel.INF_TIME, haz.firstHitboxUnsafeMs(40, 128, 0, BotHazardModel.MAX_HORIZON_MS))

            shield.filter(
                obs = obs,
                hazard = haz,
                selfRow = obs.selfGridRow,
                selfCol = obs.selfGridCol,
                selfPosX = 40,
                selfPosY = 128,
                selfRemSubPx = 0L,
                speedLevel = 5,
                canPassBox = false,
                invulnEndMs = 0,
                proposedDirIdx = 3, // DOWN
                proposedPlaceBomb = false,
                alreadyUsingActiveItem = false,
            )
            assertNotEquals(3, shield.outDirIdx, "直线前瞻无法逃出 750ms 水柱时，护盾应在门外直接拒绝 DOWN 而非放行后下帧拽回")
        }

        // 2) 对照：去掉 (4,1) 墙后，直线前瞻在 9 帧内即可完全穿出 (3,1) 进入永久安全的 (4,1)，护盾应正常放行 DOWN
        run {
            val sim = BattleSimulation(
                width = w,
                height = h,
                config = SimConfig(flameWindowMs = 570L, gameOverDelayMs = 0L, enableAutoOutcome = false),
            )
            sim.reset(
                initialTiles = Array(h * w) { InitialCellTile.EMPTY },
                slotSpecs = listOf(
                    SimSlotSpec(slotId = 0, teamId = 0, bomberId = 10, spawnPosX = 40, spawnPosY = 128),
                    SimSlotSpec(slotId = 1, teamId = 1, isSimulated = false, spawnPosX = px(0, 6).first, spawnPosY = px(0, 6).second),
                ),
            )
            sim.registerBomb(bombId = 402, ownerSlotId = 1, row = 3, col = 3, power = 2, fuseMs = 750L)
            val obs = sim.observationView(0)
            val haz = BotHazardModel().also { assertTrue(it.build(obs)) }
            shield.filter(
                obs = obs,
                hazard = haz,
                selfRow = obs.selfGridRow,
                selfCol = obs.selfGridCol,
                selfPosX = 40,
                selfPosY = 128,
                selfRemSubPx = 0L,
                speedLevel = 5,
                canPassBox = false,
                invulnEndMs = 0,
                proposedDirIdx = 3, // DOWN
                proposedPlaceBomb = false,
                alreadyUsingActiveItem = false,
            )
            assertEquals(3, shield.outDirIdx, "直线前瞻可穿出 750ms 单格水柱到达永久安全格 (4,1) 时应正常放行 DOWN")
        }
    }
}
