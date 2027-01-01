package com.erci.asr.tiny

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TinyAsrProtocolTest {
    @Test fun parsesNativeCommitPartialEouAndReplace() {
        val json = "[" +
            "{\"type\":\"commit\",\"words\":[{\"text\":\"你好\",\"start\":0.1,\"end\":0.3,\"join\":false},{\"text\":\"，\",\"start\":0.3,\"end\":0.31,\"join\":true}]}," +
            "{\"type\":\"partial\",\"open\":[{\"text\":\"中\",\"start\":0.4,\"end\":0.5,\"join\":false}],\"tail\":[{\"text\":\"文\",\"start\":0.5,\"end\":0.6,\"join\":true}]}," +
            "{\"type\":\"eou\",\"at\":1.25,\"p\":0.91}," +
            "{\"type\":\"replace\",\"words\":[{\"text\":\"整段\",\"start\":0,\"end\":1,\"join\":true}]}" +
            "]"
        val events = TinyAsrProtocol.parseUtf8(json.toByteArray(Charsets.UTF_8))
        assertEquals(4, events.size)
        val commit = events[0] as TinyEvent.Commit
        assertEquals("你好，", TinyAsrProtocol.render(commit.words))
        val partial = events[1] as TinyEvent.Partial
        assertEquals("中文", TinyAsrProtocol.render(partial.open, partial.tail))
        val eou = events[2] as TinyEvent.Eou
        assertEquals(0.91, eou.probability, 0.0001)
        assertEquals("整段", TinyAsrProtocol.render((events[3] as TinyEvent.Replace).words))
    }

    @Test fun joinRuleKeepsEnglishSpacesButJoinsChineseCharacters() {
        val zh = listOf(TinyWord("开放", join = false), TinyWord("时间", join = true), TinyWord("。", join = true))
        assertEquals("开放时间。", TinyAsrProtocol.render(zh))
        val en = listOf(TinyWord("open"), TinyWord("now"), TinyWord("!", join = true))
        assertEquals("open now!", TinyAsrProtocol.render(en))
    }

    @Test fun ignoresUnknownEventsAndEmptyWords() {
        val json = "[{\"type\":\"diagnostic\",\"x\":1},{\"type\":\"partial\",\"open\":[{\"text\":\"\"}],\"tail\":[]},{\"type\":\"commit\",\"words\":[]}]"
        val events = TinyAsrProtocol.parseUtf8(json.toByteArray(Charsets.UTF_8))
        assertEquals(2, events.size)
        assertTrue(TinyAsrProtocol.render(((events[0] as TinyEvent.Partial).open)).isEmpty())
        assertTrue(TinyAsrProtocol.render((events[1] as TinyEvent.Commit).words).isEmpty())
    }

    @Test(expected = org.json.JSONException::class) fun malformedJsonIsRejected() {
        TinyAsrProtocol.parseUtf8("not-json".toByteArray())
    }
}
