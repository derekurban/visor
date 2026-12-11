package com.macedonga.visor.core.assistant

// The speech engine has the same list (speech_engine/conversation/visor.py, CANCEL): a client that misses one is
// still caught there.
private const val LEAD = """(?:(?:hey|hi|ok|okay|oh|uh|um|no|nah|actually)\s+)*(?:(?:jarvis|meta)\s+)?"""
private const val WORDS = """never\s*mind(?:\s+(?:that|then))?|nevermind|forget\s+(?:it|that|about\s+it)|cancel(?:\s+(?:that|it))?|""" +
    """stop(?:\s+(?:that|it|talking|listening))?|shut\s+up|be\s+quiet|quiet|silence|that'?s\s+all|""" +
    """that\s+is\s+all|nothing|ignore\s+(?:that|it|me)|scratch\s+that|abort"""
private val CANCEL = Regex("""^$LEAD(?:$WORDS)(?:\s+(?:jarvis|please|thanks|thank\s+you))*$""", RegexOption.IGNORE_CASE)

/**
 * The utterance does nothing but call the turn off: "never mind", "cancel", "stop", "shut up", "forget it", with "hey
 * Jarvis" or "please" around it. Anything more ("stop the build", "cancel my timer") is a request.
 */
fun isCancelWords(text: String): Boolean {
    val words = text.lowercase().replace('’', '\'').replace(Regex("""[^\p{L}\p{N}_'\s]+"""), " ")
    return CANCEL.matches(words.replace(Regex("""\s+"""), " ").trim())
}
