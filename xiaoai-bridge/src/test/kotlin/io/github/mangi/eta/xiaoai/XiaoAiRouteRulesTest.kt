package io.github.mangi.eta.xiaoai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class XiaoAiRouteRulesTest {
    @Test
    fun expertNeverIntervenedByRuleLayer() {
        assertNull(XiaoAiRouteRules.decide("EXPERT", "打开手电筒", ""))
        assertNull(XiaoAiRouteRules.decide("EXPERT", "eta 1+1", ""))
    }

    @Test
    fun quickStaysNativeUnlessEtaPrefix() {
        assertNull(XiaoAiRouteRules.decide("QUICK", "hello", ""))
        assertNull(XiaoAiRouteRules.decide("QUICK", "打开手电筒", "eta 手电筒"))
        assertEquals(true, XiaoAiRouteRules.decide("QUICK", "eta 1+1", ""))
        assertEquals(true, XiaoAiRouteRules.decide("QUICK", "ETA，今天吃什么", "native 吃"))
    }

    @Test
    fun autoDefaultsToEta() {
        assertTrue(XiaoAiRouteRules.decideAuto("hello", ""))
        assertTrue(XiaoAiRouteRules.decideAuto("你好", "native 天气\neta 你好"))
        assertFalse(XiaoAiRouteRules.decideAuto("hello", "native hello"))
        assertFalse(XiaoAiRouteRules.decideAuto("hello", "native:hello"))
        assertFalse(XiaoAiRouteRules.decideAuto("hello", "native=hello"))
        assertTrue(XiaoAiRouteRules.decideAuto("hello", "eta 你好\nnative 伸手"))
    }

    @Test
    fun rulesAreOrderedAndIgnoreCommentsAndInvalidLines() {
        assertFalse(XiaoAiRouteRules.decideAuto("打开手电筒", "# native 手电筒\nnative 手电筒"))
        assertTrue(XiaoAiRouteRules.decideAuto("打开手电筒", "eta 手电筒\nnative 手电筒"))
        assertTrue(XiaoAiRouteRules.decideAuto("hello", "invalid line\nnative [\nnative"))
    }

    @Test
    fun etaPrefixIsStrippedForPrompt() {
        assertTrue(XiaoAiRouteRules.hasEtaPrefix("eta 今天吃什么"))
        assertTrue(XiaoAiRouteRules.hasEtaPrefix("  ETA: 1+1"))
        assertFalse(XiaoAiRouteRules.hasEtaPrefix("etalon"))
        assertFalse(XiaoAiRouteRules.hasEtaPrefix("meta 是什么"))
        assertEquals("今天吃什么", XiaoAiRouteRules.stripEtaPrefix("eta 今天吃什么"))
        assertEquals("1+1", XiaoAiRouteRules.stripEtaPrefix(" ETA:1+1"))
        assertEquals("今天吃什么", XiaoAiRouteRules.stripEtaPrefix("eta，今天吃什么"))
        assertEquals("eta", XiaoAiRouteRules.stripEtaPrefix("eta"))
    }
}
