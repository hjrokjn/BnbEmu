package bnbemu.client.assets

import bnbemu.data.BattleAttrCatalog
import bnbemu.data.BattleItemCategory
import bnbemu.data.ObjectTableCatalog
import bnbemu.server.bot.BotMoveDirection
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.g2d.TextureRegion
import java.io.File

/**
 * M2 原版资源仓库：直接从 `resource/fx/` 下的 `.bin` 按需懒加载并解码为 GPU [Texture] / [SpriteFrame]。
 *
 * - 支持 `TileXX_Ground/Box/Static/Passable` 名称映射、道具 `ItemAttr.resource` 映射、
 *   水泡/气泡/水柱动画以及角色 `LayerStatic + LayerAdjust` 换色双层合成；
 * - 任何缺失文件自动静默回退到 [fallback]（[PlaceholderSpriteRepository]），保证不中断渲染。
 */
class NexonBinSpriteRepository(
    private val fxRoot: File = resolveFxRoot(),
    private val fallback: PlaceholderSpriteRepository = PlaceholderSpriteRepository(),
) : SpriteRepository {

    override val usesRealSprites: Boolean = true

    private class LoadedAnim(
        /** 与 `.bin` 原始帧下标 1:1 对齐；`null` 代表刻意留空的闪烁帧（如箱子碎裂尾帧）。 */
        val frames: List<SpriteFrame?>,
        val textures: List<Texture>,
    )

    private val animCache = HashMap<String, LoadedAnim?>()
    private val tilePathCache = HashMap<Int, String?>()

    private val bombAnim: LoadedAnim? by lazy { loadAnim("Bomb/Bomb00.bin") }
    private val bubbleAnim: LoadedAnim? by lazy { loadAnim("Bomb/Bubble00.bin") }
    private val fireAnim: LoadedAnim? by lazy { loadAnim("Bomb/Fire00.bin") }
    private val shadowAnim: LoadedAnim? by lazy { loadAnim("Shadow/Shadow.bin", isShadowMask = true) }
    private val flameTable: FlameAnimTable? by lazy { FlameAnimTable.load(fxRoot) }
    private val tileAnimTable: TileAnimTable? by lazy { TileAnimTable.load(fxRoot) }
    private val shipAnimTable: ShipAnimTable? by lazy { ShipAnimTable.load(fxRoot) }

    override fun groundFrame(groundTileId: Int, animTimeSec: Float): SpriteFrame? {
        if (groundTileId < 0) return null
        resolveDefaultTileFrame(groundTileId, animTimeSec)?.let { return it }
        val anim = loadTileAnim(groundTileId) ?: return null
        return selectFrame(anim, animTimeSec, fps = 4f)
    }

    override fun blockFrame(blockTileId: Int, animTimeSec: Float): SpriteFrame? {
        if (blockTileId < 0) return null
        resolveDefaultTileFrame(blockTileId, animTimeSec)?.let { return it }
        val anim = loadTileAnim(blockTileId) ?: return null
        return selectFrame(anim, animTimeSec, fps = 5f)
    }

    override fun blockFrame(blockTileId: Int, animTimeSec: Float, hp: Int): SpriteFrame? {
        if (blockTileId < 0) return null
        resolveTileActionFrame(tileAnimTable?.defaultActionForHp(blockTileId, hp), animTimeSec)?.let { return it }
        val anim = loadTileAnim(blockTileId) ?: return null
        return selectFrame(anim, animTimeSec, fps = 5f)
    }

    override fun boxDamageShakeFrame(blockTileId: Int, hpBeforeHit: Int, elapsedMs: Float): SpriteFrame? {
        if (blockTileId < 0) return null
        val action = tileAnimTable?.damageShakenAction(blockTileId, hpBeforeHit) ?: return null
        val fid = action.frameIdAtElapsedMs(elapsedMs, loop = false, holdLastFrame = true)
        if (fid < 0) return null
        val anim = loadAnim("${action.resource}.bin") ?: return null
        return anim.frames.getOrNull(fid)
    }

    override fun hasBoxBreakAnim(blockTileId: Int): Boolean {
        if (blockTileId < 0) return false
        val action = tileAnimTable?.brokenAction(blockTileId) ?: return false
        return loadAnim("${action.resource}.bin") != null
    }

    override fun boxBreakDurationMs(blockTileId: Int): Float {
        if (blockTileId < 0) return 0f
        val action = tileAnimTable?.brokenAction(blockTileId) ?: return 0f
        return action.durationMs()
    }

    override fun boxBreakFrame(blockTileId: Int, elapsedMs: Float): SpriteFrame? {
        if (blockTileId < 0) return null
        val action = tileAnimTable?.brokenAction(blockTileId) ?: return null
        val fid = action.frameIdAtElapsedMs(elapsedMs, loop = false)
        if (fid < 0) return null
        val anim = loadAnim("${action.resource}.bin") ?: return null
        return anim.frames.getOrNull(fid)
    }

    override fun tileShakeDurationMs(blockTileId: Int, horizontalMove: Boolean): Float {
        if (blockTileId < 0) return 0f
        val action = tileAnimTable?.shakenAction(blockTileId, horizontalMove) ?: return 0f
        return action.durationMs()
    }

    override fun tileShakeFrame(blockTileId: Int, horizontalMove: Boolean, elapsedMs: Float): SpriteFrame? {
        if (blockTileId < 0) return null
        val action = tileAnimTable?.shakenAction(blockTileId, horizontalMove) ?: return null
        val fid = action.frameIdAtElapsedMs(elapsedMs, loop = false)
        if (fid < 0) return null
        val anim = loadAnim("${action.resource}.bin") ?: return null
        return anim.frames.getOrNull(fid)
    }

    private fun resolveDefaultTileFrame(tileId: Int, animTimeSec: Float): SpriteFrame? =
        resolveTileActionFrame(tileAnimTable?.defaultAction(tileId), animTimeSec)

    private fun resolveTileActionFrame(action: TileAction?, animTimeSec: Float): SpriteFrame? {
        if (action == null) return null
        val anim = loadAnim("${action.resource}.bin") ?: return null
        val fid = action.frameIdAtElapsedMs(animTimeSec * 1000f, loop = true)
        if (fid < 0) return null
        return anim.frames.getOrNull(fid)
    }

    override fun itemFrame(itemType: Int, animTimeSec: Float): SpriteFrame? {
        val rel = resolveItemRelativePath(itemType) ?: return null
        val anim = loadAnim(rel) ?: return null
        return selectFrame(anim, animTimeSec, fps = 8f)
    }

    override fun itemOutlineFrame(itemType: Int, animTimeSec: Float): SpriteFrame? {
        if (BattleAttrCatalog.itemCategory(itemType) == BattleItemCategory.LUCCI) return null
        val rel = resolveItemRelativePath(itemType) ?: return null
        val anim = loadOutlineAnim(rel) ?: return null
        return selectFrame(anim, animTimeSec, fps = 8f)
    }

    private fun resolveItemRelativePath(itemType: Int): String? {
        if (itemType < 0) return null
        val spec = BattleAttrCatalog.itemSpec(itemType) ?: return null
        val res = spec.resource.trim()
        if (res.isEmpty()) return null
        return if (res.contains('/')) "$res.bin" else "Item/$res.bin"
    }

    override fun bombFrame(animTimeSec: Float): SpriteFrame? {
        val anim = bombAnim ?: return null
        return selectFrame(anim, animTimeSec, fps = 1000f / 180f)
    }

    override fun bombFrameAt(frameIndex: Int): SpriteFrame? {
        val list = bombAnim?.frames ?: return null
        if (list.isEmpty()) return null
        val idx = (frameIndex % list.size).let { if (it < 0) it + list.size else it }
        return list[idx]
    }

    override fun bubbleFrame(animTimeSec: Float): SpriteFrame? {
        val anim = bubbleAnim ?: return null
        return selectFrame(anim, animTimeSec, fps = 8f)
    }

    override fun bubbleLockFrame(elapsedMs: Float): SpriteFrame? {
        val anim = bubbleAnim ?: return null
        val tick = (elapsedMs / TICK_MS).toInt().coerceAtLeast(0)
        val fid = when {
            tick < 4 -> 0
            tick < 8 -> 1
            tick < 12 -> 2
            else -> 6
        }
        return anim.frames.getOrNull(fid)
    }

    override fun bubblePopFrame(killed: Boolean, elapsedMs: Float): SpriteFrame? {
        val anim = bubbleAnim ?: return null
        val tick = (elapsedMs / TICK_MS).toInt()
        if (tick < 0 || tick >= BUBBLE_POP_TICKS) return null
        val base = if (killed) 3 else 6
        val fid = base + (tick / 4)
        return anim.frames.getOrNull(fid)
    }

    override fun flameFrame(progress01: Float): SpriteFrame? {
        val anim = fireAnim ?: return null
        if (anim.frames.isEmpty()) return null
        // 兜底（例如进度条直接 Seek 到爆炸中途）：仅使用中心水花 FireC01（帧 0..3），避免跨方向旋转
        val centerFrames = flameTable?.action(0)?.frames ?: intArrayOf(0, 1, 2, 3, 2, 3, 2, 3, 2)
        if (centerFrames.isEmpty()) return null
        val idx = ((1f - progress01.coerceIn(0f, 1f)) * (centerFrames.size - 1))
            .toInt()
            .coerceIn(0, centerFrames.lastIndex)
        return anim.frames.getOrNull(centerFrames[idx])
    }

    override fun flameActionLength(actionId: Int): Int =
        flameTable?.frameCount(actionId) ?: 0

    override fun flameActionFrame(actionId: Int, frameIndex: Int): SpriteFrame? {
        val action = flameTable?.action(actionId) ?: return null
        val fid = action.frames.getOrNull(frameIndex) ?: return null
        val anim = if (action.resource == "Bomb/Fire00") {
            fireAnim
        } else {
            loadAnim("${action.resource}.bin")
        } ?: return null
        return anim.frames.getOrNull(fid)
    }

    override fun shadowFrame(index: Int): SpriteFrame? =
        if (index < 0) null else shadowAnim?.frames?.getOrNull(index)

    override fun actorShadowFrame(): SpriteFrame? = shadowFrame(0)

    override fun blockShadowFrame(): SpriteFrame? = shadowFrame(2)

    override fun itemShadowFrame(expanded: Boolean): SpriteFrame? =
        shadowAnim?.frames?.getOrNull(if (expanded) 8 else 7)

    override fun bombShadowFrame(bombFrameIndex: Int): SpriteFrame? {
        // 对齐 Bomb00.bin 4 帧形变（0=中 40x41, 1=压扁 44x31, 2=中 40x41, 3=拉高 38x41）
        // 对应 Shadow.bin Frame 5(32x17) / Frame 4(35x21) / Frame 5(32x17) / Frame 6(28x14)
        val shadowIdx = when (bombFrameIndex and 3) {
            1 -> 4
            3 -> 6
            else -> 5
        }
        return shadowAnim?.frames?.getOrNull(shadowIdx)
    }

    override fun actorFrames(
        slotId: Int,
        bomberId: Int,
        dir: BotMoveDirection,
        isMoving: Boolean,
        isRiding: Boolean,
        animTimeSec: Float,
    ): List<SpriteFrame>? {
        val charGroup = resolveCharacterGroup(bomberId)
        val dirSuffix = when (dir) {
            BotMoveDirection.LEFT -> "Left"
            BotMoveDirection.UP -> "Up"
            BotMoveDirection.RIGHT -> "Right"
            BotMoveDirection.DOWN, BotMoveDirection.NONE -> "Down"
        }
        val prefix = if (isRiding) "Ride" else "Walk"
        val tint = slotColor(slotId)

        // 对齐 CA.exe sub_458425：基础角色仅含 _A，进阶/换装角色拆分为 _A/_B/_C 三槽并按顺序叠加
        val frames = ArrayList<SpriteFrame>(6)
        for (part in ACTOR_LAYER_PARTS) {
            val staticAnim = loadAnim("Character/$charGroup-$prefix${dirSuffix}_${part}LayerStatic.bin")
            val adjustAnim = loadAnim(
                "Character/$charGroup-$prefix${dirSuffix}_${part}LayerAdjust.bin",
                tintColor = tint,
                cacheSuffix = "#slot$slotId",
            )
            staticAnim?.let { selectActorMoveFrame(it, isMoving, isRiding, animTimeSec) }?.let { frames += it }
            adjustAnim?.let { selectActorMoveFrame(it, isMoving, isRiding, animTimeSec) }?.let { frames += it }
        }
        return frames.ifEmpty { null }
    }

    private fun selectActorMoveFrame(
        anim: LoadedAnim,
        isMoving: Boolean,
        isRiding: Boolean,
        animTimeSec: Float,
    ): SpriteFrame? = when {
        !isMoving -> anim.frames.firstOrNull()
        isRiding -> selectRideFrame(anim, animTimeSec)
        else -> selectFrame(anim, animTimeSec, fps = 10f)
    }

    override fun shipFrame(
        shipName: String,
        dir: BotMoveDirection,
        isMoving: Boolean,
        animTimeSec: Float,
    ): SpriteFrame? {
        val action = shipAnimTable?.action(shipName, dir, isMoving) ?: return null
        val fid = action.frameIdAtElapsedMs(animTimeSec * 1000f, tickMs = TICK_MS, loop = true)
        if (fid < 0) return null
        val anim = loadAnim("${action.resource}.bin") ?: return null
        return anim.frames.getOrNull(fid)
    }

    private fun selectRideFrame(anim: LoadedAnim, animTimeSec: Float): SpriteFrame? {
        val fid = ACTOR_RIDE_ACTION.frameIdAtElapsedMs(animTimeSec * 1000f, tickMs = TICK_MS, loop = true)
        return anim.frames.getOrNull(fid) ?: selectFrame(anim, animTimeSec, fps = 10f)
    }

    override fun actorTrappedFrames(
        slotId: Int,
        bomberId: Int,
        elapsedMs: Float,
    ): Pair<SpriteFrame?, SpriteFrame?>? {
        val (staticAnim, adjustAnim) = loadActorDieAnims(slotId, bomberId) ?: return null
        val tick = (elapsedMs / TICK_MS).toInt().coerceAtLeast(0)
        // 对齐 CA.exe CGOBomber_DrawTrappedBubble: (tick % 8) / 4 -> 在 Die 帧 0/1 间每 4 tick 切换挣扎姿势
        val fid = (tick % 8) / 4
        val sf = staticAnim?.frames?.getOrNull(fid)
        val af = adjustAnim?.frames?.getOrNull(fid)
        if (sf == null && af == null) return null
        return sf to af
    }

    override fun actorDieFrames(
        slotId: Int,
        bomberId: Int,
        elapsedMs: Float,
    ): Pair<SpriteFrame?, SpriteFrame?>? {
        val fid = ACTOR_DIE_ACTION.frameIdAtElapsedMs(elapsedMs, tickMs = TICK_MS, loop = false)
        if (fid < 0) return null
        val (staticAnim, adjustAnim) = loadActorDieAnims(slotId, bomberId) ?: return null
        val sf = staticAnim?.frames?.getOrNull(fid)
        val af = adjustAnim?.frames?.getOrNull(fid)
        if (sf == null && af == null) return null
        return sf to af
    }

    override fun actorReleaseFrames(
        slotId: Int,
        bomberId: Int,
        elapsedMs: Float,
    ): List<SpriteFrame>? {
        val fid = ACTOR_RELEASE_ACTION.frameIdAtElapsedMs(elapsedMs, tickMs = TICK_MS, loop = false)
            .takeIf { it >= 0 } ?: 0
        val charGroup = resolveCharacterGroup(bomberId)
        val tint = slotColor(slotId)
        val frames = ArrayList<SpriteFrame>(6)
        for (part in ACTOR_LAYER_PARTS) {
            val staticAnim = loadAnim("Character/$charGroup-Hurrah_${part}LayerStatic.bin")
            val adjustAnim = loadAnim(
                "Character/$charGroup-Hurrah_${part}LayerAdjust.bin",
                tintColor = tint,
                cacheSuffix = "#slot$slotId",
            )
            staticAnim?.frames?.getOrNull(fid)?.let { frames += it }
            adjustAnim?.frames?.getOrNull(fid)?.let { frames += it }
        }
        return frames.ifEmpty { null }
    }

    override fun thrownDartFrame(dirIndex: Int): SpriteFrame? {
        if (dirIndex !in 0..3) return null
        return loadAnim("Item/ThrownDart.bin")?.frames?.getOrNull(dirIndex)
    }

    private fun loadActorDieAnims(slotId: Int, bomberId: Int): Pair<LoadedAnim?, LoadedAnim?>? {
        val charGroup = resolveCharacterGroup(bomberId)
        val staticAnim = loadAnim("Character/$charGroup-DieLayerStatic.bin")
        val tint = slotColor(slotId)
        val adjustAnim = loadAnim(
            "Character/$charGroup-DieLayerAdjust.bin",
            tintColor = tint,
            cacheSuffix = "#slot$slotId",
        )
        if (staticAnim == null && adjustAnim == null) return null
        return staticAnim to adjustAnim
    }

    private fun resolveCharacterGroup(bomberId: Int): String {
        val raw = BattleAttrCatalog.bomberStats(bomberId).name
        val group = raw.substringAfterLast('/')
        return if (group.startsWith("C") || group.startsWith("N")) group else "C00"
    }

    private fun loadTileAnim(tileId: Int): LoadedAnim? {
        val rel = tilePathCache.getOrPut(tileId) { resolveTileRelativePath(tileId) } ?: return null
        return loadAnim(rel)
    }

    private fun resolveTileRelativePath(tileId: Int): String? {
        val objName = ObjectTableCatalog.nameOf(tileId) ?: return null
        val slash = objName.indexOf('/')
        if (slash > 0) {
            val folder = objName.substring(0, slash)
            val leaf = objName.substring(slash + 1)
            val strippedFolder = folder.substringBefore('_')
            val candidate1 = "$strippedFolder/$leaf.bin"
            if (File(fxRoot, candidate1).isFile) return candidate1
            val candidate2 = "$folder/$leaf.bin"
            if (File(fxRoot, candidate2).isFile) return candidate2
        } else {
            val direct = "$objName.bin"
            if (File(fxRoot, direct).isFile) return direct
        }
        return null
    }

    private fun loadAnim(
        relativePath: String,
        tintColor: Color? = null,
        cacheSuffix: String = "",
        isShadowMask: Boolean = false,
    ): LoadedAnim? {
        val key = relativePath + cacheSuffix
        if (animCache.containsKey(key)) return animCache[key]

        val file = File(fxRoot, relativePath)
        if (!file.isFile) {
            animCache[key] = null
            return null
        }

        val loaded = runCatching {
            val sheet = BnbSpriteDecoder.decode(file)
            val textures = ArrayList<Texture>()
            val surfaceTextures = Array<Texture?>(sheet.surfaces.size) { idx ->
                val surf = sheet.surfaces[idx] ?: return@Array null
                val rgba = when {
                    isShadowMask -> BnbSpriteDecoder.convertShadowMaskToAlpha(surf.rgba8888)
                    tintColor != null -> BnbSpriteDecoder.recolorRedLayer(surf.rgba8888, tintColor.r, tintColor.g, tintColor.b)
                    else -> surf.rgba8888
                }
                val pixmap = Pixmap(surf.width, surf.height, Pixmap.Format.RGBA8888)
                pixmap.pixels.put(rgba)
                pixmap.pixels.rewind()
                val tex = Texture(pixmap)
                tex.setFilter(Texture.TextureFilter.Nearest, Texture.TextureFilter.Nearest)
                pixmap.dispose()
                textures += tex
                tex
            }

            val frames = sheet.frames.map { f ->
                val tex = surfaceTextures.getOrNull(f.surfaceIndex) ?: return@map null
                if (f.srcW <= 0 || f.srcH <= 0) return@map null
                val region = TextureRegion(tex, f.srcX, f.srcY, f.srcW, f.srcH)
                // Y-Down 相机下需要垂直翻转 TextureRegion 以正向显示
                region.flip(false, true)
                SpriteFrame(
                    region = region,
                    pivotX = f.pivotX,
                    pivotY = f.pivotY,
                    width = f.srcW,
                    height = f.srcH,
                    shadowIndex = f.shadowIndex,
                )
            }
            if (frames.none { it != null }) {
                textures.forEach { it.dispose() }
                null
            } else {
                LoadedAnim(frames = frames, textures = textures)
            }
        }.getOrNull()

        animCache[key] = loaded
        return loaded
    }

    private fun loadOutlineAnim(relativePath: String): LoadedAnim? {
        val key = "$relativePath#outline"
        if (animCache.containsKey(key)) return animCache[key]

        val file = File(fxRoot, relativePath)
        if (!file.isFile) {
            animCache[key] = null
            return null
        }

        val loaded = runCatching {
            val sheet = BnbSpriteDecoder.decode(file)
            val textures = ArrayList<Texture>()
            val frames = sheet.frames.map { f ->
                val surf = sheet.surfaces.getOrNull(f.surfaceIndex) ?: return@map null
                if (f.srcW <= 0 || f.srcH <= 0) return@map null
                val outW = f.srcW + 2
                val outH = f.srcH + 2
                val outlineRgba = BnbSpriteDecoder.buildFrameOutlineRgba(surf, f)
                val pixmap = Pixmap(outW, outH, Pixmap.Format.RGBA8888)
                pixmap.pixels.put(outlineRgba)
                pixmap.pixels.rewind()
                val tex = Texture(pixmap)
                tex.setFilter(Texture.TextureFilter.Nearest, Texture.TextureFilter.Nearest)
                pixmap.dispose()
                textures += tex

                val region = TextureRegion(tex, 0, 0, outW, outH)
                region.flip(false, true)
                SpriteFrame(
                    region = region,
                    pivotX = f.pivotX + 1,
                    pivotY = f.pivotY + 1,
                    width = outW,
                    height = outH,
                    shadowIndex = -1,
                )
            }
            if (frames.none { it != null }) {
                textures.forEach { it.dispose() }
                null
            } else {
                LoadedAnim(frames = frames, textures = textures)
            }
        }.getOrNull()

        animCache[key] = loaded
        return loaded
    }

    private fun selectFrame(anim: LoadedAnim, animTimeSec: Float, fps: Float): SpriteFrame? {
        val list = anim.frames
        if (list.isEmpty()) return null
        if (list.size == 1) return list[0]
        val idx = ((animTimeSec * fps).toInt() % list.size).let { if (it < 0) it + list.size else it }
        return list[idx]
    }

    override fun groundColor(groundTileId: Int, row: Int, col: Int): Color =
        fallback.groundColor(groundTileId, row, col)

    override fun wallColor(blockTileId: Int): Color = fallback.wallColor(blockTileId)
    override fun boxColor(blockTileId: Int, hp: Int): Color = fallback.boxColor(blockTileId, hp)
    override fun slotColor(slotId: Int): Color = fallback.slotColor(slotId)
    override fun itemColor(itemType: Int): Color = fallback.itemColor(itemType)
    override fun itemShortLabel(itemType: Int): String = fallback.itemShortLabel(itemType)

    override fun dispose() {
        for (anim in animCache.values) {
            anim?.textures?.forEach { it.dispose() }
        }
        animCache.clear()
        tilePathCache.clear()
        fallback.dispose()
    }

    companion object {
        const val TICK_MS: Float = 30f
        const val BUBBLE_LOCK_WRAP_TICKS: Int = 12
        const val BUBBLE_LOCK_WRAP_MS: Float = BUBBLE_LOCK_WRAP_TICKS * TICK_MS
        const val BUBBLE_POP_TICKS: Int = 12
        const val BUBBLE_POP_MS: Float = BUBBLE_POP_TICKS * TICK_MS
        val ACTOR_LAYER_PARTS: Array<String> = arrayOf("A", "B", "C")

        /**
         * 原版 `ObjectTable.bin` 中角色骑乘移动动作（`04..07 Ride Left/Up/Right/Down`，24 tick = 720ms），
         * 与 `Ship/` 坐骑移动帧序保持逐 tick 同相。
         */
        val ACTOR_RIDE_ACTION: TileAction = TileAction(
            name = "Ride",
            resource = "Character/C00-RideDown_A",
            frameIds = intArrayOf(0, 1, 2, 3, 2, 1),
            frameDelays = intArrayOf(6, 3, 3, 6, 3, 3),
        )

        /**
         * 原版 `ObjectTable.bin` 中全角色通用 `01 Die` 动作序列（44 段，共 92 tick = 2760ms）：
         * 帧 0/1 挣扎 -> 帧 2..7 倒地 -> 帧 8..12 与空帧 13 交替闪烁直至消失。
         */
        val ACTOR_DIE_ACTION: TileAction = TileAction(
            name = "01 Die",
            resource = "Character/C00-Die",
            frameIds = intArrayOf(
                0, 1, 0, 1, 2, 3, 4, 5, 6, 7,
                8, 13, 9, 13, 10, 13, 9, 13, 10, 13, 9, 13, 10, 13,
                11, 13, 12, 13, 11, 13, 12, 13, 11, 13, 12, 13,
                9, 13, 10, 13, 9, 13, 10, 13,
            ),
            frameDelays = intArrayOf(
                2, 2, 2, 2, 4, 4, 4, 4, 4, 4,
                2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
                2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
                1, 1, 1, 1, 1, 1, 1, 1,
            ),
        )

        val ACTOR_DIE_DURATION_MS: Float = ACTOR_DIE_ACTION.durationMs(TICK_MS)

        /**
         * 原版 `ObjectTable.bin` 中全角色通用 `26 Release` 脱困欢呼动作序列（3 段，共 16 tick = 480ms）：
         * 帧 `0 (8 tick) -> 3 (4 tick) -> 0 (4 tick)`，资源 `Character/Cxx-Hurrah_A/B/C`。
         */
        val ACTOR_RELEASE_ACTION: TileAction = TileAction(
            name = "26 Release",
            resource = "Character/C00-Hurrah_A",
            frameIds = intArrayOf(0, 3, 0),
            frameDelays = intArrayOf(8, 4, 4),
        )

        val ACTOR_RELEASE_DURATION_MS: Float = ACTOR_RELEASE_ACTION.durationMs(TICK_MS)

        fun resolveFxRoot(): File {
            val candidates = listOf(File("resource/fx"), File("../resource/fx"))
            return candidates.firstOrNull { it.isDirectory } ?: File("resource/fx")
        }
    }
}
