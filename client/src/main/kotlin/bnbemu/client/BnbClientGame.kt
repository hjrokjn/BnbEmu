package bnbemu.client

import bnbemu.client.assets.NexonBinSpriteRepository
import bnbemu.client.audio.GdxBattleAudio
import bnbemu.client.driver.BattleDriver
import bnbemu.client.driver.DuelReplayDriver
import bnbemu.client.driver.LocalPlayDriver
import bnbemu.client.screen.BattleScreen
import com.badlogic.gdx.Game
import java.io.File

sealed interface ClientLaunchMode {
    data class LocalPlay(
        val mapName: String = LocalPlayDriver.DEFAULT_MAP_NAME,
        val botCount: Int = LocalPlayDriver.DEFAULT_BOT_COUNT,
        val botBrainId: String = LocalPlayDriver.DEFAULT_BOT_BRAIN_ID,
        val seed: Int? = null,
    ) : ClientLaunchMode

    data class Replay(
        val replayFile: File,
    ) : ClientLaunchMode
}

/**
 * LibGDX 客户端主入口（默认启用原版 `.bin` 精灵解码仓库，F4 可随时切换占位渲染）。
 */
class BnbClientGame(
    private val launchMode: ClientLaunchMode,
) : Game() {

    constructor(replayFile: File) : this(ClientLaunchMode.Replay(replayFile))

    override fun create() {
        val driver: BattleDriver = when (launchMode) {
            is ClientLaunchMode.LocalPlay -> LocalPlayDriver(
                mapName = launchMode.mapName,
                botCount = launchMode.botCount,
                botBrainId = launchMode.botBrainId,
                fixedSeed = launchMode.seed,
            )
            is ClientLaunchMode.Replay -> DuelReplayDriver.fromFile(launchMode.replayFile)
        }
        val sprites = NexonBinSpriteRepository()
        val audio = GdxBattleAudio()
        setScreen(BattleScreen(driver = driver, sprites = sprites, audio = audio))
    }

    override fun dispose() {
        screen?.dispose()
        super.dispose()
    }
}
