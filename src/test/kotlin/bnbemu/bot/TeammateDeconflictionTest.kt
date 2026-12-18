package bnbemu.bot

import bnbemu.data.BattleAttrCatalog
import bnbemu.data.InitialCellTile
import bnbemu.data.MapCatalog
import bnbemu.data.TileKind
import bnbemu.server.bot.BotBrain
import bnbemu.server.bot.TacticalBotBrain
import bnbemu.server.sim.BattleSimulation
import bnbemu.server.sim.SimConfig
import bnbemu.server.sim.SimSlotSpec
import kotlin.math.abs
import kotlin.math.max
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TeammateDeconflictionTest {

    private fun px(row: Int, col: Int): Pair<Int, Int> = (col * 40) to (row * 40 + 39)

    @Test
    fun `co-located teammates in 1-tile-wide corridor separate into front-rear spacing within 450ms`() {
        val w = 14
        val h = 3
        val tiles = Array(h * w) { InitialCellTile(TileKind.WALL) }.apply {
            for (c in 1..12) {
                this[1 * w + c] = InitialCellTile.EMPTY
            }
        }
        val sim = BattleSimulation(
            width = w,
            height = h,
            config = SimConfig(flameWindowMs = 570L, gameOverDelayMs = 0L, enableAutoOutcome = false),
        )
        val (sx, sy) = px(1, 1)
        val (ex, ey) = px(1, 12)
        sim.reset(
            initialTiles = tiles,
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, bomberId = 10, spawnPosX = sx, spawnPosY = sy),
                SimSlotSpec(slotId = 1, teamId = 0, bomberId = 10, spawnPosX = sx, spawnPosY = sy),
                SimSlotSpec(slotId = 2, teamId = 1, isSimulated = false, spawnPosX = ex, spawnPosY = ey),
            ),
        )

        val b0 = TacticalBotBrain().apply { reset() }
        val b1 = TacticalBotBrain().apply { reset() }

        var separatedAtMs = -1L
        var reOverlappedAfterSep = false
        for (tick in 1..45) {
            sim.setIntent(0, b0.decideBattle(sim.observationView(0)))
            sim.setIntent(1, b1.decideBattle(sim.observationView(1)))
            sim.step(30L)

            val s0 = sim.slots[0]
            val s1 = sim.slots[1]
            assertTrue(s0.isAlive && !s0.isTrapped)
            assertTrue(s1.isAlive && !s1.isTrapped)

            val distPx = abs(s0.posX - s1.posX) + abs(s0.posY - s1.posY)
            val sameCell = s0.gridRow == s1.gridRow && s0.gridCol == s1.gridCol
            if (separatedAtMs < 0L && !sameCell && distPx >= 40) {
                separatedAtMs = sim.nowMs
            } else if (separatedAtMs >= 0L && s0.gridCol < 10 && sameCell) {
                reOverlappedAfterSep = true
            }
        }

        assertTrue(
            separatedAtMs in 1L..450L,
            "单行道同像素出生的两名同队 Bot 应在 450ms 内拉开超过 1 格身位 (separatedAtMs=$separatedAtMs, " +
                "pos0=(${sim.slots[0].posX},${sim.slots[0].posY}), pos1=(${sim.slots[1].posX},${sim.slots[1].posY}))",
        )
        assertFalse(reOverlappedAfterSep, "单行道跟进拉开身位后在巡航段不应再次叠回同一格")
    }

    @Test
    fun `2v1 co-located teammates split onto opposite flanks around central pillar`() {
        val w = 9
        val h = 7
        val tiles = Array(h * w) { InitialCellTile.EMPTY }.apply {
            for (r in 2..4) {
                for (c in 3..5) {
                    this[r * w + c] = InitialCellTile(TileKind.WALL)
                }
            }
        }
        val sim = BattleSimulation(
            width = w,
            height = h,
            config = SimConfig(flameWindowMs = 570L, gameOverDelayMs = 0L, enableAutoOutcome = false),
        )
        val (sx, sy) = px(3, 1)
        val (ex, ey) = px(3, 7)
        sim.reset(
            initialTiles = tiles,
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, bomberId = 10, spawnPosX = sx, spawnPosY = sy),
                SimSlotSpec(slotId = 1, teamId = 0, bomberId = 10, spawnPosX = sx, spawnPosY = sy),
                SimSlotSpec(slotId = 2, teamId = 1, isSimulated = false, spawnPosX = ex, spawnPosY = ey),
            ),
        )

        val b0 = TacticalBotBrain().apply { reset() }
        val b1 = TacticalBotBrain().apply { reset() }

        var sawUpperFlank = false
        var sawLowerFlank = false
        repeat(45) {
            sim.setIntent(0, b0.decideBattle(sim.observationView(0)))
            sim.setIntent(1, b1.decideBattle(sim.observationView(1)))
            sim.step(30L)
            val r0 = sim.slots[0].gridRow
            val r1 = sim.slots[1].gridRow
            val c0 = sim.slots[0].gridCol
            val c1 = sim.slots[1].gridCol
            if ((c0 in 3..5 && r0 <= 1) || (c1 in 3..5 && r1 <= 1)) sawUpperFlank = true
            if ((c0 in 3..5 && r0 >= 5) || (c1 in 3..5 && r1 >= 5)) sawLowerFlank = true
        }

        assertTrue(
            sawUpperFlank && sawLowerFlank,
            "2v1 同起点追击柱后敌人时应一上一下分路包夹 (sawUpper=$sawUpperFlank, sawLower=$sawLowerFlank, " +
                "cell0=(${sim.slots[0].gridRow},${sim.slots[0].gridCol}), cell1=(${sim.slots[1].gridRow},${sim.slots[1].gridCol}))",
        )
    }

    @Test
    fun `farther teammate yields single nearby item to closer ally instead of running to same tile`() {
        val needleType = BattleAttrCatalog.findItemType("Item/ItemNiddle")
        val w = 11
        val h = 7
        val sim = BattleSimulation(
            width = w,
            height = h,
            config = SimConfig(flameWindowMs = 570L, gameOverDelayMs = 0L, enableAutoOutcome = false),
        )
        sim.reset(
            initialTiles = Array(h * w) { InitialCellTile.EMPTY },
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, bomberId = 10, spawnPosX = px(1, 2).first, spawnPosY = px(1, 2).second),
                SimSlotSpec(slotId = 1, teamId = 0, bomberId = 10, spawnPosX = px(4, 2).first, spawnPosY = px(4, 2).second),
                SimSlotSpec(slotId = 2, teamId = 1, isSimulated = false, spawnPosX = px(4, 9).first, spawnPosY = px(4, 9).second),
            ),
        )
        // 自救针在 (0, 2)：距 slot 0 仅 1 格，距 slot 1 有 4 格
        sim.board.addGroundItem(itemSeq = 501, row = 0, col = 2, itemType = needleType, nowMs = 0L)

        val b0 = TacticalBotBrain().apply { reset() }
        val b1 = TacticalBotBrain().apply { reset() }
        var climbedToTopItemRows = false
        repeat(20) {
            sim.setIntent(0, b0.decideBattle(sim.observationView(0)))
            sim.setIntent(1, b1.decideBattle(sim.observationView(1)))
            sim.step(30L)
            if (sim.slots[1].gridRow <= 1 && sim.slots[1].gridCol == 2) {
                climbedToTopItemRows = true
            }
        }

        assertEquals(1, sim.slots[0].stats.needleCount, "更近的队友 slot 0 应顺利拾取自救针")
        assertFalse(climbedToTopItemRows, "较远的队友 slot 1 应主动让渡该道具而非跟着跑到 (0..1, 2)")
        assertTrue(sim.slots[1].gridCol >= 4, "slot 1 应直接向右推进压迫敌人 (col=${sim.slots[1].gridCol})")
    }

    @Test
    fun `sole 1x1 safe shelter is still shared by teammates without sacrificing survival`() {
        val w = 6
        val h = 3
        val tiles = Array(h * w) { InitialCellTile(TileKind.WALL) }.apply {
            this[1 * w + 0] = InitialCellTile(TileKind.BOX)
            this[1 * w + 1] = InitialCellTile.EMPTY
            this[1 * w + 2] = InitialCellTile.EMPTY
            this[1 * w + 3] = InitialCellTile.EMPTY
        }
        val sim = BattleSimulation(
            width = w,
            height = h,
            config = SimConfig(flameWindowMs = 570L, gameOverDelayMs = 0L, enableAutoOutcome = false),
        )
        sim.reset(
            initialTiles = tiles,
            slotSpecs = listOf(
                SimSlotSpec(slotId = 0, teamId = 0, bomberId = 10, spawnPosX = px(1, 1).first, spawnPosY = px(1, 1).second),
                SimSlotSpec(slotId = 1, teamId = 0, bomberId = 10, spawnPosX = px(1, 1).first, spawnPosY = px(1, 1).second),
                SimSlotSpec(slotId = 2, teamId = 1, isSimulated = false, spawnPosX = px(1, 5).first, spawnPosY = px(1, 5).second),
            ),
        )
        // (1,1) power=1 引信 1800ms -> 波及 (1,1) 与 (1,2)，仅剩 (1,3) 唯一安全格
        sim.registerBomb(bombId = 701, ownerSlotId = 0, row = 1, col = 1, power = 1, fuseMs = 1_800L)

        val b0 = TacticalBotBrain().apply { reset() }
        val b1 = TacticalBotBrain().apply { reset() }
        while (sim.nowMs < 2_600L) {
            sim.setIntent(0, b0.decideBattle(sim.observationView(0)))
            sim.setIntent(1, b1.decideBattle(sim.observationView(1)))
            sim.step(30L)
            assertTrue(sim.slots[0].isAlive && !sim.slots[0].isTrapped, "唯一安全格场景下 slot 0 不得因排斥被挤入火线")
            assertTrue(sim.slots[1].isAlive && !sim.slots[1].isTrapped, "唯一安全格场景下 slot 1 不得因排斥被挤入火线")
        }
    }

    @Test
    fun `1v2 and 2v2 multi-map benchmark eliminates multi-second lockstep overlapping`() {
        val maps = listOf("Patrit14", "Village10", "Bula00", "Cemetery04", "Camp04")
        val dtMs = 33L
        val maxTicks = 1_800 // ~60s

        data class OverlapStats(
            val pairTicks: Long,
            val sameCellTicks: Long,
            val closePxTicks: Long,
            val maxSameCellRunMs: Long,
            val maxClosePxRunMs: Long,
        ) {
            val sameCellPct: Double get() = if (pairTicks == 0L) 0.0 else sameCellTicks * 100.0 / pairTicks
            val closePxPct: Double get() = if (pairTicks == 0L) 0.0 else closePxTicks * 100.0 / pairTicks
        }

        fun evaluate(forceSameSpawn: Boolean, brainFactory: () -> BotBrain): OverlapStats {
            var totalPairTicks = 0L
            var totalSameCellTicks = 0L
            var totalClosePxTicks = 0L
            var globalMaxSameCellRunMs = 0L
            var globalMaxClosePxRunMs = 0L

            for (mapName in maps) {
                val tpl = MapCatalog.byName.getValue(mapName)
                val mapId = MapCatalog.refByName(mapName)?.mapId ?: 0
                for (seedIdx in 0..1) {
                    val seed = 4100 + seedIdx * 97
                    // 同时覆盖 1v2（槽 1,2 同队追槽 0）与 2v2（槽 0,1 vs 槽 2,3）
                    for (mode in 0..1) {
                        val sim = BattleSimulation(
                            width = tpl.width,
                            height = tpl.height,
                            mapId = mapId,
                            config = SimConfig(matchTimeoutMs = 65_000L, gameOverDelayMs = 0L),
                        )
                        val sp0 = tpl.spawnCell(0)!!.toBomberPixel()
                        val sp1 = tpl.spawnCell(1 % tpl.spawns.size)!!.toBomberPixel()
                        val sp2 = tpl.spawnCell(2 % tpl.spawns.size)!!.toBomberPixel()
                        val sp3 = tpl.spawnCell(3 % tpl.spawns.size)!!.toBomberPixel()

                        val specs = if (mode == 0) {
                            // 1v2: Team 0 = [slot 0], Team 1 = [slot 1, slot 2]
                            listOf(
                                SimSlotSpec(0, teamId = 0, bomberId = 10, spawnPosX = sp0.first, spawnPosY = sp0.second),
                                SimSlotSpec(1, teamId = 1, bomberId = 10, spawnPosX = sp1.first, spawnPosY = sp1.second),
                                SimSlotSpec(
                                    2,
                                    teamId = 1,
                                    bomberId = 10,
                                    spawnPosX = if (forceSameSpawn) sp1.first else sp2.first,
                                    spawnPosY = if (forceSameSpawn) sp1.second else sp2.second,
                                ),
                            )
                        } else {
                            // 2v2: Team 0 = [slot 0, slot 1], Team 1 = [slot 2, slot 3]
                            listOf(
                                SimSlotSpec(0, teamId = 0, bomberId = 10, spawnPosX = sp0.first, spawnPosY = sp0.second),
                                SimSlotSpec(
                                    1,
                                    teamId = 0,
                                    bomberId = 10,
                                    spawnPosX = if (forceSameSpawn) sp0.first else sp2.first,
                                    spawnPosY = if (forceSameSpawn) sp0.second else sp2.second,
                                ),
                                SimSlotSpec(2, teamId = 1, bomberId = 10, spawnPosX = sp1.first, spawnPosY = sp1.second),
                                SimSlotSpec(
                                    3,
                                    teamId = 1,
                                    bomberId = 10,
                                    spawnPosX = if (forceSameSpawn) sp1.first else sp3.first,
                                    spawnPosY = if (forceSameSpawn) sp1.second else sp3.second,
                                ),
                            )
                        }

                        sim.resetFromMapTemplate(template = tpl, slotSpecs = specs, randomSeed = seed, mapId = mapId)
                        val brains = specs.associate { it.slotId to brainFactory().apply { reset() } }
                        val pairs = if (mode == 0) listOf(1 to 2) else listOf(0 to 1, 2 to 3)
                        val sameCellRun = LongArray(pairs.size)
                        val closePxRun = LongArray(pairs.size)

                        var ticks = 0
                        while (!sim.isFinished && ticks < maxTicks) {
                            for (sp in specs) {
                                val s = sim.slots[sp.slotId]
                                if (!s.isAlive || s.isRideAnimLocked(sim.nowMs) || s.isSpringJumping(sim.nowMs)) continue
                                sim.setIntent(sp.slotId, brains.getValue(sp.slotId).decideBattle(sim.observationView(sp.slotId)))
                            }
                            sim.step(dtMs)
                            ticks++

                            for (pIdx in pairs.indices) {
                                val (aId, bId) = pairs[pIdx]
                                val sa = sim.slots[aId]
                                val sb = sim.slots[bId]
                                if (!sa.isAlive || !sb.isAlive || sa.isTrapped || sb.isTrapped) {
                                    sameCellRun[pIdx] = 0L
                                    closePxRun[pIdx] = 0L
                                    continue
                                }
                                totalPairTicks++
                                val sameCell = sa.gridRow == sb.gridRow && sa.gridCol == sb.gridCol
                                val manhPx = abs(sa.posX - sb.posX) + abs(sa.posY - sb.posY)
                                if (sameCell) {
                                    totalSameCellTicks++
                                    sameCellRun[pIdx] += dtMs
                                    globalMaxSameCellRunMs = max(globalMaxSameCellRunMs, sameCellRun[pIdx])
                                } else {
                                    sameCellRun[pIdx] = 0L
                                }
                                if (manhPx <= 20) {
                                    totalClosePxTicks++
                                    closePxRun[pIdx] += dtMs
                                    globalMaxClosePxRunMs = max(globalMaxClosePxRunMs, closePxRun[pIdx])
                                } else {
                                    closePxRun[pIdx] = 0L
                                }
                            }
                        }
                    }
                }
            }
            return OverlapStats(
                pairTicks = totalPairTicks,
                sameCellTicks = totalSameCellTicks,
                closePxTicks = totalClosePxTicks,
                maxSameCellRunMs = globalMaxSameCellRunMs,
                maxClosePxRunMs = globalMaxClosePxRunMs,
            )
        }

        val legacyNormal = evaluate(forceSameSpawn = false) { bnbemu.server.bot.legacy.TacticalBotBrain() }
        val newNormal = evaluate(forceSameSpawn = false) { TacticalBotBrain() }
        val legacyForced = evaluate(forceSameSpawn = true) { bnbemu.server.bot.legacy.TacticalBotBrain() }
        val newForced = evaluate(forceSameSpawn = true) { TacticalBotBrain() }

        println(
            "[Overlap Normal] legacy: sameCell=${"%.2f".format(legacyNormal.sameCellPct)}% " +
                "(maxRun=${legacyNormal.maxSameCellRunMs}ms, closePx=${"%.2f".format(legacyNormal.closePxPct)}%, maxClose=${legacyNormal.maxClosePxRunMs}ms) | " +
                "new: sameCell=${"%.2f".format(newNormal.sameCellPct)}% " +
                "(maxRun=${newNormal.maxSameCellRunMs}ms, closePx=${"%.2f".format(newNormal.closePxPct)}%, maxClose=${newNormal.maxClosePxRunMs}ms)"
        )
        println(
            "[Overlap ForcedSameSpawn] legacy: sameCell=${"%.2f".format(legacyForced.sameCellPct)}% " +
                "(maxRun=${legacyForced.maxSameCellRunMs}ms, closePx=${"%.2f".format(legacyForced.closePxPct)}%, maxClose=${legacyForced.maxClosePxRunMs}ms) | " +
                "new: sameCell=${"%.2f".format(newForced.sameCellPct)}% " +
                "(maxRun=${newForced.maxSameCellRunMs}ms, closePx=${"%.2f".format(newForced.closePxPct)}%, maxClose=${newForced.maxClosePxRunMs}ms)"
        )

        assertTrue(
            newNormal.sameCellPct < 3.0,
            "常规出生 1v2/2v2 同格重叠帧占比应 < 3.0% (实际=${"%.2f".format(newNormal.sameCellPct)}%, legacy=${"%.2f".format(legacyNormal.sameCellPct)}%)",
        )
        assertTrue(
            newNormal.maxClosePxRunMs <= 2_500L,
            "常规出生 1v2/2v2 最长连续贴身重叠应 <= 2.5s (实际=${newNormal.maxClosePxRunMs}ms, legacy=${legacyNormal.maxClosePxRunMs}ms)",
        )
        assertTrue(
            newForced.sameCellPct < legacyForced.sameCellPct * 0.45,
            "强制同像素出生下同格重叠率应较旧版下降超过 55% (new=${"%.2f".format(newForced.sameCellPct)}%, legacy=${"%.2f".format(legacyForced.sameCellPct)}%)",
        )
        assertTrue(
            newForced.maxClosePxRunMs <= 5_500L,
            "即使强制同像素出生在单安全格封闭箱区（含进退+2.8s引信+0.57s火焰+0.21~0.45s破箱动画周期），最长连续贴身也应 <= 5.5s (实际=${newForced.maxClosePxRunMs}ms, legacy=${legacyForced.maxClosePxRunMs}ms)",
        )
    }
}
