package com.oea.launcher.miniapps

import java.nio.charset.Charset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Reading a subtitle file that was not written in UTF-8.
 *
 * Every case here is a real file somebody has met: a Russian `.srt` from a
 * tracker, a Turkish one from a streaming rip, a fansub in GBK or Shift_JIS.
 * Reading them as UTF-8 does not fail — it prints `Ïðèâåò` over the film — so the
 * reader decides, and this pins the decisions it is allowed to make.
 *
 * The one thing it is never allowed to do is second-guess UTF-8. Valid UTF-8 *is*
 * UTF-8, including a file that happens to look like something else to a scorer.
 */
class OeaTextDecodingTest {

    private fun bytes(text: String, charset: String) = text.toByteArray(Charset.forName(charset))

    @Test fun utf8IsNeverSecondGuessed() {
        val hindi = "नमस्ते दुनिया, यह एक फिल्म है।"
        assertEquals(hindi, OeaTextDecoding.decode(bytes(hindi, "UTF-8")))
        assertEquals("UTF-8", OeaTextDecoding.charsetOf(bytes(hindi, "UTF-8")))
        val yoruba = "Ẹ kú àárọ̀, ṣé àlàáfíà ni?"
        assertEquals(yoruba, OeaTextDecoding.decode(bytes(yoruba, "UTF-8")))
    }

    @Test fun aByteOrderMarkIsBelieved() {
        val text = "Привет, как дела? Всё хорошо."
        val withBom = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + bytes(text, "UTF-16LE")
        assertEquals(text, OeaTextDecoding.decode(withBom))
        assertEquals("UTF-16LE", OeaTextDecoding.charsetOf(withBom))
    }

    @Test fun russianInWindows1251ReadsAsRussian() {
        val text = "Привет, как дела? Всё хорошо."
        val raw = bytes(text, "windows-1251")
        assertEquals(text, OeaTextDecoding.decode(raw))
        assertTrue(OeaTextDecoding.charsetOf(raw), OeaTextDecoding.charsetOf(raw).contains("1251"))
    }

    @Test fun frenchInWindows1252KeepsItsAccents() {
        val text = "Bonsoir à tous, c'est très bien."
        assertEquals(text, OeaTextDecoding.decode(bytes(text, "windows-1252")))
        val german = "Grüße aus München — schön, oder?"
        assertEquals(german, OeaTextDecoding.decode(bytes(german, "windows-1252")))
    }

    @Test fun turkishKeepsItsDottedIAndItsCedilla() {
        val text = "Merhaba, nasılsın? İyiyim, teşekkürler."
        assertEquals(text, OeaTextDecoding.decode(bytes(text, "windows-1254")))
    }

    @Test fun simplifiedChineseInGbkReadsAsChinese() {
        val text = "你好，世界。今天天气很好。"
        assertEquals(text, OeaTextDecoding.decode(bytes(text, "GBK")))
    }

    @Test fun japaneseInShiftJisReadsAsJapanese() {
        val text = "こんにちは世界。今日はいい天気です。"
        assertEquals(text, OeaTextDecoding.decode(bytes(text, "Shift_JIS")))
    }

    @Test fun aRealSubtitleFileSurvivesTimestampsAndAll() {
        // The common shape: ASCII cue numbers and timings around a few bytes of
        // dialogue, which is exactly where a per-character average goes blind.
        val file = listOf(
            "1",
            "00:00:01,000 --> 00:00:03,000",
            "你好，世界。",
            "",
            "2",
            "00:00:04,000 --> 00:00:06,000",
            "今天天气很好。",
            ""
        ).joinToString("\n")
        assertEquals(file, OeaTextDecoding.decode(bytes(file, "GBK")))
        val russian = file.replace("你好，世界。", "Добрый вечер.").replace("今天天气很好。", "Как ваши дела?")
        assertEquals(russian, OeaTextDecoding.decode(bytes(russian, "windows-1251")))
    }

    @Test fun anEmptyFileIsEmptyNotACrash() {
        assertEquals("", OeaTextDecoding.decode(ByteArray(0)))
        assertEquals("UTF-8", OeaTextDecoding.charsetOf(ByteArray(0)))
    }

    @Test fun plainAsciiNeedsNoDecision() {
        val text = "00:00:01,000 --> 00:00:03,000\nHello there.\n"
        assertEquals(text, OeaTextDecoding.decode(text.toByteArray(Charsets.UTF_8)))
    }
}
