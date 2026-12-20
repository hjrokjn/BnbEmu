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
            "Wave/Itm_TankMove.bin",
            "Wave/Itm_TankRide.bin",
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
        val kickBeforeLaunch = kickCount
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
        assertEquals(tankBefore + 1, tankFireCount, "Expected tank fire SFX to trigger on direct onBombLaunched")
        assertEquals(kickBeforeLaunch + 1, kickCount, "Expected kick/slide SFX to trigger when tank bomb slides out")
        val launchFx = bridge.effects.filterIsInstance<bnbemu.client.bridge.VisualEffect.BombSlide>().lastOrNull { it.bombId == 88 }
        assertNotNull(launchFx, "Expected VisualEffect.BombSlide to be queued on tank launch")
    }

    @Test
    fun `tank fire plays TankFire on enqueue, KickBomb on slide-out, and alternates under single-instance cooldown`() {
        val tankFireWav = GdxBattleAudio.decodeOggToStereoWav(File(fxRoot, "Wave/Itm_TankFire.bin").readBytes())
        val kickWav = GdxBattleAudio.decodeOggToStereoWav(File(fxRoot, "Wave/Cha_KickBomb.bin").readBytes())
        assertNotNull(tankFireWav)
        assertNotNull(kickWav)
        val tankFireDurationNs = GdxBattleAudio.wavDurationNs(tankFireWav!!)
        val kickDurationNs = GdxBattleAudio.wavDurationNs(kickWav!!)
        assertTrue(tankFireDurationNs in 440_000_000L..460_000_000L, "Expected Itm_TankFire ~449ms, got $tankFireDurationNs")
        assertTrue(kickDurationNs in 370_000_000L..390_000_000L, "Expected Cha_KickBomb ~380ms, got $kickDurationNs")

        var clockNs = 0L
        val tankFireGate = SfxCooldownGate(tankFireDurationNs) { clockNs }
        val kickGate = SfxCooldownGate(kickDurationNs) { clockNs }
        val rawEvents = mutableListOf<Pair<Long, String>>()
        val gatedEvents = mutableListOf<Pair<Long, String>>()

        val spyAudio = object : BattleAudio {
            override var muted: Boolean = false
            override fun startMapBgm(mapTemplate: MapTemplate) = Unit
            override fun setBgmPaused(paused: Boolean) = Unit
            override fun restartBgm() = Unit
            override fun playBombPlace() = Unit
            override fun playBombExplode(multi: Boolean) = Unit
            override fun playBombKick() {
                rawEvents += (clockNs / 1_000_000L) to "KICK"
                if (kickGate.tryAcquire()) {
                    gatedEvents += (clockNs / 1_000_000L) to "KICK"
                }
            }
            override fun playTankFire() {
                rawEvents += (clockNs / 1_000_000L) to "FIRE"
                if (tankFireGate.tryAcquire()) {
                    gatedEvents += (clockNs / 1_000_000L) to "FIRE"
                }
            }
            override fun playItemPick(isCoin: Boolean) = Unit
            override fun playActorTrapped() = Unit
            override fun playActorDied() = Unit
            override fun dispose() = Unit
        }

        val driver = LocalPlayDriver(
            mapName = "Patrit14",
            botCount = 1,
            botBrainId = "dummy",
            fixedSeed = 42,
            bombRepeatDelayMs = 120L,
        )
        val sim = driver.sim
        val tankItemType = bnbemu.data.BattleAttrCatalog.findItemType("Tank")
        assertTrue(tankItemType >= 0, "Expected Tank item type in catalog")
        // 使用空旷棋盘，确保 P0 骑乘坦克可向右连续发射多发水泡
        sim.reset(
            initialTiles = Array(sim.height * sim.width) { bnbemu.data.InitialCellTile(bnbemu.data.TileKind.EMPTY) },
            slotSpecs = listOf(
                bnbemu.server.sim.SimSlotSpec(slotId = 0, teamId = 0, bomberId = 0, spawnPosX = 40, spawnPosY = 159),
                bnbemu.server.sim.SimSlotSpec(slotId = 1, teamId = 1, bomberId = 1, isSimulated = false, spawnPosX = 40, spawnPosY = 39),
            ),
        )
        sim.setRiding(0, riding = true, vehicleItemType = tankItemType)
        sim.slots[0].lastMoveDir = bnbemu.server.bot.BotMoveDirection.RIGHT

        val bridge = PresentationBridge(audio = spyAudio)
        bridge.syncImmediate(sim)

        // 1) 单次发射：第 1 tick 入队时立即播 Itm_TankFire，此时尚未滑行不播 Cha_KickBomb
        driver.queuePlaceBomb()
        bridge.capturePreStep(sim)
        driver.stepOneTick(bridge)
        bridge.capturePostStep(sim)
        assertEquals(listOf(0L to "FIRE"), rawEvents, "Expected immediate TankFire on enqueue tick")

        // 2) 推进至 bombKickDelayMs(90ms) 到期起飞：此时仅补播一次 Cha_KickBomb，不重复播 TankFire
        repeat(3) {
            clockNs += driver.tickDtMs * 1_000_000L
            bridge.capturePreStep(sim)
            driver.stepOneTick(bridge)
            bridge.capturePostStep(sim)
        }
        assertEquals(
            listOf(0L to "FIRE", 90L to "KICK"),
            rawEvents,
            "Expected KickBomb on slide-out without duplicating TankFire",
        )

        // 3) 持续按住连发约 1.2s：同类音效在播毕前被冷却抑制，整体呈现 FIRE 与 KICK 交替播放
        driver.setPlaceBombHeld(true)
        repeat(40) {
            clockNs += driver.tickDtMs * 1_000_000L
            bridge.capturePreStep(sim)
            driver.stepOneTick(bridge)
            bridge.capturePostStep(sim)
        }
        assertTrue(rawEvents.size > gatedEvents.size, "Rapid-fire should suppress overlapping same-sound triggers")
        val fireTimes = gatedEvents.filter { it.second == "FIRE" }.map { it.first }
        val kickTimes = gatedEvents.filter { it.second == "KICK" }.map { it.first }
        assertTrue(fireTimes.size >= 2, "Expected multiple gated TankFire plays during rapid-fire: $gatedEvents")
        assertTrue(kickTimes.size >= 2, "Expected multiple gated KickBomb plays during rapid-fire: $gatedEvents")
        for (i in 1 until fireTimes.size) {
            assertTrue(
                fireTimes[i] - fireTimes[i - 1] >= tankFireDurationNs / 1_000_000L,
                "TankFire cooldown violated: $fireTimes",
            )
        }
        for (i in 1 until kickTimes.size) {
            assertTrue(
                kickTimes[i] - kickTimes[i - 1] >= kickDurationNs / 1_000_000L,
                "KickBomb cooldown violated: $kickTimes",
            )
        }
    }

    @Test
    fun `tank mount plays TankRide once for local player and tank move plays TankMove under single-instance cooldown`() {
        val tankMoveWav = GdxBattleAudio.decodeOggToStereoWav(File(fxRoot, "Wave/Itm_TankMove.bin").readBytes())
        val tankRideWav = GdxBattleAudio.decodeOggToStereoWav(File(fxRoot, "Wave/Itm_TankRide.bin").readBytes())
        assertNotNull(tankMoveWav)
        assertNotNull(tankRideWav)
        val tankMoveDurationNs = GdxBattleAudio.wavDurationNs(tankMoveWav!!)
        val tankRideDurationNs = GdxBattleAudio.wavDurationNs(tankRideWav!!)
        assertTrue(tankMoveDurationNs in 700_000_000L..720_000_000L, "Expected Itm_TankMove ~710ms, got $tankMoveDurationNs")
        assertTrue(tankRideDurationNs in 480_000_000L..505_000_000L, "Expected Itm_TankRide ~491ms, got $tankRideDurationNs")

        var clockNs = 0L
        val moveGate = SfxCooldownGate(tankMoveDurationNs) { clockNs }
        val rideGate = SfxCooldownGate(tankRideDurationNs) { clockNs }
        val rideTimes = mutableListOf<Long>()
        val rawMoveTimes = mutableListOf<Long>()
        val gatedMoveTimes = mutableListOf<Long>()

        val spyAudio = object : BattleAudio {
            override var muted: Boolean = false
            override fun startMapBgm(mapTemplate: MapTemplate) = Unit
            override fun setBgmPaused(paused: Boolean) = Unit
            override fun restartBgm() = Unit
            override fun playBombPlace() = Unit
            override fun playBombExplode(multi: Boolean) = Unit
            override fun playTankRide() {
                if (rideGate.tryAcquire()) {
                    rideTimes += clockNs / 1_000_000L
                }
            }
            override fun playTankMove() {
                rawMoveTimes += clockNs / 1_000_000L
                if (moveGate.tryAcquire()) {
                    gatedMoveTimes += clockNs / 1_000_000L
                }
            }
            override fun playItemPick(isCoin: Boolean) = Unit
            override fun playActorTrapped() = Unit
            override fun playActorDied() = Unit
            override fun dispose() = Unit
        }

        val driver = LocalPlayDriver(mapName = "Patrit14", botCount = 1, botBrainId = "dummy", fixedSeed = 42)
        val sim = driver.sim
        val tankItemType = bnbemu.data.BattleAttrCatalog.findItemType("Tank")
        val owlItemType = bnbemu.data.BattleAttrCatalog.findItemType("Owl")
        assertTrue(tankItemType >= 0, "Expected Tank item type in catalog")
        assertTrue(owlItemType >= 0, "Expected Owl item type in catalog")

        sim.reset(
            initialTiles = Array(sim.height * sim.width) { bnbemu.data.InitialCellTile(bnbemu.data.TileKind.EMPTY) },
            slotSpecs = listOf(
                bnbemu.server.sim.SimSlotSpec(slotId = 0, teamId = 0, bomberId = 0, spawnPosX = 40, spawnPosY = 159),
                bnbemu.server.sim.SimSlotSpec(slotId = 1, teamId = 1, bomberId = 1, isSimulated = false, spawnPosX = 200, spawnPosY = 39),
            ),
        )
        val bridge = PresentationBridge(audio = spyAudio)
        bridge.syncImmediate(sim)

        // 1) Bot 骑上坦克不触发本地玩家的 TankRide / TankMove
        bridge.capturePreStep(sim)
        sim.setRiding(1, riding = true, vehicleItemType = tankItemType)
        driver.stepOneTick(bridge)
        bridge.capturePostStep(sim)
        assertTrue(rideTimes.isEmpty(), "Bot mounting tank should not trigger local TankRide")
        assertTrue(rawMoveTimes.isEmpty(), "Bot mounting tank should not trigger local TankMove")

        // 2) 本地玩家骑上非坦克坐骑（Owl）并移动，不触发 TankRide / TankMove
        clockNs += driver.tickDtMs * 1_000_000L
        bridge.capturePreStep(sim)
        sim.setRiding(0, riding = true, vehicleItemType = owlItemType)
        driver.setMoveDirection(bnbemu.server.bot.BotMoveDirection.RIGHT)
        driver.stepOneTick(bridge)
        bridge.capturePostStep(sim)
        assertTrue(rideTimes.isEmpty(), "Non-tank mount should not trigger TankRide")
        assertTrue(rawMoveTimes.isEmpty(), "Non-tank mount should not trigger TankMove")

        // 卸下非坦克坐骑
        sim.setRiding(0, riding = false)
        driver.setMoveDirection(bnbemu.server.bot.BotMoveDirection.NONE)
        bridge.syncImmediate(sim)

        // 3) 本地玩家上坦克：仅在切换为坦克坐骑的当 tick 播放一次 TankRide，静止不播 TankMove
        clockNs += driver.tickDtMs * 1_000_000L
        bridge.capturePreStep(sim)
        sim.applyItemToSlot(0, tankItemType)
        driver.stepOneTick(bridge)
        bridge.capturePostStep(sim)
        assertEquals(1, rideTimes.size, "Expected TankRide once when local player mounts tank")
        assertTrue(rawMoveTimes.isEmpty(), "Idle tank should not trigger TankMove")

        // 等上马锁定结束，保持静止期间不再重复触发 TankRide，也不触发 TankMove
        repeat(15) {
            clockNs += driver.tickDtMs * 1_000_000L
            bridge.capturePreStep(sim)
            driver.stepOneTick(bridge)
            bridge.capturePostStep(sim)
        }
        assertEquals(1, rideTimes.size, "TankRide should not re-trigger while already riding tank")
        assertTrue(rawMoveTimes.isEmpty(), "Idle tank should still not trigger TankMove")

        // 4) 持续向右驾驶坦克 ~1.5s：逐 tick 触发 playTankMove，受单实例时长（~710ms）冷却节流
        driver.setMoveDirection(bnbemu.server.bot.BotMoveDirection.RIGHT)
        repeat(50) {
            clockNs += driver.tickDtMs * 1_000_000L
            bridge.capturePreStep(sim)
            driver.stepOneTick(bridge)
            bridge.capturePostStep(sim)
        }
        assertTrue(rawMoveTimes.size >= 40, "Expected per-tick TankMove requests while moving, got ${rawMoveTimes.size}")
        assertTrue(gatedMoveTimes.size in 2..3, "Expected 2-3 gated TankMove plays over 1.5s, got $gatedMoveTimes")
        for (i in 1 until gatedMoveTimes.size) {
            assertTrue(
                gatedMoveTimes[i] - gatedMoveTimes[i - 1] >= tankMoveDurationNs / 1_000_000L,
                "TankMove cooldown violated: $gatedMoveTimes",
            )
        }

        // 5) 松开方向键停下后不再请求 TankMove
        val movesBeforeStop = rawMoveTimes.size
        driver.setMoveDirection(bnbemu.server.bot.BotMoveDirection.NONE)
        repeat(10) {
            clockNs += driver.tickDtMs * 1_000_000L
            bridge.capturePreStep(sim)
            driver.stepOneTick(bridge)
            bridge.capturePostStep(sim)
        }
        assertEquals(movesBeforeStop, rawMoveTimes.size, "Stopping tank should stop requesting TankMove")
    }
}
