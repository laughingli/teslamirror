package com.teslacast.app.util

import android.content.Context
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object FileLog {
    private var writer: FileWriter? = null
    private val dateFmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    @Volatile private var initialized = false

    @Synchronized
    fun init(context: Context) {
        if (initialized) return
        try {
            val dir = File(context.filesDir, "logs").apply { mkdirs() }
            val file = File(dir, "teslacast.log")
            writer = FileWriter(file, true)
            writer?.write("\n\n===== TeslaCast log started at ${dateFmt.format(Date())} =====\n")
            writer?.flush()
            initialized = true
        } catch (_: Exception) {}
    }

    @Synchronized
    fun i(tag: String, msg: String) {
        write("I/$tag: $msg")
    }

    @Synchronized
    fun w(tag: String, msg: String) {
        write("W/$tag: $msg")
    }

    @Synchronized
    fun e(tag: String, msg: String, t: Throwable? = null) {
        write("E/$tag: $msg")
        if (t != null) {
            write("E/$tag: ${t.stackTraceToString()}")
        }
    }

    private fun write(line: String) {
        try {
            val ts = dateFmt.format(Date())
            writer?.write("$ts $line\n")
            writer?.flush()
        } catch (_: Exception) {}
    }
}
