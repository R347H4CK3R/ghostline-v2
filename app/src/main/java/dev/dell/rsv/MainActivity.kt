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
                        else Status(s, model) {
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
        Text("RSV Voice Cloner", style = MaterialTheme.typography.headlineLarge)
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
private fun ColumnScope.Status(s: Screen, model: JobModel, save: () -> Unit) {
    BackHandler { model.back() }
    val clipboard = checkNotNull(LocalContext.current.getSystemService(ClipboardManager::class.java))
    val scroll = rememberLazyListState()
    LaunchedEffect(s.lines.size) {
        if (s.lines.isNotEmpty() && !scroll.isScrollInProgress) scroll.scrollToItem(s.lines.lastIndex)
    }
    Text("Verbose status", style = MaterialTheme.typography.headlineMedium)
    Text("${s.stage}  ·  ${s.percent}%", Modifier.padding(vertical = 12.dp))
    LinearProgressIndicator(progress = { s.percent / 100f }, modifier = Modifier.fillMaxWidth())
    s.failure?.let { Text(it, Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.error) }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton({ clipboard.setPrimaryClip(ClipData.newPlainText("RSV logs", s.lines.joinToString("\n"))) }) { Text("Copy Logs") }
        TextButton(model::clear) { Text("Clear") }
        TextButton(model::back) { Text(if (s.failure != null || s.hash != null) "Back" else "Cancel") }
    }
    LazyColumn(Modifier.weight(1f).fillMaxWidth().background(Color(0xFF0C1C1B), RoundedCornerShape(14.dp)),
        state = scroll, contentPadding = PaddingValues(12.dp)) {
        items(s.lines) { line ->
            Text(line, color = Color(0xFFBDEADB), fontFamily = FontFamily.Monospace,
                fontSize = 12.sp, lineHeight = 17.sp)
        }
    }
    if (s.hash != null && s.stage != "Closing") {
        Spacer(Modifier.height(14.dp))
        Button(save, Modifier.fillMaxWidth().height(52.dp), enabled = s.saving == null) {
            Text(s.saving?.let { "Downloading $it%" } ?: "Download .rsv")
        }
    }
}
