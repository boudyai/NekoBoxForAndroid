package io.nekohasekai.sagernet.group

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Base64

data class ParsedSubscriptionLink(
    val url: String,
    val name: String? = null,
)

data class InlineSubscriptionMeta(
    val title: String? = null,
    val userinfo: String? = null,
    val updateIntervalHours: Int? = null,
    val webPageUrl: String? = null,
    val bodyWithoutMeta: String,
)

/**
 * Normalizes subscription deep links from Xray/V2Ray/Clash/sing-box clients
 * (v2rayTun, Happ, Hiddify, sing-box, Streisand, V2Box, v2rayNG, Shadowrocket,
 * Clash/ClashMeta/Mihomo, SagerNet/NekoBox, sub://) and decodes subscription
 * metadata headers/comments.
 */
object SubscriptionLinkParser {

    private val PATH_EMBEDDED_PREFIXES = listOf(
        "v2raytun://import/",
        "happ://add/",
        "hiddify://import/",
        "streisand://import/",
        "nekobox://import/",
        "xray://import/",
    )

    private val QUERY_BASED_SCHEMES = setOf(
        "sn",
        "clash",
        "clashmeta",
        "mihomo",
        "sing-box",
        "v2raytun",
        "happ",
        "hiddify",
        "streisand",
        "v2box",
        "v2rayng",
        "nekobox",
        "xray",
    )

    fun isAllowedSubscriptionUrl(rawUrl: String): Boolean {
        val parsed = rawUrl.trim().toHttpUrlOrNull() ?: return false
        val scheme = parsed.scheme.lowercase()
        return (scheme == "http" || scheme == "https") && parsed.host.isNotBlank()
    }

    fun isSubscriptionDeepLink(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return false
        val lower = trimmed.lowercase()
        if (lower.startsWith("sn://subscription?") || lower.startsWith("sn://subscription/?")) {
            return true
        }
        return parseSubscriptionLink(trimmed) != null
    }

    /**
     * Parses any supported subscription wrapper URI into its underlying HTTP(S) URL and optional title.
     * Returns null if [raw] is not a recognized subscription wrapper or does not contain a valid HTTP(S) URL.
     * Note: legacy Kryo-encoded `sn://subscription?<base64>` without `url=` returns null so the caller can
     * handle Kryo deserialization separately.
     */
    fun parseSubscriptionLink(raw: String): ParsedSubscriptionLink? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val lower = trimmed.lowercase()

        // 1. Shadowrocket wrapper: shadowrocket://add/sub://<base64>[?remark=...][#name]
        if (lower.startsWith("shadowrocket://add/")) {
            val inner = trimmed.substring("shadowrocket://add/".length)
            if (inner.lowercase().startsWith("sub://")) {
                return parseSubScheme(inner)
            }
            if (isAllowedSubscriptionUrl(inner)) {
                return splitUrlAndFragment(inner)
            }
            return null
        }

        // 2. sub://<base64>[?remark=...][#name]
        if (lower.startsWith("sub://")) {
            return parseSubScheme(trimmed)
        }

        // 3. Path-embedded wrappers: v2raytun://import/https://..., happ://add/https://..., hiddify://import/https://...
        for (prefix in PATH_EMBEDDED_PREFIXES) {
            if (lower.startsWith(prefix)) {
                val remainder = trimmed.substring(prefix.length).trim()
                if (remainder.isEmpty()) return null
                // Some panels double-encode the embedded URL (e.g. happ://add/https%3A%2F%2F...)
                val candidate = if (
                    remainder.startsWith("http%3A", ignoreCase = true) ||
                    remainder.startsWith("https%3A", ignoreCase = true)
                ) {
                    urlDecodeSafe(remainder)
                } else {
                    remainder
                }
                if (candidate.startsWith("sub://", ignoreCase = true)) {
                    return parseSubScheme(candidate)
                }
                if (candidate.startsWith("http://", ignoreCase = true) ||
                    candidate.startsWith("https://", ignoreCase = true)
                ) {
                    return splitUrlAndFragment(candidate)
                }
                // Fall through to query-based parsing if path didn't start with a URL
            }
        }

