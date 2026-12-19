package bnbemu.client.audio

import bnbemu.client.assets.NexonBinSpriteRepository
import bnbemu.client.bridge.PresentationBridge
import bnbemu.client.driver.LocalPlayDriver
import bnbemu.data.MapCatalog
import bnbemu.data.MapTemplate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

class BattleAudioTest {

    private val fxRoot: File = NexonBinSpriteRepository.resolveFxRoot()

    private fun assertOggFile(file: File?) {
        assertNotNull(file, "Expected audio file to exist")
        assertTrue(file!!.isFile, "Not a file: ${file.path}")
        val hdr = file.inputStream().use { it.readNBytes(4) }
        assertEquals("OggS", String(hdr, Charsets.ISO_8859_1), "Expected Ogg Vorbis header in ${file.path}")
        val handle = OggAliasedFileHandle(file)
        assertEquals("ogg", handle.extension())
        assertTrue(handle.name().endsWith(".ogg"))
    }

    @Test
    fun `resolves map BGM files from mapscript, fxdynmapinfo stage, and theme fallback`() {
        val cases = listOf(
            "Patrit14" to "Patrit.bin",
            "Village10" to "Village.bin",
            "Camp08" to "Camp.bin",
            "MonPen03" to "M_P_BossStage.bin",
            "MonGolem01" to "M_G_BossStage.bin",
            "RetroPatritN01" to "RetroPatrit.bin",
        )
        for ((mapName, expectedFileName) in cases) {
            val tpl = MapCatalog.byName[mapName]
            assertNotNull(tpl, "Map $mapName not found in MapCatalog")
            val bgm = MapBgmResolver.resolveBgmFile(tpl!!, fxRoot)
            assertOggFile(bgm)
            assertEquals(expectedFileName.lowercase(), bgm!!.name.lowercase(), "BGM mismatch for $mapName")
        }
    }

    @Test
    fun `verifies core gameplay SFX assets are valid Ogg Vorbis streams`() {
        val sfxPaths = listOf(
            "Wave/Cha_BombIgnite.bin",
            "Wave/Cha_BombExplode.bin",
            "Wave/Cha_BombExplodeMulti.bin",
            "Wave/Cha_KickBomb.bin",
            "Wave/Itm_TankFire.bin",
            "Wave/Itm_ItemEaten.bin",
            "Wave/Itm_TakeCoin.bin",
            "Wave/Cha_LockedIn.bin",
            "Wave/Cha_Die.bin",
            "Wave/Cha_Release.bin",
            "Wave/Itm_Niddle.bin",
            "Wave/Itm_ThrowDart.bin",
        )
        for (rel in sfxPaths) {
            val file = File(fxRoot, rel)
            assertOggFile(file)
            val wav = GdxBattleAudio.decodeOggToStereoWav(file.readBytes())
            assertNotNull(wav, "Expected stereo WAV decode to succeed for $rel")
            val bb = ByteBuffer.wrap(wav!!).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals("RIFF", String(wav, 0, 4, Charsets.ISO_8859_1))
            assertEquals("WAVE", String(wav, 8, 4, Charsets.ISO_8859_1))
            assertEquals(2.toShort(), bb.getShort(22), "Expected stereo (2 channels) for $rel")
            assertEquals(44100, bb.getInt(24), "Expected 44100Hz sample rate for $rel")
            assertEquals(16.toShort(), bb.getShort(34), "Expected 16-bit PCM for $rel")
            val dataSize = bb.getInt(40)
            assertTrue(dataSize > 1000 && wav.size == 44 + dataSize, "Invalid PCM payload size for $rel")
            var peak = 0
            var off = 44
            while (off + 4 <= wav.size) {
                val l = bb.getShort(off).toInt()
                val r = bb.getShort(off + 2).toInt()
                assertEquals(l, r, "Upmixed mono SFX should have identical L/R channels for $rel")
                if (abs(l) > peak) peak = abs(l)
                off += 4
            }
            assertTrue(peak in 29_000..31_500, "Expected normalized peak near 30500 for $rel, got $peak")
        }
    }

