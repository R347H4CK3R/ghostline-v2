package dev.dell.rsv

import android.app.Application
import android.media.AudioTrack
import android.media.AudioFormat
import android.os.SystemClock
import android.content.Context
import android.content.Intent
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

private val Context.store by preferencesDataStore("connection")
private val baseKey = stringPreferencesKey("base")
private val jobKey = stringPreferencesKey("active_job")
private val batchKey = stringPreferencesKey("video_batch_v1")
private val batchOriginKey = stringPreferencesKey("video_batch_origin_sha")
private fun originPin(base:String)=GhostlineWire.sha(base.trim().trimEnd('/').toByteArray(Charsets.UTF_8))
private val tokenKey = stringPreferencesKey("token")

data class Voice(
    val key: String, val name: String, val result: String? = null,
    val savedId: String = "", val hash: String? = null, val bytes: Long? = null,
    val candidate: GhostlineWire.Candidate? = null, val previewTicket: GhostlineWire.PreviewTicket? = null,
    val libraryVoice: String? = null, val marker: String? = null, val attempt: String? = null, val eventId: String? = null
)

data class LogEntry(val id: Long, val text: String)

data class Screen(
    val loaded: Boolean = false, val base: String = "", val token: String = "",
    val url: String = "", val stage: String = "", val percent: Int = 0,
    val connectionStatus: String? = null,
    val logGeneration: Long = 0, val summary: List<LogEntry> = emptyList(),
    val lines: List<LogEntry> = emptyList(), val failure: String? = null,
    val eta: ProgressEta.Snapshot = ProgressEta.Snapshot.empty(),
    val backgroundNoticeActive: Boolean = false,
    val batch: BatchQueue? = null, val batchRunning: Boolean = false,
    val voices: List<Voice> = emptyList(), val playing: String? = null,
    val reviewing: String? = null,
    val finished: Boolean = false, val saving: Int? = null, val notice: String? = null
) {
    val validBase get() = ConnectionPolicy.validBase(base)
    val validToken get() = ConnectionPolicy.validToken(token)
    val validConnection get() = loaded && validBase && validToken
    val validVideo get() = ConnectionPolicy.batchVideos(url) != null
}

class JobModel(private val app: Application) : AndroidViewModel(app) {
    private val state = MutableStateFlow(Screen())
    private val eta = ProgressEta()
    private val logSequence = java.util.concurrent.atomic.AtomicLong()
    private val jobGeneration = java.util.concurrent.atomic.AtomicLong()
    val screen = state.asStateFlow()
    private lateinit var worker: Worker
    @Volatile private var id = ""
    private var task: Job? = null
    private var sample: Job? = null
    private var downloadTask: Job? = null
    private val batchLock = Mutex()
    @Volatile private var cancelIntent: Pair<String,String>? = null
    @Volatile private var downloadClient: Worker? = null
    private val uiVisible = MutableStateFlow(false)
    private val visible = MutableStateFlow(false)
    private var progressMonitor: BackgroundProgressBridge.Session? = null
    private lateinit var reviewClient: Worker