        // 4. Query-based wrappers: clash://install-config?url=..., sing-box://import-remote-profile?url=...#name, etc.
        val schemeEnd = lower.indexOf("://")
        if (schemeEnd <= 0) return null
        val scheme = lower.substring(0, schemeEnd)
        if (scheme !in QUERY_BASED_SCHEMES) return null

        val asHttp = ("https://" + trimmed.substring(schemeEnd + 3)).toHttpUrlOrNull() ?: return null
        val host = asHttp.host.lowercase()
        if (scheme == "sn" && host != "subscription") return null

        val urlParam = asHttp.queryParameter("url")
            ?: asHttp.queryParameter("sub")
            ?: asHttp.queryParameter("link")
            ?: return null

        val cleanParam = urlParam.trim()
        val explicitName = asHttp.queryParameter("name")
            ?: asHttp.queryParameter("remark")
            ?: asHttp.queryParameter("remarks")
            ?: asHttp.queryParameter("title")
            ?: asHttp.fragment

        if (cleanParam.startsWith("sub://", ignoreCase = true)) {
            val subParsed = parseSubScheme(cleanParam) ?: return null
            return subParsed.copy(name = explicitName?.takeIf { it.isNotBlank() } ?: subParsed.name)
        }

        val resolved = splitUrlAndFragment(cleanParam) ?: return null
        val finalName = explicitName?.takeIf { it.isNotBlank() } ?: resolved.name
        return resolved.copy(name = finalName)
    }

    /**
     * Unwraps a subscription wrapper URI (if recognized) to its underlying HTTP(S) URL.
     * Leaves plain HTTP(S), content://, and unrecognized strings unchanged (trimmed).
     */
    fun unwrapSubscriptionUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true) ||
            trimmed.startsWith("content://", ignoreCase = true)
        ) {
            return trimmed
        }
        return parseSubscriptionLink(trimmed)?.url ?: trimmed
    }

    fun toCanonicalDeepLink(parsed: ParsedSubscriptionLink): String {
        val builder = HttpUrl.Builder()
            .scheme("https")
            .host("subscription")
            .addQueryParameter("url", parsed.url)
        if (!parsed.name.isNullOrBlank()) {
            builder.addQueryParameter("name", parsed.name)
        }
        return builder.build().toString()
            .replaceFirst("https://subscription/?", "sn://subscription?")
            .replaceFirst("https://", "sn://")
    }

    /**
     * Decodes a subscription header value (e.g. `Profile-Title: base64:8J+agCBUZXN0` or plain text).
     */
    fun decodeHeaderValue(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (trimmed.startsWith("base64:", ignoreCase = true)) {
            val encoded = trimmed.substring("base64:".length).trim()
            val decoded = decodeBase64Flexible(encoded)?.toString(StandardCharsets.UTF_8)?.trim()
            return decoded?.takeIf { it.isNotEmpty() }
        }
        return trimmed
    }

    /**
     * Extracts inline `#profile-title:`, `#subscription-userinfo:`, `#profile-update-interval:`,
     * and `#profile-web-page-url:` directives commonly embedded in Hiddify/Happ/Remnawave/v2RayTun
     * subscription bodies, leaving all non-metadata lines intact.
     */
    fun extractInlineMetadata(text: String): InlineSubscriptionMeta {
        var title: String? = null
        var userinfo: String? = null
        var updateIntervalHours: Int? = null
        var webPageUrl: String? = null

        val lines = text.split("\n")
        val keptLines = ArrayList<String>(lines.size)
        var strippedAny = false

        for (rawLine in lines) {
            val trimmed = rawLine.trim()
            if (trimmed.startsWith("#") || trimmed.startsWith("//")) {
                val comment = trimmed.removePrefix("//").removePrefix("#").trim()
                val colonIdx = comment.indexOf(':')
                if (colonIdx > 0) {
                    val key = comment.substring(0, colonIdx).trim().lowercase()
                    val value = comment.substring(colonIdx + 1).trim()
                    when (key) {
                        "profile-title" -> {
                            if (title == null) title = decodeHeaderValue(value)
                            strippedAny = true
                            continue
                        }

                        "subscription-userinfo" -> {
                            if (userinfo == null && value.isNotEmpty()) userinfo = value
                            strippedAny = true
                            continue
                        }

                        "profile-update-interval" -> {
                            if (updateIntervalHours == null) {
                                updateIntervalHours = parseUpdateIntervalHours(value)
                            }
                            strippedAny = true
                            continue
                        }

                        "profile-web-page-url", "support-url" -> {
                            if (webPageUrl == null && isAllowedSubscriptionUrl(value)) {
                                webPageUrl = value
                            }
                            strippedAny = true
                            continue
                        }
                    }
                }
            }
            keptLines.add(rawLine)
        }

        return InlineSubscriptionMeta(
            title = title,
            userinfo = userinfo,
            updateIntervalHours = updateIntervalHours,
            webPageUrl = webPageUrl,
            bodyWithoutMeta = if (strippedAny) keptLines.joinToString("\n") else text,
        )
    }

    fun parseUpdateIntervalHours(raw: String?): Int? {
        val hours = raw?.trim()?.toIntOrNull() ?: return null
        return if (hours in 1..720) hours else null
    }

    fun decodeBase64Flexible(raw: String): ByteArray? {
        val cleaned = raw.trim().replace("\r", "").replace("\n", "").replace(" ", "")
        if (cleaned.isEmpty()) return null
        val standard = cleaned.replace('-', '+').replace('_', '/')
        val padLen = (4 - (standard.length % 4)) % 4
        val padded = if (padLen == 0) standard else standard + "=".repeat(padLen)
        return runCatching {
            Base64.getDecoder().decode(padded)
        }.getOrNull() ?: runCatching {
            android.util.Base64.decode(padded, android.util.Base64.DEFAULT)
        }.getOrNull()
    }

    private fun parseSubScheme(raw: String): ParsedSubscriptionLink? {
        var rest = raw.trim().substring("sub://".length)
        var name: String? = null

        val hashIdx = rest.indexOf('#')
        if (hashIdx >= 0) {
            name = urlDecodeSafe(rest.substring(hashIdx + 1)).takeIf { it.isNotBlank() }
            rest = rest.substring(0, hashIdx)
        }

        val queryIdx = rest.indexOf('?')
        if (queryIdx >= 0) {
            val queryPart = rest.substring(queryIdx + 1)
            rest = rest.substring(0, queryIdx)
            val dummy = ("https://localhost/?$queryPart").toHttpUrlOrNull()
            val qName = dummy?.queryParameter("remark")
                ?: dummy?.queryParameter("remarks")
                ?: dummy?.queryParameter("name")
            if (name.isNullOrBlank() && !qName.isNullOrBlank()) {
                name = qName
            }
        }

        val decoded = decodeBase64Flexible(rest)?.toString(StandardCharsets.UTF_8)?.trim() ?: return null
        val resolved = splitUrlAndFragment(decoded) ?: return null
        return resolved.copy(name = name?.takeIf { it.isNotBlank() } ?: resolved.name)
    }

    private fun splitUrlAndFragment(rawUrl: String): ParsedSubscriptionLink? {
        val trimmed = rawUrl.trim()
        val hashIdx = trimmed.indexOf('#')
        val baseUrl = if (hashIdx >= 0) trimmed.substring(0, hashIdx) else trimmed
        val fragmentName = if (hashIdx >= 0) {
            urlDecodeSafe(trimmed.substring(hashIdx + 1)).takeIf { it.isNotBlank() }
        } else {
            null
        }
        if (!isAllowedSubscriptionUrl(baseUrl)) return null
        return ParsedSubscriptionLink(url = baseUrl, name = fragmentName)
    }

    private fun urlDecodeSafe(value: String): String {
        return runCatching {
            URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8.name())
        }.getOrDefault(value)
    }
}
