package dev.dell.rsv

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect

class MainActivity : ComponentActivity() {
    private val model by viewModels<JobModel>()

    override fun onStart() {
        super.onStart()
        model.visible(true)
    }

    override fun onStop() {
        model.visible(false)
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val s by model.screen.collectAsState()
            val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
                if (it) model.download() else {
                    model.pendingDownload = null
                    model.notice("Storage permission is required to save a ZIP.")
                }
            }
            val progressPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
                if (allowed) {
                    if (model.enableBackgroundProgress()) moveTaskToBack(true)
                } else model.notice("Notification permission declined. The Dell job continues; reopen Ghostline to check it.")
            }
            val runInBackground: () -> Unit = {
                if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                    progressPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                else if (model.enableBackgroundProgress()) moveTaskToBack(true)
            }
            val messages = remember { SnackbarHostState() }
            LaunchedEffect(s.notice) {
                s.notice?.let { message ->
                    messages.showSnackbar(message, withDismissAction = true)
                    if (model.screen.value.notice == message) model.notice(null)
                }
            }
            GhostlineTheme {
                Scaffold(
                    snackbarHost = { SnackbarHost(messages) },
                    containerColor = MaterialTheme.colorScheme.background,
                    contentWindowInsets = WindowInsets.safeDrawing
                ) { padding ->
                    Column(
                        Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)
                            .imePadding().padding(horizontal = 16.dp)
                    ) {
                        BrandHeader(compact = s.stage.isNotEmpty())
                        if (s.stage.isEmpty()) Connection(s, model)
                        else Status(s, model, runInBackground) { voice ->
                            model.pendingDownload = voice
                            val write = Manifest.permission.WRITE_EXTERNAL_STORAGE
                            if (Build.VERSION.SDK_INT < 29 && checkSelfPermission(write) != PackageManager.PERMISSION_GRANTED)
                                permission.launch(write)
                            else model.download()
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BrandHeader(compact: Boolean) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = if (compact) 8.dp else 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Image(
            painterResource(R.drawable.icon), contentDescription = null,
            modifier = Modifier.size(if (compact) 40.dp else 56.dp)
        )
        Column(Modifier.weight(1f)) {
            Text(
                stringResource(R.string.app_name),
                style = if (compact) MaterialTheme.typography.titleLarge else MaterialTheme.typography.headlineLarge,
                fontWeight = FontWeight.Bold
            )
            Text(
                "PRIVATE VOICE TRAINER",
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.labelSmall,
                letterSpacing = 1.sp
            )
        }
    }
}

@Composable
private fun Panel(content: @Composable ColumnScope.() -> Unit) {
    OutlinedCard(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
            content = content
        )
    }
}