    @Test
    fun `presentation bridge triggers bomb place, bomb explode, and item pick audio callbacks`() {
        var placeCount = 0
        var explodeCount = 0
        var kickCount = 0
        var tankFireCount = 0
        var itemCount = 0
        var coinCount = 0
        var trappedCount = 0
        var diedCount = 0
        var releasedCount = 0
        var needleCount = 0
        var dartCount = 0

        val spyAudio = object : BattleAudio {
            override var muted: Boolean = false
            override fun startMapBgm(mapTemplate: MapTemplate) = Unit
            override fun setBgmPaused(paused: Boolean) = Unit
            override fun restartBgm() = Unit
            override fun playBombPlace() { placeCount++ }
            override fun playBombExplode(multi: Boolean) { explodeCount++ }
            override fun playBombKick() { kickCount++ }
            override fun playTankFire() { tankFireCount++ }
            override fun playItemPick(isCoin: Boolean) {
                if (isCoin) coinCount++ else itemCount++
            }
            override fun playActorTrapped() { trappedCount++ }
            override fun playActorDied() { diedCount++ }
            override fun playActorReleased() { releasedCount++ }
            override fun playNeedleUse() { needleCount++ }
            override fun playDartThrow() { dartCount++ }
            override fun dispose() = Unit
        }

        val driver = LocalPlayDriver(mapName = "Patrit14", botCount = 1, botBrainId = "dummy", fixedSeed = 42)
        val bridge = PresentationBridge(audio = spyAudio)
        bridge.syncImmediate(driver.sim)

        driver.queuePlaceBomb()
        repeat(120) {
            bridge.capturePreStep(driver.sim)
            driver.stepOneTick(bridge)
            bridge.capturePostStep(driver.sim)
            bridge.updateEffects(driver.tickDtMs.toFloat())
        }

        assertTrue(placeCount >= 1, "Expected bomb place SFX to trigger")
        assertTrue(explodeCount >= 1, "Expected bomb explode SFX to trigger")
        assertTrue(trappedCount >= 1, "Expected trapped SFX to trigger when player is hit by bomb")

        // 直接验证道具拾取与死亡回调
        val itemsBefore = itemCount
        bridge.onItemPicked(slotId = 0, row = 1, col = 1, itemSeq = 1, itemType = 0)
        assertEquals(itemsBefore + 1, itemCount, "Expected normal item pick SFX to trigger")

        val diedBefore = diedCount
        bridge.onActorDied(slotId = 1, killerSlotId = 0)
        assertEquals(diedBefore + 1, diedCount, "Expected died SFX to trigger")

        val needleBefore = needleCount
        val releasedBefore = releasedCount
        bridge.onActorUsedNeedle(slotId = 0, posX = 160, posY = 240)
        assertEquals(needleBefore + 1, needleCount, "Expected needle use SFX to trigger")
        assertEquals(releasedBefore + 1, releasedCount, "Expected release SFX to trigger on needle rescue")

        bridge.onActorRescued(slotId = 0, saverSlotId = 1, posX = 160, posY = 240)
        assertEquals(releasedBefore + 2, releasedCount, "Expected release SFX to trigger on ally rescue")

        val dartBefore = dartCount
        bridge.onActorThrewDart(
            slotId = 0,
            startX = 160,
            startY = 240,
            dirIndex = 2,
            rangePx = 120,
            targetBombId = -1,
            delayMs = 0,
        )
        assertEquals(dartBefore + 1, dartCount, "Expected dart throw SFX to trigger")
        val dartFx = bridge.effects.filterIsInstance<bnbemu.client.bridge.VisualEffect.DartShot>().lastOrNull()
        assertNotNull(dartFx, "Expected VisualEffect.DartShot to be queued")
        assertEquals(160f, dartFx!!.startX)
        assertEquals(220f, dartFx.startY)
        assertEquals(120f, dartFx.durationMs)

        // 验证踢泡与坦克发泡音效 + BombSlide 滑行动画入队
        val kickBefore = kickCount
        bridge.onBombKicked(
            slotId = 0,
            bombId = 77,
            fromRow = 2,
            fromCol = 1,
            toRow = 2,
            toCol = 6,
            dirIndex = 2,
            moveDurationMs = 240L,
        )
        assertEquals(kickBefore + 1, kickCount, "Expected bomb kick SFX to trigger")
        val kickFx = bridge.effects.filterIsInstance<bnbemu.client.bridge.VisualEffect.BombSlide>().lastOrNull { it.bombId == 77 }
        assertNotNull(kickFx, "Expected VisualEffect.BombSlide to be queued on kick")
        assertEquals(40f to 119f, bridge.findSlidingBombAnchor(77))

        val tankBefore = tankFireCount
        bridge.onBombLaunched(
            slotId = 0,
            bombId = 88,
            originRow = 3,
            originCol = 1,
            landingRow = 3,
            landingCol = 5,
            launchDirIndex = 2,
            power = 3,
        )
        assertEquals(tankBefore + 1, tankFireCount, "Expected tank fire SFX to trigger")
        val launchFx = bridge.effects.filterIsInstance<bnbemu.client.bridge.VisualEffect.BombSlide>().lastOrNull { it.bombId == 88 }
        assertNotNull(launchFx, "Expected VisualEffect.BombSlide to be queued on tank launch")
    }
}