    init {
        viewModelScope.launch {
            val prefs = try { app.store.data.first() } catch (e: java.io.IOException) {
                state.update { it.copy(loaded = true, notice = "Could not load saved connection. Enter it again.") }
                return@launch
            }
            state.update { it.copy(loaded = true, base = prefs[baseKey].orEmpty(), token = prefs[tokenKey].orEmpty()) }
            val savedBatch = prefs[batchKey]
            if (savedBatch != null) {
                try {
                    val q = BatchPersistence.decode(savedBatch)
                    check(prefs[batchOriginKey]==originPin(state.value.base)) { "Saved batch worker differs" }
                    val resumed = q.recover()
                    if (resumed !== q) writeBatch(resumed)
                    state.update { it.copy(batch = resumed, url = resumed.entries().joinToString("\n") { item ->
                        ConnectionPolicy.canonicalVideo(item.sourceId())
                    }) }
                    if (!resumed.paused() && state.value.validConnection && (resumed.activeIndex() >= 0 || resumed.nextIndex() >= 0)) launchBatch()
                    else batchOverview(resumed)
                } catch (_: Exception) {
                    state.update { it.copy(stage = "Batch held", finished = true,
                        failure = "Saved batch could not be verified. No submission was repeated.") }
                }
            } else prefs[jobKey]?.takeIf { it.matches(Regex("[a-f0-9]{32}")) && state.value.validConnection }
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

    private fun log(line: String, brief: String? = line) {
        val seq = logSequence.incrementAndGet()
        state.update {
            it.copy(lines = (it.lines + LogEntry(seq, line)).takeLast(5000),
                summary = if (brief == null) it.summary else (it.summary + LogEntry(seq, brief)).takeLast(1000))
        }
    }

    private fun resetEta() {
        eta.reset()
        state.update { it.copy(eta = ProgressEta.Snapshot.empty()) }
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
        if (type == "review" || type == "trained" || type == "done" || type == "error") resetEta()
        val message = when (type) {
            "progress" -> {
                val label = data.getString("stage")
                val percent = data.getInt("percent").coerceIn(0, 100)
                // Only actual worker epoch events carry usable timing, not weighted progress milestones.
                val eventTime = runCatching { java.time.Instant.parse(data.getString("timestamp")).toEpochMilli() }.getOrDefault(-1)
                if (visible.value) eta.observe(label, eventTime, SystemClock.elapsedRealtime()) else eta.reset()
                state.update { it.copy(stage = label, percent = percent, eta = eta.snapshot()) }
                "$label · $percent%"
            }
            "review" -> {
                val keys = data.getJSONArray("speakers")
                val video = state.value.batch?.activeIndex()?.takeIf { it >= 0 }
                val prefix = if (video == null) "" else "Video ${video + 1} · "
                val voices = List(keys.length()) { Voice(keys.getString(it), "${prefix}Unknown voice ${it + 1}") }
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
                        hash = data.getString("sha256"), bytes = data.getLong("size_bytes")) else it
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

    // Worker.observe receives the union of visible UI and the exact user-initiated foreground monitor.
    // While hidden, only the existing observer stays connected; the service never opens another SSE.
    private fun updateObservation() {
        val monitor = progressMonitor
        val keep = BackgroundProgressGate.keepObserving(uiVisible.value, monitor != null, monitor?.stopReason?.get() != null)
        visible.value = keep
        if (!keep) {
            resetEta()
            if (::worker.isInitialized) worker.pauseEvents()
        }
    }

    fun enableBackgroundProgress(): Boolean {
        val s = state.value
        val exactJob = id
        val exactBatch = s.batch?.batchId()?.takeIf { s.batchRunning }
        val activeJob = (exactBatch != null || exactJob.isNotEmpty() && !s.finished && s.failure == null) && s.stage != "Closing"
        if (!BackgroundProgressGate.canOffer(uiVisible.value, true, activeJob)) {
            notice("No active job to monitor yet. Reopen Ghostline when the job is connected.")
            return false
        }
        if (!BackgroundProgressGate.canOffer(uiVisible.value, BackgroundProgressBridge.notificationsAllowed(app), activeJob)) {
            notice("Enable Ghostline notifications to see background progress. The Dell job continues.")
            return false
        }
        progressMonitor?.let {
            if (it.stopReason.get() == null) return true
            notice("Previous progress notification is closing. Try again shortly.")
            return false
        }
        val monitor = BackgroundProgressBridge.offer(
            reading = {
                val current = state.value
                val batch = current.batch
                val transitioning = current.batchRunning && current.finished
                val reading = BackgroundProgressGate.project(if (transitioning) "Queued next video" else current.stage,
                    if (transitioning) 0 else current.percent, current.connectionStatus != null,
                    current.finished && !current.batchRunning, current.failure != null && !current.batchRunning,
                    if (transitioning) ProgressEta.Snapshot.empty() else current.eta, SystemClock.elapsedRealtime())
                if (batch == null || exactBatch == null || reading.terminal()) reading else {
                    val index = batch.activeIndex().takeIf { it >= 0 } ?: batch.nextIndex()
                    val title = if (index >= 0) "Video ${index + 1}/${batch.entries().size} · ${reading.title()}" else reading.title()
                    BackgroundProgressGate.Reading(false, reading.percent(), reading.indeterminate(), title,
                        "${reading.detail()} · ${batch.completed()} complete, ${batch.partial()} partial, ${batch.failed()} failed")
                }
            },
            jobCurrent = {
                val current = state.value
                if (exactBatch != null) current.batchRunning && current.batch?.batchId() == exactBatch &&
                    current.stage != "Closing"
                else id == exactJob && !current.finished && current.failure == null &&
                    current.stage.isNotEmpty() && current.stage != "Closing"
            },
            attached = { exact ->
                viewModelScope.launch {
                    if (progressMonitor === exact) state.update { it.copy(backgroundNoticeActive = true) }
                }
            },
            retired = { exact, reason ->
                viewModelScope.launch {
                    if (progressMonitor === exact) {
                        progressMonitor = null
                        state.update { it.copy(backgroundNoticeActive = false) }
                        updateObservation()
                        if (reason != null) notice(reason)
                    }
                }
            }
        ) ?: run { notice("A progress notification is already being retired. Try again shortly."); return false }
        progressMonitor = monitor
        updateObservation()
        try {
            app.startForegroundService(Intent(app, BackgroundProgressService::class.java)
                .setAction(BackgroundProgressBridge.ACTION)
                .putExtra(BackgroundProgressBridge.EXTRA, monitor.permit.key()))
        } catch (_: RuntimeException) {
            BackgroundProgressBridge.stop(monitor, "Could not start background status. The Dell job continues.")
            return false
        }
        viewModelScope.launch {
            delay(10050)
            BackgroundProgressBridge.expirePending(monitor)
        }
        return true
    }

    private fun stopBackgroundProgress(reason: String) {
        progressMonitor?.let { BackgroundProgressBridge.stop(it, reason) }
        updateObservation()
    }

    fun visible(value: Boolean) {
        uiVisible.value = value
        updateObservation()
        if (!value && state.value.playing != null) {
            sample?.cancel()
            if (::reviewClient.isInitialized) reviewClient.current?.cancel()
        }
    }

    fun start() {
        val s = state.value
        val ids = ConnectionPolicy.batchVideos(s.url)
        if (!s.validConnection || ids == null || s.stage.isNotEmpty()) {
            notice("Enter one to eight distinct valid YouTube links, one per line.")
            return
        }
        launchBatch(BatchQueue.create(ids))
    }

    private suspend fun writeBatch(next: BatchQueue, connection: Screen? = null, durable: Pair<String,String>? = null) {
        app.store.edit {
            it[batchKey] = BatchPersistence.encode(next)
            if (durable != null) it[stringPreferencesKey("voice_events_${durable.first}")] = durable.second
            val known = next.activeIndex().takeIf { i -> i >= 0 }?.let { i -> next.entries()[i].jobId() }
            if (known == null) it.remove(jobKey) else it[jobKey] = known
            if (connection != null) { it[baseKey] = connection.base; it[tokenKey] = connection.token; it[batchOriginKey] = originPin(connection.base) }
            else check(it[batchOriginKey]==originPin(state.value.base)) { "Saved batch worker differs" }
        }
        state.update { it.copy(batch = next) }
    }

    private suspend fun storedBatch(): BatchQueue? = app.store.data.first()[batchKey]?.let(BatchPersistence::decode)

    private suspend fun changeBatch(change: (BatchQueue) -> BatchQueue): BatchQueue = batchLock.withLock {
        // Read the durable authority, not a possibly stale in-memory assignment after a cancelled commit.
        val before = checkNotNull(storedBatch())
        check(state.value.batch?.batchId() == before.batchId())
        val after = change(before)
        if (after !== before) writeBatch(after) else state.update { it.copy(batch = before) }
        after
    }

    private suspend fun reconcileReviewed(exactJob: String, exactIndex: Int, client: Worker): DurableVoiceEvents.State {
        check(GhostlineWire.RUNTIME_REVIEWED)
        val key = stringPreferencesKey("voice_events_$exactJob")
        val empty = DurableVoiceEvents.replay(DurableVoiceEvents.jobKey(exactJob), emptyList())
        val stored = app.store.data.first()[key] ?: "[]"
        val prior = GhostlineWire.replay(stored, exactJob, empty)
        val raw = client.replayReviewed(exactJob, prior.cursor())
        val next = GhostlineWire.replay(raw, exactJob, prior)
        batchLock.withLock {
            val exact = checkNotNull(storedBatch())
            check(exact.activeIndex() == exactIndex && exact.entries()[exactIndex].jobId() == exactJob)
            check((app.store.data.first()[key] ?: "[]") == stored)
            var queue = exact
            for (e in next.exports()) {
                val x=e.payload(); val slot=x["slot"] as String
                val existing=queue.entries()[exactIndex].exports().find { it.version()==x["model"] }
                val label=existing?.label() ?: state.value.voices.find { it.key==slot }?.name ?: "Unknown voice ${slot.substringAfter('_')}"
                val item=BatchQueue.Export(slot,label,x["model"] as String,x["sha256"] as String,x["bytes"] as Long,
                    x["voice"] as String,x["marker"] as String,x["attempt"] as String,e.id())
                if (e.seq()<=prior.cursor()) check(existing==item) { "Durable export effect missing or changed" }
                else queue=queue.exported(exactIndex,item)
            }
            val expectedModels=next.exports().map { it.payload()["model"] }.toSet()
            check(queue.entries()[exactIndex].exports().map { it.version() }.toSet()==expectedModels)
            writeBatch(queue,durable=exactJob to GhostlineWire.prefix(next))
        }
        val results=checkNotNull(state.value.batch).entries()[exactIndex].exports()
        state.update { current -> current.copy(voices=current.voices.map { voice ->
            results.find { it.slot()==voice.key }?.let { x -> voice.copy(result="Trained",savedId=x.version(),hash=x.sha(),bytes=x.bytes(),
                libraryVoice=x.libraryVoice(),marker=x.marker(),attempt=x.attempt(),eventId=x.eventId()) } ?: voice
        }) }
        return next
    }

    private fun batchOverview(q: BatchQueue, note: String? = null) {
        val held = q.entries().any { it.phase() == BatchQueue.Phase.HELD || it.phase() == BatchQueue.Phase.SUBMITTING }
        val stage = when { held -> "Batch held"; q.activeIndex() >= 0 -> "Batch paused"; q.complete() -> "Batch finished"; else -> "Batch waiting" }
        state.update { it.copy(batch = q, batchRunning = false, stage = stage, finished = true,
            failure = if (held) "Submission outcome uncertain. Nothing was resubmitted. Reconciliation is required." else null,
            notice = note ?: it.notice, eta = ProgressEta.Snapshot.empty()) }
    }

    private fun newVideoScreen() {
        sample?.cancel()
        if (::reviewClient.isInitialized) reviewClient.current?.cancel()
        resetEta(); total = 0; label = ""; initial = 0
        state.update { it.copy(stage = "Connecting", percent = 0, finished = false, failure = null,
            connectionStatus = null, voices = emptyList(), playing = null, reviewing = null,
            lines = emptyList(), summary = emptyList(), logGeneration = jobGeneration.incrementAndGet(), eta = ProgressEta.Snapshot.empty()) }
    }

    private fun launchBatch(new: BatchQueue? = null) {
        val original = state.value
        if (task?.isActive == true || cancelIntent != null || !original.validConnection) return
        worker = Worker(original.base.trim().trimEnd('/'), original.token.trim())
        reviewClient = Worker(original.base.trim().trimEnd('/'), original.token.trim())
        id = ""
        state.update { it.copy(stage = "Batch queued", batch = if (new == null) it.batch else null,
            batchRunning = true, finished = false, failure = null) }
        task = viewModelScope.launch(Dispatchers.IO) {
            var submitting = -1
            var note: String? = null
            try {
                val reviewedClient = if (GhostlineWire.RUNTIME_REVIEWED) Worker(original.base.trim().trimEnd('/'), original.token.trim()).also { it.qualifyReviewedProtocol() } else null
                batchLock.withLock {
                    val persisted = storedBatch()
                    if (new != null) {
                        // An unresolved durable queue can never be replaced by a new submission.
                        if (persisted != null && !persisted.complete()) {
                            val held = persisted.recover()
                            if (held !== persisted) writeBatch(held) else state.update { it.copy(batch = persisted) }
                            throw IllegalStateException("Saved queue needs reconciliation")
                        }
                        writeBatch(new, original)
                    } else {
                        val saved = checkNotNull(persisted)
                        check(app.store.data.first()[batchOriginKey]==originPin(original.base))
                        check(state.value.batch?.batchId() == saved.batchId())
                        val recovered = saved.recover()
                        if (recovered !== saved) writeBatch(recovered) else state.update { it.copy(batch = saved) }
                    }
                }
                while (isActive) {
                    visible.first { it }
                    var q = checkNotNull(state.value.batch)
                    var index = q.activeIndex()
                    if (index < 0) {
                        // Same mutex as durable stop and terminal: no POST admitted after a stop wins.
                        val admitted = batchLock.withLock {
                            val exact = checkNotNull(storedBatch())
                            if (cancelIntent != null || exact.paused() || exact.nextIndex() < 0) return@withLock false
                            index = exact.nextIndex()
                            val pending = exact.begin(index)
                            writeBatch(pending)
                            // A cancellation racing durable begin but before transport admission holds;
                            // no transparent request retry, and no next-job call may be cancelled by old intent.
                            cancelIntent?.let { intent ->
                                // No network call exists yet. Undo only this unissued reservation and
                                // durably pause the exact prior job, rather than inventing uncertainty.
                                check(intent.first == pending.batchId())
                                writeBatch(pending.deferBeforePost(index).pauseFor(intent.second))
                                return@withLock false
                            }
                            submitting = index
                            newVideoScreen()
                            val remote = worker.start(ConnectionPolicy.canonicalVideo(pending.entries()[index].sourceId()))
                            writeBatch(pending.accept(index, remote))
                            submitting = -1
                            id = remote
                            true
                        }
                        if (!admitted) break
                    } else {
                        if (cancelIntent != null || q.paused()) break
                        id = checkNotNull(q.entries()[index].jobId())
                        newVideoScreen()
                    }
                    val exactJob = id
                    val exactIndex = index
                    log("Job $exactJob", "Video ${index + 1}: job connected")
                    var durable = reviewedClient?.let { reconcileReviewed(exactJob,exactIndex,it) }
                    if (durable != null && durable!!.outcome() != "running") {
                        val terminal=durable!!.outcome()
                        changeBatch { exact -> exact.terminal(exactIndex,terminal=="completed") }
                        id=""; if(cancelIntent!=null) break; continue
                    }
                    worker.observe(exactJob, visible, { status ->
                        resetEta(); state.update { it.copy(connectionStatus = status, voices = if(status==null) it.voices else it.voices.map { voice -> voice.copy(previewTicket=null) }) }
                    }) { type, data, raw ->
                        check(id == exactJob)
                        if (reviewedClient != null) {
                            when(type) {
                                "review" -> {
                                    val projection=GhostlineWire.reviewSse(raw,exactJob)
                                    val voices=projection.candidates().map { c -> Voice(c.slot(),"Video ${exactIndex+1} · Unknown voice ${c.rank()}",candidate=c) }
                                    resetEta();state.update { it.copy(stage="Review voices",voices=voices) }
                                    log("Review exact local voice samples", "Review ${voices.size} anonymous voice samples")
                                }
                                "reviewed" -> {
                                    val slot=data.getString("speaker")
                                    val current=state.value.voices.find { it.key==slot }?.candidate ?: error("Exact review candidate unavailable")
                                    val verified=data.getBoolean("verified")
                                    val claim=app.store.data.first()[stringPreferencesKey("review_once_${exactJob}_${slot}")]
                                    val expectedName=GhostlineWire.claimName(current,verified,claim)
                                    val receipt=GhostlineWire.reviewReceiptSse(raw,current,verified,expectedName)
                                    persistReviewedReceipt(exactJob,current,receipt)
                                }
                                "trained" -> {
                                    val hint=GhostlineWire.trainedSse(raw,exactJob)
                                    durable=reconcileReviewed(exactJob,exactIndex,reviewedClient)
                                    check(durable!!.exports().any { e -> e.payload()["slot"]==hint.slot()&&e.payload()["model"]==hint.model()&&e.payload()["voice"]==hint.voice()&&e.payload()["sha256"]==hint.sha()&&e.payload()["bytes"]==hint.bytes()&&e.payload()["marker"]==hint.marker() })
                                    resetEta();log("Verified RVC export receipt", "RVC package ready")
                                }
                                "done" -> {
                                    val terminal=GhostlineWire.doneSse(raw,exactJob)
                                    durable=reconcileReviewed(exactJob,exactIndex,reviewedClient)
                                    check(terminal.matches(durable))
                                    val status=terminal.status()
                                    resetEta();state.update { it.copy(finished=true,stage=if(status=="partial") "Partial" else status.replaceFirstChar { c -> c.uppercase() },percent=if(status=="completed")100 else it.percent,failure=if(status=="completed")null else "Some or all voices failed; verified exports retained.") }
                                }
                                "error" -> throw IllegalStateException("Worker outcome held; reconcile durable event authority")
                                else -> event(type,data)
                            }
                        } else {
                            // A newer typed protocol may never be silently interpreted as legacy.
                            check(!data.has("protocol")) { "Reviewed voice protocol held; no downgrade" }
                            if (type == "trained") {
                                val exported=BatchQueue.Export(data.getString("speaker"),data.getString("name"),ConnectionPolicy.job(data.getString("voice_id")),data.getString("sha256"),data.getLong("size_bytes"))
                                changeBatch { exact -> check(exact.activeIndex()==exactIndex&&exact.entries()[exactIndex].jobId()==exactJob); exact.exported(exactIndex,exported) }
                            }
                            event(type,data)
                        }
                    }
                    val result = state.value
                    check(result.finished)
                    if (reviewedClient != null) check(durable != null && durable!!.outcome() != "running")
                    changeBatch { exact ->
                        check(exact.activeIndex() == exactIndex && exact.entries()[exactIndex].jobId() == exactJob)
                        exact.terminal(exactIndex, result.failure == null)
                    }
                    id = ""
                    if (cancelIntent != null || state.value.batch?.nextIndex()?.let { it >= 0 } != true) break
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (submitting >= 0) {
                    try { changeBatch { exact -> if (exact.entries()[submitting].phase() == BatchQueue.Phase.SUBMITTING) exact.hold(submitting) else exact } }
                    catch (_: Exception) { /* persisted SUBMITTING recovers as HELD */ }
                    note = "Submission outcome uncertain. Do not retry; reconcile the worker first."
                } else note = if (GhostlineWire.RUNTIME_REVIEWED && state.value.voices.isNotEmpty() && state.value.voices.all { it.result=="Skipped" })
                    "All voices skipped; no trained model selected. A typed all-skipped terminal is not established, so queue remains held."
                    else "Batch paused. Reconnect to the exact saved job before processing more."
            } finally {
                if (isActive) {
                    val q = state.value.batch
                    if (q != null) batchOverview(q, note)
                    else state.update { it.copy(stage="Batch held", batchRunning=false, finished=true,
                        failure="Could not durably save the queue. No submission was attempted.") }
                } else state.update { it.copy(batchRunning = false) }
            }
        }
    }

    fun continueBatch() = viewModelScope.launch {
        val q = state.value.batch ?: return@launch
        if (cancelIntent != null || state.value.batchRunning || (q.activeIndex() < 0 && q.nextIndex() < 0 && !q.paused())) return@launch
        try {
            if (q.paused()) changeBatch { it.resume() }
            launchBatch()
        } catch (_: Exception) { notice("Queue remains held; no submission was repeated.") }
    }
    fun skipVideo(index: Int) = viewModelScope.launch {
        try {
            val q = changeBatch { it.skip(index) }
            if (!state.value.batchRunning) batchOverview(q)
        } catch (_: Exception) { notice("This video could not be skipped safely.") }
    }
    fun retryVideo(index: Int) = viewModelScope.launch {
        if (state.value.batchRunning) return@launch
        try { batchOverview(changeBatch { it.retry(index) }, "Retry queued. Tap Continue queue to submit once.") }
        catch (_: Exception) { notice("Retry held. Existing or uncertain export data must be reconciled first.") }
    }
    fun cancelBatchVideo(expectedBatch: String, expectedJob: String) {
        val screen = state.value
        val q = screen.batch ?: return
        val index = q.activeIndex()
        if (q.batchId() != expectedBatch || index < 0 || q.entries()[index].jobId() != expectedJob) {
            notice("That video is no longer active. Nothing was cancelled."); return
        }
        if (!screen.validConnection || screen.saving != null || screen.reviewing != null) {
            notice("Wait for the current save or review before cancelling."); return
        }
        if (cancelIntent != null) return
        val intent = expectedBatch to expectedJob
        cancelIntent = intent
        viewModelScope.launch {
            try {
                val stopped = batchLock.withLock {
                    val exact = checkNotNull(storedBatch())
                    check(exact.batchId() == expectedBatch)
                    val paused = exact.pauseFor(expectedJob)
                    writeBatch(paused)
                    paused.activeIndex() == index && paused.entries()[index].jobId() == expectedJob
                }
                state.update { it.copy(stage = "Closing") }
                stopBackgroundProgress("Background status stopped.")
                if (!stopped) {
                    // Terminal already won, but the durable pause won before the next admission.
                    batchOverview(checkNotNull(state.value.batch), "The video already ended; the remaining queue is paused.")
                    return@launch
                }
                // Only this exact durable active identity can cancel the monitor/transport.
                // No next submission can begin while the durable queue is paused.
                check(id.isEmpty() || id == expectedJob)
                task?.cancel(); if (::worker.isInitialized) worker.current?.cancel(); task?.join()
                val observed = if (GhostlineWire.RUNTIME_REVIEWED) emptyList() else state.value.voices.filter { it.hash != null && it.bytes != null && it.savedId.isNotEmpty() }
                changeBatch { exact ->
                    check(exact.paused() && exact.pauseJob() == expectedJob && exact.activeIndex() == index && exact.entries()[index].jobId() == expectedJob)
                    observed.fold(exact) { acc, voice -> acc.exported(index, BatchQueue.Export(voice.key, voice.name,
                        voice.savedId, checkNotNull(voice.hash), checkNotNull(voice.bytes))) }
                }
                val cancellationClient = Worker(screen.base.trim().trimEnd('/'), screen.token.trim())
                val removed = withContext(Dispatchers.IO) { runCatching { if(GhostlineWire.RUNTIME_REVIEWED)cancellationClient.qualifyReviewedProtocol();cancellationClient.delete(expectedJob) }.isSuccess }
                if (!removed) { batchOverview(checkNotNull(state.value.batch), "Cancellation not confirmed; exact job and pause retained.");return@launch }
                if (!GhostlineWire.RUNTIME_REVIEWED) { batchOverview(checkNotNull(state.value.batch), "Cancellation transport acknowledged; exact termination receipt not available. Queue held.");return@launch }
                val receipt=withContext(Dispatchers.IO) { cancellationClient.cancellationReceipt(expectedJob) }
                val finalPrefix=withContext(Dispatchers.IO) { reconcileReviewed(expectedJob,index,cancellationClient) }
                check(receipt.matches(finalPrefix)) { "Cancellation final prefix completeness held" }
                val next=batchLock.withLock {
                    val exact=checkNotNull(storedBatch());check(exact.paused()&&exact.pauseJob()==expectedJob&&exact.activeIndex()==index&&exact.entries()[index].jobId()==expectedJob)
                    val canceled=exact.cancel(index);app.store.edit { check(it[batchOriginKey]==originPin(screen.base));it[batchKey]=BatchPersistence.encode(canceled);it.remove(jobKey);check(it[stringPreferencesKey("voice_events_$expectedJob")]==GhostlineWire.prefix(finalPrefix));it[stringPreferencesKey("cancel_receipt_$expectedJob")]=JSONObject().put("receipt",receipt.receipt()).put("cursor",receipt.finalCursor()).put("last",receipt.finalEventId() ?: JSONObject.NULL).put("prefix",receipt.prefixSha()).toString() };state.update { it.copy(batch=canceled) };canceled
                }
                id = ""; batchOverview(next, "Exact termination receipt verified. The remaining queue is paused.")
            } catch (_: Exception) {
                // Stale cancellation must never stop the next job or its transport.
                state.update { current -> if (current.stage == "Closing") current.copy(stage = "Batch held", failure = "Cancellation could not be reconciled.") else current }
                notice("Cancellation held; no different job was cancelled.")
            } finally { if (cancelIntent == intent) cancelIntent = null }
        }
    }
    fun batchVoices(): List<Voice> = state.value.batch?.entries()?.flatMap { entry ->
        entry.exports().map { e -> Voice(e.slot(), e.label(), "Trained", e.version(), e.sha(), e.bytes(), libraryVoice=e.libraryVoice(),marker=e.marker(),attempt=e.attempt(),eventId=e.eventId()) }
    } ?: emptyList()

    /** Restore an earlier pre-batch job without ever POSTing a new one. */
    private fun connect(existing: String) {
        if(GhostlineWire.RUNTIME_REVIEWED) { notice("Legacy saved job needs explicit reconciliation; no protocol downgrade.");return }
        val s = state.value
        if (s.stage.isNotEmpty()) return
        if (!s.validConnection) {
            notice("Enter a private worker address and bearer token.")
            return
        }
        resetEta()
        worker = Worker(s.base.trim().trimEnd('/'), s.token.trim())
        reviewClient = Worker(s.base.trim().trimEnd('/'), s.token.trim())
        state.update { it.copy(stage = "Restoring job",logGeneration=jobGeneration.incrementAndGet()) }
        task = viewModelScope.launch(Dispatchers.IO) {
            try {
                id = ConnectionPolicy.job(existing)
                log("Job $id", "Reconnected · restoring history")
                worker.observe(id, visible, { status ->
                    resetEta() // reconnect/replayed history must accumulate fresh paced samples
                    state.update { it.copy(connectionStatus = status) }
                }) { type, data, _ -> check(!data.has("protocol") && !GhostlineWire.RUNTIME_REVIEWED) { "Legacy saved job incompatible with reviewed protocol" };event(type,data) }
            } catch (e: Exception) {
                ensureActive()
                resetEta()
                state.update { it.copy(stage = "Failed", failure = e.message ?: "Connection failed") }
            }
        }
    }

    private fun exactRow(voice:Voice,generation:Long,current:Screen):Boolean =
        current.logGeneration==generation && current.voices.any { row -> row.key==voice.key &&
            (if(GhostlineWire.RUNTIME_REVIEWED)GhostlineWire.sameCandidate(generation,current.logGeneration,voice.candidate,row.candidate,id)
            else row.candidate==voice.candidate) }

    fun rename(voice:Voice,generation:Long,name: String) {
        if (name.length <= 64) state.update { s ->
            if(!exactRow(voice,generation,s))s else s.copy(voices=s.voices.map { if(it.key==voice.key&&it.candidate==voice.candidate&&it.result==null)it.copy(name=name) else it })
        }
    }

    fun play(voice:Voice,generation:Long) {
        val current=state.value
        if(!exactRow(voice,generation,current)||current.stage!="Review voices")return
        val key=voice.key
        if (current.playing != null) {
            if(current.playing==key){sample?.cancel();reviewClient.current?.cancel()}
            return
        }
        val exactJob=id
        val exactClient=reviewClient
        state.update { it.copy(playing = key) }
        sample = viewModelScope.launch {
            try {
                check(id==exactJob&&exactRow(voice,generation,state.value))
                val candidate=voice.candidate
                val pinned=if(GhostlineWire.RUNTIME_REVIEWED) withContext(Dispatchers.IO) { exactClient.previewReviewed(checkNotNull(candidate)) } else null
                val pcm=pinned?.pcm ?: withContext(Dispatchers.IO) { exactClient.preview(exactJob,key) }
                check(id==exactJob&&exactRow(voice,generation,state.value))
                val format = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(24000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
                val track = AudioTrack.Builder().setAudioFormat(format)
                    .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm.size).build()
                try {
                    check(track.write(pcm, 0, pcm.size) == pcm.size)
                    ensureActive();check(id==exactJob&&exactRow(voice,generation,state.value))
                    track.play()
                    delay(pcm.size / 48L + 150L)
                    if(pinned!=null&&id==exactJob)state.update { current -> if(!exactRow(voice,generation,current))current else current.copy(voices=current.voices.map { row -> if(row.key==key&&pinned.ticket.matches(row.candidate)) row.copy(previewTicket=pinned.ticket) else row }) }
                } finally { track.release() }
            } catch (e: Exception) {
                ensureActive()
                if(exactRow(voice,generation,state.value))notice("Preview failed · ${e.message}")
            } finally {
                state.update { current -> if(exactRow(voice,generation,current)&&current.playing==key)current.copy(playing=null) else current }
            }
        }
    }

    private suspend fun persistReviewedReceipt(job: String,c: GhostlineWire.Candidate,r: GhostlineWire.ReviewReceipt) {
        check(id==job&&c.job()==job&&r.job()==job&&r.protocol()==GhostlineWire.PROTOCOL&&r.slot()==c.slot())
        val key=stringPreferencesKey("review_receipt_${job}_${c.slot()}")
        val value=JSONObject().put("protocol",r.protocol()).put("job_id",r.job()).put("verified",r.verified()).put("name",r.name()).put("manifest",r.manifest()).put("sample",r.sample()).put("preview",r.preview()).put("receipt",r.receipt() ?: JSONObject.NULL).toString()
        val claim=stringPreferencesKey("review_once_${job}_${c.slot()}")
        app.store.edit { val previous=it[key];check(previous==null||previous==value);check(it[claim]==GhostlineWire.reviewClaim(c,r.verified(),r.name()));it[key]=value }
        state.update { current -> current.copy(voices=current.voices.map { voice -> if(voice.key==c.slot()&&voice.candidate==c) voice.copy(name=r.name().ifBlank{voice.name},result=if(r.verified())"Verified" else "Skipped",previewTicket=null) else voice }) }
    }
    fun review(voice: Voice, verified: Boolean, generation:Long) {
        val s = state.value
        if(!exactRow(voice,generation,s))return
        if (s.reviewing != null || s.playing != null || s.stage != "Review voices") return
        val reviewedJob = id
        val candidate=voice.candidate
        if(GhostlineWire.RUNTIME_REVIEWED&&(candidate==null||candidate.job()!=reviewedJob||verified&&(!candidate.eligible()||voice.previewTicket?.matches(candidate)!=true))) { notice("Listen to the exact eligible sample before confirming.");return }
        if (!reviewedJob.matches(Regex("[a-f0-9]{32}"))) return
        val exactClient=reviewClient
        state.update { it.copy(reviewing = voice.key) }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    check(id == reviewedJob && state.value.stage == "Review voices" && exactRow(voice,generation,state.value))
                    if(GhostlineWire.RUNTIME_REVIEWED){val current=state.value.voices.find{it.key==voice.key};check(current?.candidate==candidate&&(!verified||current?.previewTicket?.matches(candidate)==true))}
                    val claim = stringPreferencesKey("review_once_${reviewedJob}_${ConnectionPolicy.speaker(voice.key)}")
                    val video = s.batch?.activeIndex()?.takeIf { it >= 0 }
                    val prefix = if (video == null) "" else "Video ${video + 1} · "
                    val fallback = "${prefix}Unknown voice ${s.voices.indexOfFirst { it.key == voice.key }.coerceAtLeast(0) + 1}"
                    val name=if(candidate!=null)GhostlineWire.requestedLabel(voice.name,fallback,verified) else voice.name.trim().ifBlank { fallback }
                    val claimValue=if(candidate==null)"pending" else GhostlineWire.reviewClaim(candidate,verified,name)
                    var first=false
                    app.store.edit { if(it[claim]==null){it[claim]=claimValue;first=true} }
                    check(first) { "Review already submitted or uncertain; reconcile exact worker result." }
                    check(id==reviewedJob&&exactRow(voice,generation,state.value))
                    if(GhostlineWire.RUNTIME_REVIEWED){ val c=checkNotNull(candidate);val receipt=exactClient.reviewPinned(c,name,verified);persistReviewedReceipt(reviewedJob,c,receipt) }
                    else exactClient.review(reviewedJob,voice.key,name,verified)
                }
            } catch (e: Exception) {
                ensureActive()
                if(exactRow(voice,generation,state.value))notice("Review failed · ${e.message}")
            } finally {
                state.update { current -> if(exactRow(voice,generation,current)&&current.reviewing==voice.key)current.copy(reviewing=null) else current }
            }
        }
    }

    var pendingDownload: Voice? = null

    fun download() {
        val voice = pendingDownload ?: return
        pendingDownload = null
        val screen = state.value
        if (screen.saving != null || !screen.validConnection || voice.hash == null || voice.bytes == null ||
            (screen.voices + batchVoices()).none { it.savedId == voice.savedId && it.hash == voice.hash && it.bytes == voice.bytes && it.marker == voice.marker && it.eventId == voice.eventId }) return
        val deliveryIdentity = try { BatchQueue.deliveryKey(voice.savedId,checkNotNull(voice.hash),checkNotNull(voice.bytes)) }
        catch (_: IllegalArgumentException) { notice("Package metadata held."); return }
        val delivery=stringPreferencesKey(if(voice.marker!=null) "reviewed_delivery_${voice.savedId}" else deliveryIdentity)
        val receiptIdentity=if(voice.marker!=null) "$deliveryIdentity:${voice.marker}:${voice.eventId}" else deliveryIdentity
        state.update { it.copy(saving = 0) }
        downloadTask = viewModelScope.launch(Dispatchers.IO) {
            try {
                if(screen.batch!=null)check(app.store.data.first()[batchOriginKey]==originPin(screen.base))
                var claimed = false
                app.store.edit { prefs ->
                    if (BatchQueue.deliveryMayBegin(prefs[delivery])) { prefs[delivery] = "pending:$receiptIdentity"; claimed = true }
                }
                if (!claimed) {
                    notice("This exact package was already saved or a prior save is uncertain. Check Downloads; no duplicate was created.")
                    return@launch
                }
                val transfer = Worker(screen.base.trim().trimEnd('/'), screen.token.trim())
                downloadClient = transfer
                val name = transfer.download(app, voice) { n -> state.update { it.copy(saving = n) } }
                app.store.edit { check(it[delivery]=="pending:$receiptIdentity");it[delivery] = "saved:$receiptIdentity" }
                notice("Saved to Downloads/$name")
            } catch (e: Exception) {
                ensureActive()
                notice("Download held · ${e.message}. Check Downloads before any retry.")
            } finally {
                downloadClient = null
                state.update { it.copy(saving = null) }
            }
        }
    }

    fun back() {
        val s = state.value
        if (s.stage == "Closing" || s.reviewing != null || s.saving != null) return
        s.batch?.let { q ->
            if (q.activeIndex() >= 0) { notice("Active video retained. Use its explicit Cancel video action if needed."); return }
            if (!q.complete()) { notice("Batch retained. Continue, retry or skip queued videos first."); return }
            state.value = Screen(true, s.base, s.token, s.url, batch = q)
            return
        }
        if (s.stage == "Batch held") { notice("Uncertain batch retained; reconcile it before starting another."); return }
        sample?.cancel()
        if (::reviewClient.isInitialized) reviewClient.current?.cancel()
        resetEta()
        state.update { it.copy(stage = "Closing") }
        stopBackgroundProgress("Background status stopped.")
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
        downloadClient?.current?.cancel()
        downloadTask?.cancel()
        progressMonitor?.let { BackgroundProgressBridge.stop(it, "Background monitoring stopped. The Dell job continues.") }
        if (::reviewClient.isInitialized) reviewClient.current?.cancel()
        if (::worker.isInitialized) worker.current?.cancel()
    }
}
