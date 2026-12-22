package com.xayah.databackup.move

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Session log kept on disk so a failed migration can be inspected and copied from the app. */
internal object MoveLog {
    private const val MAX_BYTES = 512 * 1024L
    private val format = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    @Volatile private var file: File? = null

    fun init(context: Context) {
        val dir = context.getExternalFilesDir(null) ?: context.filesDir
        val target = File(dir, "phonemove-log.txt")
        runCatching {
            if (target.length() > MAX_BYTES) {
                File(dir, "phonemove-log.old.txt").delete()
                target.renameTo(File(dir, "phonemove-log.old.txt"))
            }
        }
        file = target
    }

    fun path(): String = file?.path.orEmpty()

    fun i(text: String) = write("I", text, null)

    fun e(text: String, error: Throwable? = null) = write("E", text, error)

    @Synchronized
    private fun write(level: String, text: String, error: Throwable?) {
        val line = buildString {
            append(format.format(Date())).append(' ').append(level).append(' ')
            append('[').append(Thread.currentThread().name).append("] ").append(text)
            if (error != null) append('\n').append(error.stackTraceToString())
            append('\n')
        }
        // android.util.Log is a stub in JVM unit tests, so never let logging fail the caller.
        runCatching { Log.println(if (level == "E") Log.ERROR else Log.INFO, "PhoneMove", line.trimEnd()) }
        runCatching {
            val target = file ?: return@runCatching
            if (target.length() > MAX_BYTES) {
                val old = File(target.parentFile, "phonemove-log.old.txt")
                old.delete()
                target.renameTo(old)
            }
            target.appendText(line)
        }
    }

    fun read(maxChars: Int = 60_000): String = runCatching {
        val text = file?.takeIf { it.isFile }?.readText().orEmpty()
        if (text.length > maxChars) text.takeLast(maxChars) else text
    }.getOrDefault("")

    fun clear() {
        runCatching { file?.writeText("") }
    }
}
