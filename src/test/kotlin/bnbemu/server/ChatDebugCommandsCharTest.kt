package bnbemu.server

import bnbemu.domain.CharacterType
import bnbemu.domain.PlayerProfile
import bnbemu.netty.ClientSocket
import bnbemu.netty.Decode1
import bnbemu.netty.DecodeCipherStr
import bnbemu.netty.OpcodeManager
import bnbemu.netty.PKT
import bnbemu.netty.SendPacketBase
import bnbemu.packet.ClientStage
import bnbemu.packet.SYSTEM_CHAT_SENDER
import bnbemu.service.PlayerService
import bnbemu.service.player
import io.netty.buffer.Unpooled
import io.netty.channel.embedded.EmbeddedChannel
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ChatDebugCommandsCharTest {

    @AfterEach
    fun tearDown() {
        Room.leave()
    }

    private fun readSystemChatLines(ch: EmbeddedChannel): List<String> {
        val lines = mutableListOf<String>()
        while (true) {
            val pkt = ch.readOutbound<PKT>() ?: break
            if (OpcodeManager.getSendOp(pkt::class.java) != 21) continue
            val buf = Unpooled.buffer()
            pkt.encode(SendPacketBase(buf))
            val prefix = buf.DecodeCipherStr
            assertEquals(SYSTEM_CHAT_SENDER, prefix)
            lines += buf.DecodeCipherStr
            buf.Decode1
        }
        return lines
    }

    @Test
    fun testResolveBomberIdByIdAndCaseInsensitiveName() {
        assertEquals(0, resolveBomberId("0"))
        assertEquals(7, resolveBomberId("7"))
        assertEquals(31, resolveBomberId("31"))
        assertEquals(20, resolveBomberId("20"))

        assertEquals(CharacterType.Dao.value, resolveBomberId("Dao"))
        assertEquals(CharacterType.Dao.value, resolveBomberId("dao"))
        assertEquals(CharacterType.Dao.value, resolveBomberId("DAO"))
        assertEquals(CharacterType.PoshEvie.value, resolveBomberId("poshevie"))
        assertEquals(CharacterType.SuperErini.value, resolveBomberId("SUPERERINI"))
        assertEquals(CharacterType.SuperUni1.value, resolveBomberId("superUni1"))

        assertNull(resolveBomberId(""))
        assertNull(resolveBomberId("   "))
        assertNull(resolveBomberId("-1"))
        assertNull(resolveBomberId("32"))
        assertNull(resolveBomberId("unknown"))
    }

    @Test
    fun testFormatCharHelpLinesIsCompactAndComplete() {
        val lines = formatCharHelpLines()
        assertTrue(lines.size in 1..5, "帮助信息应紧凑（实际 ${lines.size} 行）")
        lines.forEach { line ->
            assertTrue(line.length <= 80, "单行长度不应超过 80: ${line.length} ($line)")
        }
        val joined = lines.joinToString(" ")
        val expected = CharacterType.entries
            .sortedBy { it.value }
            .joinToString(" ") { "${it.value}:${it.name}" }
        assertEquals(expected, joined)
    }

    @Test
    fun testDispatchCharByNameAndIdAndInvalidHelp() {
        val ch = EmbeddedChannel()
        val profile = PlayerService.registerProfile(
            PlayerProfile(9688, "char_cmd_tester", "CharTester", bomber = CharacterType.Dao.value),
        )
        val client = ClientSocket().apply {
            playerId = profile.userId
            stage = ClientStage.Lobby.value
        }
        ch.pipeline().addLast(client)

        try {
            // 按角色名（忽略大小写）切换
            assertTrue(ChatDebugCommands.dispatch(client, "!char poshevie"))
            assertEquals(CharacterType.PoshEvie.value, client.player?.bomber)
            val nameReply = readSystemChatLines(ch)
            assertTrue(nameReply.any { it.contains("10(PoshEvie)") }, "应回执切换至 10(PoshEvie): $nameReply")

            // 按数字 id 切换
            assertTrue(ChatDebugCommands.dispatch(client, "!char 7"))
            assertEquals(CharacterType.Plunk.value, client.player?.bomber)
            val idReply = readSystemChatLines(ch)
            assertTrue(idReply.any { it.contains("7(Plunk)") }, "应回执切换至 7(Plunk): $idReply")

            // 非法名称 → 不改角色，打印紧凑合法值帮助
            assertTrue(ChatDebugCommands.dispatch(client, "!char notachar"))
            assertEquals(CharacterType.Plunk.value, client.player?.bomber)
            val invalidNameLines = readSystemChatLines(ch)
            assertTrue(invalidNameLines.first().contains("notachar"), "首行应提示非法参数: $invalidNameLines")
            assertEquals(formatCharHelpLines(), invalidNameLines.drop(1))

            // 越界数字 → 不改角色，打印紧凑合法值帮助
            assertTrue(ChatDebugCommands.dispatch(client, "!char 99"))
            assertEquals(CharacterType.Plunk.value, client.player?.bomber)
            val outOfRangeLines = readSystemChatLines(ch)
            assertTrue(outOfRangeLines.first().contains("99"), "首行应提示越界参数: $outOfRangeLines")
            assertEquals(formatCharHelpLines(), outOfRangeLines.drop(1))

            // 缺参 → 不改角色，打印紧凑合法值帮助
            assertTrue(ChatDebugCommands.dispatch(client, "!char"))
            assertEquals(CharacterType.Plunk.value, client.player?.bomber)
            val missingArgLines = readSystemChatLines(ch)
            assertTrue(missingArgLines.first().contains("usage"), "首行应提示用法: $missingArgLines")
            assertEquals(formatCharHelpLines(), missingArgLines.drop(1))
        } finally {
            ch.finishAndReleaseAll()
        }
    }
}
