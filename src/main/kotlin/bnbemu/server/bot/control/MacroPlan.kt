package bnbemu.server.bot.control

/**
 * 15Hz 战术规划层与 30Hz 运动控制/安全护盾层之间的零堆分配宏动作契约（每大脑独享复用）。
 *
 * 将低频决策（目标格心轨道航点、亚格碰触矩形、推箱站位、落泡与主动道具触发）与每帧像素级闭环追踪彻底解耦。
 */
internal class MacroPlan {

    enum class Mode {
        IDLE,
        RAIL_WAYPOINTS,
        TOUCH_RECT,
        PUSH_BOX,
        /** 主动吃火模式：当前用于炸掉龟速载具下马，并预留给 2v2 队友掩护下自杀式换命袭击。 */
        SELF_BLAST,
    }

    enum class SelfBlastReason {
        NONE,
        /** 骑上龟速载具（慢乌龟/破飞艇等）后主动吃火下马恢复步行移速。 */
        DISMOUNT_VEHICLE,
        /** 预留语义：2v2 队友掩护下对落单敌人发动自杀式封杀，由队友营救或自救针脱困。 */
        SACRIFICE_ATTACK,
    }

    var mode: Mode = Mode.IDLE
    var firstWaypointCell: Int = -1
    var secondWaypointCell: Int = -1
    var goalCell: Int = -1
    var preferredFirstDir: Int = -1

    // TOUCH_RECT 模式参数（含接近站位格与目标像素框）
    var approachCell: Int = -1
    var rectMinX: Int = 0
    var rectMaxX: Int = 0
    var rectMinY: Int = 0
    var rectMaxY: Int = 0

    // PUSH_BOX 模式参数
    var pushStandCell: Int = -1
    var pushDirIdx: Int = -1

    // SELF_BLAST 模式参数（主动吃火站位、动机与护盾放行闸门）
    var selfBlastReason: SelfBlastReason = SelfBlastReason.NONE
    var blastStandCell: Int = -1
    var blastTargetSlotId: Int = -1
    var blastRescuerSlotId: Int = -1
    var allowHitOnStandCell: Boolean = false

    // 单次消费的瞬发动作（仅在重规划当帧置位，派发后立即清零，绝不在节流帧重复误发）
    var pendingPlaceBomb: Boolean = false
    var pendingUseActiveItem: Boolean = false
    var pendingActiveItemDirIdx: Int = -1

    /** 是否处于逃生、救人/补刀、破锁推箱、主动吃火或战略跨网等高优紧迫态（为 true 时跳过常规巡航防抖压制）。 */
    var isUrgentOrDanger: Boolean = false

    fun clearAll() {
        mode = Mode.IDLE
        firstWaypointCell = -1
        secondWaypointCell = -1
        goalCell = -1
        preferredFirstDir = -1
        approachCell = -1
        rectMinX = 0
        rectMaxX = 0
        rectMinY = 0
        rectMaxY = 0
        pushStandCell = -1
        pushDirIdx = -1
        selfBlastReason = SelfBlastReason.NONE
        blastStandCell = -1
        blastTargetSlotId = -1
        blastRescuerSlotId = -1
        allowHitOnStandCell = false
        pendingPlaceBomb = false
        pendingUseActiveItem = false
        pendingActiveItemDirIdx = -1
        isUrgentOrDanger = false
    }

    fun setIdle(urgent: Boolean = false) {
        mode = Mode.IDLE
        firstWaypointCell = -1
        secondWaypointCell = -1
        goalCell = -1
        preferredFirstDir = -1
        isUrgentOrDanger = urgent
    }

    fun setRailWaypoints(
        firstDir: Int,
        firstWp: Int,
        secondWp: Int = -1,
        goal: Int = firstWp,
        urgent: Boolean = false,
    ) {
        if (firstDir !in 0..3 && firstWp < 0) {
            setIdle(urgent)
            return
        }
        mode = Mode.RAIL_WAYPOINTS
        preferredFirstDir = firstDir
        firstWaypointCell = firstWp
        secondWaypointCell = secondWp
        goalCell = goal
        isUrgentOrDanger = urgent
    }

    fun setTouchRect(
        firstDir: Int,
        firstWp: Int,
        approachCell: Int,
        minX: Int,
        maxX: Int,
        minY: Int,
        maxY: Int,
    ) {
        mode = Mode.TOUCH_RECT
        preferredFirstDir = firstDir
        firstWaypointCell = firstWp
        secondWaypointCell = -1
        goalCell = approachCell
        this.approachCell = approachCell
        this.rectMinX = minOf(minX, maxX)
        this.rectMaxX = maxOf(minX, maxX)
        this.rectMinY = minOf(minY, maxY)
        this.rectMaxY = maxOf(minY, maxY)
        isUrgentOrDanger = true
    }

    fun setPushBox(
        firstDir: Int,
        firstWp: Int,
        standCell: Int,
        pushDirIdx: Int,
        mustBreakout: Boolean,
    ) {
        mode = Mode.PUSH_BOX
        preferredFirstDir = firstDir
        firstWaypointCell = firstWp
        secondWaypointCell = -1
        goalCell = standCell
        this.pushStandCell = standCell
        this.pushDirIdx = pushDirIdx
        isUrgentOrDanger = mustBreakout || standCell >= 0
    }

    fun setSelfBlast(
        reason: SelfBlastReason,
        firstDir: Int,
        firstWp: Int,
        secondWp: Int = -1,
        standCell: Int,
        allowHitOnStandCell: Boolean,
        targetSlotId: Int = -1,
        rescuerSlotId: Int = -1,
    ) {
        mode = Mode.SELF_BLAST
        preferredFirstDir = firstDir
        firstWaypointCell = firstWp
        secondWaypointCell = secondWp
        goalCell = standCell
        this.selfBlastReason = reason
        this.blastStandCell = standCell
        this.blastTargetSlotId = targetSlotId
        this.blastRescuerSlotId = rescuerSlotId
        this.allowHitOnStandCell = allowHitOnStandCell
        isUrgentOrDanger = true
    }
}
