package dev.ii.tools.screen

import android.content.Context
import dev.ii.tools.link.Http
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Request

internal data class DictationSettings(
    val language: String,
    val installed: Boolean,
    val whisper: Boolean,
    val progress: Int? = null,
    val failed: Boolean = false,
)

/** Shared by Settings and Second screen. No network access until the user taps Download. */
internal class DictationModel private constructor(context: Context) {
    companion object {
        private const val SIZE = 190085487L
        private const val SHA = "ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb"
        private const val URL = "https://huggingface.co/ggerganov/whisper.cpp/resolve/" +
            "5359861c739e955e79d9a303bcbc70fb988958b1/ggml-small-q5_1.bin"

        private var instance: DictationModel? = null
        @Synchronized fun get(ctx: Context) = instance ?: DictationModel(ctx.applicationContext).also { instance = it }
    }

    private val prefs = context.getSharedPreferences("dictation", Context.MODE_PRIVATE)
    val file = File(context.noBackupFilesDir, "ggml-small-q5_1.bin")
    private val partial = File(file.parentFile, "whisper.part")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var call: Call? = null
    private val state: MutableStateFlow<DictationSettings>
    init {
        partial.delete()
        val installed = file.length() == SIZE
        state = MutableStateFlow(DictationSettings(
            prefs.getString("language", "auto") ?: "auto",
            installed, installed && prefs.getBoolean("whisper", false),
        ))
    }
    val settings = state.asStateFlow()

    fun language(tag: String) {
        prefs.edit().putString("language", tag).apply()
        state.update { it.copy(language = tag) }
    }

    fun select(whisper: Boolean) {
        if (whisper && !state.value.installed) return
        prefs.edit().putBoolean("whisper", whisper).apply()
        state.update { it.copy(whisper = whisper) }
    }

    fun remove() {
        if (call != null) return
        if (file.exists() && !file.delete()) {
            state.update { it.copy(failed = true) }
            return
        }
        select(false)
        state.update { it.copy(installed = false, failed = false) }
    }

    fun cancel() = call?.cancel()

    fun download() {
        if (call != null || state.value.installed) return
        val transfer = Http.base.newCall(Request.Builder().url(URL).build())
        call = transfer
        state.update { it.copy(progress = 0, failed = false) }
        scope.launch {
            val installed = withContext(Dispatchers.IO) {
                try {
                    fetch(transfer)
                    !transfer.isCanceled() && partial.renameTo(file)
                } catch (_: IOException) {
                    false
                } finally {
                    partial.delete()
                }
            }
            call = null
            state.update { it.copy(installed = installed, failed = !installed && !transfer.isCanceled(), progress = null) }
        }
    }

    private fun fetch(transfer: Call) {
        if (partial.parentFile!!.usableSpace < SIZE) throw IOException("Storage")
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        transfer.execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val input = response.body.byteStream()
            val buffer = ByteArray(65536)
            partial.outputStream().use { output ->
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > SIZE || transfer.isCanceled()) throw IOException("Invalid transfer")
                    digest.update(buffer, 0, count)
                    output.write(buffer, 0, count)
                    val progress = (100 * total / SIZE).toInt()
                    if (progress != state.value.progress) state.update { it.copy(progress = progress) }
                }
            }
        }
        if (total != SIZE || digest.digest().joinToString("") { "%02x".format(it) } != SHA) {
            throw IOException("Invalid model")
        }
    }
}
