package bnbemu.client.assets

import bnbemu.data.BattleAttrCatalog
import bnbemu.data.BattleItemCategory
import bnbemu.data.ObjectTableCatalog
import bnbemu.server.bot.BotMoveDirection
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.utils.Disposable

/**
 * 带锚点偏移的精灵帧（坐标直接对齐 CA.exe `pivotX/pivotY`，绘制时落于 `(anchorX - pivotX, anchorY - pivotY)`）。
 */
data class SpriteFrame(
    val region: TextureRegion,
    val pivotX: Int,
    val pivotY: Int,
    val width: Int,
    val height: Int,
    /** 原版 `Shadow/Shadow.bin` 阴影帧索引（`-1` 表示该帧无阴影）。 */
    val shadowIndex: Int = -1,
)

/**
 * 客户端美术资源仓库抽象。
 *
 * - M1 使用 [PlaceholderSpriteRepository]（纯几何+色板占位）；
 * - M2 使用 [NexonBinSpriteRepository]（从 `resource/fx/` 实时解码原版 `.bin` 精灵为 [SpriteFrame]）。
 */
interface SpriteRepository : Disposable {
    val usesRealSprites: Boolean

    fun groundFrame(groundTileId: Int, animTimeSec: Float): SpriteFrame? = null
    fun blockFrame(blockTileId: Int, animTimeSec: Float): SpriteFrame? = null
    /** 带剩余耐久 [hp] 的可破坏方块待机帧（对齐 CA.exe `Default` / `Default02..Default05` 破损阶段贴图）。 */
    fun blockFrame(blockTileId: Int, animTimeSec: Float, hp: Int): SpriteFrame? = blockFrame(blockTileId, animTimeSec)
    /** 多血量强力箱受击但未毁时的震动过渡帧（对齐 CA.exe `Default01_Shaken..Default04_Shaken`）。 */
    fun boxDamageShakeFrame(blockTileId: Int, hpBeforeHit: Int, elapsedMs: Float): SpriteFrame? = null
    fun hasBoxBreakAnim(blockTileId: Int): Boolean = false
    fun boxBreakDurationMs(blockTileId: Int): Float = 0f
    fun boxBreakFrame(blockTileId: Int, elapsedMs: Float): SpriteFrame? = null
    /** 草丛/帐篷等 `PASSABLE_HIDE` 方块进出抖动动画总时长（ms，无抖动动画返回 `0f`）。 */
    fun tileShakeDurationMs(blockTileId: Int, horizontalMove: Boolean): Float = 0f
    /** 草丛/帐篷等 `PASSABLE_HIDE` 方块进出抖动动画当前帧（对齐 `ShakenHorz`/`ShakenVert`）。 */
    fun tileShakeFrame(blockTileId: Int, horizontalMove: Boolean, elapsedMs: Float): SpriteFrame? = null
    fun itemFrame(itemType: Int, animTimeSec: Float): SpriteFrame? = null
    /** 场上道具 1px 外部轮廓纯白遮罩帧（与 [itemFrame] 逐帧同相，尺寸宽/高各 +2px、pivot 各 +1px）。 */
    fun itemOutlineFrame(itemType: Int, animTimeSec: Float): SpriteFrame? = null
    fun bombFrame(animTimeSec: Float): SpriteFrame? = null
    fun bombFrameAt(frameIndex: Int): SpriteFrame? = null
    fun bubbleFrame(animTimeSec: Float): SpriteFrame? = null

    /**
     * 原版 `Bomb/Bubble` `00 Lock` 动作：
     * 前 12 tick（360ms）依次播放帧 `0 -> 1 -> 2`（水泡生成包裹），之后持续停留在帧 `6`（完整水泡）。
     */
    fun bubbleLockFrame(elapsedMs: Float): SpriteFrame? = null

    /**
     * 原版 `Bomb/Bubble` 破裂动作（12 tick = 360ms）：
     * - `killed = true`：`02 ExpKill`（帧 `3 -> 4 -> 5`）；
     * - `killed = false`：`01 ExpLive`（帧 `6 -> 7 -> 8`，被队友或针救出）。
     */
    fun bubblePopFrame(killed: Boolean, elapsedMs: Float): SpriteFrame? = null

