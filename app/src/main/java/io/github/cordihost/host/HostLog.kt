package io.github.cordihost.host

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.StringWriter
import java.time.Instant

/**
 * Small, append-only diagnostic journal for the host process.
 *
 * The journal is deliberately independent from Compose state. A failed VM can
 * disappear before the UI receives its final packet, while this file still
 * records the request, the selected backend and the last process evidence.
 */
internal class HostLog(private val context: Context) {
    private val directory = File(context.filesDir, "diagnostics")
    private val current = File(directory, "host.jsonl")
    private val lock = Any()

    fun event(
        runId: Long?, stage: String, message: String,
        fields: Map<String, Any?> = emptyMap(), throwable: Throwable? = null
    ) {
        val line = JSONObject().apply {
            put("schema", 1)
            put("time", Instant.now().toString())
            put("elapsedMs", SystemClock.elapsedRealtime())
            put("pid", android.os.Process.myPid())
            if (runId == null) put("runId", JSONObject.NULL) else put("runId", runId)
            put("stage", stage.take(80))
            put("message", sanitize(message).take(4000))
            fields.forEach { (key, value) ->
                put(key.take(80), when (value) {
                    is String -> sanitize(value).take(16000)
                    else -> value ?: JSONObject.NULL
                })
            }
            if (throwable != null) {
                val stack = StringWriter().also { throwable.printStackTrace(java.io.PrintWriter(it)) }
                put("exception", sanitize(stack.toString()).take(8000))
            }
        }.toString()
        synchronized(lock) {
            runCatching {
                directory.mkdirs()
                rotateIfNeeded()
                FileOutputStream(current, true).use { output ->
                    output.write((line + "\n").toByteArray(Charsets.UTF_8))
                }
            }.onFailure { Log.w(TAG, "Unable to persist diagnostic event", it) }
        }
        Log.i(TAG, "$stage: ${sanitize(message).take(512)}")
    }

    fun copyTo(uri: Uri): Boolean = synchronized(lock) {
        runCatching {
            context.contentResolver.openOutputStream(uri, "wt").use { output ->
                checkNotNull(output) { "无法打开日志目标" }
                output.write(allText().toByteArray(Charsets.UTF_8))
            }
            true
        }.getOrDefault(false)
    }

    private fun allText(maxChars: Int = 2 * 1024 * 1024): String {
        val files = (ROTATIONS downTo 1).map { File(directory, "host.jsonl.$it") } + current
        return files.filter { it.isFile }.joinToString(separator = "") { it.readText() }.takeLast(maxChars)
    }

    private fun rotateIfNeeded() {
        if (!current.exists() || current.length() < MAX_BYTES) return
        for (index in ROTATIONS downTo 1) {
            val from = File(directory, "host.jsonl" + if (index == 1) "" else ".${index - 1}")
            val to = File(directory, "host.jsonl.$index")
            if (from.exists()) {
                if (to.exists()) to.delete()
                from.renameTo(to)
            }
        }
    }

    private fun sanitize(value: String): String = value
        .replace(Regex("/data/local/tmp/cordihost-[^/\\s]+"), "<avf-instance>")
        .replace(Regex("[\\u0000-\\u0008\\u000b\\u000c\\u000e-\\u001f]"), "?")

    private companion object {
        const val TAG = "CordiHost"
        const val MAX_BYTES = 512L * 1024
        const val ROTATIONS = 3
    }
}
