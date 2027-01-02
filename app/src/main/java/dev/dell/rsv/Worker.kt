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
private val submitOnce = http.newBuilder().retryOnConnectionFailure(false).build()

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
        // No transparent POST retry: an interrupted response can mean the job already exists.
        val once = object : RequestBody() {
            override fun contentType() = body.contentType()
            override fun contentLength() = body.contentLength()
            override fun writeTo(sink: okio.BufferedSink) = body.writeTo(sink)
            override fun isOneShot() = true
        }
        val call = submitOnce.newCall(request("").post(once).build())
        current = call
        return call.execute().use {
            if (!it.isSuccessful) throw IOException("Submission result uncertain (HTTP ${it.code})")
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
        val once = object : RequestBody() {
            override fun contentType() = body.contentType()
            override fun contentLength() = body.contentLength()
            override fun writeTo(sink: okio.BufferedSink) = body.writeTo(sink)
            override fun isOneShot() = true
        }
        val client = submitOnce.newBuilder().readTimeout(120, TimeUnit.SECONDS).build()
        execute(request("/${ConnectionPolicy.job(id)}/voices/${ConnectionPolicy.speaker(speaker)}/review").post(once), client).close()
    }

    private fun exactHeader(response:Response,name:String):String { val values=response.headers(name);check(values.size==1);return values.single() }
    private fun reviewedGate() { check(GhostlineWire.RUNTIME_REVIEWED) { "Reviewed voice protocol runtime held" } }
    private fun boundedJson(response: Response): String {
        val body = checkNotNull(response.body)
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        body.byteStream().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                check(n > 0 && out.size() + n <= GhostlineWire.MAX_JSON) { "Reviewed voice response held" }
                out.write(buf, 0, n)
            }
        }
        return Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(out.toByteArray())).toString()
    }
    fun qualifyReviewedProtocol() {
        reviewedGate()
        execute(request("").url("$base/capabilities")).use { GhostlineWire.capabilities(boundedJson(it)) }
    }
    data class ReviewedPreview(val pcm: ByteArray, val ticket: GhostlineWire.PreviewTicket)
    fun previewReviewed(c: GhostlineWire.Candidate): ReviewedPreview {
        reviewedGate()
        return execute(request("/${ConnectionPolicy.job(c.job())}/voices/${ConnectionPolicy.speaker(c.slot())}/preview")).use { response ->
            val body = checkNotNull(response.body)
            check(body.contentLength() == c.previewBytes().toLong())
            val pcm = body.byteStream().use { input ->
                val bytes = ByteArray(c.previewBytes()); var at = 0
                while (at < bytes.size) { val n = input.read(bytes,at,bytes.size-at);check(n>0);at += n }
                check(input.read() == -1);bytes
            }
            val ticket = GhostlineWire.preview(c,c.job(),exactHeader(response,"X-Ghostline-Manifest-Sha"),
                exactHeader(response,"X-Ghostline-Sample-Sha"),exactHeader(response,"X-Ghostline-Preview-Sha"),pcm)
            ReviewedPreview(pcm,ticket)
        }
    }
    fun reviewPinned(c: GhostlineWire.Candidate, name: String, verified: Boolean): GhostlineWire.ReviewReceipt {
        reviewedGate()
        val json = JSONObject().put("name",name).put("verified",verified).put("manifest_sha",c.manifest())
            .put("sample_sha",c.sample()).put("preview_sha",c.preview())
        val body = json.toString().toRequestBody("application/json".toMediaType())
        val once = object : RequestBody() {
            override fun contentType() = body.contentType()
            override fun contentLength() = body.contentLength()
            override fun writeTo(sink: okio.BufferedSink) = body.writeTo(sink)
            override fun isOneShot() = true
        }
        val client = submitOnce.newBuilder().readTimeout(120,TimeUnit.SECONDS).build()
        return execute(request("/${ConnectionPolicy.job(c.job())}/voices/${ConnectionPolicy.speaker(c.slot())}/review").post(once),client).use {
            GhostlineWire.reviewReceipt(boundedJson(it),c,verified,name)
        }
    }
    fun replayReviewed(job: String, after: Int): String {
        reviewedGate(); require(after in 0..GhostlineWire.MAX_EVENTS)
        return execute(request("/${ConnectionPolicy.job(job)}/durable-events?after=$after")).use(::boundedJson)
    }
    fun cancellationReceipt(job: String): GhostlineWire.Cancellation {
        reviewedGate()
        return execute(request("/${ConnectionPolicy.job(job)}/cancellation")).use { GhostlineWire.cancellation(boundedJson(it),job) }
    }
    fun delete(id: String) {
        val call = submitOnce.newCall(request("/${ConnectionPolicy.job(id)}").delete().build())
        current = call
        call.execute().use { response ->
            check(response.isSuccessful) { "HTTP ${response.code} ${response.message}" }
        }
    }

    @Volatile private var lastLine = 0L

    // Never close the POST, review or file transfer when the activity stops.
    @Volatile private var eventCall: Call? = null

    fun pauseEvents() {
        eventCall?.cancel()
    }

    suspend fun observe(id: String, visible: StateFlow<Boolean>, status: (String?) -> Unit,
                        receive: suspend (String, JSONObject, String) -> Unit) = coroutineScope {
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

    private suspend fun consume(id: String, visible: StateFlow<Boolean>, status: (String?) -> Unit, receive: suspend (String, JSONObject, String) -> Unit) {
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
                                val raw = data.joinToString("\n")
                                receive(type, JSONObject(raw), raw)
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
                status("Reconnecting to your PCâ€¦ Check Tailscale if this persists.")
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
        val version = ConnectionPolicy.job(voice.savedId)
        val name = "RVC-${label.take(48).ifBlank { "Voice" }}-$version.zip"
        val builder = request("").url("$base/voices/${voice.savedId}/rvc")
        execute(builder).use { response ->
            val body = response.body!!
            val length = body.contentLength()
            val limit = if (voice.marker != null) GhostlineWire.MAX_ZIP else 1073741824L
            check(length in 1L..limit && voice.bytes == length) { "Package size does not match verified metadata" }
            if (voice.marker != null) {
                reviewedGate()
                check(exactHeader(response,"X-Ghostline-Archive-Sha") == hash) { "Versioned archive digest header mismatch" }
            }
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
            fun verifyStored(input: java.io.InputStream) {
                val digest = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(65536)
                var total = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    check(count > 0 && total + count <= length)
                    digest.update(buffer, 0, count); total += count
                }
                check(total == length && digest.digest().joinToString("") { "%02x".format(it) } == hash) {
                    "Stored package readback mismatch"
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
                    // The provider may rename on collision. Hold rather than creating a second version filename.
                    fun exactName(): Boolean = resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
                        ?.use { it.count == 1 && it.moveToFirst() && it.getString(0) == name } == true
                    check(exactName()) { "Exact version filename unavailable" }
                    checkNotNull(resolver.openOutputStream(uri)).use { write(it) }
                    checkNotNull(resolver.openInputStream(uri)).use { verifyStored(it) }
                    values.clear()
                    values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                    check(resolver.update(uri, values, null, null) == 1 && exactName())
                    checkNotNull(resolver.openInputStream(uri)).use { verifyStored(it) }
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
                    file.inputStream().use { verifyStored(it) }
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