    fun flameFrame(progress01: Float): SpriteFrame? = null
    fun flameActionFrame(actionId: Int, frameIndex: Int): SpriteFrame? = null
    fun flameActionLength(actionId: Int): Int = 0
    fun shadowFrame(index: Int): SpriteFrame? = null
    fun actorShadowFrame(): SpriteFrame? = null
    fun blockShadowFrame(): SpriteFrame? = null
    fun itemShadowFrame(expanded: Boolean): SpriteFrame? = null
    fun bombShadowFrame(bombFrameIndex: Int): SpriteFrame? = null

    /** 返回角色单帧按原版渲染顺序（`_A` -> `_B` -> `_C`，每槽先 Static 后 Adjust）排列的多层精灵。 */
    fun actorFrames(
        slotId: Int,
        bomberId: Int,
        dir: BotMoveDirection,
        isMoving: Boolean,
        isRiding: Boolean,
        animTimeSec: Float,
    ): List<SpriteFrame>? = null

    /**
     * 返回骑乘坐骑的当前精灵帧（对齐 `ObjectTable.bin` 中 `Ship/` 的 `00..03 Move` 与 `04..07 Stop` 动作）。
     */
    fun shipFrame(
        shipName: String,
        dir: BotMoveDirection,
        isMoving: Boolean,
        animTimeSec: Float,
    ): SpriteFrame? = null

    /**
     * 返回角色被困水泡内挣扎的 `(staticLayer, adjustLayer)` 双层精灵：
     * 对齐原版 `25 Locked In` 与 `CGOBomber_DrawTrappedBubble`，每 4 tick（120ms）在 `Die` 帧 0/1 间切换。
     */
    fun actorTrappedFrames(
        slotId: Int,
        bomberId: Int,
        elapsedMs: Float,
    ): Pair<SpriteFrame?, SpriteFrame?>? = null

    /**
     * 返回角色被击杀后 `01 Die` 动画的 `(staticLayer, adjustLayer)` 双层精灵（共 92 tick = 2760ms）：
     * 含挣扎、倒地、躺地闪烁（帧 13 为空帧）后消失；空帧或播完返回 `null`。
     */
    fun actorDieFrames(
        slotId: Int,
        bomberId: Int,
        elapsedMs: Float,
    ): Pair<SpriteFrame?, SpriteFrame?>? = null

    /**
     * 返回角色脱困 `26 Release` 欢呼动作（对齐 `ObjectTable.bin` `Character/Cxx-Hurrah_*`，帧序 `0(8t) -> 3(4t) -> 0(4t)`，共 16 tick = 480ms）。
     */
    fun actorReleaseFrames(
        slotId: Int,
        bomberId: Int,
        elapsedMs: Float,
    ): List<SpriteFrame>? = null

    /**
     * 原版 `Item/ThrownDart.bin` 飞镖飞行精灵帧（对齐 `ObjectTable.bin` `Item/ThrownDart`）：
     * `dirIndex`: `0 = Left`, `1 = Up`, `2 = Right`, `3 = Down`。
     */
    fun thrownDartFrame(dirIndex: Int): SpriteFrame? = null

    fun groundColor(groundTileId: Int, row: Int, col: Int): Color
    fun wallColor(blockTileId: Int): Color
    fun boxColor(blockTileId: Int, hp: Int): Color
    fun slotColor(slotId: Int): Color
    fun itemColor(itemType: Int): Color
    fun itemShortLabel(itemType: Int): String
}

/**
 * M1 占位资源仓库：基于主题/对象名和道具类别生成高辨识度的配色与短标签，
 * 同时作为 M2 原版资源仓库的兜底色板与文字回退。
 */
class PlaceholderSpriteRepository : SpriteRepository {

    override val usesRealSprites: Boolean = false

    private val slotPalette = arrayOf(
        Color(0.20f, 0.56f, 0.98f, 1f), // slot 0: ME (亮蓝)
        Color(0.92f, 0.28f, 0.28f, 1f), // slot 1: BOT 1 (红)
        Color(0.95f, 0.65f, 0.16f, 1f), // slot 2: BOT 2 (橙黄)
        Color(0.68f, 0.34f, 0.92f, 1f), // slot 3: BOT 3 (紫)
        Color(0.22f, 0.78f, 0.45f, 1f), // slot 4: 绿
        Color(0.18f, 0.80f, 0.84f, 1f), // slot 5: 青
        Color(0.92f, 0.42f, 0.72f, 1f), // slot 6: 粉
        Color(0.75f, 0.75f, 0.78f, 1f), // slot 7: 银
    )

