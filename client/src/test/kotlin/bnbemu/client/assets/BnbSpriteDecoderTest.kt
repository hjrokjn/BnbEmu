package bnbemu.client.assets

import bnbemu.client.render.BattleRenderer
import bnbemu.data.BattleAttrCatalog
import bnbemu.server.bot.BotMoveDirection
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

class BnbSpriteDecoderTest {

    private fun fxFile(rel: String): File {
        val direct = File("resource/fx/$rel")
        if (direct.isFile) return direct
        val parent = File("../resource/fx/$rel")
        require(parent.isFile) { "Missing fx asset: $rel" }
        return parent
    }

    @Test
    fun `decodes Patrit14 ground and block tiles cleanly`() {
        val tiles = listOf(
            Triple("Tile04/TileA00.bin", 40 to 40, -1),
            Triple("Tile04/TileA01.bin", 40 to 40, -1),
            Triple("Tile04/TileC00.bin", 40 to 40, -1),
            Triple("Tile04/TileC01.bin", 40 to 40, -1),
            Triple("Tile04/Box00.bin", 40 to 45, 2),
            Triple("Tile04/Box01.bin", 40 to 45, 2),
            Triple("Tile04/Box02.bin", 40 to 45, 2),
            Triple("Tile04/Box03.bin", 40 to 45, 2),
            Triple("Tile04/MastTileA.bin", 139 to 162, -1),
            Triple("Tile04/Rope.bin", 36 to 58, 1),
        )
        for ((rel, expectedSize, expectedShadowIdx) in tiles) {
            val sheet = BnbSpriteDecoder.decode(fxFile(rel))
            assertTrue(sheet.frames.isNotEmpty(), "No frames in $rel")
            val f0 = sheet.frames[0]
            assertEquals(expectedSize.first, f0.srcW, "Width mismatch for $rel")
            assertEquals(expectedSize.second, f0.srcH, "Height mismatch for $rel")
            assertEquals(expectedShadowIdx, f0.shadowIndex, "Shadow index mismatch for $rel")
            val surf = sheet.surfaces[f0.surfaceIndex]
            assertNotNull(surf, "Surface missing for $rel")
            val opaquePixels = countOpaquePixels(surf!!.rgba8888)
            assertTrue(opaquePixels > 100, "Expected opaque pixels in $rel, got $opaquePixels")
        }
    }

    @Test
    fun `decodes bomb bubble flame and character dual layers with recolor`() {
        val bomb = BnbSpriteDecoder.decode(fxFile("Bomb/Bomb00.bin"))
        assertEquals(4, bomb.frames.size)
        assertTrue(countOpaquePixels(bomb.surfaces[0]!!.rgba8888) > 200)

        val bubble = BnbSpriteDecoder.decode(fxFile("Bomb/Bubble00.bin"))
        assertEquals(9, bubble.frames.size)

        val fire = BnbSpriteDecoder.decode(fxFile("Bomb/Fire00.bin"))
        assertEquals(100, fire.frames.size)

        val charStatic = BnbSpriteDecoder.decode(fxFile("Character/C00-WalkDown_ALayerStatic.bin"))
        val charAdjust = BnbSpriteDecoder.decode(fxFile("Character/C00-WalkDown_ALayerAdjust.bin"))
        assertEquals(5, charStatic.frames.size)
        assertEquals(5, charAdjust.frames.size)

        val adjustRgba = charAdjust.surfaces[0]!!.rgba8888
        val recoloredBlue = BnbSpriteDecoder.recolorRedLayer(adjustRgba, 0.2f, 0.56f, 0.98f)
        assertEquals(adjustRgba.size, recoloredBlue.size)

        // 验证至少存在原本偏红的像素被成功换色为偏蓝
        var blueShifted = 0
        var i = 0
        while (i < recoloredBlue.size) {
            if ((recoloredBlue[i + 3].toInt() and 0xFF) == 255) {
                val r = recoloredBlue[i].toInt() and 0xFF
                val b = recoloredBlue[i + 2].toInt() and 0xFF
                if (b > r + 40) blueShifted++
            }
            i += 4
        }
        assertTrue(blueShifted > 50, "Expected red outfit pixels to shift blue, got $blueShifted")
    }

