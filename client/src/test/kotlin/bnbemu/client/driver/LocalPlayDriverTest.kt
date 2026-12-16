package bnbemu.client.driver

import bnbemu.server.bot.BotMoveDirection
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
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
}
