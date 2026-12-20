package bnbemu.client.driver

import bnbemu.client.assets.NexonBinSpriteRepository
import bnbemu.client.assets.ShipAnimTable
import bnbemu.client.assets.TileAnimTable
import bnbemu.client.bridge.PresentationBridge
import bnbemu.client.bridge.VisualEffect
import bnbemu.client.render.BattleRenderer
import bnbemu.domain.CharacterType
import bnbemu.server.bot.BotMoveDirection
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LocalPlayDriverTest {

    @Test
    fun `initializes local match with player and bots`() {
        val driver = LocalPlayDriver(mapName = "Patrit14", botCount = 3, botBrainId = "dummy", fixedSeed = 42)
        assertFalse(driver.isSeekable)
        assertEquals(0, driver.currentTick)
        assertEquals(42, driver.activeSeed)
        assertTrue(driver.sim.slots[0].hasSeat && driver.sim.slots[0].isAlive)
        assertEquals(CharacterType.Sue.value, driver.sim.slots[0].bomberId)
        for (slotId in 1..3) {
            assertTrue(driver.sim.slots[slotId].hasSeat && driver.sim.slots[slotId].isAlive)
            assertEquals(CharacterType.PoshEvie.value, driver.sim.slots[slotId].bomberId)
        }
    }

    @Test
    fun `player movement and queued bomb placement drive BattleSimulation`() {
        val driver = LocalPlayDriver(mapName = "Patrit14", botCount = 1, botBrainId = "dummy", fixedSeed = 7)
        val startX = driver.sim.slots[0].posX
        val startY = driver.sim.slots[0].posY

        driver.queuePlaceBomb()
        driver.stepOneTick()
        assertEquals(1, driver.currentTick)
        assertEquals(1, driver.sim.activeBombCountForSlot(0), "queued bomb should spawn on next tick")

        // 沿合法空方向移动多 tick，确认位置发生变化且不会重复放泡
        driver.setMoveDirection(BotMoveDirection.DOWN)
        repeat(8) { driver.stepOneTick() }
        driver.setMoveDirection(BotMoveDirection.RIGHT)
        repeat(8) { driver.stepOneTick() }

        val moved = driver.sim.slots[0].posX != startX || driver.sim.slots[0].posY != startY
        assertTrue(moved, "player should move when holding direction")
        assertEquals(1, driver.sim.activeBombCountForSlot(0), "bomb latch must be edge-triggered")

        driver.reset()
        assertEquals(0, driver.currentTick)
        assertEquals(0, driver.sim.activeBombCount)
        assertEquals(startX, driver.sim.slots[0].posX)
        assertEquals(startY, driver.sim.slots[0].posY)
    }

    @Test
    fun `random seed changes across resets when fixedSeed is null`() {
        val driver = LocalPlayDriver(mapName = "patrit14", botCount = 1, botBrainId = "dummy", fixedSeed = null)
        val firstSeed = driver.activeSeed
        driver.reset()
        assertNotEquals(firstSeed, driver.activeSeed)
    }

    @Test
    fun `presentation bridge captures destroyed blockTileId and per-tile break duration`() {
        val table = TileAnimTable.load(NexonBinSpriteRepository.resolveFxRoot())
        assertNotNull(table)

        val driver = LocalPlayDriver(mapName = "Patrit14", botCount = 1, botBrainId = "dummy", fixedSeed = 42)
        val bridge = PresentationBridge(
            boxBreakDurationMsProvider = { id ->
                table!!.brokenAction(id)?.durationMs() ?: PresentationBridge.DEFAULT_BOX_BREAK_MS
            },
        )
        bridge.syncImmediate(driver.sim)

        // 记录初始盘面上每个箱子的 blockTileId，放泡等待其炸毁周边箱子
        val initialBlocks = HashMap<Pair<Int, Int>, Int>()
        for (r in 0 until driver.sim.height) {
            for (c in 0 until driver.sim.width) {
                val bid = driver.sim.board.blockTileIdAt(r, c)
                if (bid >= 0) initialBlocks[r to c] = bid
            }
        }

        driver.queuePlaceBomb()
        var foundBreak: VisualEffect.BoxBreak? = null
        repeat(120) {
            bridge.capturePreStep(driver.sim)
            driver.stepOneTick(bridge)
            bridge.capturePostStep(driver.sim)
            val hit = bridge.effects.filterIsInstance<VisualEffect.BoxBreak>().firstOrNull()
            if (hit != null && foundBreak == null) {
                foundBreak = hit
            }
            bridge.updateEffects(driver.tickDtMs.toFloat())
        }

        val breakFx = requireNotNull(foundBreak) { "Expected bomb explosion to destroy at least one box" }
        val expectedBlockId = initialBlocks[breakFx.row to breakFx.col]
        assertEquals(expectedBlockId, breakFx.blockTileId, "BoxBreak should preserve destroyed blockTileId")
        val expectedDuration = table!!.brokenAction(breakFx.blockTileId)!!.durationMs()
        assertEquals(expectedDuration, breakFx.durationMs, "BoxBreak duration should match ObjectTable Broken action")
    }

    @Test
    fun `item pop-in waits until box break animation finishes before scaling in`() {
        val breakMs = 270f
        val bridge = PresentationBridge(boxBreakDurationMsProvider = { breakMs })
        bridge.onBoxDestroyed(row = 3, col = 4, revealedItemSeq = 12, revealedItemType = 1, ownerSlotId = 0)

        val popFx = bridge.effects.filterIsInstance<VisualEffect.ItemPopIn>().single()
        assertEquals(breakMs, popFx.delayMs)
        assertTrue(bridge.isItemPopWaiting(3, 4))
        assertEquals(0f, bridge.findItemPopProgress(3, 4))

        // 碎裂动画尚未播完前，道具继续处于等待隐藏状态
        bridge.updateEffects(breakMs - 30f)
        assertTrue(bridge.isItemPopWaiting(3, 4))
        assertEquals(0f, bridge.findItemPopProgress(3, 4))
        assertFalse(popFx.isFinished)

        // 碎裂动画恰好播完，开始弹出（进度 0 -> 1）
        bridge.updateEffects(30f)
        assertFalse(bridge.isItemPopWaiting(3, 4))
        assertEquals(0f, bridge.findItemPopProgress(3, 4))

        bridge.updateEffects(PresentationBridge.ITEM_POP_IN_MS * 0.5f)
        assertFalse(bridge.isItemPopWaiting(3, 4))
        assertEquals(0.5f, bridge.findItemPopProgress(3, 4)!!, 0.001f)

        // 弹出动画播完后移除
        bridge.updateEffects(PresentationBridge.ITEM_POP_IN_MS * 0.5f)
        assertFalse(bridge.isItemPopWaiting(3, 4))
        assertEquals(null, bridge.findItemPopProgress(3, 4))
        assertTrue(bridge.effects.filterIsInstance<VisualEffect.ItemPopIn>().isEmpty())
    }

    @Test
    fun `presentation bridge tracks trapped timer and spawns ActorDie and BubblePop effects`() {
        val driver = LocalPlayDriver(mapName = "Patrit14", botCount = 1, botBrainId = "dummy", fixedSeed = 42)
        val bridge = PresentationBridge()
        bridge.syncImmediate(driver.sim)

        val p0 = driver.sim.slots[0]
        bridge.onActorTrapped(slotId = 0, posX = p0.posX, posY = p0.posY, attackerSlotId = 1)
        assertEquals(0f, bridge.trappedElapsedMs(0))

        bridge.updateEffects(450f)
        assertEquals(450f, bridge.trappedElapsedMs(0))

        // 被救出时清理受困计时并生成 ExpLive 水泡破裂
        bridge.onActorRescued(slotId = 0, saverSlotId = 0, posX = p0.posX, posY = p0.posY)
        assertEquals(0f, bridge.trappedElapsedMs(0))
        val livePop = bridge.effects.filterIsInstance<VisualEffect.BubblePop>().lastOrNull()
        assertNotNull(livePop)
        assertFalse(livePop!!.killed)

        // 再次被困后被击杀：同时生成 ExpKill 水泡破裂与 01 Die 死亡动画（2760ms）
        bridge.onActorTrapped(slotId = 0, posX = p0.posX, posY = p0.posY, attackerSlotId = 1)
        bridge.updateEffects(600f)
        bridge.onActorDied(slotId = 0, killerSlotId = 1)

        val killPop = bridge.effects.filterIsInstance<VisualEffect.BubblePop>().lastOrNull { it.killed }
        val dieFx = bridge.effects.filterIsInstance<VisualEffect.ActorDie>().lastOrNull()
        assertNotNull(killPop, "Expected BubblePop(killed=true) on trapped actor death")
        assertNotNull(dieFx, "Expected ActorDie effect on actor death")
        assertEquals(0, dieFx!!.slotId)
        assertEquals(NexonBinSpriteRepository.ACTOR_DIE_DURATION_MS, dieFx.durationMs)
    }

    @Test
    fun `trapped player can crawl slowly at 1px per 60ms without placing bombs`() {
        val driver = LocalPlayDriver(mapName = "Patrit14", botCount = 1, botBrainId = "dummy", fixedSeed = 7)
        val p0 = driver.sim.slots[0]
        // 找到出生点周围一个合法可走方向，先走几步再原路折返，确保受困爬行前方无障碍
        val probeDirs = listOf(
            BotMoveDirection.DOWN to BotMoveDirection.UP,
            BotMoveDirection.UP to BotMoveDirection.DOWN,
            BotMoveDirection.RIGHT to BotMoveDirection.LEFT,
            BotMoveDirection.LEFT to BotMoveDirection.RIGHT,
        )
        var crawlDir = BotMoveDirection.NONE
        for ((goDir, backDir) in probeDirs) {
            val sx = p0.posX
            val sy = p0.posY
            driver.setMoveDirection(goDir)
            repeat(6) { driver.stepOneTick() }
            if (kotlin.math.abs(p0.posX - sx) + kotlin.math.abs(p0.posY - sy) >= 10) {
                crawlDir = backDir
                break
            }
        }
        assertNotEquals(BotMoveDirection.NONE, crawlDir, "Expected at least one walkable direction from spawn")

        assertTrue(driver.sim.trapActor(slotId = 0))
        assertTrue(p0.isTrapped)
        val startX = p0.posX
        val startY = p0.posY

        // 被困期间按住移动并尝试放泡：每 2 tick(60ms) 缓慢移动 1px，10 tick(300ms) = 5px，且不能放泡
        driver.setMoveDirection(crawlDir)
        driver.queuePlaceBomb()
        repeat(10) { driver.stepOneTick() }

        assertTrue(p0.isTrapped)
        assertEquals(0, driver.sim.activeBombCountForSlot(0), "trapped player must not place bombs")
        val movedPx = kotlin.math.abs(p0.posX - startX) + kotlin.math.abs(p0.posY - startY)
        assertEquals(5, movedPx, "trapped player should crawl 1px per 60ms (5px in 10 ticks)")
        assertTrue(BotMoveDirection.isTrappedMoveAction(p0.action), "expected trapped move action 52..55, got ${p0.action}")

        // 松开方向键后回到 56 (Locked In Stop) 且停止移动
        driver.setMoveDirection(BotMoveDirection.NONE)
        val stopX = p0.posX
        val stopY = p0.posY
        repeat(4) { driver.stepOneTick() }
        assertEquals(stopX, p0.posX)
        assertEquals(stopY, p0.posY)
        assertEquals(BotMoveDirection.LOCKED_IN_STOP, p0.action)
    }

    @Test
    fun `holding place bomb continuously places bombs and fires again once capacity recovers`() {
        val driver = LocalPlayDriver(
            mapName = "Patrit14",
            botCount = 1,
            botBrainId = "dummy",
            fixedSeed = 7,
            playerBomberId = CharacterType.Dao.value,
        )
        val p0 = driver.sim.slots[0]
        assertEquals(1, p0.stats.bombCapacity, "Dao starting capacity should be 1")

        val startRow = p0.gridRow
        val startCol = p0.gridCol

        driver.setPlaceBombHeld(true)
        driver.stepOneTick()
        assertEquals(1, driver.sim.activeBombCountForSlot(0), "holding bomb should place immediately")

        // 先移动到另一格，避免原地被第一颗泡炸死
        driver.setMoveDirection(BotMoveDirection.DOWN)
        repeat(8) { driver.stepOneTick() }
        driver.setMoveDirection(BotMoveDirection.RIGHT)
        repeat(8) { driver.stepOneTick() }
        driver.setMoveDirection(BotMoveDirection.NONE)
        assertEquals(1, driver.sim.activeBombCountForSlot(0), "capacity full must still cap active bombs at 1")

        // 继续按住放泡键等待首泡爆炸、容量恢复
        var placedSecondBomb = false
        repeat(120) {
            driver.stepOneTick()
            if (driver.sim.activeBombCountForSlot(0) == 1) {
                val activeBomb = (0 until driver.sim.height).any { r ->
                    (0 until driver.sim.width).any { c ->
                        (r != startRow || c != startCol) && driver.sim.hasActiveBombAt(r, c)
                    }
                }
                if (activeBomb) {
                    placedSecondBomb = true
                    return@repeat
                }
            }
        }
        assertTrue(placedSecondBomb, "holding bomb key should automatically place a new bomb once capacity recovers")

        // 松开后不应在 reset 后继续放泡
        driver.setPlaceBombHeld(false)
        driver.reset()
        driver.stepOneTick()
        assertEquals(0, driver.sim.activeBombCountForSlot(0), "reset/release must clear held bomb state")
    }

    @Test
    fun `holding place bomb waits for initial repeat delay then fires immediately`() {
        val driver = LocalPlayDriver(
            mapName = "Patrit14",
            botCount = 1,
            botBrainId = "dummy",
            fixedSeed = 7,
            dtMs = 30L,
            bombRepeatDelayMs = 250L,
        )

        // 按下瞬间（第 1 tick，t=0ms）立即触发一次放泡
        driver.setPlaceBombHeld(true)
        driver.stepOneTick()
        assertTrue(driver.currentSegmentSummary.contains("+BOMB"), "initial press should fire immediately")
        assertEquals(1, driver.sim.activeBombCountForSlot(0))

        // 持续按住但未达到 250ms 初始延迟（第 2..9 tick，累计 30ms..240ms）：不应重复触发
        for (tick in 2..9) {
            driver.stepOneTick()
            assertFalse(
                driver.currentSegmentSummary.contains("+BOMB"),
                "tick $tick (${(tick - 1) * 30}ms) is still within 250ms initial repeat delay",
            )
        }

        // 第 10 tick（t=270ms >= 250ms）起：后续每 tick 立即尝试放泡
        for (tick in 10..12) {
            driver.stepOneTick()
            assertTrue(driver.currentSegmentSummary.contains("+BOMB"), "tick $tick should fire immediately after delay")
        }

        // 松开再重新按下：立即重置延迟并瞬间触发一次，随后再次进入初始延迟窗口
        driver.setPlaceBombHeld(false)
        driver.stepOneTick()
        assertFalse(driver.currentSegmentSummary.contains("+BOMB"))

        driver.setPlaceBombHeld(true)
        driver.stepOneTick()
        assertTrue(driver.currentSegmentSummary.contains("+BOMB"), "re-pressing after release must fire immediately")
        driver.stepOneTick()
        assertFalse(driver.currentSegmentSummary.contains("+BOMB"), "re-pressing must restart initial repeat delay")
    }

    @Test
    fun `tank riding hold-to-repeat is rate-limited to 200ms by default without throttling non-tank mounts or manual taps`() {
        val tankItemType = bnbemu.data.BattleAttrCatalog.findItemType("Tank")
        assertTrue(tankItemType >= 0, "Expected Tank item type in catalog")

        val driver = LocalPlayDriver(
            mapName = "Patrit14",
            botCount = 1,
            botBrainId = "dummy",
            fixedSeed = 7,
            dtMs = 30L,
            bombRepeatDelayMs = 250L,
        )
        assertEquals(200L, driver.tankBombRepeatIntervalMs)

        // 空旷棋盘 + P0 骑乘坦克面朝右，验证每次触发都能真实入队/发射且遵循 200ms 频率上限
        val sim = driver.sim
        sim.reset(
            initialTiles = Array(sim.height * sim.width) { bnbemu.data.InitialCellTile(bnbemu.data.TileKind.EMPTY) },
            slotSpecs = listOf(
                bnbemu.server.sim.SimSlotSpec(slotId = 0, teamId = 0, bomberId = 0, spawnPosX = 40, spawnPosY = 159),
                bnbemu.server.sim.SimSlotSpec(slotId = 1, teamId = 1, bomberId = 1, isSimulated = false, spawnPosX = 40, spawnPosY = 39),
            ),
        )
        sim.setRiding(0, riding = true, vehicleItemType = tankItemType)
        sim.slots[0].lastMoveDir = BotMoveDirection.RIGHT

        driver.setPlaceBombHeld(true)
        val firedTicks = mutableListOf<Int>()
        for (tick in 1..22) {
            driver.stepOneTick()
            if (driver.currentSegmentSummary.contains("+BOMB")) {
                firedTicks += tick
            }
        }
        // tick 1 (0ms) 首次按下触发；tick 10 (270ms >= 250ms) 首次连发；之后每 6 tick (200ms) 触发一次：tick 16 (450ms), tick 22 (630ms)
        assertEquals(listOf(1, 10, 16, 22), firedTicks, "tank hold-repeat should fire at 0ms, 270ms, 450ms, 630ms")
        assertEquals(4, sim.activeBombCountForSlot(0), "each rate-limited trigger should spawn one tank bomb")

        // 松开再立刻点按（手动连点）：不受 200ms 长按连发限频阻塞，按下即触发
        driver.setPlaceBombHeld(false)
        driver.stepOneTick()
        driver.setPlaceBombHeld(true)
        driver.stepOneTick()
        assertTrue(driver.currentSegmentSummary.contains("+BOMB"), "manual re-press must fire immediately in tank mode")

        // 当初始延迟小于 200ms（如 0ms）时，首枪后的首次连发同样受 200ms 间隔限制
        val zeroDelayDriver = LocalPlayDriver(
            mapName = "Patrit14",
            botCount = 1,
            botBrainId = "dummy",
            fixedSeed = 7,
            dtMs = 30L,
            bombRepeatDelayMs = 0L,
        )
        zeroDelayDriver.sim.setRiding(0, riding = true, vehicleItemType = tankItemType)
        zeroDelayDriver.setPlaceBombHeld(true)
        val zeroDelayTicks = mutableListOf<Int>()
        for (tick in 1..13) {
            zeroDelayDriver.stepOneTick()
            if (zeroDelayDriver.currentSegmentSummary.contains("+BOMB")) {
                zeroDelayTicks += tick
            }
        }
        assertEquals(listOf(1, 7, 13), zeroDelayTicks, "0ms delay should still space tank repeat fires by 200ms (6 ticks)")

        // 非坦克载具（如飞艇）不受坦克连发限频影响，达到初始延迟后保持每 tick 尝试放泡
        val airshipDriver = LocalPlayDriver(
            mapName = "Patrit14",
            botCount = 1,
            botBrainId = "dummy",
            fixedSeed = 7,
            dtMs = 30L,
            bombRepeatDelayMs = 0L,
        )
        airshipDriver.sim.setRiding(0, riding = true, vehicleItemType = 25)
        airshipDriver.setPlaceBombHeld(true)
        for (tick in 1..4) {
            airshipDriver.stepOneTick()
            assertTrue(
                airshipDriver.currentSegmentSummary.contains("+BOMB"),
                "non-tank mount should not be throttled by tank repeat interval (tick=$tick)",
            )
        }
    }

    @Test
    fun `riding move holds idle frame 0 for 6 ticks before playing mount animation and resets on turn`() {
        val shipTable = ShipAnimTable.load(NexonBinSpriteRepository.resolveFxRoot())
        assertNotNull(shipTable)
        val shipAction = requireNotNull(shipTable!!.action("Ship/Airship", BotMoveDirection.DOWN, isMoving = true))

        val driver = LocalPlayDriver(mapName = "Patrit14", botCount = 1, botBrainId = "dummy", fixedSeed = 7)
        driver.sim.applyItemToSlot(0, 25) // 飞艇 (Ship/Airship)
        assertTrue(driver.sim.slots[0].isRiding)

        val bridge = PresentationBridge()
        bridge.syncImmediate(driver.sim)

        fun stepOnce() {
            bridge.capturePreStep(driver.sim)
            driver.stepOneTick(bridge)
            bridge.capturePostStep(driver.sim)
        }

        // 先等完上马硬直（450ms = 15 tick）再额外静止数 tick，确保静止累积时长不会污染后续起步动画
        repeat(20) { stepOnce() }
        assertFalse(driver.sim.slots[0].isRideAnimLocked(driver.sim.nowMs))
        assertTrue(bridge.actionElapsedMs(0) >= 570f)

        // 起步向下移动：首 6 tick（t=0..150ms）保持帧 0（静止漂移），第 7 tick（t=180ms）进入帧 1
        driver.setMoveDirection(BotMoveDirection.DOWN)
        for (tick in 0 until 6) {
            stepOnce()
            val elapsed = bridge.actionElapsedMs(0)
            assertEquals(tick * 30f, elapsed, "tick $tick elapsed should match action duration")
            assertEquals(
                0,
                NexonBinSpriteRepository.ACTOR_RIDE_ACTION.frameIdAtElapsedMs(elapsed, loop = true),
                "rider should stay on static frame 0 during initial 6-tick glide (tick=$tick)",
            )
            assertEquals(
                0,
                shipAction.frameIdAtElapsedMs(elapsed, loop = true),
                "ship should stay on static frame 0 during initial 6-tick glide (tick=$tick)",
            )
        }

        // 第 7 tick（累计 180ms）：角色与坐骑同步进入帧 1 开始播放动作动画
        stepOnce()
        val animStartMs = bridge.actionElapsedMs(0)
        assertEquals(180f, animStartMs)
        assertEquals(1, NexonBinSpriteRepository.ACTOR_RIDE_ACTION.frameIdAtElapsedMs(animStartMs, loop = true))
        assertEquals(1, shipAction.frameIdAtElapsedMs(animStartMs, loop = true))

        // 骑乘中转向：动作切换归零，重新进入 6 tick 静止漂移起步
        driver.setMoveDirection(BotMoveDirection.RIGHT)
        stepOnce()
        assertEquals(0f, bridge.actionElapsedMs(0), "turning while riding must reset action timer to 0")
        assertEquals(0, shipAction.frameIdAtElapsedMs(bridge.actionElapsedMs(0), loop = true))
    }

    @Test
    fun `needle self-rescue enters 480ms Release lock, blocks move and bomb, then resumes control`() {
        val driver = LocalPlayDriver(mapName = "Patrit14", botCount = 1, botBrainId = "dummy", fixedSeed = 7)
        val p0 = driver.sim.slots[0]
        // 先找到出生点附近一个可通行方向
        val probeDir = listOf(
            BotMoveDirection.DOWN,
            BotMoveDirection.UP,
            BotMoveDirection.RIGHT,
            BotMoveDirection.LEFT,
        ).first { dir ->
            val r = p0.gridRow + dir.dy
            val c = p0.gridCol + dir.dx
            driver.sim.board.inBounds(r, c) && driver.sim.board.isWalkable(r, c)
        }

        // 发放 1 枚自救针（Item/ItemNiddle）并使其受困
        val needleItemType = bnbemu.data.BattleAttrCatalog.findItemType("Item/ItemNiddle")
        assertTrue(needleItemType >= 0, "Expected Item/ItemNiddle in BattleAttrCatalog")
        driver.sim.applyItemToSlot(0, needleItemType)
        assertTrue(driver.sim.trapActor(slotId = 0))
        assertTrue(p0.isTrapped)

        val bridge = PresentationBridge()
        bridge.syncImmediate(driver.sim)

        // 按 Ctrl 使用自救针
        driver.queueUseActiveItem(probeDir)
        bridge.capturePreStep(driver.sim)
        driver.stepOneTick(bridge)
        bridge.capturePostStep(driver.sim)

        assertFalse(p0.isTrapped, "actor should escape bubble immediately on needle use")
        assertTrue(p0.isReleaseAnimLocked(driver.sim.nowMs), "actor must enter 480ms 26 Release lock")
        assertTrue(p0.isRescueInvulnActive(driver.sim.nowMs), "actor must receive 990ms rescue invuln")
        assertEquals(BotMoveDirection.RELEASE_ACTION, p0.action)
        assertEquals(BotMoveDirection.DOWN, p0.lastMoveDir)
        assertNotNull(
            bridge.effects.filterIsInstance<VisualEffect.BubblePop>().lastOrNull { !it.killed },
            "Expected ExpLive BubblePop effect on needle self-rescue",
        )

        // 校验 26 Release 帧序：0 (0..239ms) -> 3 (240..359ms) -> 0 (360..479ms)
        assertEquals(480f, NexonBinSpriteRepository.ACTOR_RELEASE_DURATION_MS)
        assertEquals(0, NexonBinSpriteRepository.ACTOR_RELEASE_ACTION.frameIdAtElapsedMs(0f, loop = false))
        assertEquals(0, NexonBinSpriteRepository.ACTOR_RELEASE_ACTION.frameIdAtElapsedMs(210f, loop = false))
        assertEquals(3, NexonBinSpriteRepository.ACTOR_RELEASE_ACTION.frameIdAtElapsedMs(240f, loop = false))
        assertEquals(0, NexonBinSpriteRepository.ACTOR_RELEASE_ACTION.frameIdAtElapsedMs(360f, loop = false))

        // 15 个 tick（450ms）内仍在 480ms 硬直中：持续按移动和放泡均被锁定
        val lockedX = p0.posX
        val lockedY = p0.posY
        driver.setMoveDirection(probeDir)
        driver.queuePlaceBomb()
        repeat(15) {
            bridge.capturePreStep(driver.sim)
            driver.stepOneTick(bridge)
            bridge.capturePostStep(driver.sim)
        }
        assertTrue(p0.isReleaseAnimLocked(driver.sim.nowMs), "still locked after 450ms (15 ticks)")
        assertEquals(lockedX, p0.posX, "must not move during 26 Release lock")
        assertEquals(lockedY, p0.posY, "must not move during 26 Release lock")
        assertEquals(0, driver.sim.activeBombCountForSlot(0), "must not place bomb during 26 Release lock")

        // 第 16 个 tick（累计 480ms）：硬直解除，立刻恢复移动与放泡，且仍处于 990ms 脱困无敌剩余窗口内
        driver.setMoveDirection(probeDir)
        driver.queuePlaceBomb()
        bridge.capturePreStep(driver.sim)
        driver.stepOneTick(bridge)
        bridge.capturePostStep(driver.sim)
        assertFalse(p0.isReleaseAnimLocked(driver.sim.nowMs), "release lock should expire at 480ms")
        assertTrue(p0.isRescueInvulnActive(driver.sim.nowMs), "rescue invuln should remain active after release lock")
        assertTrue(
            kotlin.math.abs(p0.posX - lockedX) + kotlin.math.abs(p0.posY - lockedY) > 0,
            "actor should resume moving once 26 Release lock ends",
        )
        assertEquals(1, driver.sim.activeBombCountForSlot(0), "actor should be able to place bomb once lock ends")
    }

    @Test
    fun `presentation bridge smoothly interpolates kicked bomb slide along CA deceleration curve`() {
        val bridge = PresentationBridge()
        val bombId = 42
        val slideMs = bnbemu.server.sim.BattleSimulation.estimateClientBombSlideMs(
            fromRow = 2,
            fromCol = 1,
            toRow = 2,
            toCol = 6,
        )
        assertTrue(slideMs >= 180L, "Expected multi-tick slide duration, got $slideMs")

        bridge.onBombKicked(
            slotId = 0,
            bombId = bombId,
            fromRow = 2,
            fromCol = 1,
            toRow = 2,
            toCol = 6,
            dirIndex = 2,
            moveDurationMs = slideMs,
        )

        // t = 0ms：位于起始格 (row=2, col=1) -> (40, 119)
        val start = requireNotNull(bridge.findSlidingBombAnchor(bombId))
        assertEquals(40f, start.first, 0.01f)
        assertEquals(119f, start.second, 0.01f)

        // t = 15ms（半 tick）：平滑亚 tick 插值，严格介于起点与终点之间
        bridge.updateEffects(15f)
        val halfTick = requireNotNull(bridge.findSlidingBombAnchor(bombId))
        assertTrue(halfTick.first > 40f && halfTick.first < 240f, "Expected mid-tick X in (40, 240), got ${halfTick.first}")
        assertEquals(119f, halfTick.second, 0.01f)

        // t = 30ms（满 1 tick）：对齐 CA.exe sub_4741C5 首 tick 步长（dist=200 -> step=(199/8)+1=25px -> x=65）
        bridge.updateEffects(15f)
        val oneTick = requireNotNull(bridge.findSlidingBombAnchor(bombId))
        assertEquals(65f, oneTick.first, 0.01f)
        assertEquals(119f, oneTick.second, 0.01f)

        // 推进至滑行结束：特效自动移除，恢复为静止格渲染
        bridge.updateEffects((slideMs - 30L).toFloat())
        assertEquals(null, bridge.findSlidingBombAnchor(bombId), "BombSlide should finish and clear at slideMs")
    }

    @Test
    fun `TileAnimTable parses ShakenHorz and ShakenVert for PASSABLE_HIDE tiles`() {
        val table = requireNotNull(TileAnimTable.load(NexonBinSpriteRepository.resolveFxRoot()))
        // 326 = Tile00_Passable/Herb00
        val vertMoveShake = requireNotNull(table.shakenAction(326, horizontalMove = false))
        assertEquals("ShakenHorz", vertMoveShake.name)
        assertEquals(180f, vertMoveShake.durationMs(), 0.01f)

        val horzMoveShake = requireNotNull(table.shakenAction(326, horizontalMove = true))
        assertEquals("ShakenVert", horzMoveShake.name)
        assertEquals(180f, horzMoveShake.durationMs(), 0.01f)

        // 1111 = Tile16_Passble/ArmyTent01（ShakenVert 仅 1 帧，水平查询时回退到 3 帧的 ShakenHorz）
        val tentShake = requireNotNull(table.shakenAction(1111, horizontalMove = true))
        assertEquals("ShakenHorz", tentShake.name)
        assertTrue(tentShake.frameIds.size > 1)
    }

    @Test
    fun `PASSABLE_HIDE grass shakes on enter and exit, hides bomb, and vanishes when blasted`() {
        val table = requireNotNull(TileAnimTable.load(NexonBinSpriteRepository.resolveFxRoot()))
        val driver = LocalPlayDriver(mapName = "Village10", botCount = 1, botBrainId = "dummy", fixedSeed = 42)
        val sim = driver.sim
        val board = sim.board

        // 在 Village10 上找一格与空地相邻的 PASSABLE_HIDE 草丛
        var grassCell: Pair<Int, Int>? = null
        var openCell: Pair<Int, Int>? = null
        outer@ for (r in 0 until sim.height) {
            for (c in 0 until sim.width) {
                if (board.isHideTileAt(r, c)) {
                    for ((dr, dc) in listOf(0 to -1, 0 to 1, -1 to 0, 1 to 0)) {
                        val nr = r + dr
                        val nc = c + dc
                        if (board.inBounds(nr, nc) && board.tileKindAt(nr, nc) == bnbemu.data.TileKind.EMPTY) {
                            grassCell = r to c
                            openCell = nr to nc
                            break@outer
                        }
                    }
                }
            }
        }
        val (gr, gc) = requireNotNull(grassCell) { "Village10 should contain PASSABLE_HIDE grass" }
        val (or, oc) = requireNotNull(openCell) { "Grass should have an adjacent EMPTY cell" }

        val bridge = PresentationBridge(
            tileShakeDurationMsProvider = { id, horz ->
                table.shakenAction(id, horz)?.durationMs() ?: PresentationBridge.DEFAULT_TILE_SHAKE_MS
            },
        )

        // 将角色 0 放到相邻空地，同步初始状态
        val s0 = sim.slots[0]
        s0.posX = oc * 40
        s0.posY = or * 40 + 39
        s0.gridRow = or
        s0.gridCol = oc
        bridge.syncImmediate(sim)

        // 1. 进入草丛：触发草丛抖动，且角色所在格处于隐藏态
        bridge.capturePreStep(sim)
        s0.posX = gc * 40
        s0.posY = gr * 40 + 39
        s0.gridRow = gr
        s0.gridCol = gc
        bridge.capturePostStep(sim)

        val enterShake = requireNotNull(bridge.findTileShake(gr, gc)) { "Entering grass should trigger TileShake" }
        assertEquals(gc != oc, enterShake.horizontalMove)
        assertTrue(board.isHideTileAt(s0.gridRow, s0.gridCol), "Actor inside grass should be hidden")

        // 2. 在草丛格放泡：水泡位于隐藏格内
        driver.queuePlaceBomb()
        bridge.capturePreStep(sim)
        driver.stepOneTick(bridge)
        bridge.capturePostStep(sim)
        val bomb = (0 until sim.activeBombCount).map { sim.activeBombAt(it) }.first { it.active && it.ownerSlotId == 0 }
        assertEquals(gr, bomb.gridRow)
        assertEquals(gc, bomb.gridCol)
        assertTrue(board.isHideTileAt(bomb.gridRow, bomb.gridCol), "Bomb placed in grass should be hidden")

        // 播完进入抖动后退出草丛：再次触发草丛抖动且角色脱离隐藏态
        bridge.updateEffects(enterShake.durationMs + 10f)
        assertEquals(null, bridge.findTileShake(gr, gc))

        bridge.capturePreStep(sim)
        s0.posX = oc * 40
        s0.posY = or * 40 + 39
        s0.gridRow = or
        s0.gridCol = oc
        bridge.capturePostStep(sim)

        assertNotNull(bridge.findTileShake(gr, gc), "Exiting grass should trigger TileShake")
        assertFalse(board.isHideTileAt(s0.gridRow, s0.gridCol), "Actor outside grass should be visible")

        // 3. 推进到草丛内水泡爆炸：草丛消失，残留抖动被清理，该格不再隐藏
        repeat(120) {
            bridge.capturePreStep(sim)
            driver.stepOneTick(bridge)
            bridge.capturePostStep(sim)
        }
        assertEquals(bnbemu.data.TileKind.EMPTY, board.tileKindAt(gr, gc), "Grass should vanish after explosion")
        assertFalse(board.isHideTileAt(gr, gc))
        assertEquals(null, bridge.findTileShake(gr, gc))
    }

    @Test
    fun `Camp03 ArmyTent allows vertical movement only and truncates horizontal flames in sim and bridge`() {
        val driver = LocalPlayDriver(mapName = "Camp03", botCount = 1, botBrainId = "dummy", fixedSeed = 42)
        val sim = driver.sim
        val board = sim.board
        val upDown = bnbemu.data.TileDirMask.BIT_UP or bnbemu.data.TileDirMask.BIT_DOWN

        // 在 Camp03 上找一个上下开口的 ArmyTent 格（1111/1112），且上下至少有一侧可通行
        var tentCell: Pair<Int, Int>? = null
        outer@ for (r in 1 until sim.height - 1) {
            for (c in 1 until sim.width - 1) {
                if (board.isHideTileAt(r, c) && board.moveMaskAt(r, c) == upDown) {
                    if (board.isWalkable(r - 1, c) || board.isWalkable(r + 1, c)) {
                        tentCell = r to c
                        break@outer
                    }
                }
            }
        }
        val (tr, tc) = requireNotNull(tentCell) { "Camp03 should contain an ArmyTent with up-down mask" }

        val bridge = PresentationBridge()
        val s0 = sim.slots[0]
        s0.stats.bombPower = 3
        s0.posX = tc * 40
        s0.posY = tr * 40 + 39
        s0.gridRow = tr
        s0.gridCol = tc
        bridge.syncImmediate(sim)

        // 1. 帐篷内向左/向右移动应被侧壁挡住
        driver.setMoveDirection(BotMoveDirection.LEFT)
        repeat(4) { driver.stepOneTick(bridge) }
        assertEquals(tc * 40, s0.posX, "Actor inside ArmyTent must not exit LEFT")

        driver.setMoveDirection(BotMoveDirection.RIGHT)
        repeat(4) { driver.stepOneTick(bridge) }
        assertEquals(tc * 40, s0.posX, "Actor inside ArmyTent must not exit RIGHT")

        // 2. 在帐篷内放泡，再沿可通行的垂直方向走出帐篷
        driver.setMoveDirection(BotMoveDirection.NONE)
        driver.queuePlaceBomb()
        driver.stepOneTick(bridge)

        val exitDir = if (board.isWalkable(tr - 1, tc)) BotMoveDirection.UP else BotMoveDirection.DOWN
        driver.setMoveDirection(exitDir)
        repeat(10) { driver.stepOneTick(bridge) }
        assertNotEquals(tr * 40 + 39, s0.posY, "Actor inside ArmyTent should exit vertically")
        driver.setMoveDirection(BotMoveDirection.NONE)

        // 3. 等水泡爆炸，检查 SimBoard 与 PresentationBridge.activeFlames 均截断左右水柱
        var exploded = false
        for (tick in 0 until 120) {
            driver.stepOneTick(bridge)
            if (bridge.totalBombsExploded > 0) {
                exploded = true
                break
            }
        }
        assertTrue(exploded, "Bomb inside ArmyTent should explode")
        assertEquals(bnbemu.data.TileKind.PASSABLE_HIDE, board.tileKindAt(tr, tc), "ArmyTent must survive explosion")

        val flameCoords = bridge.activeFlames.map { it.row to it.col }.toSet()
        assertTrue((tr to tc) in flameCoords, "Center cell of tent should have flame")
        assertFalse((tr to tc - 1) in flameCoords, "Left flame must be truncated by ArmyTent")
        assertFalse((tr to tc + 1) in flameCoords, "Right flame must be truncated by ArmyTent")
        assertFalse(board.isCellOnFlame(tr, tc - 1, sim.nowMs), "SimBoard must not ignite left cell")
        assertFalse(board.isCellOnFlame(tr, tc + 1, sim.nowMs), "SimBoard must not ignite right cell")

        val openVertRow = if (exitDir == BotMoveDirection.UP) tr - 1 else tr + 1
        assertTrue((openVertRow to tc) in flameCoords, "Vertical flame should exit ArmyTent")
        assertTrue(board.isCellOnFlame(openVertRow, tc, sim.nowMs), "SimBoard should ignite vertical cell")
    }

    @Test
    fun `PASSABLE_HIDE actor visibility matches CA sub_4650FE asymmetric top vs bottom thresholds`() {
        val driver = LocalPlayDriver(mapName = "Camp03", botCount = 1, botBrainId = "dummy", fixedSeed = 42)
        val sim = driver.sim
        val board = sim.board

        // 在 Camp03 上找一个上下两格都不是隐藏块的 ArmyTent，便于单独验证上方/下方进入阈值
        var tentCell: Pair<Int, Int>? = null
        outer@ for (r in 1 until sim.height - 1) {
            for (c in 0 until sim.width) {
                if (board.isHideTileAt(r, c) && !board.isHideTileAt(r - 1, c) && !board.isHideTileAt(r + 1, c)) {
                    tentCell = r to c
                    break@outer
                }
            }
        }
        val (tr, tc) = requireNotNull(tentCell) { "Camp03 should contain an isolated ArmyTent" }
        val x = (tc * 40).toFloat()

        // 从上方格中心 (40*tr - 1) 向下进入：下移 1px 到 40*tr 脚底格立即落入帐篷，立刻隐藏
        assertFalse(
            BattleRenderer.isActorHiddenInPassable(board, x, (tr * 40 - 1).toFloat()),
            "Actor centered in cell above tent should still be visible",
        )
        assertTrue(
            BattleRenderer.isActorHiddenInPassable(board, x, (tr * 40).toFloat()),
            "Entering tent from above must hide immediately at posY = 40*row (1px below upper cell center)",
        )

        // 从下方格中心 (40*(tr+1) + 39) 向上进入：需上移 25px 至 40*(tr+1) + 14（centerY = posY - 15 落入帐篷）才隐藏
        assertFalse(
            BattleRenderer.isActorHiddenInPassable(board, x, ((tr + 1) * 40 + 39).toFloat()),
            "Actor centered in cell below tent should be visible",
        )
        assertFalse(
            BattleRenderer.isActorHiddenInPassable(board, x, ((tr + 1) * 40 + 15).toFloat()),
            "Entering tent from below should remain visible at posY = 40*(row+1) + 15",
        )
        assertTrue(
            BattleRenderer.isActorHiddenInPassable(board, x, ((tr + 1) * 40 + 14).toFloat()),
            "Entering tent from below must hide at posY = 40*(row+1) + 14 (25px above lower cell center)",
        )

        // 弹簧跳起期间（sub_45B7C3）位于帐篷格上空也不应隐藏
        assertFalse(
            BattleRenderer.isActorHiddenInPassable(board, x, (tr * 40 + 39).toFloat(), isSpringJumping = true),
            "Spring-jumping actor above tent must remain visible",
        )
    }

    @Test
    fun `multi-HP StrongBox triggers BoxDamageShake on non-lethal hit and transitions to damaged idle`() {
        val driver = LocalPlayDriver(mapName = "Camp15", botCount = 1, botBrainId = "dummy", fixedSeed = 42)
        val sim = driver.sim
        val board = sim.board

        // 在 Camp15 上找一格与空地相邻的 2+ HP 强力箱
        var boxCell: Pair<Int, Int>? = null
        var openCell: Pair<Int, Int>? = null
        outer@ for (r in 0 until sim.height) {
            for (c in 0 until sim.width) {
                if (board.tileKindAt(r, c).destructible && board.tileHpAt(r, c) >= 2) {
                    for ((dr, dc) in listOf(0 to -1, 0 to 1, -1 to 0, 1 to 0)) {
                        val nr = r + dr
                        val nc = c + dc
                        if (board.inBounds(nr, nc) && board.tileKindAt(nr, nc) == bnbemu.data.TileKind.EMPTY) {
                            boxCell = r to c
                            openCell = nr to nc
                            break@outer
                        }
                    }
                }
            }
        }
        val (br, bc) = requireNotNull(boxCell) { "Camp15 should contain a multi-HP StrongBox adjacent to EMPTY" }
        val (or, oc) = requireNotNull(openCell)
        val initialHp = board.tileHpAt(br, bc)
        assertTrue(initialHp >= 2)

        val bridge = PresentationBridge()
        val s0 = sim.slots[0]
        s0.posX = oc * 40
        s0.posY = or * 40 + 39
        s0.gridRow = or
        s0.gridCol = oc
        bridge.syncImmediate(sim)

        // 在强力箱相邻格放泡并引爆
        driver.queuePlaceBomb()
        bridge.capturePreStep(sim)
        driver.stepOneTick(bridge)
        bridge.capturePostStep(sim)

        var hitDetected = false
        for (tick in 0 until 120) {
            bridge.capturePreStep(sim)
            driver.stepOneTick(bridge)
            bridge.capturePostStep(sim)
            if (board.tileHpAt(br, bc) == initialHp - 1) {
                hitDetected = true
                break
            }
        }
        assertTrue(hitDetected, "StrongBox HP should decrement by 1 after first blast")
        assertTrue(board.tileKindAt(br, bc).destructible, "StrongBox should remain intact after non-lethal hit")

        val shake = requireNotNull(bridge.findBoxDamageShake(br, bc)) {
            "Non-lethal blast on StrongBox should trigger BoxDamageShake"
        }
        assertEquals(initialHp, shake.hpBeforeHit)
        assertEquals(PresentationBridge.BOX_DAMAGE_SHAKE_MS, shake.durationMs, 0.01f)

        // 推进满 14 tick (420ms) 后受击震动结束，回落到剩余 HP 对应的破损待机图
        bridge.updateEffects(PresentationBridge.BOX_DAMAGE_SHAKE_MS)
        assertEquals(null, bridge.findBoxDamageShake(br, bc))
    }

    @Test
    fun `chain bomb detonation keeps first-exploding flame on top and skips overlapped chained cells`() {
        val driver = LocalPlayDriver(mapName = "Village10", botCount = 1, botBrainId = "dummy", fixedSeed = 42)
        val sim = driver.sim
        val board = sim.board
        val bridge = PresentationBridge()

        // 找一列连续 3 格空地 (r..r+2, c)，在 (r, c) 放先爆泡 A，在 (r+1, c) 放后爆泡 B（power=1）
        var runStart: Pair<Int, Int>? = null
        outer@ for (c in 0 until sim.width) {
            for (r in 0 until sim.height - 2) {
                if ((0..2).all { d -> board.tileKindAt(r + d, c) == bnbemu.data.TileKind.EMPTY }) {
                    runStart = r to c
                    break@outer
                }
            }
        }
        val (rA, c) = requireNotNull(runStart) { "Village10 should have 3 consecutive vertical empty cells" }
        val rB = rA + 1

        val s0 = sim.slots[0]
        s0.stats.bombCapacity = 3
        s0.stats.bombPower = 1
        s0.posX = c * 40
        s0.posY = rA * 40 + 39
        s0.gridRow = rA
        s0.gridCol = c
        bridge.syncImmediate(sim)

        // Tick 0: 在 (rA, c) 放置先爆泡 A
        driver.queuePlaceBomb()
        bridge.capturePreStep(sim)
        driver.stepOneTick(bridge)
        bridge.capturePostStep(sim)

        // 等 5 tick 后在 (rB, c) 放置后爆泡 B，保证 A 先到期并连锁引爆 B
        repeat(5) {
            bridge.capturePreStep(sim)
            driver.stepOneTick(bridge)
            bridge.capturePostStep(sim)
        }
        s0.posX = c * 40
        s0.posY = rB * 40 + 39
        s0.gridRow = rB
        s0.gridCol = c
        driver.queuePlaceBomb()
        bridge.capturePreStep(sim)
        driver.stepOneTick(bridge)
        bridge.capturePostStep(sim)

        // 推进直到两颗泡在同一波连锁引爆
        var detonated = false
        for (tick in 0 until 120) {
            bridge.capturePreStep(sim)
            driver.stepOneTick(bridge)
            bridge.capturePostStep(sim)
            if (bridge.totalBombsExploded >= 2) {
                detonated = true
                break
            }
        }
        assertTrue(detonated, "Primary bomb A should chain-detonate bomb B")

        // (rA, c) 仅保留 A 的中心水花（actionId = power - 1 = 0），不被 B 的上臂覆盖
        val flamesAtA = bridge.activeFlames.filter { it.row == rA && it.col == c }
        assertEquals(1, flamesAtA.size, "First bomb center cell should not be overwritten by chained bomb")
        assertEquals(0, flamesAtA.single().actionId, "Center of bomb A (power=1) must keep center actionId=0")

        // (rB, c) 仅保留 A 的下臂水柱（dir=3, rem=1 -> 15*3+1+14=60），不被 B 的中心水花（actionId=0）覆盖
        val flamesAtB = bridge.activeFlames.filter { it.row == rB && it.col == c }
        assertEquals(1, flamesAtB.size, "Chained bomb center cell should keep triggering bomb's arm flame")
        assertEquals(15 * 3 + 1 + 14, flamesAtB.single().actionId, "Cell (rB, c) must keep bomb A's down arm")

        // (rA+2, c) 超出 A 射程但落在 B 下臂末端（dir=3, rem=1 -> 60），应由 B 正常延伸覆盖
        val flamesAtB2 = bridge.activeFlames.filter { it.row == rA + 2 && it.col == c }
        assertEquals(1, flamesAtB2.size, "Chained bomb arm must still extend beyond primary bomb reach")
        assertEquals(15 * 3 + 1 + 14, flamesAtB2.single().actionId)
    }
}
