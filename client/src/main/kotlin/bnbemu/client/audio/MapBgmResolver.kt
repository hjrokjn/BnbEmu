package bnbemu.client.audio

import bnbemu.client.assets.NexonBinSpriteRepository
import bnbemu.data.FxdynMapInfo
import bnbemu.data.MapTemplate
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * 按原版 `CA.exe` 规则解析当前地图对应的背景音乐（`resource/fx/MP3/<name>.bin`，实际内容为 Ogg Vorbis）：
 * 1. 地图 `.bin` 尾部 `<mapscriptoption bgm="Mp3/..." />` 显式覆盖（怪物图 / 奖励图等）；
 * 2. `fxdynmapinfo.json`（`CDynamicMapMan`）中该地图条目的 `stage` 字段；
 * 3. `MapTemplate.themeName` 派生回退（兼容 `Ex*` 与 `Retro*N` 命名变体）。
 */
object MapBgmResolver {

    private val bgmAttrRegex = Regex("""bgm\s*=\s*"([^"]+)"""", RegexOption.IGNORE_CASE)

    fun resolveBgmFile(
        mapTemplate: MapTemplate,
        fxRoot: File = NexonBinSpriteRepository.resolveFxRoot(),
    ): File? {
        val mp3Dir = File(fxRoot, "MP3")
        if (!mp3Dir.isDirectory) return null

        // 1. 地图脚本显式 bgm 属性（最高优先级，对齐 CA.exe mapscriptoption）
        extractMapScriptBgm(mapTemplate.name, fxRoot)?.let { raw ->
            val stem = normalizeBgmStem(raw)
            if (stem != null) {
                findMp3CaseInsensitive(mp3Dir, stem)?.let { return it }
            }
        }

        // 2. fxdynmapinfo.json 的 stage 字段（权威地图 -> BGM 映射）
        val dynStage = FxdynMapInfo.records
            .firstOrNull { it.name.equals(mapTemplate.name, ignoreCase = true) }
            ?.stage
        normalizeBgmStem(dynStage)?.let { stem ->
            findMp3CaseInsensitive(mp3Dir, stem)?.let { return it }
        }

        // 3. 按主题名回退（Theme/Patrit -> Patrit.bin；ExPatrit -> Patrit.bin；RetroPatritN -> RetroPatrit.bin）
        val theme = mapTemplate.themeName?.removePrefix("Theme/")
        if (!theme.isNullOrBlank()) {
            val candidates = buildList {
                add(theme)
                if (theme.startsWith("Ex", ignoreCase = true) && theme.length > 2) {
                    add(theme.substring(2))
                }
                if (theme.endsWith("N") && theme.length > 1) {
                    add(theme.dropLast(1))
                }
            }
            for (cand in candidates) {
                findMp3CaseInsensitive(mp3Dir, cand)?.let { return it }
            }
        }

        return null
    }

    internal fun extractMapScriptBgm(mapName: String, fxRoot: File): String? {
        val mapFile = File(fxRoot, "Map/$mapName.bin")
        if (!mapFile.isFile) return null
        return runCatching {
            val bytes = mapFile.readBytes()
            val text = String(bytes, StandardCharsets.ISO_8859_1)
            val scriptIdx = text.indexOf("<mapscript", ignoreCase = true)
            if (scriptIdx < 0) return@runCatching null
            bgmAttrRegex.find(text, startIndex = scriptIdx)?.groupValues?.getOrNull(1)
        }.getOrNull()
    }

    private fun normalizeBgmStem(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
            .replace('\\', '/')
            .substringAfterLast('/')
            .removeSuffix(".bin")
            .removeSuffix(".mp3")
            .removeSuffix(".ogg")
            .trim()
        if (trimmed.isEmpty() || trimmed.equals("none", ignoreCase = true)) return null
        return trimmed
    }

    private fun findMp3CaseInsensitive(mp3Dir: File, stem: String): File? {
        val exact = File(mp3Dir, "$stem.bin")
        if (exact.isFile) return exact
        val target = "$stem.bin"
        return mp3Dir.listFiles()?.firstOrNull { it.isFile && it.name.equals(target, ignoreCase = true) }
    }
}
