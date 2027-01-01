package dev.dell.rsv

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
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
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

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
                        else Status(s, model) { voice ->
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
            Section("02 · Choose a recording", "Use only a recording and speakers you are authorized to train.")
            OutlinedTextField(
                value = s.url,
                onValueChange = model::video,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("YouTube video URL") },
                placeholder = { Text("https://www.youtube.com/watch?v=…") },
                maxLines = 3,
                supportingText = {
                    Text(if (s.url.isNotEmpty() && !s.validVideo) "Enter a valid YouTube video link." else "Preview and verify every identified voice before training.")
                },
                isError = s.url.isNotEmpty() && !s.validVideo,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done)
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = {
                    val clip = clipboard.primaryClip
                    if (clip != null && clip.itemCount > 0) {
                        model.video(clip.getItemAt(0).text?.toString().orEmpty().trim())
                    }
                }) { Text("Paste link") }
                TextButton(onClick = { model.video("") }, enabled = s.url.isNotEmpty()) { Text("Clear") }
            }
        }
        Button(
            onClick = model::start,
            modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp),
            enabled = s.validConnection && s.validVideo,
            shape = RoundedCornerShape(14.dp)
        ) { Text("Start voice review", fontWeight = FontWeight.SemiBold) }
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
                Text("JOB STATUS", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(s.stage, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            }
            Text(
                "$percent%", style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary
            )
        }
        LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth())
        if (!s.finished && s.failure == null) Text(
            s.connectionStatus ?: "Training runs on your Dell. Reopen the app to catch up.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall
        )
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
                Text("Speaker ${index + 1}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(voice.key, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                onValueChange = { model.rename(voice.key, it) },
                modifier = Modifier.fillMaxWidth(),
                enabled = s.reviewing == null,
                singleLine = true,
                label = { Text("Voice name") },
                supportingText = { Text("Name for the trained RVC ZIP.") },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done)
            )
            OutlinedButton(
                onClick = { model.play(voice.key) },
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
                onClick = { model.review(voice, true) },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                enabled = idle && voice.name.isNotBlank(),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text(if (s.reviewing == voice.key) "Confirming…" else "Verify for training")
            }
            TextButton(
                onClick = { model.review(voice, false) },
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
private fun ColumnScope.Status(s: Screen, model: JobModel, save: (Voice) -> Unit) {
    val activity = LocalContext.current as Activity
    val clipboard = checkNotNull(activity.getSystemService(ClipboardManager::class.java))
    val terminal = s.finished || s.failure != null
    val closing = s.stage == "Closing"
    val reviewing = s.stage == "Review voices"
    val pending = s.voices.count { it.result == null }
    val packages = if (s.finished) s.voices.filter { it.hash != null } else emptyList()
    var full by rememberSaveable { mutableStateOf(false) }
    var confirmCancel by rememberSaveable { mutableStateOf(false) }
    val lines = if (full) s.lines else s.summary
    val scroll = rememberLazyListState()
    val scope = rememberCoroutineScope()

    BackHandler {
        if (closing || s.saving != null || !terminal) activity.moveTaskToBack(true)
        else model.back()
    }
    if (confirmCancel && !terminal && !closing) {
        AlertDialog(
            onDismissRequest = { confirmCancel = false },
            title = { Text("Cancel this job?") },
            text = { Text("This stops training on your Dell and requests removal of the active job's temporary files. Saved packages are not removed.") },
            confirmButton = {
                Button(onClick = { confirmCancel = false; model.back() }) { Text("Cancel job") }
            },
            dismissButton = { TextButton(onClick = { confirmCancel = false }) { Text("Keep running") } }
        )
    }
    LazyColumn(
        Modifier.weight(1f).fillMaxWidth(),
        state = scroll, contentPadding = PaddingValues(bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item(key = "progress") { ProgressCard(s) }
        if (reviewing) {
            item(key = "review-heading") {
                Panel {
                    Section(
                        "Review speakers",
                        if (s.voices.isEmpty()) "Waiting for speaker samples from the Dell."
                        else "${s.voices.size - pending} of ${s.voices.size} reviewed. Training begins after every decision."
                    )
                }
            }
            itemsIndexed(s.voices, key = { _, voice -> "review:${voice.key}" }) { index, voice ->
                VoiceReviewCard(index, voice, s, model)
            }
        }
        if (s.finished) {
            item(key = "exports-heading") {
                Panel {
                    Section(
                        "RVC packages",
                        if (packages.isEmpty()) "No completed packages available for this job."
                        else "${packages.size} ready to save to Downloads."
                    )
                }
            }
            items(packages, key = { "export:${it.key}" }) { voice ->
                ExportCard(voice, saving = s.saving != null) { save(voice) }
            }
        }
        item(key = "log-controls") {
            Panel {
                Section("Activity log", "Switch between a readable summary and raw worker output.")
                Row(
                    Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(selected = !full, onClick = { full = false }, label = { Text("Summary") })
                    FilterChip(selected = full, onClick = { full = true }, label = { Text("Full log") })
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(
                        onClick = {
                            clipboard.setPrimaryClip(ClipData.newPlainText("Ghostline logs", lines.joinToString("\n").takeLast(350000)))
                            model.notice("Copied visible logs.")
                        },
                        enabled = lines.isNotEmpty(), modifier = Modifier.weight(1f)
                    ) { Text("Copy logs") }
                    TextButton(
                        onClick = model::clear, enabled = lines.isNotEmpty(), modifier = Modifier.weight(1f)
                    ) { Text("Clear") }
                }
                TextButton(
                    onClick = {
                        scope.launch {
                            val last = scroll.layoutInfo.totalItemsCount - 1
                            if (last >= 0) scroll.animateScrollToItem(last)
                        }
                    },
                    enabled = lines.isNotEmpty(), modifier = Modifier.align(Alignment.End)
                ) { Text("Jump to latest") }
            }
        }
        if (lines.isEmpty()) item(key = "empty-log") {
            Panel { Text("No log entries yet.", color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        items(lines) { line ->
            SelectionContainer {
                Text(
                    text = line,
                    modifier = Modifier.fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(8.dp))
                        .padding(horizontal = 12.dp, vertical = if (full) 7.dp else 10.dp),
                    color = if ("Warning ·" in line) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                    fontFamily = if (full) FontFamily.Monospace else FontFamily.Default,
                    fontSize = if (full) 13.sp else 15.sp,
                    lineHeight = if (full) 19.sp else 22.sp
                )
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
                onClick = { confirmCancel = true }, modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                enabled = !closing && s.reviewing == null
            ) { Text(if (closing) "Closing…" else "Cancel job") }
            FilledTonalButton(
                onClick = { activity.moveTaskToBack(true) },
                modifier = Modifier.weight(1f).heightIn(min = 48.dp)
            ) { Text("Run in background") }
        }
    }
}
