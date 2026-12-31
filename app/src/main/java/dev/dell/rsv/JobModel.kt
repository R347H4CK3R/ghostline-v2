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
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import java.time.LocalTime

private val Context.store by preferencesDataStore("connection")
private val baseKey = stringPreferencesKey("base")
private val tokenKey = stringPreferencesKey("token")

data class Voice(
    val key: String, val name: String, val result: String? = null,
    val savedId: String = "", val hash: String? = null
)

data class Screen(
    val loaded: Boolean = false, val base: String = "", val token: String = "",
    val url: String = "", val stage: String = "", val percent: Int = 0,
    val lines: List<String> = emptyList(), val failure: String? = null,
    val voices: List<Voice> = emptyList(), val playing: String? = null,
    val reviewing: String? = null,
    val finished: Boolean = false, val saving: Int? = null, val notice: String? = null
) {
    val validBase get() = base.trim().toHttpUrlOrNull()?.let {
        it.username.isEmpty() && it.password.isEmpty() && it.encodedPath == "/" &&
            it.query == null && it.fragment == null
    } == true
    val validVideo get() = url.trim().toHttpUrlOrNull()?.let {
        val parts = it.pathSegments
        val video = when (it.host) {
            "youtu.be" -> parts.singleOrNull()
            "youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com" ->
                when (parts.first()) {
                    "watch" -> it.queryParameter("v")
                    "shorts", "live", "embed" -> parts.getOrNull(1)
                    else -> null
                }
            else -> null
        }
        video?.matches(Regex("[A-Za-z0-9_-]{11}")) == true
    } == true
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
            val prefs = app.store.data.first()
            state.update { it.copy(loaded = true, base = prefs[baseKey].orEmpty(), token = prefs[tokenKey].orEmpty()) }
        }
    }

    fun connection(base: String, token: String) {
        state.update { it.copy(base = base, token = token) }
        viewModelScope.launch {
            app.store.edit { it[baseKey] = base; it[tokenKey] = token }
        }
    }

    fun video(value: String) = state.update { it.copy(url = value) }
    fun clear() = state.update { it.copy(lines = emptyList()) }
    fun notice(value: String?) = state.update { it.copy(notice = value) }
    private fun log(line: String) = state.update { it.copy(lines = it.lines + line) }

    private fun event(type: String, data: JSONObject) {
        val message = when (type) {
            "progress" -> {
                val label = data.getString("stage")
                val percent = data.getInt("percent")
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
        log("${data.getString("timestamp").substringAfter('T').take(8)} $message")
    }

    fun start() {
        val s = state.value
        if (s.stage.isNotEmpty()) return
        worker = Worker(s.base.trim().trimEnd('/'), s.token.trim())
        reviewClient = Worker(s.base.trim().trimEnd('/'), s.token.trim())
        state.update { it.copy(stage = "Connecting") }
        task = viewModelScope.launch(Dispatchers.IO) {
            try {
                id = worker.start(s.url.trim())
                log("Job $id")
                worker.observe(id, { log("${LocalTime.now().withNano(0)} $it") }, ::event)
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
        reviewClient.current?.cancel()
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
            id = ""
            state.value = Screen(true, s.base, s.token, s.url, notice = warning)
        }
    }

    override fun onCleared() {
        if (::reviewClient.isInitialized) reviewClient.current?.cancel()
        if (::worker.isInitialized) worker.current?.cancel()
    }
}