    private val deckLight = Color(0.79f, 0.69f, 0.52f, 1f)
    private val deckDark = Color(0.73f, 0.63f, 0.46f, 1f)
    private val deckAccentA = Color(0.69f, 0.58f, 0.42f, 1f)
    private val deckAccentB = Color(0.75f, 0.65f, 0.48f, 1f)

    private val wallBase = Color(0.32f, 0.35f, 0.40f, 1f)
    private val wallWood = Color(0.42f, 0.29f, 0.20f, 1f)
    private val boxNormal = Color(0.76f, 0.47f, 0.24f, 1f)
    private val boxAlt = Color(0.66f, 0.40f, 0.20f, 1f)
    private val boxStrong = Color(0.55f, 0.34f, 0.24f, 1f)

    override fun groundColor(groundTileId: Int, row: Int, col: Int): Color {
        val checker = ((row + col) and 1) == 0
        if (groundTileId < 0) return if (checker) deckLight else deckDark
        return when (groundTileId and 3) {
            0 -> if (checker) deckLight else deckDark
            1 -> if (checker) deckAccentB else deckAccentA
            2 -> if (checker) deckAccentA else deckDark
            else -> if (checker) deckLight else deckAccentB
        }
    }

    override fun wallColor(blockTileId: Int): Color {
        val name = ObjectTableCatalog.nameOf(blockTileId).orEmpty()
        return if (name.contains("Mast", ignoreCase = true) || name.contains("Rope", ignoreCase = true)) {
            wallWood
        } else {
            wallBase
        }
    }

    override fun boxColor(blockTileId: Int, hp: Int): Color {
        if (hp > 1) return boxStrong
        return if ((blockTileId and 1) == 0) boxNormal else boxAlt
    }

    override fun slotColor(slotId: Int): Color = slotPalette[slotId.coerceIn(0, slotPalette.lastIndex)]

    override fun itemColor(itemType: Int): Color = when (BattleAttrCatalog.itemCategory(itemType)) {
        BattleItemCategory.BOMB -> Color(0.18f, 0.52f, 0.96f, 1f)
        BattleItemCategory.POWER, BattleItemCategory.MAX_POWER -> Color(0.95f, 0.36f, 0.20f, 1f)
        BattleItemCategory.SPEED, BattleItemCategory.MAX_SPEED -> Color(0.24f, 0.82f, 0.42f, 1f)
        BattleItemCategory.KICK, BattleItemCategory.PUNCH -> Color(0.94f, 0.72f, 0.18f, 1f)
        BattleItemCategory.NEEDLE, BattleItemCategory.SHIELD, BattleItemCategory.DART, BattleItemCategory.SPRING ->
            Color(0.84f, 0.32f, 0.88f, 1f)
        BattleItemCategory.VEHICLE -> Color(0.16f, 0.80f, 0.82f, 1f)
        BattleItemCategory.SUPERMAN -> Color(1.0f, 0.85f, 0.12f, 1f)
        BattleItemCategory.LUCCI -> Color(0.96f, 0.80f, 0.22f, 1f)
        else -> Color(0.82f, 0.82f, 0.86f, 1f)
    }

    override fun itemShortLabel(itemType: Int): String = when (BattleAttrCatalog.itemCategory(itemType)) {
        BattleItemCategory.BOMB -> "B"
        BattleItemCategory.POWER -> "P"
        BattleItemCategory.MAX_POWER -> "P+"
        BattleItemCategory.SPEED -> "S"
        BattleItemCategory.MAX_SPEED -> "S+"
        BattleItemCategory.KICK -> "K"
        BattleItemCategory.PUNCH -> "G"
        BattleItemCategory.NEEDLE -> "N"
        BattleItemCategory.SHIELD -> "SH"
        BattleItemCategory.DART -> "D"
        BattleItemCategory.SPRING -> "SP"
        BattleItemCategory.VEHICLE -> "V"
        BattleItemCategory.SUPERMAN -> "SM"
        BattleItemCategory.LUCCI -> "$"
        else -> "?"
    }

    override fun dispose() {
        // 占位仓库无 GPU 纹理资源需要释放
    }
}
