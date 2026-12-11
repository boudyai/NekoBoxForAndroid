package io.nekohasekai.sagernet.ktx

import android.util.Log
import io.nekohasekai.sagernet.SagerNet
import libcore.Libcore
import java.io.InputStream
import java.io.OutputStream

object Logs {

    private fun mkTag(): String {
        val stackTrace = Thread.currentThread().stackTrace
        return if (stackTrace.size > 4) {
            stackTrace[4].className.substringAfterLast(".")
        } else {
            "NekoBox"
        }
    }

    private fun writeLine(level: Int, tag: String, line: String) {
        if (SagerNet.isCoreInitialized()) {
            Libcore.nekoLogPrintln(line)
        } else {
            runCatching { Log.println(level, tag, line) }
        }
    }

    // level int use logrus.go

    fun d(message: String) {
        val tag = mkTag()
        writeLine(Log.DEBUG, tag, "[Debug] [$tag] $message")
    }

    fun d(message: String, exception: Throwable) {
        val tag = mkTag()
        writeLine(Log.DEBUG, tag, "[Debug] [$tag] $message\n${exception.stackTraceToString()}")
    }

    fun i(message: String) {
        val tag = mkTag()
        writeLine(Log.INFO, tag, "[Info] [$tag] $message")
    }

    fun i(message: String, exception: Throwable) {
        val tag = mkTag()
        writeLine(Log.INFO, tag, "[Info] [$tag] $message\n${exception.stackTraceToString()}")
    }

    fun w(message: String) {
        val tag = mkTag()
        writeLine(Log.WARN, tag, "[Warning] [$tag] $message")
    }

    fun w(message: String, exception: Throwable) {
        val tag = mkTag()
        writeLine(Log.WARN, tag, "[Warning] [$tag] $message\n${exception.stackTraceToString()}")
    }

    fun w(exception: Throwable) {
        val tag = mkTag()
        writeLine(Log.WARN, tag, "[Warning] [$tag] ${exception.stackTraceToString()}")
    }

    fun e(message: String) {
        val tag = mkTag()
        writeLine(Log.ERROR, tag, "[Error] [$tag] $message")
    }

    fun e(message: String, exception: Throwable) {
        val tag = mkTag()
        writeLine(Log.ERROR, tag, "[Error] [$tag] $message\n${exception.stackTraceToString()}")
    }

    fun e(exception: Throwable) {
        val tag = mkTag()
        writeLine(Log.ERROR, tag, "[Error] [$tag] ${exception.stackTraceToString()}")
    }

}

fun InputStream.use(out: OutputStream) {
    use { input ->
        out.use { output ->
            input.copyTo(output)
        }
    }
}
