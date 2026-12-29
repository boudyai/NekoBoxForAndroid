package io.nekohasekai.sagernet.ui

import java.io.BufferedReader
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.nio.charset.CodingErrorAction

object LogcatStreamReader {

    const val DEFAULT_MAX_BYTES = 128L * 1024L
    const val DEFAULT_MAX_LINES = 4000
    private const val STREAM_BUFFER_SIZE = 8192
    private const val MAX_PARTIAL_LINE_SCAN_BYTES = 64 * 1024

    enum class LogLevel(val label: String) {
        ALL("ALL"),
        ERROR("ERROR"),
        WARN("WARN"),
        INFO("INFO"),
        DEBUG("DEBUG"),
    }

    data class LogLine(
        val text: String,
        val level: LogLevel,
    )

    fun detectLevel(line: String, previousLevel: LogLevel = LogLevel.ALL): LogLevel {
        return when {
            line.contains("ERROR[") ||
                line.contains("ERRO[") ||
                line.contains("FATAL[") ||
                line.contains("PANIC[") ||
                line.contains(" [Error]") ||
                line.contains(" [Fatal]") ||
                line.contains("[ERROR]") ||
                line.contains("[FATAL]") ||
                line.contains("level=error") ||
                line.contains("level=fatal") ||
                line.contains(" E/") ||
                line.contains(" F/") ||
                line.contains(" ERR ") -> LogLevel.ERROR

            line.contains("WARN[") ||
                line.contains("WARNING[") ||
                line.contains(" [Warning]") ||
                line.contains(" [Warn]") ||
                line.contains("[WARN]") ||
                line.contains("level=warn") ||
                line.contains(" W/") ||
                line.contains(" WRN ") -> LogLevel.WARN

            line.contains("INFO[") ||
                line.contains(" [Info]") ||
                line.contains("[INFO]") ||
                line.contains("level=info") ||
                line.contains(" I/") ||
                line.contains(" INF ") -> LogLevel.INFO

            line.contains("DEBUG[") ||
                line.contains("DEBU[") ||
                line.contains("TRACE[") ||
                line.contains(" [Debug]") ||
                line.contains(" [Trace]") ||
                line.contains("[DEBUG]") ||
                line.contains("[TRACE]") ||
                line.contains("level=debug") ||
                line.contains("level=trace") ||
                line.contains(" D/") ||
                line.contains(" V/") ||
                line.contains(" DBG ") -> LogLevel.DEBUG

            previousLevel != LogLevel.ALL && isContinuationLine(line) -> previousLevel

            else -> LogLevel.ALL
        }
    }

    private fun isContinuationLine(line: String): Boolean {
        return line.startsWith("\t") ||
            line.startsWith("    ") ||
            line.startsWith("Caused by:") ||
            line.startsWith("at ")
    }

    fun filterLines(
        lines: List<LogLine>,
        level: LogLevel,
        query: String,
    ): List<LogLine> {
        val trimmedQuery = query.trim()
        if (level == LogLevel.ALL && trimmedQuery.isEmpty()) {
            return lines
        }
        val result = ArrayList<LogLine>(lines.size)
        for (entry in lines) {
            if (level != LogLevel.ALL && entry.level != level) continue
            if (trimmedQuery.isNotEmpty() && !entry.text.contains(trimmedQuery, ignoreCase = true)) {
                continue
            }
            result.add(entry)
        }
        return result
    }

    fun levelColor(level: LogLevel, isNightMode: Boolean): Int = when (level) {
        LogLevel.ERROR -> if (isNightMode) 0xFFFF8A80.toInt() else 0xFFB71C1C.toInt()
        LogLevel.WARN -> if (isNightMode) 0xFFFFE082.toInt() else 0xFF8D4E00.toInt()
        LogLevel.INFO -> if (isNightMode) 0xFFA5D6A7.toInt() else 0xFF1B5E20.toInt()
        LogLevel.DEBUG -> if (isNightMode) 0xFFB0BEC5.toInt() else 0xFF455A64.toInt()
        LogLevel.ALL -> if (isNightMode) 0xFFBDBDBD.toInt() else 0xFF616161.toInt()
    }