    @Test
    fun `parses Flame_Flame directional actions from ObjectTable without cross-direction rotation`() {
        val fxRoot = fxFile("Bomb/Fire00.bin").parentFile.parentFile
        val table = FlameAnimTable.load(fxRoot)
        assertNotNull(table, "Expected ObjectTable/ObjectTable.bin Flame/Flame table to load")
        assertEquals(76, table!!.actions.size)

        // 0..14 中心水花：所有帧均在 0..3 内
        for (a in 0..14) {
            val act = table.action(a)!!
            assertTrue(act.frames.isNotEmpty())
            assertTrue(act.frames.all { it in 0..3 }, "Center action $a has unexpected frame: ${act.frames.toList()}")
        }
        // 15..74 四方向水柱（0=Left, 1=Up, 2=Right, 3=Down）：每条动作的所有帧号 mod 4 必须严格等于方向号
        for (dir in 0 until 4) {
            val base = 15 + dir * 15
            for (offset in 0 until 15) {
                val act = table.action(base + offset)!!
                assertEquals(19, act.frames.size, "Arm action ${act.name} length mismatch")
                assertTrue(
                    act.frames.all { it >= 4 && it % 4 == dir },
                    "Arm action ${act.name} mixes directions: ${act.frames.toList()}",
                )
            }
        }
    }

    @Test
    fun `decodes Shadow_bin actor and block shadows into semi-transparent alpha masks`() {
        val sheet = BnbSpriteDecoder.decode(fxFile("Shadow/Shadow.bin"))
        assertTrue(sheet.frames.size >= 3)

        val actorFrame = sheet.frames[0]
        assertEquals(32, actorFrame.srcW)
        assertEquals(15, actorFrame.srcH)
        val actorAlpha = BnbSpriteDecoder.convertShadowMaskToAlpha(sheet.surfaces[actorFrame.surfaceIndex]!!.rgba8888)
        var semiTransparent = 0
        var i = 0
        while (i < actorAlpha.size) {
            val a = actorAlpha[i + 3].toInt() and 0xFF
            if (a > 0) {
                assertEquals(0, actorAlpha[i].toInt() and 0xFF)
                assertTrue(a in 1..128, "Expected semi-transparent shadow alpha, got $a")
                semiTransparent++
            }
            i += 4
        }
        assertTrue(semiTransparent > 200, "Expected actor shadow pixels, got $semiTransparent")

        val blockFrame = sheet.frames[2]
        assertEquals(45, blockFrame.srcW)
        assertEquals(45, blockFrame.srcH)
        assertEquals(5, blockFrame.pivotX)
        assertEquals(39, blockFrame.pivotY)

        val itemShadowSmall = sheet.frames[7]
        assertEquals(14, itemShadowSmall.srcW)
        assertEquals(7, itemShadowSmall.srcH)
        val itemShadowLarge = sheet.frames[8]
        assertEquals(18, itemShadowLarge.srcW)
        assertEquals(9, itemShadowLarge.srcH)

        // 水泡形变同步阴影（Frame 4 压扁 / Frame 5 居中 / Frame 6 拉高）
        assertEquals(35 to 21, sheet.frames[4].srcW to sheet.frames[4].srcH)
        assertEquals(32 to 17, sheet.frames[5].srcW to sheet.frames[5].srcH)
        assertEquals(28 to 14, sheet.frames[6].srcW to sheet.frames[6].srcH)
    }

