package bnbemu.client

import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import java.io.File

private const val DEFAULT_REPLAY_PATH = "logs/neon-p14.json"

fun main(args: Array<String>) {
    val replayPath = parseReplayArg(args) ?: DEFAULT_REPLAY_PATH
    val replayFile = resolveReplayFile(replayPath)

    val config = Lwjgl3ApplicationConfiguration().apply {
        setTitle("BnB Client - ${replayFile.name}")
        setWindowedMode(960, 720)
        useVsync(true)
        setForegroundFPS(60)
    }
    Lwjgl3Application(BnbClientGame(replayFile), config)
}

private fun parseReplayArg(args: Array<String>): String? {
    for (i in args.indices) {
        if (args[i] == "--replay" && i + 1 < args.size) {
            return args[i + 1]
        }
        if (args[i].startsWith("--replay=")) {
            return args[i].substringAfter('=')
        }
    }
    return args.firstOrNull { !it.startsWith("-") }
}

private fun resolveReplayFile(path: String): File {
    val direct = File(path)
    if (direct.isFile) return direct
    val parent = File("..", path)
    if (parent.isFile) return parent
    error(
        "找不到回放文件 '$path'（已尝试: ${direct.absolutePath}, ${parent.absolutePath}）。" +
            "请在项目根目录执行: mvn -f client/pom.xml compile exec:java"
    )
}