@Composable
private fun Section(title: String, subtitle: String? = null) {
    Text(
        title, Modifier.semantics { heading() },
        style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold
    )
    if (subtitle != null) Text(
        subtitle, style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
private fun Tag(
    label: String,
    foreground: Color = MaterialTheme.colorScheme.onPrimaryContainer,
    background: Color = MaterialTheme.colorScheme.primaryContainer
) {
    Surface(color = background, contentColor = foreground, shape = RoundedCornerShape(10.dp)) {
        Text(
            label, Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
            style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun Connection(s: Screen, model: JobModel) {
    val clipboard = checkNotNull(LocalContext.current.getSystemService(ClipboardManager::class.java))
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(
            "Set up a voice training job",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            "Prepare speech, review each speaker, then train an RVC model on your private Dell worker.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium
        )
        Panel {
            Section("01 · Connect to your Dell", "Use the worker address and token shown by Ghostline setup.")
            if (!s.loaded) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text("Loading saved connection…", style = MaterialTheme.typography.bodySmall)
            } else {
                Tag(if (s.validConnection) "Connection details ready" else "Connection required")
            }
            OutlinedTextField(
                value = s.base,
                onValueChange = { model.connection(it, s.token) },
                modifier = Modifier.fillMaxWidth(),
                enabled = s.loaded,
                label = { Text("Private worker address") },
                singleLine = true,
                placeholder = { Text("http://100.x.y.z:8000") },
                supportingText = {
                    Text(
                        if (s.base.isNotEmpty() && !s.validBase)
                            "Use the Dell's Tailscale IPv4 address and port, not a public URL."
                        else "Same tailnet · include the port shown in setup."
                    )
                },
                isError = s.base.isNotEmpty() && !s.validBase,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next)
            )
            OutlinedTextField(
                value = s.token,
                onValueChange = { model.connection(s.base, it) },
                modifier = Modifier.fillMaxWidth(),
                enabled = s.loaded,
                label = { Text("Bearer token (required)") },
                singleLine = true,
                supportingText = {
                    Text(
                        if (s.token.isNotBlank() && !s.validToken) "Paste only the token, without spaces or the Bearer prefix."
                        else "Paste the secret token from the Dell setup window."
                    )
                },
                isError = s.token.isNotBlank() && !s.validToken,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Next)
            )
        }
        Panel {
            Section("02 · Choose recordings", "Up to eight separate authorized YouTube videos, one link per line. Local video upload is not supported by this worker.")
            OutlinedTextField(
                value = s.url,
                onValueChange = model::video,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("YouTube video links") },
                placeholder = { Text("https://www.youtube.com/watch?v=…") },
                maxLines = 6,
                supportingText = {
                    val count = ConnectionPolicy.batchVideos(s.url)?.size
                    Text(if (s.url.isNotEmpty() && count == null) "Enter up to eight distinct valid links, one per line."
                        else if (count != null) "$count video(s) · processed one at a time; review each source separately."
                        else "Detected local voices remain separate. Review before training.")
                },
                isError = s.url.isNotEmpty() && !s.validVideo,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Default)
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = {
                    val clip = clipboard.primaryClip
                    if (clip != null && clip.itemCount > 0) {
                        model.video(clip.getItemAt(0).text?.toString().orEmpty().trim())
                    }
                }) { Text("Paste links") }
                TextButton(onClick = { model.video("") }, enabled = s.url.isNotEmpty()) { Text("Clear") }
            }
        }
        Button(
            onClick = model::start,
            modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp),
            enabled = s.validConnection && s.validVideo,
            shape = RoundedCornerShape(14.dp)
        ) { Text("Start video queue", fontWeight = FontWeight.SemiBold) }
        Text(
            "Voice preparation and training run on the worker, not your phone. RVC ZIPs can be downloaded after training.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(horizontal = 2.dp)
        )
    }
}

