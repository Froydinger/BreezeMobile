package com.froydinger.breeze.core

import java.net.URLEncoder

sealed interface InputRoute {
    data class OpenUrl(val url: String) : InputRoute
    data class Search(val query: String, val engine: SearchEngine, val url: String) : InputRoute
}

/** Text submitted in either browser address field uses the same routing. */
object InputRouter {
    fun route(rawInput: String, engine: SearchEngine = SearchEngine.GOOGLE): InputRoute? {
        val input = rawInput.trim().takeIf(String::isNotEmpty) ?: return null
        if (looksLikeUrl(input)) return InputRoute.OpenUrl(normalizeUrl(input))
        return InputRoute.Search(input, engine, searchUrl(input, engine))
    }

    fun looksLikeUrl(rawInput: String): Boolean {
        val input = rawInput.trim()
        if (input.contains("://")) {
            val scheme = input.substringBefore("://").lowercase()
            if (scheme != "http" && scheme != "https") return false
            return runCatching {
                val uri = java.net.URI(input)
                !uri.host.isNullOrBlank()
            }.getOrDefault(false)
        }
        // Avoid treating arbitrary colon/dot punctuation as a URL. Validate a
        // conventional DNS name (including localhost) with an optional port/path.
        if (input.any(Char::isWhitespace)) return false
        return runCatching {
            val uri = java.net.URI("https://$input")
            val host = uri.host ?: return false
            val labels = host.trimEnd('.').split('.')
            val validHost = host.equals("localhost", ignoreCase = true) ||
                host.matches(Regex("\\d{1,3}(?:\\.\\d{1,3}){3}")) ||
                (labels.size >= 2 && labels.all { it.isNotEmpty() && it.length <= 63 } &&
                    (labels.last().length >= 2 || labels.last().startsWith("xn--", ignoreCase = true)))
            validHost && (uri.port == -1 || uri.port in 1..65535)
        }.getOrDefault(false)
    }

    fun searchUrl(query: String, engine: SearchEngine): String {
        val encoded = URLEncoder.encode(query, "UTF-8").replace("+", "%20")
        val base = when (engine) {
            SearchEngine.GOOGLE -> "https://www.google.com/search?q="
            SearchEngine.DUCKDUCKGO -> "https://duckduckgo.com/?q="
            SearchEngine.BING -> "https://www.bing.com/search?q="
            SearchEngine.BRAVE -> "https://search.brave.com/search?q="
        }
        return base + encoded
    }

    private fun normalizeUrl(input: String): String =
        if (input.contains("://")) input else "https://$input"
}
