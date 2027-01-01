package dev.dell.rsv

import android.app.Application
import android.media.AudioTrack
import android.media.AudioFormat
import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.JSONObject

private val Context.store by preferencesDataStore("connection")
private val baseKey = stringPreferencesKey("base")
private val jobKey = stringPreferencesKey("active_job")
private val tokenKey = stringPreferencesKey("token")

data class Voice(
    val key: String, val name: String, val result: String? = null,
    val savedId: String = "", val hash: String? = null
)

data class Screen(
    val loaded: Boolean = false, val base: String = "", val token: String = "",
    val url: String = "", val stage: String = "", val percent: Int = 0,
    val connectionStatus: String? = null,
    val summary: List<String> = emptyList(),
    val lines: List<String> = emptyList(), val failure: String? = null,
    val voices: List<Voice> = emptyList(), val playing: String? = null,
    val reviewing: String? = null,
    val finished: Boolean = false, val saving: Int? = null, val notice: String? = null
) {
    val validBase get() = ConnectionPolicy.validBase(base)
    val validToken get() = ConnectionPolicy.validToken(token)
    val validConnection get() = loaded && validBase && validToken
    val validVideo get() = ConnectionPolicy.validVideo(url)
}

class JobModel(private val app: Application) : AndroidViewModel(app) {
    private val state = MutableStateFlow(Screen())
    val screen = state.asStateFlow()
    private lateinit var worker: Worker
    @Volatile private var id = ""
    private var task: Job? = null
    private var sample: Job? = null
    private lateinit var reviewClient: Worker

    init {
        viewModelScope.launch {
            val prefs = try { app.store.data.first() } catch (e: java.io.IOException) {
                state.update { it.copy(loaded = true, notice = "Could not load saved connection. Enter it again.") }
                return@launch
            }
            state.update { it.copy(loaded = true, base = prefs[baseKey].orEmpty(), token = prefs[tokenKey].orEmpty()) }
            prefs[jobKey]?.takeIf { it.matches(Regex("[a-f0-9]{32}")) && state.value.validConnection }
                ?.let { connect(it) }
        }
    }

    fun connection(base: String, token: String) {
        state.update { it.copy(base = base, token = token) }
        viewModelScope.launch {
            try { app.store.edit { it[baseKey] = base; it[tokenKey] = token } }
            catch (e: java.io.IOException) { notice("Could not save connection settings.") }
        }
    }

    fun video(value: String) = state.update { it.copy(url = value) }
    fun clear() = state.update { it.copy(lines = emptyList(), summary = emptyList()) }
    fun notice(value: String?) = state.update { it.copy(notice = value) }
    private val clock = java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss")
        .withZone(java.time.ZoneId.systemDefault())
    private val plan = Regex("Training RVC v2 for (\\d+) epochs")
    private val pass = Regex("""voice_\w+ \| epoch=(\d+) \| step=\d+ \| time=.*""")
    private var total = 0
    private var label = ""
    private var initial = 0

    private fun log(line: String, brief: String? = line) = state.update {
        it.copy(lines = (it.lines + line).takeLast(5000), summary = if (brief == null) it.summary else (it.summary + brief).takeLast(1000))
    }

