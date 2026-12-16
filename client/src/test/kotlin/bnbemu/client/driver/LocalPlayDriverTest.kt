package bnbemu.client.driver

import bnbemu.client.assets.NexonBinSpriteRepository
import bnbemu.client.assets.TileAnimTable
import bnbemu.client.bridge.PresentationBridge
import bnbemu.client.bridge.VisualEffect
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
        for (slotId in 1..3) {
            assertTrue(driver.sim.slots[slotId].hasSeat && driver.sim.slots[slotId].isAlive)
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
}
