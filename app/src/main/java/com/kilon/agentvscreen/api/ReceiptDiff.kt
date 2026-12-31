package com.kilon.agentvscreen.api

/** xl31 receipt compression: when a reply is mostly the previous screen text, send only the delta.
 *  Pure logic, unit-tested. Full text stays available via vscreen_look --full (【全文】 marker). */
internal object ReceiptDiff {
    private val lastBySession = java.util.concurrent.ConcurrentHashMap<String, List<String>>()

    fun compress(session: String?, text: String): String {
        if (session.isNullOrBlank() || text.contains("【全文】") || text.length < 1200) {
            if (!session.isNullOrBlank()) lastBySession[session] = lines(text)
            return text
        }
        val now = lines(text)
        val prev = lastBySession.put(session, now) ?: return text
        val prevSet = prev.toSet(); val nowSet = now.toSet()
        val common = nowSet.count { it in prevSet }
        val similarity = if (nowSet.isEmpty()) 0.0 else common.toDouble() / nowSet.size
        if (similarity < 0.75) return text
        val added = now.filter { it !in prevSet }.distinct().take(30)
        val gone = prev.filter { it !in nowSet }.distinct().take(15)
        val head = now.take(3)
        return buildString {
            head.forEach { appendLine(it) }
            appendLine("【增量回执】画面与上次大体相同（相似 ${"%.0f".format(similarity * 100)}%），只回变化；要全文用 vscreen_look --full")
            if (added.isEmpty() && gone.isEmpty()) appendLine("（无文字变化）")
            added.forEach { appendLine("+ $it") }
            gone.forEach { appendLine("- $it") }
        }.trimEnd() + "\n"
    }

    private fun lines(text: String) = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
    internal fun resetForTest() = lastBySession.clear()
}
