package bnbemu.client.audio

import bnbemu.client.assets.NexonBinSpriteRepository
import bnbemu.data.MapTemplate
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.audio.Music
import com.badlogic.gdx.audio.Sound
import com.badlogic.gdx.files.FileHandle
import com.badlogic.gdx.utils.BufferUtils
import com.badlogic.gdx.utils.Disposable
import org.lwjgl.stb.STBVorbis
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.libc.LibCStdlib
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 模拟客户端音频接口（BGM + 高实时性局内音效）。
 */
interface BattleAudio : Disposable {
    var muted: Boolean
    fun startMapBgm(mapTemplate: MapTemplate)
    fun setBgmPaused(paused: Boolean)
    fun restartBgm()
    fun playBombPlace()
    fun playBombExplode(multi: Boolean = false)
    fun playBombKick() = Unit
    fun playTankFire() = Unit
    fun playTankMove() = Unit
    fun playTankRide() = Unit
    fun playItemPick(isCoin: Boolean = false)
    fun playActorTrapped()
    fun playActorDied()
    fun playActorReleased() = Unit
    fun playNeedleUse() = Unit
    fun playDartThrow() = Unit
    fun playTileShake(isTent: Boolean = false) = Unit
}

/**
 * 无头测试与降级环境使用的空音频实现。
 */
object NoOpBattleAudio : BattleAudio {
    override var muted: Boolean = false
    override fun startMapBgm(mapTemplate: MapTemplate) = Unit
    override fun setBgmPaused(paused: Boolean) = Unit
    override fun restartBgm() = Unit
    override fun playBombPlace() = Unit
    override fun playBombExplode(multi: Boolean) = Unit
    override fun playBombKick() = Unit
    override fun playTankFire() = Unit
    override fun playTankMove() = Unit
    override fun playTankRide() = Unit
    override fun playItemPick(isCoin: Boolean) = Unit
    override fun playActorTrapped() = Unit
    override fun playActorDied() = Unit
    override fun playActorReleased() = Unit
    override fun playNeedleUse() = Unit
    override fun playDartThrow() = Unit
    override fun playTileShake(isTent: Boolean) = Unit
    override fun dispose() = Unit
}

/**
 * 原版 `resource/fx/MP3/<name>.bin` 与 `resource/fx/Wave/<name>.bin` 均为标准 Ogg Vorbis 音频流；
 * 通过将扩展名伪装为 `.ogg`，让 LibGDX `OpenALAudio` 直接零拷贝走 `Ogg.Music` / `Ogg.Sound` 解码，
 * 无需落地临时文件。
 */
internal class OggAliasedFileHandle(file: File) : FileHandle(file) {
    override fun extension(): String = "ogg"
    override fun name(): String = "${file.nameWithoutExtension}.ogg"
}

/**
 * 内存 WAV 字节句柄，供 `Gdx.audio.newSound` 直接加载已上混为双声道并归一化的短音效 PCM。
 */
internal class InMemoryWavFileHandle(
    private val label: String,
    private val wavBytes: ByteArray,
) : FileHandle(label) {
    override fun extension(): String = "wav"
    override fun name(): String = "$label.wav"
    override fun read(): InputStream = ByteArrayInputStream(wavBytes)
    override fun readBytes(): ByteArray = wavBytes
    override fun length(): Long = wavBytes.size.toLong()
}

/**
 * 单实例播放冷却闸门（对齐原版 CA.exe `sub_76B420(this, soundId, a3=1, 0)` + EOS 回调 `sub_76ADD0` 语义）：
 * 同一音效在自身完整播放时长内再次触发时直接忽略，待当前实例播毕后才允许下一次播放。
 */
internal class SfxCooldownGate(
    val cooldownNs: Long,
    private val clockNs: () -> Long = System::nanoTime,
) {
    private var lastPlayedNs: Long = Long.MIN_VALUE

    fun tryAcquire(): Boolean {
        val now = clockNs()
        if (lastPlayedNs != Long.MIN_VALUE && now - lastPlayedNs < cooldownNs) {
            return false
        }
        lastPlayedNs = now
        return true
    }

    fun reset() {
        lastPlayedNs = Long.MIN_VALUE
    }
}

