package dev.dell.rsv

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import android.content.ClipboardManager
import android.content.ClipData
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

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
                if (it) model.download() else model.notice("Storage permission required to save")
            }
            LaunchedEffect(s.notice) {
                s.notice?.let {
                    Toast.makeText(this@MainActivity, it, Toast.LENGTH_LONG).show()
                    model.notice(null)
                }
            }
            MaterialTheme(colorScheme = if (isSystemInDarkTheme())
                darkColorScheme(primary = Color(0xFF79DEC5))
            else lightColorScheme(primary = Color(0xFF006B58))) {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.safeDrawingPadding().imePadding().padding(20.dp)) {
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
private fun Connection(s: Screen, model: JobModel) {
    val clipboard = checkNotNull(LocalContext.current.getSystemService(ClipboardManager::class.java))
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("RVC Voice Trainer", style = MaterialTheme.typography.headlineLarge)
        Text("Worker connection", style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(s.base, { model.connection(it, s.token) }, Modifier.fillMaxWidth(),
            enabled = s.loaded, label = { Text("Worker base URL") }, singleLine = true,
            placeholder = { Text("http://dell-hostname:8000") },
            isError = s.base.isNotEmpty() && !s.validBase)
        OutlinedTextField(s.token, { model.connection(s.base, it) }, Modifier.fillMaxWidth(),
            enabled = s.loaded, label = { Text("Bearer token (optional)") }, singleLine = true,
            visualTransformation = PasswordVisualTransformation())
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        OutlinedTextField(s.url, model::video, Modifier.fillMaxWidth(),
            label = { Text("YouTube URL") }, maxLines = 3,
            isError = s.url.isNotEmpty() && !s.validVideo)
        Text("Use only voices you have permission to clone.", style = MaterialTheme.typography.bodySmall)
        Row(Modifier.align(Alignment.End)) {
            TextButton({ model.video(clipboard.primaryClip?.getItemAt(0)?.text?.toString().orEmpty().trim()) }) { Text("Paste") }
            TextButton({ model.video("") }) { Text("Clear") }
        }
        Button(model::start, Modifier.fillMaxWidth().height(52.dp), enabled = s.validBase && s.validVideo) {
            Text("Start")
        }
    }
}

@Composable
private fun ColumnScope.Status(s: Screen, model: JobModel, save: (Voice) -> Unit) {
    val activity = LocalContext.current as android.app.Activity
    BackHandler {
        if (s.finished || s.failure != null) model.back() else activity.moveTaskToBack(true)
    }
    val clipboard = checkNotNull(LocalContext.current.getSystemService(ClipboardManager::class.java))
    var full by remember { mutableStateOf(false) }
    val lines = if (full) s.lines else s.summary
    val scroll = rememberLazyListState()
    val reviewing = s.stage == "Review voices"
    LaunchedEffect(lines.size, reviewing, s.finished, full) {
        if (reviewing) {
            val next = s.voices.indexOfFirst { it.result == null }
            if (next >= 0) scroll.scrollToItem(next)
        } else if (lines.isNotEmpty() && !scroll.isScrollInProgress) scroll.scrollToItem(lines.lastIndex + if (!s.finished) 0 else s.voices.count { it.hash != null })
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically) {
        Text(if (full) "Full log" else "Job summary", style = MaterialTheme.typography.titleLarge)
        TextButton({ full = !full }) { Text(if (full) "Summary" else "Full log") }
    }
    Text("${s.stage}  ·  ${s.percent}%", Modifier.padding(vertical = 12.dp))
    LinearProgressIndicator(progress = { s.percent / 100f }, modifier = Modifier.fillMaxWidth())
    if (!s.finished && s.failure == null) {
        Text(s.connectionStatus ?: "Runs on your PC. Reopen to catch up.", style = MaterialTheme.typography.bodySmall)
    }
    s.failure?.let { Text(it, Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.error) }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton({ clipboard.setPrimaryClip(ClipData.newPlainText("RVC logs", lines.joinToString("\n").takeLast(350000))) }) { Text("Copy Logs") }
        TextButton(model::clear) { Text("Clear") }
        TextButton(model::back) { Text(if (s.failure != null || s.finished) "Back" else "Cancel") }
    }
    LazyColumn(Modifier.weight(1f).fillMaxWidth().background(Color(0xFF0C1C1B), RoundedCornerShape(14.dp)),
        state = scroll, contentPadding = PaddingValues(12.dp)) {
        if (reviewing) {
            items(s.voices, key = { it.key }) { voice ->
                Card(Modifier.fillMaxWidth().padding(bottom = 10.dp)) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("${voice.key}  ·  ${voice.result ?: "Needs review"}",
                            style = MaterialTheme.typography.labelMedium)
                        if (voice.result == null) {
                            val idle = s.reviewing == null && s.playing == null
                            OutlinedTextField(voice.name, { model.rename(voice.key, it) },
                                Modifier.fillMaxWidth(), singleLine = true, enabled = s.reviewing == null,
                                label = { Text("Voice name") })
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                TextButton({ model.play(voice.key) }, enabled = idle || s.playing == voice.key) {
                                    Text(if (s.playing == voice.key) "Stop" else "Play sample")
                                }
                                TextButton({ model.review(voice, false) }, enabled = idle) { Text("Skip") }
                            }
                            Button({ model.review(voice, true) }, Modifier.fillMaxWidth(),
                                enabled = idle && voice.name.isNotBlank()) {
                                Text(if (s.reviewing == voice.key) "Confirming…" else "Verify for training")
                            }
                        } else Text(voice.name)
                    }
                }
            }
        }
        items(lines) { line ->
            Text(line, Modifier.padding(bottom = if (full) 0.dp else 8.dp),
                color = if ("Warning ·" in line) Color(0xFFFFCA80) else Color(0xFFBDEADB),
                fontFamily = if (full) FontFamily.Monospace else FontFamily.Default,
                fontSize = if (full) 12.sp else 15.sp, lineHeight = if (full) 17.sp else 21.sp)
        }
        if (s.finished) {
            items(s.voices.filter { it.hash != null }) { voice ->
                FilledTonalButton({ save(voice) }, Modifier.fillMaxWidth().padding(top = 6.dp), enabled = s.saving == null) {
                    Text("Download ${voice.name} · RVC ZIP")
                }
            }
        }
    }
    s.saving?.let { percent ->
        Text("Downloading RVC ZIP · $percent%", Modifier.padding(top = 10.dp))
        LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth())
    }
}