    private fun milestone(type: String, message: String, data: JSONObject): String? {
        if (type == "progress") {
            if (" · epoch " in message) return null
            label = data.getString("stage")
            initial = data.getInt("percent")
            total = 0
            return message
        }
        if (type == "reviewed") return if (data.getBoolean("verified"))
            "Verified ${data.getString("name")}" else "Skipped a sample"
        if (type != "log") return message
        val line = data.getString("message")
        plan.matchEntire(line)?.let {
            total = it.groupValues[1].toInt()
            return "Training started · $total passes"
        }
        pass.matchEntire(line)?.let {
            val n = it.groupValues[1].toInt()
            if (total > 0) {
                val count = state.value.voices.count { v -> v.result == "Verified" || v.result == "Trained" }.coerceAtLeast(1)
                state.update { s -> s.copy(stage = "$label · pass $n of $total",
                    percent = maxOf(s.percent, (initial + 63 * n / total / count).coerceAtMost(99))) }
                if (n == 1 || n % 10 == 0 || n == total) return "Finished pass $n of $total"
            }
        }
        return when {
            line.startsWith("Demucs unavailable") -> "Warning · Vocal separation failed. Background sound may remain."
            line.startsWith("Preparing the RVC") -> "Preparing voice clips"
            line.startsWith("Extracting RMVPE") -> "Analyzing pitch and speech"
            line.startsWith("Saved index file") -> "Voice index ready"
            line.startsWith("Training plan:") || line.startsWith("Validated epoch") -> line
            data.optString("level") == "error" || "Error:" in line -> "Warning · $line"
            else -> null
        }
    }

    private fun event(type: String, data: JSONObject) {
        val message = when (type) {
            "progress" -> {
                val label = data.getString("stage")
                val percent = data.getInt("percent").coerceIn(0, 100)
                state.update { it.copy(stage = label, percent = percent) }
                "$label · $percent%"
            }
            "review" -> {
                val keys = data.getJSONArray("speakers")
                val voices = List(keys.length()) { Voice(keys.getString(it), "Voice ${it + 1}") }
                state.update { it.copy(stage = "Review voices", voices = voices) }
                "Listen and verify each voice before training."
            }
            "reviewed" -> {
                val key = data.getString("speaker")
                val name = data.getString("name")
                val result = if (data.getBoolean("verified")) "Verified" else "Skipped"
                state.update { s -> s.copy(voices = s.voices.map {
                    if (it.key == key) it.copy(name = name.ifBlank { it.name }, result = result,
                        savedId = data.optString("voice_id"), hash = data.optString("sha256").ifBlank { null }) else it
                }) }
                "$key · $result $name ${data.optString("voice_id")}"
            }
            "trained" -> {
                val key = data.getString("speaker")
                state.update { s -> s.copy(voices = s.voices.map {
                    if (it.key == key) it.copy(result = "Trained", savedId = data.getString("voice_id"),
                        hash = data.getString("sha256")) else it
                }) }
                "RVC package ready · ${data.getString("name")} · ${data.getLong("size_bytes")} bytes"
            }
            "done" -> {
                check(data.getString("status") == "completed")
                state.update { it.copy(finished = true, stage = "Completed", percent = 100) }
                "Training complete · ${data.getJSONArray("packages").length()} RVC packages"
            }
            "error" -> data.getString("message").also { msg ->
                state.update { it.copy(failure = msg, stage = "Failed", finished = true) }
            }
            else -> "[${data.optString("level")}] ${data.getString("message")}"
        }
        val time = runCatching { clock.format(java.time.Instant.parse(data.getString("timestamp"))) }.getOrDefault("--:--:--")
        log("$time $message", milestone(type, message, data)?.let { "$time  $it" })
    }

    private val visible = MutableStateFlow(false)

    fun visible(value: Boolean) {
        visible.value = value
        if (!value && ::worker.isInitialized) worker.pauseEvents()
        if (!value && state.value.playing != null) {
            sample?.cancel()
            if (::reviewClient.isInitialized) reviewClient.current?.cancel()
        }
    }

    fun start() = connect(null)

    private fun connect(existing: String?) {
        val s = state.value
        if (s.stage.isNotEmpty()) return
        if (!s.validConnection || (existing == null && !s.validVideo)) {
            notice("Enter a private worker address, bearer token and valid video link.")
            return
        }
        worker = Worker(s.base.trim().trimEnd('/'), s.token.trim())
        reviewClient = Worker(s.base.trim().trimEnd('/'), s.token.trim())
        state.update { it.copy(stage = if (existing == null) "Connecting" else "Restoring job") }
        task = viewModelScope.launch(Dispatchers.IO) {
            try {
                id = existing ?: worker.start(s.url.trim())
                if (existing == null) app.store.edit {
                    it[baseKey] = s.base
                    it[tokenKey] = s.token
                    it[jobKey] = id
                }
                log("Job $id", if (existing == null) "Job started" else "Reconnected · restoring history")
                worker.observe(id, visible, { status ->
                    state.update { it.copy(connectionStatus = status) }
                }, ::event)
            } catch (e: Exception) {
                ensureActive()
                state.update { it.copy(stage = "Failed", failure = e.message ?: "Connection failed") }
            }
        }
    }