    @Test
    fun `parses per-tile Broken and Default actions from ObjectTable and decodes Box break sprites`() {
        val fxRoot = fxFile("Tile04/Box03break.bin").parentFile.parentFile
        val table = TileAnimTable.load(fxRoot)
        assertNotNull(table, "Expected ObjectTable/ObjectTable.bin TileAnimTable to load")

        // Patrit14 四种箱子：472..475 -> Tile04/Box00break .. Box03break
        val patritBoxes = listOf(
            Triple(472, "Tile04/Box00break", 13),
            Triple(473, "Tile04/Box01break", 13),
            Triple(474, "Tile04/Box02break", 13),
            Triple(475, "Tile04/Box03break", 9),
        )
        for ((tileId, expectedRes, expectedTicks) in patritBoxes) {
            val broken = table!!.brokenAction(tileId)
            assertNotNull(broken, "Missing Broken action for tileId=$tileId")
            assertEquals(expectedRes, broken!!.resource)
            assertEquals(expectedTicks, broken.totalTicks)
            assertEquals(expectedTicks * 30f, broken.durationMs())

            val sheet = BnbSpriteDecoder.decode(fxFile("$expectedRes.bin"))
            assertTrue(sheet.frames.isNotEmpty(), "No frames decoded from $expectedRes.bin")
            var visibleFrames = 0
            for (fid in broken.frameIds.distinct()) {
                val frame = sheet.frames.getOrNull(fid)
                assertNotNull(frame, "Frame $fid out of range in $expectedRes.bin")
                val surf = sheet.surfaces.getOrNull(frame!!.surfaceIndex)
                if (surf != null && frame.srcW > 0 && frame.srcH > 0) {
                    visibleFrames++
                }
            }
            assertTrue(visibleFrames >= 6, "Expected >= 6 visible break frames in $expectedRes.bin, got $visibleFrames")
            assertEquals(broken.frameIds[0], broken.frameIdAtElapsedMs(0f, loop = false))
            assertEquals(-1, broken.frameIdAtElapsedMs(broken.durationMs(), loop = false))
        }

        // 同文件多帧型箱子（如 Tile00_Box/BoxGray = 307）：Default 仅取第 0 帧，Broken 取 1..7 帧
        val boxGrayDefault = table!!.defaultAction(307)
        val boxGrayBroken = table.brokenAction(307)
        assertNotNull(boxGrayDefault)
        assertNotNull(boxGrayBroken)
        assertEquals("Tile00/BoxGray", boxGrayDefault!!.resource)
        assertEquals(listOf(0), boxGrayDefault.frameIds.toList())
        assertEquals("Tile00/BoxGray", boxGrayBroken!!.resource)
        assertEquals(listOf(1, 2, 3, 4, 5, 6, 7), boxGrayBroken.frameIds.toList())
    }

    @Test
    fun `decodes character Die dual layers and validates 01 Die blink sequence`() {
        val dieStatic = BnbSpriteDecoder.decode(fxFile("Character/C00-DieLayerStatic.bin"))
        val dieAdjust = BnbSpriteDecoder.decode(fxFile("Character/C00-DieLayerAdjust.bin"))
        assertEquals(14, dieStatic.frames.size)
        assertEquals(14, dieAdjust.frames.size)

        // 帧 0/1 为水泡内挣扎帧，帧 2..12 为倒地与躺地帧，均应有有效像素；帧 13 为躺地闪烁空帧
        for (fid in 0..12) {
            val sf = dieStatic.frames[fid]
            val af = dieAdjust.frames[fid]
            assertTrue(sf.srcW > 0 || af.srcW > 0, "Expected visible pixels in C00-Die frame $fid")
        }
        assertEquals(0, dieStatic.frames[13].srcW)
        assertEquals(0, dieAdjust.frames[13].srcW)

        val act = NexonBinSpriteRepository.ACTOR_DIE_ACTION
        assertEquals(92, act.totalTicks)
        assertEquals(2760f, NexonBinSpriteRepository.ACTOR_DIE_DURATION_MS)
        assertEquals(0, act.frameIdAtElapsedMs(0f, loop = false))
        assertEquals(1, act.frameIdAtElapsedMs(60f, loop = false))
        // tick 34 (1020ms) 处于躺地闪烁空帧 13
        assertEquals(13, act.frameIdAtElapsedMs(34 * 30f, loop = false))
        // 播完后返回 -1
        assertEquals(-1, act.frameIdAtElapsedMs(NexonBinSpriteRepository.ACTOR_DIE_DURATION_MS, loop = false))
    }

