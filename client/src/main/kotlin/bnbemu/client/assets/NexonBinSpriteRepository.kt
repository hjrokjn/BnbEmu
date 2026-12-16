package bnbemu.client.assets

import bnbemu.data.BattleAttrCatalog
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

    private fun resolveDefaultTileFrame(tileId: Int, animTimeSec: Float): SpriteFrame? {
        val action = tileAnimTable?.defaultAction(tileId) ?: return null
        val anim = loadAnim("${action.resource}.bin") ?: return null
        val fid = action.frameIdAtElapsedMs(animTimeSec * 1000f, loop = true)
        if (fid < 0) return null
        return anim.frames.getOrNull(fid)
    }

    override fun itemFrame(itemType: Int, animTimeSec: Float): SpriteFrame? {
        if (itemType < 0) return null
        val spec = BattleAttrCatalog.itemSpec(itemType) ?: return null
        val res = spec.resource.trim()
        if (res.isEmpty()) return null
        val rel = if (res.contains('/')) "$res.bin" else "Item/$res.bin"
        val anim = loadAnim(rel) ?: return null
        return selectFrame(anim, animTimeSec, fps = 8f)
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

    override fun actorShadowFrame(): SpriteFrame? = shadowAnim?.frames?.getOrNull(0)

    override fun blockShadowFrame(): SpriteFrame? = shadowAnim?.frames?.getOrNull(2)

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
    ): Pair<SpriteFrame?, SpriteFrame?>? {
        val charGroup = resolveCharacterGroup(bomberId)
        val dirSuffix = when (dir) {
            BotMoveDirection.LEFT -> "Left"
            BotMoveDirection.UP -> "Up"
            BotMoveDirection.RIGHT -> "Right"
            BotMoveDirection.DOWN, BotMoveDirection.NONE -> "Down"
        }
        val prefix = if (isRiding) "Ride" else "Walk"
        val staticRel = "Character/$charGroup-$prefix${dirSuffix}_ALayerStatic.bin"
        val adjustRel = "Character/$charGroup-$prefix${dirSuffix}_ALayerAdjust.bin"

        val staticAnim = loadAnim(staticRel)
        val tint = slotColor(slotId)
        val adjustAnim = loadAnim(adjustRel, tintColor = tint, cacheSuffix = "#slot$slotId")
        if (staticAnim == null && adjustAnim == null) return null

        val staticFrame = staticAnim?.let {
            if (isMoving) selectFrame(it, animTimeSec, fps = 10f) else it.frames.firstOrNull()
        }
        val adjustFrame = adjustAnim?.let {
            if (isMoving) selectFrame(it, animTimeSec, fps = 10f) else it.frames.firstOrNull()
        }
        return staticFrame to adjustFrame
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
        fun resolveFxRoot(): File {
            val candidates = listOf(File("resource/fx"), File("../resource/fx"))
            return candidates.firstOrNull { it.isDirectory } ?: File("resource/fx")
        }
    }
}