    fun rename(key: String, name: String) {
        if (name.length <= 64) state.update { s -> s.copy(voices = s.voices.map {
            if (it.key == key && it.result == null) it.copy(name = name) else it
        }) }
    }

    fun play(key: String) {
        if (state.value.playing != null) {
            sample?.cancel()
            reviewClient.current?.cancel()
            return
        }
        state.update { it.copy(playing = key) }
        sample = viewModelScope.launch {
            try {
                val pcm = withContext(Dispatchers.IO) { reviewClient.preview(id, key) }
                val format = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(24000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
                val track = AudioTrack.Builder().setAudioFormat(format)
                    .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm.size).build()
                try {
                    check(track.write(pcm, 0, pcm.size) == pcm.size)
                    track.play()
                    delay(pcm.size / 48L + 150L)
                } finally {
                    track.release()
                }
            } catch (e: Exception) {
                ensureActive()
                notice("Preview failed · ${e.message}")
            } finally {
                state.update { it.copy(playing = null) }
            }
        }
    }

    fun review(voice: Voice, verified: Boolean) {
        val s = state.value
        if (s.reviewing != null || s.playing != null || s.stage != "Review voices") return
        state.update { it.copy(reviewing = voice.key) }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    reviewClient.review(id, voice.key, voice.name.trim(), verified)
                }
            } catch (e: Exception) {
                ensureActive()
                notice("Review failed · ${e.message}")
            } finally {
                state.update { it.copy(reviewing = null) }
            }
        }
    }

    var pendingDownload: Voice? = null

    fun download() {
        val voice = pendingDownload ?: return
        pendingDownload = null
        if (state.value.saving != null || !state.value.finished) return
        state.update { it.copy(saving = 0) }
        task = viewModelScope.launch(Dispatchers.IO) {
            try {
                val name = worker.download(app, voice) { n -> state.update { it.copy(saving = n) } }
                notice("Saved to Downloads/$name")
            } catch (e: Exception) {
                ensureActive()
                notice("Download failed · ${e.message}")
            } finally {
                state.update { it.copy(saving = null) }
            }
        }
    }

    fun back() {
        val s = state.value
        if (s.stage == "Closing" || s.reviewing != null) return
        sample?.cancel()
        if (::reviewClient.isInitialized) reviewClient.current?.cancel()
        state.update { it.copy(stage = "Closing") }
        viewModelScope.launch {
            task?.cancel()
            if (id.isNotEmpty()) worker.current?.cancel()
            task?.join()
            val warning = if (id.isNotEmpty() && !s.finished) {
                withContext(Dispatchers.IO) {
                    runCatching { worker.delete(id) }.exceptionOrNull()?.let { "Cleanup failed · ${it.message}" }
                }
            } else null
            if (warning != null) {
                state.update { it.copy(stage = s.stage, notice = "$warning · Reconnect and try again. Job was retained.") }
                return@launch
            }
            try { app.store.edit { it.remove(jobKey) } }
            catch (e: java.io.IOException) {
                state.update { it.copy(stage = s.stage, notice = "Could not clear saved job. Try again.") }
                return@launch
            }
            id = ""
            state.value = Screen(true, s.base, s.token, s.url, notice = warning)
        }
    }

    override fun onCleared() {
        if (::reviewClient.isInitialized) reviewClient.current?.cancel()
        if (::worker.isInitialized) worker.current?.cancel()
    }
}