    @Test
    fun `parses all Ship actions from ObjectTable and decodes mount sprites with shadowIndex`() {
        val fxRoot = fxFile("ObjectTable/ObjectTable.bin").parentFile.parentFile
        val shipTable = ShipAnimTable.load(fxRoot)
        assertNotNull(shipTable, "Expected ObjectTable/ObjectTable.bin ShipAnimTable to load")
        assertTrue(shipTable!!.shipCount >= 12, "Expected >= 12 Ship entries, got ${shipTable.shipCount}")

        val dirs = listOf(
            BotMoveDirection.LEFT,
            BotMoveDirection.UP,
            BotMoveDirection.RIGHT,
            BotMoveDirection.DOWN,
        )
        // ItemAttr.bin 中的全部 13 个坐骑规格均可在 ObjectTable.bin 中解析出 4 方向 Move/Stop 动作与有效 .bin 帧
        assertTrue(BattleAttrCatalog.shipSpecs.isNotEmpty())
        for (spec in BattleAttrCatalog.shipSpecs) {
            for (dir in dirs) {
                for (moving in listOf(true, false)) {
                    val action = shipTable.action(spec.name, dir, moving)
                    assertNotNull(action, "Missing Ship action for ${spec.name} dir=$dir moving=$moving")
                    val sheet = BnbSpriteDecoder.decode(fxFile("${action!!.resource}.bin"))
                    val fid = action.frameIdAtElapsedMs(0f, loop = true)
                    val frame = sheet.frames.getOrNull(fid)
                    assertNotNull(frame, "Frame $fid out of range in ${action.resource}.bin")
                    assertTrue(frame!!.srcW > 0 && frame.srcH > 0, "Empty frame in ${action.resource}.bin[$fid]")
                }
            }
        }

        // Ship/Kart 静止四方向复用单文件 Ship/Kart.bin 的帧 1(L)/2(U)/3(R)/0(D)
        val kartExpectedStopFrames = mapOf(
            BotMoveDirection.LEFT to 1,
            BotMoveDirection.UP to 2,
            BotMoveDirection.RIGHT to 3,
            BotMoveDirection.DOWN to 0,
        )
        for ((dir, expectedFid) in kartExpectedStopFrames) {
            val stopAct = shipTable.action("Ship/Kart", dir, isMoving = false)!!
            assertEquals("Ship/Kart", stopAct.resource)
            assertEquals(expectedFid, stopAct.frameIdAtElapsedMs(0f, loop = true))
        }

        // 验证阴影索引与前景/背底层级：Airship(tier=2, shadow=0), Kart(tier=1, shadow=15), Turtle0(tier=1, shadow=0)
        val airshipSheet = BnbSpriteDecoder.decode(fxFile("Ship/Airship-Down.bin"))
        assertEquals(0, airshipSheet.frames[0].shadowIndex)
        assertEquals(2, BattleAttrCatalog.shipSpec(1)?.tier)

        val kartDownSheet = BnbSpriteDecoder.decode(fxFile("Ship/Kart_Down.bin"))
        assertEquals(15, kartDownSheet.frames[0].shadowIndex)
        assertEquals(1, BattleAttrCatalog.shipSpec(10)?.tier)

        val turtleSheet = BnbSpriteDecoder.decode(fxFile("Ship/Turtle0-Down.bin"))
        assertEquals(0, turtleSheet.frames[0].shadowIndex)
        assertEquals(1, BattleAttrCatalog.shipSpec(3)?.tier)
    }

    @Test
    fun `matches CA exe mount and dismount jump parabolas and ship blink cadence`() {
        // 上马：m_nShipRideCount 从 15 -> 0（450ms），中段约 8.67 tick 处达到最高 -16px，落回 0px
        val startCount = BattleRenderer.shipRideCount(isRiding = true, rideAnimLockUntilMs = 1450L, nowMs = 1000L, alpha = 0f)
        assertEquals(15f, startCount, 1e-4f)
        assertTrue(BattleRenderer.rideJumpOffsetY(15f) < -7f)
        assertEquals(-16f, BattleRenderer.rideJumpOffsetY(13f / 1.5f), 1e-3f)
        assertEquals(0f, BattleRenderer.rideJumpOffsetY(0f), 1e-4f)
        assertTrue(BattleRenderer.isShipVisibleForRideCount(15f))

        // 下马：m_nShipRideCount 从 -50 -> 0（1500ms）
        // 前 20 tick (-50..-30) 仍在坐骑上不跳起，坐骑每 4 tick 闪烁一次
        val dismountStart = BattleRenderer.shipRideCount(isRiding = false, rideAnimLockUntilMs = 2500L, nowMs = 1000L, alpha = 0f)
        assertEquals(-50f, dismountStart, 1e-4f)
        assertEquals(0f, BattleRenderer.rideJumpOffsetY(-50f), 1e-4f)
        assertEquals(0f, BattleRenderer.rideJumpOffsetY(-30f), 1e-4f)
        assertFalse(BattleRenderer.isShipVisibleForRideCount(-50f)) // 50 % 8 = 2 < 4
        assertTrue(BattleRenderer.isShipVisibleForRideCount(-46f))  // 46 % 8 = 6 >= 4
        // -29..-1 跳起下马，-17 tick 处达最高 -36px；-9..-1 坐骑已消失
        assertEquals(-36f, BattleRenderer.rideJumpOffsetY(-17f), 1e-3f)
        assertTrue(BattleRenderer.rideJumpOffsetY(-1f) > 15f)
        assertFalse(BattleRenderer.isShipVisibleForRideCount(-9f))
    }

