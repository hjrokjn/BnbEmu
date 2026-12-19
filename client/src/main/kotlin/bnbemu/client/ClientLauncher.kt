package bnbemu.client

import bnbemu.client.driver.LocalPlayDriver
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import java.awt.GraphicsEnvironment
import java.io.File

private const val BASE_WINDOW_WIDTH = 800
private const val BASE_WINDOW_HEIGHT = 600

fun main(args: Array<String>) {
    val mode = parseLaunchMode(args)
    val title = when (mode) {
        is ClientLaunchMode.LocalPlay ->
            "BnB Client - Local Play (${mode.mapName} 1v${mode.botCount} ${mode.botBrainId})"
        is ClientLaunchMode.Replay ->
            "BnB Client - Replay (${mode.replayFile.name})"
    }

    val dpiScale = detectSystemDpiScale()
    val initialScale = if (dpiScale in 1.7..2.1) 2 else 1
    val windowWidth = BASE_WINDOW_WIDTH * initialScale
    val windowHeight = BASE_WINDOW_HEIGHT * initialScale

    val config = Lwjgl3ApplicationConfiguration().apply {
        setTitle(title)
        setWindowedMode(windowWidth, windowHeight)
        useVsync(true)
        setForegroundFPS(60)
    }
    Lwjgl3Application(BnbClientGame(mode), config)
}

/**
 * 读取主显示器的系统 DPI 缩放倍率；在无图形环境或异常时回退为 1.0。
 */
private fun detectSystemDpiScale(): Double = runCatching {
    val transform = GraphicsEnvironment
        .getLocalGraphicsEnvironment()
        .defaultScreenDevice
        .defaultConfiguration
        .defaultTransform
    maxOf(transform.scaleX, transform.scaleY)
}.getOrDefault(1.0)

private fun parseLaunchMode(args: Array<String>): ClientLaunchMode {
    var replayPath: String? = null
    var forcePlay = false
    var mapName = LocalPlayDriver.DEFAULT_MAP_NAME
    var botCount = LocalPlayDriver.DEFAULT_BOT_COUNT
    var botBrainId = LocalPlayDriver.DEFAULT_BOT_BRAIN_ID
    var seed: Int? = null

    var i = 0
    while (i < args.size) {
        val arg = args[i]
        when {
            arg == "--play" -> forcePlay = true
            arg == "--replay" && i + 1 < args.size -> {
                replayPath = args[++i]
            }
            arg.startsWith("--replay=") -> {
                replayPath = arg.substringAfter('=')
            }
            arg == "--map" && i + 1 < args.size -> {
                mapName = args[++i]
            }
            arg.startsWith("--map=") -> {
                mapName = arg.substringAfter('=')
            }
            arg == "--bots" && i + 1 < args.size -> {
                botCount = args[++i].toIntOrNull() ?: botCount
            }
            arg.startsWith("--bots=") -> {
                botCount = arg.substringAfter('=').toIntOrNull() ?: botCount
            }
            arg == "--brain" && i + 1 < args.size -> {
                botBrainId = args[++i]
            }
            arg.startsWith("--brain=") -> {
                botBrainId = arg.substringAfter('=')
            }
            arg == "--seed" && i + 1 < args.size -> {
                seed = args[++i].toIntOrNull()
            }
            arg.startsWith("--seed=") -> {
                seed = arg.substringAfter('=').toIntOrNull()
            }
            !arg.startsWith("-") && replayPath == null -> {
                replayPath = arg
            }
        }
        i++
    }

    if (!forcePlay && replayPath != null) {
        return ClientLaunchMode.Replay(resolveReplayFile(replayPath))
    }
    return ClientLaunchMode.LocalPlay(
        mapName = mapName,
        botCount = botCount,
        botBrainId = botBrainId,
        seed = seed,
    )
}

private fun resolveReplayFile(path: String): File {
    val direct = File(path)
    if (direct.isFile) return direct
    val parent = File("..", path)
    if (parent.isFile) return parent
    error(
        "找不到回放文件 '$path'（已尝试: ${direct.absolutePath}, ${parent.absolutePath}）。" +
            "请在项目根目录执行: mvn -f client/pom.xml compile exec:java -Dexec.args=\"--replay logs/duel-p14-r3.json\""
    )
}
