package com.macedonga.visor.core.assistant

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// The same cases as the speech engine's tests/conversation/test_visor_cancel.py.
class CancelWordsTest {
    @Test
    fun theseWordsCallTheTurnOff() {
        listOf(
            "never mind", "Nevermind.", "Hey Jarvis, never mind", "jarvis cancel", "cancel that", "Cancel.", "stop",
            "Stop talking, please.", "shut up", "Jarvis, shut up", "forget it", "Oh, forget about it", "no, stop",
            "actually never mind", "that's all", "That’s all, thanks", "nothing", "scratch that", "be quiet", "hey meta stop",
            "um never mind then",
        ).forEach { assertTrue(it, isCancelWords(it)) }
    }

    @Test
    fun theseAreRequests() {
        listOf(
            "", "stop the build", "cancel my timer", "never mind the weather, what's on today", "don't stop",
            "can you stop the docs thread", "how do I cancel a turn", "nothing works", "what is the stop button for",
            "tell me when it's done", "driver shut up now",
        ).forEach { assertFalse(it, isCancelWords(it)) }
    }
}
