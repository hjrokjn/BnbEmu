package bnbemu.client.driver

import bnbemu.data.MapTemplate
import bnbemu.server.bot.BotMoveDirection
import bnbemu.server.sim.BattleEventSink
import bnbemu.server.sim.BattleSimulation

/**
 * 仿真驱动器抽象：屏蔽输入来源（回放文件 / 本地键盘+Bot / 网络协议），
 * 使渲染层与 UI 层无需关心 [BattleSimulation] 是如何被推进的。
 */
interface BattleDriver {
    val sim: BattleSimulation
    val mapTemplate: MapTemplate
    val tickDtMs: Long
    val currentTick: Int
    val totalTicks: Int?
    val isSeekable: Boolean
    val modeLabel: String

    /** 当前帧槽位 0 的意图摘要（用于 Debug 叠层与 HUD 展示）。 */
    val currentIntentDir: BotMoveDirection get() = BotMoveDirection.NONE
    val currentSegmentSummary: String get() = ""

    /** 对齐原版 `CA.exe` 角色头顶显示名（本地玩家为 `Player`，AI 槽位为 `Bot1`, `Bot2`, ...）。 */
    fun slotDisplayName(slotId: Int): String = if (slotId == 0) "Player" else "Bot$slotId"

    /** 推进一个确定性仿真 tick；若已结束或无更多输入则返回 false。 */
    fun stepOneTick(sink: BattleEventSink? = null): Boolean

    /** 重置到开局第 0 tick。 */
    fun reset()

    /** 确定性跳转到指定 tick（仅当 [isSeekable] 为 true 时有效）。 */
    fun seekToTick(targetTick: Int) {}
}
