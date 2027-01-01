package dev.dell.rsv

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.SystemClock
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.Proxy
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

private val http = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false).authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE).build()
private val events = http.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).build()

class Worker(private val base: String, private val token: String) {
    init {
        require(ConnectionPolicy.validBase(base)) { "Use a direct private worker address." }
        require(ConnectionPolicy.validToken(token)) { "Bearer token is required." }
    }
    @Volatile var current: Call? = null
    private fun request(path: String) = Request.Builder().url("$base/jobs$path").apply {
        header("Authorization", "Bearer $token")
    }

    private fun execute(builder: Request.Builder, client: OkHttpClient = http): Response {
        val call = client.newCall(builder.build())
        current = call
        return checked(call)
    }

    private fun checked(call: Call): Response {
        val response = call.execute()
        if (!response.isSuccessful) {
            response.close()
            if (response.code >= 500) throw IOException("HTTP ${response.code}")
            error("HTTP ${response.code} ${response.message}")
        }
        return response
    }

    fun start(url: String): String {
        val body = JSONObject().put("url", url).toString().toRequestBody("application/json".toMediaType())
        return execute(request("").post(body)).use {
            ConnectionPolicy.job(JSONObject(it.body!!.string()).getString("job_id"))
        }
    }

    fun preview(id: String, speaker: String): ByteArray =
        execute(request("/${ConnectionPolicy.job(id)}/voices/${ConnectionPolicy.speaker(speaker)}/preview")).use { response ->
            val body = response.body!!
            check(body.contentLength() in 2L..480000L && body.contentLength() % 2 == 0L) { "Invalid voice sample" }
            body.bytes().also { check(it.size.toLong() == body.contentLength()) { "Incomplete voice sample" } }
        }

    fun review(id: String, speaker: String, name: String, verified: Boolean) {
        val json = JSONObject().put("name", name).put("verified", verified)
        val body = json.toString().toRequestBody("application/json".toMediaType())
        val client = http.newBuilder().readTimeout(120, TimeUnit.SECONDS).build()
        execute(request("/${ConnectionPolicy.job(id)}/voices/${ConnectionPolicy.speaker(speaker)}/review").post(body), client).close()
    }

    fun delete(id: String) {
        val call = http.newCall(request("/${ConnectionPolicy.job(id)}").delete().build())
        current = call
        call.execute().use { response ->
            check(response.isSuccessful || response.code == 404) { "HTTP ${response.code} ${response.message}" }
        }
    }

    @Volatile private var lastLine = 0L

    // Never close the POST, review or file transfer when the activity stops.
    @Volatile private var eventCall: Call? = null

    fun pauseEvents() {
        eventCall?.cancel()
    }

    suspend fun observe(id: String, visible: StateFlow<Boolean>, status: (String?) -> Unit,
                        receive: (String, JSONObject) -> Unit) = coroutineScope {
        // A vanished VPN route can leave the TCP connection half-open indefinitely.
        val watchdog = launch {
            while (isActive) {
                delay(12000)
                if (SystemClock.elapsedRealtime() - lastLine > 40000) pauseEvents()
            }
        }
        try {
            consume(id, visible, status, receive)
        } finally {
            lastLine = 0L
            watchdog.cancel()
        }
    }

    private suspend fun consume(id: String, visible: StateFlow<Boolean>, status: (String?) -> Unit, receive: (String, JSONObject) -> Unit) {
        var last = 0L
        var backoff = 1000L
        while (currentCoroutineContext().isActive) {
            visible.first { it }
            val builder = request("/${ConnectionPolicy.job(id)}/events").header("Accept", "text/event-stream")
            if (last > 0) builder.header("Last-Event-ID", last.toString())
            val call = events.newCall(builder.build())
            lastLine = SystemClock.elapsedRealtime()
            eventCall = call
            current = call
            try {
                currentCoroutineContext().ensureActive()
                if (!visible.value) continue
                checked(call).use { response ->
                    status(null)
                    val source = response.body!!.source()
                    var number = 0L
                    var type = ""
                    val data = mutableListOf<String>()
                    var dataSize = 0
                    while (currentCoroutineContext().isActive && visible.value) {
                        val line = try { source.readUtf8LineStrict(32768L) }
                        catch (e: java.io.EOFException) {
                            if (source.exhausted()) throw IOException("Stream closed", e)
                            error("Invalid event stream line")
                        }
                        lastLine = SystemClock.elapsedRealtime()
                        val value = line.substringAfter(':').trimStart()
                        when (line.substringBefore(':')) {
                            "id" -> number = value.toLongOrNull() ?: error("Invalid event ID")
                            "event" -> type = value
                            "data" -> {
                                dataSize += value.length
                                check(dataSize <= 65536) { "Event payload too large" }
                                data.add(value)
                            }
                        }
                        if (line.isEmpty() && data.isNotEmpty()) {
                            if (number > last) {
                                check(number == last + 1 && type.isNotEmpty()) { "Missing or invalid event" }
                                receive(type, JSONObject(data.joinToString("\n")))
                                last = number
                                backoff = 1000L
                                if (type == "done" || type == "error") return
                            }
                            data.clear()
                            dataSize = 0
                            number = 0L
                            type = ""
                        }
                    }
                }
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                if (!visible.value) continue
                status("Reconnecting to your PC… Check Tailscale if this persists.")
                withTimeoutOrNull(backoff) { visible.first { !it } }
                backoff = if (visible.value) minOf(backoff * 2, 30000L) else 1000L
            } finally {
                eventCall = null
            }
        }
    }

    fun download(context: Context, voice: Voice, progress: (Int) -> Unit): String {
        val hash = requireNotNull(voice.hash).also { require(it.matches(Regex("[a-f0-9]{64}"))) { "Invalid package checksum" } }
        val label = voice.name.replace(Regex("[^\\p{L}\\p{N} _-]"), "_")
        val name = "RVC-$label-${System.currentTimeMillis()}.zip"
        ConnectionPolicy.job(voice.savedId)
        val builder = request("").url("$base/voices/${voice.savedId}/rvc")
        execute(builder).use { response ->
            val body = response.body!!
            val length = body.contentLength()
            check(length in 1L..1073741824L) { "Invalid package size (maximum 1 GiB)" }
            fun write(out: OutputStream) {
                val digest = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(65536)
                val input = body.byteStream()
                var total = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    check(total + count <= length) { "Download exceeded expected length" }
                    out.write(buffer, 0, count)
                    digest.update(buffer, 0, count)
                    total += count
                    if (length > 0) progress((total * 100 / length).toInt())
                }
                check(total == length) { "Incomplete download" }
                check(digest.digest().joinToString("") { "%02x".format(it) } == hash) {
                    "Download checksum mismatch"
                }
            }
            if (Build.VERSION.SDK_INT >= 29) {
                val resolver = context.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
                try {
                    checkNotNull(resolver.openOutputStream(uri)).use { write(it) }
                    values.clear()
                    values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                    check(resolver.update(uri, values, null, null) == 1)
                } catch (e: Exception) {
                    runCatching { resolver.delete(uri, null, null) }
                    throw e
                }
            } else {
                @Suppress("DEPRECATION")
                val folder = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                folder.mkdirs()
                val file = File(folder, name)
                check(file.createNewFile()) { "Download filename already exists" }
                try {
                    file.outputStream().use { write(it) }
                } catch (e: Exception) {
                    file.delete()
                    throw e
                }
                MediaScannerConnection.scanFile(context, arrayOf(file.path), null, null)
            }
        }
        return name
    }
}
