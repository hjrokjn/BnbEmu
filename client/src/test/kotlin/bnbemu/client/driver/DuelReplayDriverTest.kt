package bnbemu.client.driver

import bnbemu.client.bridge.PresentationBridge
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

class DuelReplayDriverTest {

    private fun resolveDuelFile(): File {
        val candidates = listOf(
            File("logs/duel-patrit14-1v3.json"),
            File("../logs/duel-patrit14-1v3.json"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Cannot find logs/duel-patrit14-1v3.json from cwd=${File(".").absolutePath}")
    }

    @Test
    fun `replays duel-patrit14-1v3 deterministically with valid ground tiles and events`() {
        val file = resolveDuelFile()
        val driver = DuelReplayDriver.fromFile(file)
        val bridge = PresentationBridge()

        assertEquals("Patrit14", driver.mapTemplate.name)
        assertEquals(15, driver.mapTemplate.width)
        assertEquals(13, driver.mapTemplate.height)
        assertTrue(driver.totalTicks > 0, "Replay must contain ticks")
        assertTrue(
            driver.mapTemplate.initialTileAt(0, 0).groundTileId >= 0,
            "MapTemplate should preserve groundTileId for rendering",
        )

        bridge.syncImmediate(driver.sim)
        while (driver.stepOneTick(bridge)) {
            // step to end
        }

        val finalTick = driver.currentTick
        val finalElapsedMs = driver.sim.elapsedMs
        val finalOutcome = driver.sim.outcome ?: driver.sim.pendingOutcome
        val finalP0X = driver.sim.slots[0].posX
        val finalP0Y = driver.sim.slots[0].posY

        assertTrue(finalTick > 100, "Expected substantial replay length, got $finalTick")
        assertTrue(bridge.totalBombsPlaced > 0, "Expected bombs placed during replay")
        assertTrue(bridge.totalBombsExploded > 0, "Expected bombs exploded during replay")
        assertTrue(bridge.totalBoxesDestroyed > 0, "Expected boxes destroyed during replay")

        // 验证反向 Seek 与正向 Seek 完全确定性一致
        val midTick = finalTick / 2
        driver.seekToTick(midTick)
        assertEquals(midTick, driver.currentTick)
        val midX = driver.sim.slots[0].posX
        val midY = driver.sim.slots[0].posY

        driver.seekToTick(finalTick)
        assertEquals(finalTick, driver.currentTick)
        assertEquals(finalElapsedMs, driver.sim.elapsedMs)
        assertEquals(finalOutcome, driver.sim.outcome ?: driver.sim.pendingOutcome)
        assertEquals(finalP0X, driver.sim.slots[0].posX)
        assertEquals(finalP0Y, driver.sim.slots[0].posY)

        driver.reset()
        driver.seekToTick(midTick)
        assertEquals(midX, driver.sim.slots[0].posX)
        assertEquals(midY, driver.sim.slots[0].posY)
    }
}
