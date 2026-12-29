package moe.matsuri.nb4a.utils

import android.annotation.SuppressLint
import android.content.Context
import android.util.Base64
import libcore.StringBox
import java.io.ByteArrayOutputStream
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.*
import java.util.zip.Deflater
import java.util.zip.Inflater

object Util {

    /**
     * Extracts the substring between two delimiters.
     *
     * @param text  Source text (e.g., "12345")
     * @param left  Leading delimiter
     * @param right Trailing delimiter
     * @return Extracted substring
     */
    fun getSubString(text: String, left: String?, right: String?): String {
        var zLen: Int
        if (left.isNullOrEmpty()) {
            zLen = 0
        } else {
            zLen = text.indexOf(left)
            if (zLen > -1) {
                zLen += left.length
            } else {
                zLen = 0
            }
        }
        var yLen = if (right == null) -1 else text.indexOf(right, zLen)
        if (yLen < 0 || right.isNullOrEmpty()) {
            yLen = text.length
        }
        return text.substring(zLen, yLen)
    }

    // Base64 for all

    fun b64EncodeUrlSafe(s: String): String {
        return b64EncodeUrlSafe(s.toByteArray())
    }

    fun b64EncodeUrlSafe(b: ByteArray): String {
        return String(Base64.encode(b, Base64.NO_PADDING or Base64.NO_WRAP or Base64.URL_SAFE))
    }

    // v2rayN Style
    fun b64EncodeOneLine(b: ByteArray): String {
        return String(Base64.encode(b, Base64.NO_WRAP))
    }

    fun b64EncodeDefault(b: ByteArray): String {
        return String(Base64.encode(b, Base64.DEFAULT))
    }

    fun b64Decode(b: String): ByteArray {
        var ret: ByteArray? = null

        // Padding is handled automatically.
        // Replace URL-safe characters manually; avoid Base64.URL_SAFE to prevent garbled output on standard input.
        val str = b.trim().replace("\r", "").replace("\n", "").replace(" ", "")
            .replace("-", "+").replace("_", "/")
        val padLen = (4 - (str.length % 4)) % 4
        val padded = if (padLen == 0) str else str + "=".repeat(padLen)

        val flags = listOf(
            Base64.DEFAULT, // Multi-line
            Base64.NO_WRAP, // Single-line
        )

        for (flag in flags) {
            try {
                ret = Base64.decode(padded, flag)
            } catch (_: Throwable) {
            }
            if (ret != null) return ret
        }

        try {
            return java.util.Base64.getDecoder().decode(padded)
        } catch (_: Throwable) {
        }

        throw IllegalStateException("Cannot decode base64")
    }

    const val DEFAULT_MAX_ZLIB_DECOMPRESS_BYTES = 4 * 1024 * 1024

    fun zlibCompress(input: ByteArray, level: Int): ByteArray {
        val compressor = Deflater(level)
        return try {
            compressor.setInput(input)
            compressor.finish()
            val outputStream = ByteArrayOutputStream(maxOf(input.size, 64))
            val buffer = ByteArray(1024)
            while (!compressor.finished()) {
                val count = compressor.deflate(buffer)
                if (count == 0) break
                outputStream.write(buffer, 0, count)
            }
            outputStream.toByteArray()
        } finally {
            compressor.end()
        }
    }

    fun zlibDecompress(
        input: ByteArray,
        maxOutputBytes: Int = DEFAULT_MAX_ZLIB_DECOMPRESS_BYTES,
    ): ByteArray {
        val inflater = Inflater()
        return try {
            ByteArrayOutputStream().use { outputStream ->
                val buffer = ByteArray(1024)
                inflater.setInput(input)
                var totalBytes = 0
                while (!inflater.finished()) {
                    val count = inflater.inflate(buffer)
                    if (count == 0) {
                        if (inflater.needsInput() || inflater.needsDictionary()) {
                            break
                        }
                        continue
                    }
                    totalBytes += count
                    if (totalBytes > maxOutputBytes) {
                        throw IllegalArgumentException(
                            "Decompressed payload exceeds limit ($maxOutputBytes bytes)"
                        )
                    }
                    outputStream.write(buffer, 0, count)
                }
                outputStream.toByteArray()
            }
        } finally {
            inflater.end()
        }
    }

    fun map2StringMap(m: Map<*, *>): MutableMap<String, Any?> {
        val o = mutableMapOf<String, Any?>()
        m.forEach {
            if (it.key is String) {
                o[it.key as String] = it.value as Any
            }
        }
        return o
    }

    fun mergeMap(dst: MutableMap<String, Any?>, src: Map<String, Any?>): MutableMap<String, Any?> {
        src.forEach { (k, v) ->
            if (v is Map<*, *> && dst[k] is Map<*, *>) {
                val currentMap = (dst[k] as Map<*, *>).toMutableMap()
                dst[k] = mergeMap(map2StringMap(currentMap), map2StringMap(v))
            } else if (v is List<*>) {
                if (k.startsWith("+")) {  // prepend
                    val dstKey = k.removePrefix("+")
                    var currentList = (dst[dstKey] as? List<*>)?.toMutableList() ?: mutableListOf()
                    currentList = (v + currentList).toMutableList()
                    dst[dstKey] = currentList
                } else if (k.endsWith("+")) {  // append
                    val dstKey = k.removeSuffix("+")
                    var currentList = (dst[dstKey] as? List<*>)?.toMutableList() ?: mutableListOf()
                    currentList = (currentList + v).toMutableList()
                    dst[dstKey] = currentList
                } else {
                    dst[k] = v
                }
            } else {
                dst[k] = v
            }
        }
        return dst
    }

    fun mergeJSON(dst: MutableMap<String, Any?>, j: String) {
        if (j.isBlank()) return
        val src = JavaUtil.gson.fromJson(j, dst.javaClass)
        mergeMap(dst, src)
    }

    // Format Time

    @SuppressLint("SimpleDateFormat")
    val sdf1 = SimpleDateFormat("yyyy-MM-dd HH:mm:ss")

    fun timeStamp2Text(t: Long): String {
        return sdf1.format(Date(t))
    }

    fun tryToSetField(o: Any, name: String, value: Any) {
        try {
            o.javaClass.getField(name).set(o, value)
        } catch (_: Exception) {
        }
    }

    @SuppressLint("WrongConstant")
    fun collapseStatusBar(context: Context) {
        try {
            val statusBarManager = context.getSystemService("statusbar")
            val collapse = statusBarManager.javaClass.getMethod("collapsePanels")
            collapse.invoke(statusBarManager)
        } catch (_: Exception) {
        }
    }

    fun getStringBox(b: StringBox?): String {
        if (b != null && b.value != null) {
            return b.value
        }
        return ""
    }

    fun decodeFilename(headerValue: String): String {
        val regex = Regex("filename\\*=[^']*''(.+)")
        val match = regex.find(headerValue)
        val encoded = match?.groupValues?.get(1) ?: ""
        return URLDecoder.decode(encoded, StandardCharsets.UTF_8.name())
    }
}