    fun readTailUtf8Lines(
        file: File,
        maxBytes: Long = DEFAULT_MAX_BYTES,
        maxLines: Int = DEFAULT_MAX_LINES,
        dropPartialFirstLine: Boolean = true,
        isCancelled: () -> Boolean = { false },
    ): List<LogLine> {
        if (!file.exists() || !file.isFile) return emptyList()
        RandomAccessFile(file, "r").use { raf ->
            val len = raf.length()
            if (len <= 0L) return emptyList()

            val startOffset = computeUtf8SafeStartOffset(
                raf = raf,
                fileLength = len,
                maxBytes = maxBytes,
                dropPartialFirstLine = dropPartialFirstLine,
            )
            if (startOffset >= len) return emptyList()
            raf.seek(startOffset)

            val stream = RandomAccessFileInputStream(raf, len - startOffset)
            return readStreamUtf8Lines(stream, maxLines = maxLines, isCancelled = isCancelled)
        }
    }

    fun readStreamUtf8Lines(
        input: InputStream,
        maxLines: Int = DEFAULT_MAX_LINES,
        isCancelled: () -> Boolean = { false },
    ): List<LogLine> {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
        val deque = ArrayDeque<LogLine>(minOf(maxLines.coerceAtLeast(16), 256))
        var previousLevel = LogLevel.ALL

        BufferedReader(InputStreamReader(input, decoder), STREAM_BUFFER_SIZE).use { reader ->
            while (!isCancelled()) {
                val line = reader.readLine() ?: break
                val level = detectLevel(line, previousLevel)
                previousLevel = level
                if (maxLines > 0 && deque.size >= maxLines) {
                    deque.removeFirst()
                }
                deque.addLast(LogLine(line, level))
            }
        }
        return ArrayList(deque)
    }

    internal fun computeUtf8SafeStartOffset(
        raf: RandomAccessFile,
        fileLength: Long,
        maxBytes: Long,
        dropPartialFirstLine: Boolean,
    ): Long {
        if (maxBytes <= 0L || fileLength <= maxBytes) return 0L
        val rawStart = fileLength - maxBytes

        // If rawStart immediately follows a newline, it is both a line boundary and a UTF-8 boundary.
        raf.seek(rawStart - 1L)
        if (raf.read() == '\n'.code) {
            return rawStart
        }

        // Advance past up to 3 UTF-8 continuation bytes (10xxxxxx) so we never split a multi-byte char.
        raf.seek(rawStart)
        var utf8Aligned = rawStart
        var skippedContinuation = 0
        while (utf8Aligned < fileLength && skippedContinuation < 4) {
            val b = raf.read()
            if (b < 0) break
            if ((b and 0xC0) == 0x80) {
                utf8Aligned++
                skippedContinuation++
            } else {
                break
            }
        }

        if (!dropPartialFirstLine) {
            return utf8Aligned
        }

        // Skip the truncated leading partial line up to the next '\n' (0x0A never appears inside
        // multi-byte UTF-8 sequences). If no newline exists before EOF, keep utf8Aligned so
        // single-line logs are still shown without corruption.
        raf.seek(utf8Aligned)
        val scanLimit = minOf(fileLength - utf8Aligned, MAX_PARTIAL_LINE_SCAN_BYTES.toLong()).toInt()
        val buf = ByteArray(minOf(STREAM_BUFFER_SIZE, scanLimit.coerceAtLeast(1)))
        var scanned = 0L
        while (scanned < scanLimit) {
            val toRead = minOf(buf.size, (scanLimit - scanned).toInt())
            val read = raf.read(buf, 0, toRead)
            if (read <= 0) break
            for (i in 0 until read) {
                if (buf[i] == '\n'.code.toByte()) {
                    val afterNewline = utf8Aligned + scanned + i + 1L
                    return if (afterNewline < fileLength) afterNewline else utf8Aligned
                }
            }
            scanned += read
        }
        return utf8Aligned
    }

    private class RandomAccessFileInputStream(
        private val raf: RandomAccessFile,
        private var remaining: Long,
    ) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0L) return -1
            val b = raf.read()
            if (b >= 0) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0L) return -1
            val toRead = minOf(len.toLong(), remaining).toInt()
            val n = raf.read(b, off, toRead)
            if (n > 0) remaining -= n
            return n
        }
    }
}
