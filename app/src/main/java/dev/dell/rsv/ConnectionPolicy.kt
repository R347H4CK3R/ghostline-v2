package dev.dell.rsv

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal object ConnectionPolicy {
    private val direct = Regex("""https?://(\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3}):(\d{1,5})/?""")
    private val videoId = Regex("[A-Za-z0-9_-]{11}")
    fun validBase(value: String): Boolean {
        val m = direct.matchEntire(value.trim()) ?: return false
        val parts = m.groupValues[1].split('.').map { it.toIntOrNull() ?: return false }
        if (parts.any { it !in 0..255 } || parts.joinToString(".") != m.groupValues[1]) return false
        val port = m.groupValues[2].toIntOrNull() ?: return false
        return port in 1..65535 && (parts == listOf(127, 0, 0, 1) ||
            (parts[0] == 100 && parts[1] in 64..127)) && value.trim().toHttpUrlOrNull() != null
    }
    fun validToken(value: String): Boolean =
        value.trim().let { it.isNotEmpty() && it.length <= 1024 && it.all { c -> c in '!'..'~' } }
    fun normalizedVideoId(value: String): String? {
        val url = value.trim()
        if (url.length > 4096) return null
        val raw = runCatching { java.net.URI(url) }.getOrNull() ?: return null
        if (raw.port != -1 || raw.rawUserInfo != null || raw.rawAuthority?.contains('@') == true) return null
        val parsed = url.toHttpUrlOrNull() ?: return null
        val parts = parsed.pathSegments
        val id = when (parsed.host) {
            "youtu.be" -> parts.singleOrNull()
            "youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com" -> when {
                parts == listOf("watch") -> parsed.queryParameter("v")
                parts.size == 2 && parts[0] in setOf("shorts", "live", "embed") -> parts[1]
                else -> null
            }
            else -> null
        }
        return id?.takeIf { it.matches(videoId) }
    }
    fun validVideo(value: String): Boolean = normalizedVideoId(value) != null
    fun batchVideos(value: String): List<String>? {
        if (value.length > BatchQueue.MAX * 4097) return null
        val rows = value.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (rows.isEmpty() || rows.size > BatchQueue.MAX) return null
        val normalized = rows.map { normalizedVideoId(it) ?: return null }
        return normalized.takeIf { it.distinct().size == it.size }
    }
    fun canonicalVideo(id: String): String {
        require(id.matches(videoId))
        return "https://www.youtube.com/watch?v=$id"
    }
    fun job(value: String): String = value.also { require(it.matches(Regex("[a-f0-9]{32}"))) { "Invalid job or package ID" } }
    fun speaker(value: String): String = value.also { require(it.matches(Regex("voice_[0-9]+(?:_face_[0-9]+)?"))) { "Invalid speaker ID" } }
}