@Composable
private fun ProgressCard(s: Screen) {
    val percent = s.percent.coerceIn(0, 100)
    Panel {
        Row(
            Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Column(Modifier.weight(1f)) {
                val batch = s.batch
                val active = batch?.activeIndex() ?: -1
                Text(if (active >= 0) "VIDEO ${active + 1}/${batch!!.entries().size} STATUS"
                    else if (batch != null) "LAST VIDEO STATUS" else "JOB STATUS",
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(s.stage, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Text(
                "$percent%", style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary
            )
        }
        LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth())
        s.batch?.let { q ->
            Text("Queue: ${q.completed()} complete · ${q.partial()} partial · ${q.failed()} failed · ${q.canceled()} cancelled · ${q.entries().size} total",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (!s.finished && s.failure == null && s.stage != "Closing") {
            val estimate = s.eta
            var elapsed by remember(estimate) { mutableLongStateOf(SystemClock.elapsedRealtime()) }
            LaunchedEffect(estimate) {
                while (true) {
                    elapsed = SystemClock.elapsedRealtime()
                    delay(1000)
                }
            }
            val caption = when {
                s.stage == "Review voices" -> "Waiting for voice review"
                s.connectionStatus != null -> "Estimating…"
                else -> estimate.caption(elapsed)
            }
            Text("Current voice ETA: $caption", Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (!s.finished && s.failure == null) Text(
            s.connectionStatus ?: if (s.backgroundNoticeActive)
                "Background progress notification active."
            else "Training runs on your Dell. Tap Run in background for a progress notification.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall
        )
    }
}

@Composable
private fun JobOutcomeCard(s: Screen) {
    if (s.failure == null && s.saving == null) return
    Panel {
        s.failure?.let {
            Surface(
                color = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                shape = RoundedCornerShape(12.dp)
            ) {
                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text("Job error", fontWeight = FontWeight.Bold)
                    SelectionContainer { Text(it, style = MaterialTheme.typography.bodyMedium) }
                    Text("Check that the Dell worker and Tailscale are connected.", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        s.saving?.let {
            val download = it.coerceIn(0, 100)
            Text("Saving RVC ZIP · $download%", style = MaterialTheme.typography.labelLarge)
            LinearProgressIndicator(progress = { download / 100f }, modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun VoiceReviewCard(index: Int, voice: Voice, s: Screen, model: JobModel) {
    Panel {
        Row(
            Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Column(Modifier.weight(1f)) {
                Text("Detected voice ${index + 1}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text("Local group · identity unknown", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                voice.candidate?.let { c ->
                    val seconds=c.cleanSeconds()
                    Text(if(seconds>=0) "$seconds s clean non-overlap sample" else "Clean duration not established",style=MaterialTheme.typography.bodySmall)
                    Text(when(c.suggestion()){ "review_candidate" -> if(c.eligible()) "Candidate for explicit review" else "Training held"; "short_preview" -> "Short sample · preview only"; else -> "Uncertain sample · preview only" },style=MaterialTheme.typography.bodySmall)
                }
            }
            when (voice.result) {
                "Verified", "Trained" -> Tag(voice.result ?: "Verified", MaterialTheme.colorScheme.tertiary, MaterialTheme.colorScheme.surfaceVariant)
                "Skipped" -> Tag("Skipped", MaterialTheme.colorScheme.onSurfaceVariant, MaterialTheme.colorScheme.surfaceVariant)
                else -> Tag(voice.result ?: "Needs review")
            }
        }
        if (voice.result == null) {
            val idle = s.reviewing == null && s.playing == null
            OutlinedTextField(
                value = voice.name,
                onValueChange = { model.rename(voice,s.logGeneration,it) },
                modifier = Modifier.fillMaxWidth(),
                enabled = s.reviewing == null,
                singleLine = true,
                label = { Text("Optional label") },
                supportingText = { Text("Unknown labels work without naming. No real identity or automatic library merge.") },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done)
            )
            OutlinedButton(
                onClick = { model.play(voice,s.logGeneration) },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                enabled = idle || s.playing == voice.key,
                shape = RoundedCornerShape(12.dp)
            ) { Text(if (s.playing == voice.key) "Stop sample" else "Play sample") }
            Text(
                "Listen first. Verify only recordings and voices you have explicit permission to train.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall
            )
            Button(
                onClick = { model.review(voice,true,s.logGeneration) },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                enabled = idle && (voice.candidate == null && !GhostlineWire.RUNTIME_REVIEWED || voice.candidate?.eligible()==true && voice.previewTicket?.matches(voice.candidate)==true),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text(if (s.reviewing == voice.key) "Confirming…" else "Use this local voice")
            }
            TextButton(
                onClick = { model.review(voice,false,s.logGeneration) },
                modifier = Modifier.align(Alignment.End),
                enabled = idle
            ) { Text("Skip this voice") }
        } else Text(voice.name, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun ExportCard(voice: Voice, saving: Boolean, onSave: () -> Unit) {
    Panel {
        Text(voice.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Text(
            "RVC ZIP · inference checkpoint (.pth) + matching index (.index)",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        FilledTonalButton(
            onClick = onSave,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            enabled = !saving
        ) { Text("Download RVC ZIP") }
    }
}

@Composable
private fun ColumnScope.Status(s: Screen, model: JobModel, background: () -> Unit, save: (Voice) -> Unit) {
    val activity = LocalContext.current as Activity
    val clipboard = checkNotNull(activity.getSystemService(ClipboardManager::class.java))
    val terminal = (s.finished || s.failure != null) && !s.batchRunning
    val closing = s.stage == "Closing"
    val reviewing = s.stage == "Review voices"
    val pending = s.voices.count { it.result == null }
    val packages = if (s.finished) s.voices.filter { it.hash != null } else emptyList()
    var full by rememberSaveable { mutableStateOf(false) }
    var confirmCancel by rememberSaveable { mutableStateOf(false) }
    var confirmBatch by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmJob by rememberSaveable { mutableStateOf<String?>(null) }
    var showQueue by rememberSaveable { mutableStateOf(false) }
    val requestCancel: () -> Unit = {
        val q = s.batch
        if (q == null) { confirmBatch = null; confirmJob = null; confirmCancel = true }
        else {
            val active = q.activeIndex()
            if (active >= 0) {
                confirmBatch = q.batchId(); confirmJob = q.entries()[active].jobId(); confirmCancel = true
            } else model.notice("No known active video to cancel.")
        }
    }
    val lines = if (full) s.lines else s.summary
    // Key only on actual new job generation, never on pane visibility or log mode.
    val summaryScroll = key(s.logGeneration) { rememberLazyListState() }
    val fullScroll = key(s.logGeneration) { rememberLazyListState() }
    val liveTail = remember(s.logGeneration) { LogTailPolicy() }
    var liveFollowing by remember(s.logGeneration) { mutableStateOf(true) }
    val scroll = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val copyLogs = {
        clipboard.setPrimaryClip(ClipData.newPlainText("Ghostline logs", lines.joinToString("\n") { it.text }.takeLast(350000)))
        model.notice("Copied visible logs.")
    }

    BackHandler {
        if (closing || s.saving != null || !terminal) activity.moveTaskToBack(true)
        else model.back()
    }
    if (confirmCancel && !closing && (!terminal || confirmBatch != null)) {
        AlertDialog(
            onDismissRequest = { confirmCancel = false },
            title = { Text(if (confirmBatch == null) "Cancel this job?" else "Cancel this video?") },
            text = { Text("Requests cancellation of only the reviewed active job and its temporary files. Existing exports remain; the rest of the batch pauses.") },
            confirmButton = {
                Button(onClick = {
                    confirmCancel = false
                    val batch = confirmBatch; val job = confirmJob
                    if (batch != null && job != null) model.cancelBatchVideo(batch, job) else if (batch == null) model.back()
                }) { Text("Confirm cancel") }
            },
            dismissButton = { TextButton(onClick = { confirmCancel = false }) { Text("Keep running") } }
        )
    }
    // Keep progress/ETA visible while the user reads the log. Review and exports are
    // never auto-scrolled away while the user is making decisions.
    ProgressCard(s)
    if (s.batch != null && !reviewing && !terminal) {
        TextButton(onClick = { showQueue = !showQueue }) { Text(if (showQueue) "Return to live log" else "Queue & exports") }
    }
    if (!reviewing && !terminal && !showQueue) {
        LiveActivityLog(lines, full, { full = it }, copyLogs, {
            model.clear(); liveTail.reset(); liveFollowing = true
        }, if (full) fullScroll else summaryScroll, liveTail, liveFollowing, { liveFollowing = it })
    } else {
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            state = scroll, contentPadding = PaddingValues(bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (s.failure != null || s.saving != null) item(key = "job-outcome") { JobOutcomeCard(s) }
            if (reviewing) {
                item(key = "review-heading") {
                    Panel {
                        Section("Review speakers",
                            if (s.voices.isEmpty()) "Waiting for speaker samples from the Dell."
                            else "${s.voices.size - pending} of ${s.voices.size} reviewed. Training begins after every decision.")
                    }
                }
                itemsIndexed(s.voices, key = { _, voice -> "review:${voice.key}" }) { index, voice ->
                    VoiceReviewCard(index, voice, s, model)
                }
            }
            if (s.batch != null) {
                batchQueueItems(s, model, save, requestCancel)
            } else if (s.finished) {
                item(key = "exports-heading") {
                    Panel { Section("RVC packages",
                        if (packages.isEmpty()) "No completed packages available for this job."
                        else "${packages.size} ready to save to Downloads.") }
                }
                items(packages, key = { "export:${it.key}" }) { voice ->
                    ExportCard(voice, saving = s.saving != null) { save(voice) }
                }
            }
            if (!showQueue || reviewing || terminal || s.batch == null) {
            item(key = "log-controls") {
                LogControls(full, { full = it }, lines.isNotEmpty(), copyLogs, model::clear, null) {
                    scope.launch {
                        val last = scroll.layoutInfo.totalItemsCount - 1
                        if (last >= 0) scroll.animateScrollToItem(last)
                    }
                }
            }
            if (lines.isEmpty()) item(key = "empty-log") { EmptyLog() }
            items(lines, key = { "log:${it.id}" }) { entry -> ActivityLogLine(entry, full) }
            }
        }
    }
    HorizontalDivider()
    if (terminal) {
        Button(
            onClick = model::back,
            modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp).heightIn(min = 48.dp),
            enabled = !closing && s.saving == null
        ) { Text("Back to setup") }
    } else {
        Row(
            Modifier.fillMaxWidth().padding(vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = requestCancel, modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                enabled = !closing && s.reviewing == null && s.saving == null &&
                    (s.batch == null || s.batch.activeIndex() >= 0)
            ) { Text(if (closing) "Closing…" else if (s.batch != null) "Cancel video" else "Cancel job") }
            FilledTonalButton(
                onClick = { if (closing) activity.moveTaskToBack(true) else background() },
                modifier = Modifier.weight(1f).heightIn(min = 48.dp)
            ) { Text("Run in background") }
        }
    }
}


@Composable
private fun LogControls(
    full: Boolean, setFull: (Boolean) -> Unit, hasLines: Boolean,
    copy: () -> Unit, clear: () -> Unit, following: Boolean?, jump: () -> Unit
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Activity log", Modifier.weight(1f).semantics { heading() },
                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            TextButton(onClick = jump, enabled = hasLines) {
                Text(if (following == null) "Jump to latest" else "Jump to live")
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(selected = !full, onClick = { setFull(false) }, label = { Text("Summary") })
            FilterChip(selected = full, onClick = { setFull(true) }, label = { Text("Full log") })
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (following != null) Text(if (following) "Following live" else "Reading earlier logs",
                Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall)
            else Spacer(Modifier.weight(1f))
            TextButton(onClick = copy, enabled = hasLines) { Text("Copy") }
            TextButton(onClick = clear, enabled = hasLines) { Text("Clear") }
        }
    }
}

@Composable
private fun EmptyLog() {
    Panel { Text("No log entries yet.", color = MaterialTheme.colorScheme.onSurfaceVariant) }
}

@Composable
private fun ActivityLogLine(entry: LogEntry, full: Boolean) {
    SelectionContainer {
        Text(
            text = entry.text,
            modifier = Modifier.fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(8.dp))
                .padding(horizontal = 12.dp, vertical = if (full) 7.dp else 10.dp),
            color = if ("Warning ·" in entry.text) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            fontFamily = if (full) FontFamily.Monospace else FontFamily.Default,
            fontSize = if (full) 13.sp else 15.sp,
            lineHeight = if (full) 19.sp else 22.sp
        )
    }
}

@Composable
private fun ColumnScope.LiveActivityLog(
    lines: List<LogEntry>, full: Boolean, setFull: (Boolean) -> Unit,
    copy: () -> Unit, clear: () -> Unit, scroll: LazyListState,
    tail: LogTailPolicy, following: Boolean, setFollowing: (Boolean) -> Unit
) {
    DisposableEffect(scroll, tail) { onDispose { tail.paneDetached() } }
    LaunchedEffect(scroll, tail) {
        snapshotFlow { scroll.isScrollInProgress to !scroll.canScrollBackward }.collect { (moving, atTail) ->
            tail.scrollChanged(moving, atTail)
            setFollowing(tail.following())
        }
    }
    // A new sequence ID triggers even after the bounded list starts dropping the oldest rows.
    // Snap only when follow is enabled; do not interrupt a user scroll or fling.
    LaunchedEffect(lines.lastOrNull()?.id, following, scroll.isScrollInProgress) {
        if (tail.shouldAnchor(scroll.isScrollInProgress, lines.size)) scroll.requestScrollToItem(0)
    }
    LogControls(full, setFull, lines.isNotEmpty(), copy, clear, following) {
        tail.jumpToLive()
        setFollowing(true)
        if (lines.isNotEmpty()) scroll.requestScrollToItem(0)
    }
    LazyColumn(
        Modifier.weight(1f).fillMaxWidth(),
        state = scroll, reverseLayout = true,
        contentPadding = PaddingValues(bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp)
    ) {
        if (lines.isEmpty()) item(key = "empty-log") { EmptyLog() }
        items(lines.asReversed(), key = { it.id }) { entry -> ActivityLogLine(entry, full) }
    }
}


private fun LazyListScope.batchQueueItems(s: Screen, model: JobModel, save: (Voice) -> Unit, requestCancel: () -> Unit) {
    val q = s.batch ?: return
    item(key = "batch-heading") {
        Panel {
            Section("Video queue", "Separate sources, review decisions and exports. No automatic cross-video merging.")
            if (!s.batchRunning && (q.activeIndex() >= 0 || q.nextIndex() >= 0 || q.paused() && !q.complete())) {
                Button(onClick = { model.continueBatch() }, modifier = Modifier.fillMaxWidth()) {
                    Text(if (q.activeIndex() >= 0) "Resume saved job" else "Continue queue")
                }
            }
        }
    }
    q.entries().forEachIndexed { index, entry ->
        item(key = "batch:${entry.sourceId()}") {
            Panel {
                Section("Video ${index + 1} · ${entry.phase().name.lowercase().replaceFirstChar { it.uppercase() }}",
                    "YouTube source: ${entry.sourceId()}")
                Text("${entry.exports().size} exported package(s) from this source", style = MaterialTheme.typography.bodySmall)
                if (entry.priorJobs().isNotEmpty()) Text("${entry.priorJobs().size} earlier attempt(s) retained.", style = MaterialTheme.typography.bodySmall)
                when (entry.phase()) {
                    BatchQueue.Phase.HELD ->
                        Text("Submission outcome uncertain. No repeat POST is allowed.", color=MaterialTheme.colorScheme.error)
                    BatchQueue.Phase.SUBMITTING -> Text("Submitting once; waiting for the worker. No repeat POST.")
                    BatchQueue.Phase.QUEUED, BatchQueue.Phase.REJECTED ->
                        TextButton(onClick = { model.skipVideo(index) }) { Text("Skip this video") }
                    BatchQueue.Phase.ACTIVE ->
                        if (!s.batchRunning) TextButton(onClick = requestCancel, enabled = s.saving == null) { Text("Cancel saved job") }
                    BatchQueue.Phase.PARTIAL ->
                        Text("Some voices exported; other training failed. Existing results remain available.", style=MaterialTheme.typography.bodySmall)
                    else -> Unit
                }
                if (!s.batchRunning && !q.paused() && (entry.phase() == BatchQueue.Phase.REJECTED ||
                        entry.phase() == BatchQueue.Phase.FAILED && entry.exports().isEmpty())) {
                    TextButton(onClick = { model.retryVideo(index) }) { Text("Queue explicit retry") }
                }
            }
        }
        items(entry.exports(), key = { "batch-export:${entry.sourceId()}:${it.version()}" }) { e ->
            val voice = Voice(e.slot(), e.label(), "Trained", e.version(), e.sha(), e.bytes(),libraryVoice=e.libraryVoice(),marker=e.marker(),attempt=e.attempt(),eventId=e.eventId())
            ExportCard(voice, saving = s.saving != null) { save(voice) }
        }
    }
}
