package dev.dell.rsv

import android.app.Application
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

data class Screen(
    val loaded: Boolean = false, val base: String = "", val token: String = "",
    val url: String = "", val stage: String = "", val percent: Int = 0,
    val lines: List<String> = emptyList(), val failure: String? = null,
    val hash: String? = null, val saving: Int? = null, val notice: String? = null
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
            "done" -> {
                check(data.getString("status") == "completed")
                state.update { it.copy(hash = data.getString("sha256"), stage = "Completed", percent = 100) }
                val speakers = data.optJSONArray("speakers")?.join(", ") ?: ""
                "${data.getString("rsv_filename")} · ${data.getLong("size_bytes")} bytes\nJob $id\nSpeakers $speakers"
            }
            "error" -> data.getString("message").also { msg ->
                state.update { it.copy(failure = msg, stage = "Failed") }
            }
            else -> "[${data.optString("level")}] ${data.getString("message")}"
        }
        log("${data.getString("timestamp").substringAfter('T').take(8)} $message")
    }

    fun start() {
        val s = state.value
        if (s.stage.isNotEmpty()) return
        worker = Worker(s.base.trim().trimEnd('/'), s.token.trim())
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

    fun download() {
        if (state.value.saving != null || state.value.stage != "Completed") return
        val hash = state.value.hash ?: return
        state.update { it.copy(saving = 0) }
        task = viewModelScope.launch(Dispatchers.IO) {
            try {
                val name = worker.download(app, id, hash) { n -> state.update { it.copy(saving = n) } }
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
        if (s.stage == "Closing") return
        state.update { it.copy(stage = "Closing") }
        viewModelScope.launch {
            task?.cancel()
            if (id.isNotEmpty()) worker.current?.cancel()
            task?.join()
            val warning = if (id.isNotEmpty() && s.hash == null) {
                withContext(Dispatchers.IO) {
                    runCatching { worker.delete(id) }.exceptionOrNull()?.let { "Cleanup failed · ${it.message}" }
                }
            } else null
            id = ""
            state.value = Screen(true, s.base, s.token, s.url, notice = warning)
        }
    }

    override fun onCleared() {
        if (::worker.isInitialized) worker.current?.cancel()
    }
}