/**
 * 基于 LibGDX OpenAL 的客户端音频管理器：
 * - 初始化时将高频短音效全量预解码到 OpenAL 内存缓冲区，保证放泡 / 爆炸 / 吃道具毫秒级响应；
 * - 原版 `Wave/<name>.bin` 均为单声道且峰值偏低（-3~-5 dB），直接以单声道交给 LibGDX OpenAL 时会被
 *   `AL_POSITION=(0,0,+1)` 触发 3D/HRTF 后方衰减导致音量极小；预加载时先上混为双声道（Stereo16）
 *   并做峰值安全归一化，使其绕过 3D 衰减、与双声道 BGM 响度平衡；
 * - 地图 BGM 通过 `Ogg.Music` 流式循环播放，并与暂停 / 重开 / 静音状态联动；
 * - 坦克发射（`Itm_TankFire`）与踢泡/炮泡滑行（`Cha_KickBomb`）对齐原版 `sub_76B420` 单实例播毕冷却
 *   （按解码后音频实际时长抑制重入，分别约 449ms / 380ms），按住连发时自然呈现发射与踢泡交替节奏；
 * - 其余短音效内置极短防叠加窗口（25ms），避免连环爆炸或倍速回放时同帧多音叠放爆音。
 */
class GdxBattleAudio(
    private val fxRoot: File = NexonBinSpriteRepository.resolveFxRoot(),
    private val clockNs: () -> Long = System::nanoTime,
) : BattleAudio {

    private data class LoadedSound(
        val sound: Sound,
        val durationNs: Long,
    )

    private val sfxBombPlace: Sound? = preloadSound("Wave/Cha_BombIgnite.bin")
    private val sfxBombExplode: Sound? = preloadSound("Wave/Cha_BombExplode.bin")
    private val sfxBombExplodeMulti: Sound? = preloadSound("Wave/Cha_BombExplodeMulti.bin")
    private val sfxBombKick: LoadedSound? = preloadSoundWithDuration("Wave/Cha_KickBomb.bin", DEFAULT_KICK_COOLDOWN_NS)
    private val sfxTankFire: LoadedSound? = preloadSoundWithDuration("Wave/Itm_TankFire.bin", DEFAULT_TANK_FIRE_COOLDOWN_NS)
    private val sfxTankMove: LoadedSound? = preloadSoundWithDuration("Wave/Itm_TankMove.bin", DEFAULT_TANK_MOVE_COOLDOWN_NS)
    private val sfxTankRide: LoadedSound? = preloadSoundWithDuration("Wave/Itm_TankRide.bin", DEFAULT_TANK_RIDE_COOLDOWN_NS)
    private val sfxItemPick: Sound? = preloadSound("Wave/Itm_ItemEaten.bin")
    private val sfxCoinPick: Sound? = preloadSound("Wave/Itm_TakeCoin.bin")
    private val sfxActorTrapped: Sound? = preloadSound("Wave/Cha_LockedIn.bin")
    private val sfxActorDied: Sound? = preloadSound("Wave/Cha_Die.bin")
    private val sfxActorReleased: Sound? = preloadSound("Wave/Cha_Release.bin")
    private val sfxNeedleUse: Sound? = preloadSound("Wave/Itm_Niddle.bin")
    private val sfxDartThrow: Sound? = preloadSound("Wave/Itm_ThrowDart.bin")
    private val sfxHerbShake: Sound? = preloadSound("Wave/Obj_Herb.bin")
    private val sfxTentShake: Sound? = preloadSound("Wave/Obj_Tent.bin")

    private var bgm: Music? = null
    private var bgmPaused: Boolean = false

    private val kickGate = SfxCooldownGate(sfxBombKick?.durationNs ?: DEFAULT_KICK_COOLDOWN_NS, clockNs)
    private val tankFireGate = SfxCooldownGate(sfxTankFire?.durationNs ?: DEFAULT_TANK_FIRE_COOLDOWN_NS, clockNs)
    private val tankMoveGate = SfxCooldownGate(sfxTankMove?.durationNs ?: DEFAULT_TANK_MOVE_COOLDOWN_NS, clockNs)
    private val tankRideGate = SfxCooldownGate(sfxTankRide?.durationNs ?: DEFAULT_TANK_RIDE_COOLDOWN_NS, clockNs)

    private var lastPlaceNs: Long = 0L
    private var lastExplodeNs: Long = 0L
    private var lastItemNs: Long = 0L
    private var lastTrappedNs: Long = 0L
    private var lastDiedNs: Long = 0L
    private var lastReleasedNs: Long = 0L
    private var lastNeedleNs: Long = 0L
    private var lastDartNs: Long = 0L
    private var lastTileShakeNs: Long = 0L

    override var muted: Boolean = false
        set(value) {
            field = value
            bgm?.volume = if (value) 0f else BGM_VOLUME
        }

    override fun startMapBgm(mapTemplate: MapTemplate) {
        stopAndDisposeBgm()
        val audio = Gdx.audio ?: return
        val bgmFile = MapBgmResolver.resolveBgmFile(mapTemplate, fxRoot) ?: return
        val music = runCatching { audio.newMusic(OggAliasedFileHandle(bgmFile)) }.getOrNull() ?: return
        music.isLooping = true
        music.volume = if (muted) 0f else BGM_VOLUME
        bgm = music
        if (!bgmPaused) {
            runCatching { music.play() }
        }
    }

    override fun setBgmPaused(paused: Boolean) {
        if (bgmPaused == paused) return
        bgmPaused = paused
        val music = bgm ?: return
        runCatching {
            if (paused) {
                if (music.isPlaying) music.pause()
            } else {
                if (!music.isPlaying) music.play()
            }
        }
    }

    override fun restartBgm() {
        val music = bgm ?: return
        runCatching {
            music.stop()
            music.volume = if (muted) 0f else BGM_VOLUME
            if (!bgmPaused) {
                music.play()
            }
        }
    }

    override fun playBombPlace() {
        if (muted) return
        val sound = sfxBombPlace ?: return
        val now = System.nanoTime()
        if (now - lastPlaceNs < SFX_BURST_GUARD_NS) return
        lastPlaceNs = now
        sound.play(SFX_VOLUME)
    }

    override fun playBombExplode(multi: Boolean) {
        if (muted) return
        val sound = (if (multi) sfxBombExplodeMulti else sfxBombExplode) ?: sfxBombExplode ?: return
        val now = System.nanoTime()
        if (now - lastExplodeNs < SFX_BURST_GUARD_NS) return
        lastExplodeNs = now
        sound.play(SFX_VOLUME)
    }

    override fun playBombKick() {
        if (muted) return
        val sound = sfxBombKick?.sound ?: return
        if (!kickGate.tryAcquire()) return
        sound.play(SFX_VOLUME)
    }

    override fun playTankFire() {
        if (muted) return
        val sound = sfxTankFire?.sound ?: return
        if (!tankFireGate.tryAcquire()) return
        sound.play(TANK_FIRE_VOLUME)
    }

    override fun playTankMove() {
        if (muted) return
        val sound = sfxTankMove?.sound ?: return
        if (!tankMoveGate.tryAcquire()) return
        sound.play(SFX_VOLUME)
    }

    override fun playTankRide() {
        if (muted) return
        val sound = sfxTankRide?.sound ?: return
        if (!tankRideGate.tryAcquire()) return
        sound.play(SFX_VOLUME)
    }

    override fun playItemPick(isCoin: Boolean) {
        if (muted) return
        val sound = (if (isCoin) sfxCoinPick else sfxItemPick) ?: sfxItemPick ?: return
        val now = System.nanoTime()
        if (now - lastItemNs < SFX_BURST_GUARD_NS) return
        lastItemNs = now
        sound.play(SFX_VOLUME)
    }

    override fun playActorTrapped() {
        if (muted) return
        val sound = sfxActorTrapped ?: return
        val now = System.nanoTime()
        if (now - lastTrappedNs < SFX_BURST_GUARD_NS) return
        lastTrappedNs = now
        sound.play(SFX_VOLUME)
    }

    override fun playActorDied() {
        if (muted) return
        val sound = sfxActorDied ?: return
        val now = System.nanoTime()
        if (now - lastDiedNs < SFX_BURST_GUARD_NS) return
        lastDiedNs = now
        sound.play(SFX_VOLUME)
    }

    override fun playActorReleased() {
        if (muted) return
        val sound = sfxActorReleased ?: return
        val now = System.nanoTime()
        if (now - lastReleasedNs < SFX_BURST_GUARD_NS) return
        lastReleasedNs = now
        sound.play(SFX_VOLUME)
    }

    override fun playNeedleUse() {
        if (muted) return
        val sound = sfxNeedleUse ?: return
        val now = System.nanoTime()
        if (now - lastNeedleNs < SFX_BURST_GUARD_NS) return
        lastNeedleNs = now
        sound.play(SFX_VOLUME)
    }

    override fun playDartThrow() {
        if (muted) return
        val sound = sfxDartThrow ?: return
        val now = System.nanoTime()
        if (now - lastDartNs < SFX_BURST_GUARD_NS) return
        lastDartNs = now
        sound.play(SFX_VOLUME)
    }

    override fun playTileShake(isTent: Boolean) {
        if (muted) return
        val sound = (if (isTent) sfxTentShake else sfxHerbShake) ?: sfxHerbShake ?: return
        val now = System.nanoTime()
        if (now - lastTileShakeNs < SFX_BURST_GUARD_NS) return
        lastTileShakeNs = now
        sound.play(SFX_VOLUME)
    }

    override fun dispose() {
        stopAndDisposeBgm()
        runCatching { sfxBombPlace?.dispose() }
        runCatching { sfxBombExplode?.dispose() }
        runCatching { sfxBombExplodeMulti?.dispose() }
        runCatching { sfxBombKick?.sound?.dispose() }
        runCatching { sfxTankFire?.sound?.dispose() }
        runCatching { sfxTankMove?.sound?.dispose() }
        runCatching { sfxTankRide?.sound?.dispose() }
        runCatching { sfxItemPick?.dispose() }
        runCatching { sfxCoinPick?.dispose() }
        runCatching { sfxActorTrapped?.dispose() }
        runCatching { sfxActorDied?.dispose() }
        runCatching { sfxActorReleased?.dispose() }
        runCatching { sfxNeedleUse?.dispose() }
        runCatching { sfxDartThrow?.dispose() }
        runCatching { sfxHerbShake?.dispose() }
        runCatching { sfxTentShake?.dispose() }
    }

    private fun stopAndDisposeBgm() {
        val current = bgm ?: return
        bgm = null
        runCatching {
            current.stop()
            current.dispose()
        }
    }

    private fun preloadSound(relativePath: String): Sound? =
        preloadSoundWithDuration(relativePath, SFX_BURST_GUARD_NS)?.sound

    private fun preloadSoundWithDuration(relativePath: String, fallbackDurationNs: Long): LoadedSound? {
        val audio = Gdx.audio ?: return null
        val file = File(fxRoot, relativePath)
        if (!file.isFile) return null
        val stereoWav = runCatching { decodeOggToStereoWav(file.readBytes()) }.getOrNull()
        if (stereoWav != null) {
            val durationNs = wavDurationNs(stereoWav).takeIf { it > 0L } ?: fallbackDurationNs
            val handle = InMemoryWavFileHandle(file.nameWithoutExtension, stereoWav)
            runCatching { audio.newSound(handle) }.getOrNull()?.let { return LoadedSound(it, durationNs) }
        }
        val fallbackSound = runCatching { audio.newSound(OggAliasedFileHandle(file)) }.getOrNull() ?: return null
        return LoadedSound(fallbackSound, fallbackDurationNs)
    }

    companion object {
        private const val BGM_VOLUME = 0.32f
        private const val SFX_VOLUME = 0.2f
        /** `Itm_TankFire` 能量集中在 <250Hz 低频且易被 90ms 后的 `Cha_KickBomb` 掩蔽，单独提升 1.5x（约 +3.5 dB）补偿听感响度。 */
        private const val TANK_FIRE_VOLUME = SFX_VOLUME * 1.5f
        private const val SFX_TARGET_PEAK = 30_500f // ~-0.6 dBFS，避免削波同时保证清晰度
        private const val SFX_MAX_GAIN = 2.5f
        private const val SFX_BURST_GUARD_NS = 25_000_000L // 25ms 同帧防爆音保护
        /** `Wave/Cha_KickBomb.bin` 兜底冷却时长（原版 Ogg 实测 ~379.5ms，对齐 `sub_76B420` 单实例播毕冷却）。 */
        internal const val DEFAULT_KICK_COOLDOWN_NS = 380_000_000L
        /** `Wave/Itm_TankFire.bin` 兜底冷却时长（原版 Ogg 实测 ~449.4ms，对齐 `sub_76B420` 单实例播毕冷却）。 */
        internal const val DEFAULT_TANK_FIRE_COOLDOWN_NS = 450_000_000L
        /** `Wave/Itm_TankMove.bin` 兜底冷却时长（原版 Ogg 实测 ~710.4ms，对齐 `sub_76B420` 单实例播毕冷却）。 */
        internal const val DEFAULT_TANK_MOVE_COOLDOWN_NS = 710_000_000L
        /** `Wave/Itm_TankRide.bin` 兜底冷却时长（原版 Ogg 实测 ~491.2ms，对齐 `sub_76B420` 单实例播毕冷却）。 */
        internal const val DEFAULT_TANK_RIDE_COOLDOWN_NS = 491_000_000L

        /** 从标准 44 字节 RIFF/WAVE PCM 字节数组中计算音频实际时长（纳秒）。 */
        internal fun wavDurationNs(wavBytes: ByteArray): Long {
            if (wavBytes.size < 44) return 0L
            val bb = ByteBuffer.wrap(wavBytes).order(ByteOrder.LITTLE_ENDIAN)
            val byteRate = bb.getInt(28)
            val dataSize = bb.getInt(40)
            if (byteRate <= 0 || dataSize <= 0) return 0L
            return (dataSize.toLong() * 1_000_000_000L) / byteRate.toLong()
        }

        /**
         * 将 Ogg Vorbis 字节流解码为双声道 16-bit PCM WAV（单声道自动复制到左右声道并做峰值安全归一化），
         * 避免 OpenAL 将单声道短音效纳入 3D/HRTF 后方衰减。
         */
        internal fun decodeOggToStereoWav(oggBytes: ByteArray): ByteArray? {
            if (oggBytes.isEmpty()) return null
            val oggBuf = BufferUtils.newByteBuffer(oggBytes.size)
            oggBuf.put(oggBytes)
            oggBuf.flip()

            MemoryStack.stackPush().use { stack ->
                val channelsBuf = stack.mallocInt(1)
                val sampleRateBuf = stack.mallocInt(1)
                val pcm = STBVorbis.stb_vorbis_decode_memory(oggBuf, channelsBuf, sampleRateBuf) ?: return null
                try {
                    val srcChannels = channelsBuf.get(0)
                    val sampleRate = sampleRateBuf.get(0)
                    if (srcChannels <= 0 || sampleRate <= 0) return null
                    val totalSrcSamples = pcm.limit()
                    val frameCount = totalSrcSamples / srcChannels
                    if (frameCount <= 0) return null

                    var peak = 0
                    for (i in 0 until totalSrcSamples) {
                        val v = abs(pcm.get(i).toInt())
                        if (v > peak) peak = v
                    }
                    val gain = if (peak > 0) {
                        (SFX_TARGET_PEAK / peak.toFloat()).coerceIn(1.0f, SFX_MAX_GAIN)
                    } else {
                        1.0f
                    }

                    val outChannels = 2
                    val dataSize = frameCount * outChannels * 2
                    val out = ByteArray(44 + dataSize)
                    val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)

                    // 标准 44 字节 RIFF/WAVE PCM 头
                    bb.put('R'.code.toByte()).put('I'.code.toByte()).put('F'.code.toByte()).put('F'.code.toByte())
                    bb.putInt(36 + dataSize)
                    bb.put('W'.code.toByte()).put('A'.code.toByte()).put('V'.code.toByte()).put('E'.code.toByte())
                    bb.put('f'.code.toByte()).put('m'.code.toByte()).put('t'.code.toByte()).put(' '.code.toByte())
                    bb.putInt(16) // PCM fmt chunk size
                    bb.putShort(1) // PCM format
                    bb.putShort(outChannels.toShort())
                    bb.putInt(sampleRate)
                    bb.putInt(sampleRate * outChannels * 2)
                    bb.putShort((outChannels * 2).toShort())
                    bb.putShort(16)
                    bb.put('d'.code.toByte()).put('a'.code.toByte()).put('t'.code.toByte()).put('a'.code.toByte())
                    bb.putInt(dataSize)

                    if (srcChannels == 1) {
                        for (i in 0 until frameCount) {
                            val s = (pcm.get(i) * gain).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                            bb.putShort(s)
                            bb.putShort(s)
                        }
                    } else {
                        for (i in 0 until frameCount) {
                            val base = i * srcChannels
                            val l = (pcm.get(base) * gain).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                            val r = (pcm.get(base + 1) * gain).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                            bb.putShort(l)
                            bb.putShort(r)
                        }
                    }
                    return out
                } finally {
                    LibCStdlib.free(pcm)
                }
            }
        }
    }
}
