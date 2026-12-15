package bnbemu.client

import bnbemu.client.assets.NexonBinSpriteRepository
import bnbemu.client.driver.DuelReplayDriver
import bnbemu.client.screen.BattleScreen
import com.badlogic.gdx.Game
import java.io.File

/**
 * LibGDX 客户端主入口（默认启用原版 `.bin` 精灵解码仓库，F4 可随时切换占位渲染）。
 */
class BnbClientGame(
    private val replayFile: File,
) : Game() {

    override fun create() {
        val driver = DuelReplayDriver.fromFile(replayFile)
        val sprites = NexonBinSpriteRepository()
        setScreen(BattleScreen(driver = driver, sprites = sprites))
    }

    override fun dispose() {
        screen?.dispose()
        super.dispose()
    }
}