    @Test
    fun `builds crisp 1px exterior white outline mask for item sprites without overlapping interior`() {
        for (rel in listOf("Item/Bomb.bin", "Item/Roller.bin", "Item/Fire.bin")) {
            val sheet = BnbSpriteDecoder.decode(fxFile(rel))
            val frame = sheet.frames[0]
            val surf = sheet.surfaces[frame.surfaceIndex]!!
            val outline = BnbSpriteDecoder.buildFrameOutlineRgba(surf, frame)
            val outW = frame.srcW + 2
            val outH = frame.srcH + 2
            assertEquals(outW * outH * 4, outline.size)

            var outlinePixels = 0
            for (oy in 0 until outH) {
                for (ox in 0 until outW) {
                    val idx = (oy * outW + ox) * 4
                    val a = outline[idx + 3].toInt() and 0xFF
                    if (a == 0) continue
                    outlinePixels++
                    // 所有描边像素均为纯白不透明，方便渲染时通过 batch.setColor 做淡红↔白色脉冲着色
                    assertEquals(255, outline[idx].toInt() and 0xFF)
                    assertEquals(255, outline[idx + 1].toInt() and 0xFF)
                    assertEquals(255, outline[idx + 2].toInt() and 0xFF)
                    assertEquals(255, a)
                    // 描边严格落在原图不透明区域外部（不与内部重叠）
                    val lx = ox - 1
                    val ly = oy - 1
                    if (lx in 0 until frame.srcW && ly in 0 until frame.srcH) {
                        val srcAlpha = surf.rgba8888[((frame.srcY + ly) * surf.width + (frame.srcX + lx)) * 4 + 3].toInt() and 0xFF
                        assertEquals(0, srcAlpha, "Outline overlapped opaque pixel in $rel at ($lx,$ly)")
                    }
                }
            }
            assertTrue(outlinePixels >= 80, "Expected >= 80 1px outline pixels for $rel, got $outlinePixels")
        }
    }

    @Test
    fun `decodes multi-part A B C layers for Sue and PoshEvie`() {
        val fxRoot = fxFile("ObjectTable/ObjectTable.bin").parentFile.parentFile
        for (group in listOf("C08", "C10")) {
            for (prefix in listOf("Walk", "Ride")) {
                for (dir in listOf("Left", "Up", "Right", "Down")) {
                    val existing = NexonBinSpriteRepository.ACTOR_LAYER_PARTS.flatMap { part ->
                        listOf(
                            "Character/$group-$prefix${dir}_${part}LayerStatic.bin",
                            "Character/$group-$prefix${dir}_${part}LayerAdjust.bin",
                        )
                    }.filter { File(fxRoot, it).isFile }

                    assertEquals(
                        4,
                        existing.size,
                        "$group-$prefix$dir should include A_Static, B_Static, B_Adjust, C_Static, got $existing",
                    )
                    for (rel in existing) {
                        val sheet = BnbSpriteDecoder.decode(File(fxRoot, rel))
                        assertTrue(sheet.frames.isNotEmpty(), "Expected frames in $rel")
                    }
                }
            }
        }
    }

