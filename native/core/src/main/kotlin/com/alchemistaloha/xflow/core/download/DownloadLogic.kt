package com.alchemistaloha.xflow.core.download

import java.util.Locale

/** Pure choices behind saving a post's media/text: names, types and URL upgrades. */
object DownloadLogic {
    private val unsafeName = Regex("""[^A-Za-z0-9._-]+""")
    private val knownExtensions = setOf("mp4", "mov", "webm", "jpg", "jpeg", "png", "webp", "gif")

    /** `xflow_<handle>_<tweetId>[_<index>].<ext>`, safe on every filesystem. */
    fun fileName(handle: String, tweetId: String, extension: String, index: Int? = null): String {
        val cleanHandle = handle.trim().trimStart('@').replace(unsafeName, "_").trim('_').ifEmpty { "x" }
        val cleanId = tweetId.replace(unsafeName, "_").trim('_').ifEmpty { "post" }
        val cleanExt = extension.lowercase(Locale.ROOT).trim().trimStart('.')
            .replace(unsafeName, "").ifEmpty { "bin" }
        val suffix = index?.let { "_${it + 1}" }.orEmpty()
        return "xflow_${cleanHandle}_${cleanId}$suffix.$cleanExt"
    }

    /** Extension from a media URL's path, ignoring query and X's `:orig` style suffix. */
    private fun stripSizeSuffix(path: String): String {
        val colon = path.lastIndexOf(':')
        val slash = path.lastIndexOf('/')
        return if (colon > slash && path.substring(colon + 1).all { it.isLetter() }) {
            path.substring(0, colon)
        } else {
            path
        }
    }

    fun extensionOf(url: String, fallback: String): String {
        val path = stripSizeSuffix(url.substringBefore('?').substringBefore('#'))
        val ext = path.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return if (ext in knownExtensions) ext else fallback
    }

    fun mimeType(extension: String, contentType: String? = null): String {
        val fromServer = contentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
        if (!fromServer.isNullOrEmpty() && '/' in fromServer && fromServer != "application/octet-stream") {
            return fromServer
        }
        return when (extension.lowercase(Locale.ROOT)) {
            "mp4" -> "video/mp4"
            "mov" -> "video/quicktime"
            "webm" -> "video/webm"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            else -> "application/octet-stream"
        }
    }

    fun isVideoUrl(url: String): Boolean = extensionOf(url, "") in setOf("mp4", "mov", "webm")
    fun isImageUrl(url: String): Boolean = extensionOf(url, "") in setOf("jpg", "jpeg", "png", "webp", "gif")
    fun isHlsUrl(url: String): Boolean =
        url.substringBefore('?').endsWith(".m3u8", ignoreCase = true)

    /**
     * The original-size version of an X image URL. pbs.twimg.com serves
     * `?format=jpg&name=orig`; other hosts are returned untouched.
     */
    fun originalImageUrl(url: String): String {
        if ("pbs.twimg.com" !in url) return url
        val base = stripSizeSuffix(url.substringBefore('?'))
        val ext = extensionOf(base, "jpg").let { if (it == "jpeg") "jpg" else it }
        return "$base?format=$ext&name=orig"
    }

    fun postUrl(handle: String, tweetId: String): String =
        "https://x.com/${handle.trim().trimStart('@')}/status/$tweetId"

    /**
     * Height of the rendered text card for [lineCount] wrapped lines. The card
     * is capped so a very long post cannot allocate an unbounded bitmap; the
     * renderer shrinks/truncates to fit this budget instead.
     */
    fun textCardHeight(lineCount: Int, lineHeightPx: Int, chromePx: Int, maxPx: Int = 4096): Int =
        (chromePx + lineCount.coerceAtLeast(1) * lineHeightPx.coerceAtLeast(1)).coerceIn(480, maxPx)

    /** Font size steps for the text card: long posts step down before truncating. */
    fun textCardFontPx(charCount: Int): Float = when {
        charCount <= 280 -> 46f
        charCount <= 700 -> 40f
        charCount <= 1400 -> 34f
        else -> 30f
    }
}
