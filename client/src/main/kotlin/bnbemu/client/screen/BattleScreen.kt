package bnbemu.client.screen

import bnbemu.client.assets.SpriteRepository
import bnbemu.client.audio.BattleAudio
import bnbemu.client.audio.NoOpBattleAudio
import bnbemu.client.bridge.PresentationBridge
import bnbemu.client.driver.BattleDriver
import bnbemu.client.driver.LocalPlayDriver
import bnbemu.client.render.BattleRenderer
import bnbemu.client.render.RenderDebugOptions
import bnbemu.data.ObjectTableCatalog
import bnbemu.server.bot.BotMoveDirection
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.ScreenAdapter
import com.badlogic.gdx.graphics.OrthographicCamera
import com.badlogic.gdx.math.Vector3
import com.badlogic.gdx.utils.viewport.FitViewport

/**
 * 主对局/回放界面：
 * - 固定步长累加器（对齐 `driver.tickDtMs = 30ms`）+ 高刷帧间插值；
 * - 支持播放/暂停、倍速、单帧步进、重播与进度条点击/拖拽 Seek；
 * - 支持 F1/F2/F3 调试叠层（网格 / 危险热力图 / 脚底受火判定框）。
 */
class BattleScreen(
    private val driver: BattleDriver,
    private val sprites: SpriteRepository,
    private val audio: BattleAudio = NoOpBattleAudio,
) : ScreenAdapter() {

    private val renderer = BattleRenderer()
    private val bridge = PresentationBridge(
        boxBreakDurationMsProvider = { blockTileId ->
            val ms = sprites.boxBreakDurationMs(blockTileId)
            when {
                ms > 0f -> ms
                blockTileId >= 0 -> ObjectTableCatalog.brokenDurationMsOf(blockTileId).let {
                    if (it > 0L) it.toFloat() else PresentationBridge.DEFAULT_BOX_BREAK_MS
                }
                else -> PresentationBridge.DEFAULT_BOX_BREAK_MS
            }
        },
        tileShakeDurationMsProvider = { blockTileId, horizontalMove ->
            val ms = sprites.tileShakeDurationMs(blockTileId, horizontalMove)
            if (ms > 0f) ms else PresentationBridge.DEFAULT_TILE_SHAKE_MS
        },
        audio = audio,
    )
    private val debug = RenderDebugOptions()

    private val camera = OrthographicCamera().apply {
        setToOrtho(true, renderer.worldWidth, renderer.worldHeight)
    }
    private val viewport = FitViewport(renderer.worldWidth, renderer.worldHeight, camera)
    private val touchWorld = Vector3()

    private val speeds = floatArrayOf(0.25f, 0.5f, 1f, 2f, 4f, 8f)
    private var speedIndex = 2 // 1x

    private var paused = false
    private var accumulatorMs = 0f
    private var animTimeSec = 0f
    private var draggingTimeline = false
    private val heldDirections = ArrayList<BotMoveDirection>(4)

    init {
        bridge.syncImmediate(driver.sim)
        audio.startMapBgm(driver.mapTemplate)
    }

    override fun resize(width: Int, height: Int) {
        val scale = snapScale(width, height, renderer.worldWidth, renderer.worldHeight)
        val scaledW = (renderer.worldWidth * scale).toInt()
        val scaledH = (renderer.worldHeight * scale).toInt()
        val offsetX = (width - scaledW) / 2
        val offsetY = (height - scaledH) / 2
        viewport.setScreenBounds(offsetX, offsetY, scaledW, scaledH)
        viewport.apply()
        camera.setToOrtho(true, renderer.worldWidth, renderer.worldHeight)
        camera.update()
    }

    override fun render(delta: Float) {
        val clampedDelta = delta.coerceAtMost(0.1f)
        animTimeSec += clampedDelta

        handleInput()
        handleTimelineDrag()
        audio.setBgmPaused(paused || draggingTimeline)

        val speed = speeds[speedIndex]
        val tickDt = driver.tickDtMs.toFloat()

        if (!paused && !draggingTimeline) {
            val scaledMs = clampedDelta * 1000f * speed
            accumulatorMs += scaledMs
            bridge.updateEffects(scaledMs)

            var steps = 0
            while (accumulatorMs >= tickDt && steps < MAX_STEPS_PER_FRAME) {
                if (!stepForward()) {
                    accumulatorMs = 0f
                    break
                }
                accumulatorMs -= tickDt
                steps++
            }
            if (steps >= MAX_STEPS_PER_FRAME) {
                accumulatorMs = 0f
            }
        }

        val alpha = if (paused || draggingTimeline) 1f else (accumulatorMs / tickDt).coerceIn(0f, 1f)
        viewport.apply()
        renderer.render(
            camera = camera,
            driver = driver,
            bridge = bridge,
            sprites = sprites,
            alpha = alpha,
            paused = paused,
            playbackSpeed = speed,
            debug = debug,
            animTimeSec = animTimeSec,
            muted = audio.muted,
        )
    }

    private fun stepForward(): Boolean {
        bridge.capturePreStep(driver.sim)
        val hasMore = driver.stepOneTick(bridge)
        bridge.capturePostStep(driver.sim)
        return hasMore
    }

    private fun seekTo(targetTick: Int) {
        driver.seekToTick(targetTick)
        bridge.syncImmediate(driver.sim)
        accumulatorMs = 0f
    }

    private fun handleInput() {
        if (Gdx.input.isKeyJustPressed(Input.Keys.ESCAPE)) {
            Gdx.app.exit()
            return
        }
        if (Gdx.input.isKeyJustPressed(Input.Keys.R)) {
            driver.reset()
            bridge.syncImmediate(driver.sim)
            accumulatorMs = 0f
            paused = false
            heldDirections.clear()
            audio.setBgmPaused(false)
            audio.restartBgm()
        }
        if (Gdx.input.isKeyJustPressed(Input.Keys.M)) {
            audio.muted = !audio.muted
        }
        if (Gdx.input.isKeyJustPressed(Input.Keys.F1)) debug.showGrid = !debug.showGrid
        if (Gdx.input.isKeyJustPressed(Input.Keys.F2)) debug.showDangerMap = !debug.showDangerMap
        if (Gdx.input.isKeyJustPressed(Input.Keys.F3)) debug.showHitboxes = !debug.showHitboxes
        if (Gdx.input.isKeyJustPressed(Input.Keys.F4)) debug.useRealSprites = !debug.useRealSprites

        val localDriver = driver as? LocalPlayDriver
        if (localDriver != null) {
            handleLocalPlayInput(localDriver)
            return
        }

        if (Gdx.input.isKeyJustPressed(Input.Keys.SPACE)) {
            paused = !paused
        }
        if (Gdx.input.isKeyJustPressed(Input.Keys.LEFT_BRACKET)) {
            speedIndex = (speedIndex - 1).coerceAtLeast(0)
        }
        if (Gdx.input.isKeyJustPressed(Input.Keys.RIGHT_BRACKET)) {
            speedIndex = (speedIndex + 1).coerceAtMost(speeds.lastIndex)
        }
        if (Gdx.input.isKeyJustPressed(Input.Keys.PERIOD) || Gdx.input.isKeyJustPressed(Input.Keys.RIGHT)) {
            paused = true
            stepForward()
            bridge.updateEffects(driver.tickDtMs.toFloat())
            accumulatorMs = 0f
        }
        if (driver.isSeekable &&
            (Gdx.input.isKeyJustPressed(Input.Keys.COMMA) || Gdx.input.isKeyJustPressed(Input.Keys.LEFT))
        ) {
            paused = true
            seekTo((driver.currentTick - 1).coerceAtLeast(0))
        }
    }

    private fun handleLocalPlayInput(localDriver: LocalPlayDriver) {
        if (Gdx.input.isKeyJustPressed(Input.Keys.P)) {
            paused = !paused
        }
        if (paused) {
            localDriver.setMoveDirection(BotMoveDirection.NONE)
            localDriver.setPlaceBombHeld(false)
            return
        }

        // 方向键 / WASD：后按优先栈，转弯时无需先松开原方向键
        updateHeldDirection(BotMoveDirection.LEFT, Input.Keys.LEFT, Input.Keys.A)
        updateHeldDirection(BotMoveDirection.RIGHT, Input.Keys.RIGHT, Input.Keys.D)
        updateHeldDirection(BotMoveDirection.UP, Input.Keys.UP, Input.Keys.W)
        updateHeldDirection(BotMoveDirection.DOWN, Input.Keys.DOWN, Input.Keys.S)
        val activeDir = heldDirections.lastOrNull() ?: BotMoveDirection.NONE
        localDriver.setMoveDirection(activeDir)

        val placeBombHeld = Gdx.input.isKeyPressed(Input.Keys.SPACE) ||
            Gdx.input.isKeyPressed(Input.Keys.Z) ||
            Gdx.input.isKeyPressed(Input.Keys.J)
        localDriver.setPlaceBombHeld(placeBombHeld)
        if (Gdx.input.isKeyJustPressed(Input.Keys.SPACE) ||
            Gdx.input.isKeyJustPressed(Input.Keys.Z) ||
            Gdx.input.isKeyJustPressed(Input.Keys.J)
        ) {
            localDriver.queuePlaceBomb()
        }
        if (Gdx.input.isKeyJustPressed(Input.Keys.CONTROL_LEFT) ||
            Gdx.input.isKeyJustPressed(Input.Keys.CONTROL_RIGHT) ||
            Gdx.input.isKeyJustPressed(Input.Keys.SHIFT_LEFT) ||
            Gdx.input.isKeyJustPressed(Input.Keys.X) ||
            Gdx.input.isKeyJustPressed(Input.Keys.K)
        ) {
            localDriver.queueUseActiveItem(activeDir)
        }
    }

    private fun updateHeldDirection(dir: BotMoveDirection, primaryKey: Int, secondaryKey: Int) {
        val pressed = Gdx.input.isKeyPressed(primaryKey) || Gdx.input.isKeyPressed(secondaryKey)
        val justPressed = Gdx.input.isKeyJustPressed(primaryKey) || Gdx.input.isKeyJustPressed(secondaryKey)
        if (!pressed) {
            heldDirections.remove(dir)
        } else if (justPressed || dir !in heldDirections) {
            heldDirections.remove(dir)
            heldDirections.add(dir)
        }
    }

    private fun handleTimelineDrag() {
        if (!driver.isSeekable) return
        val total = driver.totalTicks ?: return
        if (total <= 0) return

        val rect = renderer.timelineRect
        if (Gdx.input.isTouched) {
            touchWorld.set(Gdx.input.x.toFloat(), Gdx.input.y.toFloat(), 0f)
            viewport.unproject(touchWorld)
            val inHitArea = touchWorld.x in (rect.x - 4f)..(rect.x + rect.width + 4f) &&
                touchWorld.y in (rect.y - 8f)..(rect.y + rect.height + 8f)
            if (Gdx.input.justTouched() && inHitArea) {
                draggingTimeline = true
            }
            if (draggingTimeline) {
                val ratio = ((touchWorld.x - rect.x) / rect.width).coerceIn(0f, 1f)
                seekTo((ratio * total).toInt())
            }
        } else {
            draggingTimeline = false
        }
    }

    override fun dispose() {
        audio.dispose()
        renderer.dispose()
        sprites.dispose()
    }

    companion object {
        private const val MAX_STEPS_PER_FRAME = 16
        val ALLOWED_SCALES: FloatArray = floatArrayOf(1f, 1.5f, 2f, 2.5f)

        /**
         * 将窗口尺寸吸附到允许的离散渲染倍率（1x / 1.5x / 2x / 2.5x），
         * 取能完整放进当前窗口的最大倍率；窗口小于 1x 时回退到 1x。
         */
        fun snapScale(
            windowWidth: Int,
            windowHeight: Int,
            worldWidth: Float,
            worldHeight: Float,
        ): Float {
            return ALLOWED_SCALES.lastOrNull { scale ->
                worldWidth * scale <= windowWidth && worldHeight * scale <= windowHeight
            } ?: ALLOWED_SCALES.first()
        }
    }
}