    @Test
    fun `decodes Item ThrownDart 4-direction flight sprites with valid dimensions and pixels`() {
        val sheet = BnbSpriteDecoder.decode(fxFile("Item/ThrownDart.bin"))
        assertEquals(4, sheet.frames.size, "Item/ThrownDart.bin should have 4 direction frames (L/U/R/D)")
        assertEquals(29 to 11, sheet.frames[0].srcW to sheet.frames[0].srcH) // Left
        assertEquals(11 to 29, sheet.frames[1].srcW to sheet.frames[1].srcH) // Up
        assertEquals(29 to 11, sheet.frames[2].srcW to sheet.frames[2].srcH) // Right
        assertEquals(11 to 29, sheet.frames[3].srcW to sheet.frames[3].srcH) // Down
        for (dirIdx in 0..3) {
            val f = sheet.frames[dirIdx]
            val surf = sheet.surfaces[f.surfaceIndex]
            assertNotNull(surf, "Missing surface for ThrownDart dir=$dirIdx")
            assertTrue(countOpaquePixels(surf!!.rgba8888) > 50, "Expected opaque pixels in ThrownDart dir=$dirIdx")
        }
    }

    @Test
    fun `parses multi-HP StrongBox damage stages and shaken actions from ObjectTable and decodes all sprites`() {
        val fxRoot = fxFile("ObjectTable/ObjectTable.bin").parentFile.parentFile
        val table = requireNotNull(TileAnimTable.load(fxRoot))

        // Tile16_Box/StrongBox01 (id=1091, hp=5): hp 5..1 -> Default..Default05 (movable box01..05)
        for (hp in 5 downTo 1) {
            val stageNum = 6 - hp
            val idle = requireNotNull(table.defaultActionForHp(1091, hp)) { "Missing idle for StrongBox01 hp=$hp" }
            assertEquals("Tile16/movable box0$stageNum", idle.resource)
            assertEquals(listOf(0), idle.frameIds.toList())
            val sheet = BnbSpriteDecoder.decode(fxFile("${idle.resource}.bin"))
            val frame = requireNotNull(sheet.frames.getOrNull(idle.frameIds[0]))
            assertTrue(frame.srcW > 0 && frame.srcH > 0, "Empty frame for StrongBox01 hp=$hp")

            if (hp > 1) {
                val shaken = requireNotNull(table.damageShakenAction(1091, hp)) {
                    "Missing shaken action for StrongBox01 hpBeforeHit=$hp"
                }
                assertEquals("Tile16/movable box0$stageNum", shaken.resource)
                assertEquals(14, shaken.totalTicks)
                assertEquals(shaken.frameIds.last(), shaken.frameIdAtElapsedMs(450f, loop = false, holdLastFrame = true))
            }
        }

        // Tile16_Box/StrongBox02 (id=1092, hp=2): hp 2 -> movable box04, hp 1 -> movable box05
        val sb2Full = requireNotNull(table.defaultActionForHp(1092, 2))
        val sb2Damaged = requireNotNull(table.defaultActionForHp(1092, 1))
        val sb2Shaken = requireNotNull(table.damageShakenAction(1092, 2))
        assertEquals("Tile16/movable box04", sb2Full.resource)
        assertEquals("Tile16/movable box05", sb2Damaged.resource)
        assertEquals("Tile16/movable box04", sb2Shaken.resource)
        assertEquals(sb2Shaken.frameIds.last(), sb2Shaken.frameIdAtElapsedMs(400f, loop = false, holdLastFrame = true))

        // Tile50_Box/Block18 (id=2439, hp=2): 同文件不同帧（hp=2 -> frame 0, hp=1 -> frame 8）
        assertEquals(listOf(0), requireNotNull(table.defaultActionForHp(2439, 2)).frameIds.toList())
        assertEquals(listOf(8), requireNotNull(table.defaultActionForHp(2439, 1)).frameIds.toList())

        // Tile30_Box/Urchins00 (id=2337, hp=255): hp>=2 夹紧至 Default，hp=1 切至 Default02
        assertEquals("Default", requireNotNull(table.defaultActionForHp(2337, 255)).name)
        assertEquals("Default02", requireNotNull(table.defaultActionForHp(2337, 1)).name)
    }

    private fun countOpaquePixels(rgba: ByteArray): Int {
        var count = 0
        var i = 3
        while (i < rgba.size) {
            if ((rgba[i].toInt() and 0xFF) == 255) count++
            i += 4
        }
        return count
    }
}
