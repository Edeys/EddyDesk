package ai.muse.gadgeteverywhere

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.Locale

/**
 * Opt-in authenticated LAN HTTP receiver (port 8788) so the user's PC
 * (Chrome extension, PowerShell/Python CLI, clipboard hotkey) can push any webpage / X post
 * to the phone for reading or a follow-up call.
 */
object DeskPushServer {
    const val PORT = 8788
    private const val TAG = "DeskPush"
    private const val MAX_BODY_BYTES = 128 * 1024

    private val listener = DeskListener(
        InetSocketAddress("0.0.0.0", PORT),
        onReady = { Log.i(TAG, "DeskPushServer listening on :$PORT") },
        onFailure = { Log.w(TAG, "DeskPushServer :$PORT ${it.javaClass.simpleName}") },
    )

    // Keep the LAN credential out of DeviceBridge.settings() and any shared profile.
    private fun prefs(context: Context) =
        context.getSharedPreferences("desk_lan", Context.MODE_PRIVATE)

    fun token(context: Context): String? =
        prefs(context).getString("token", null)?.takeIf { it.length == 32 }

    fun enabled(context: Context) = token(context) != null

    @Synchronized fun setEnabled(context: Context, enable: Boolean) {
        if (enable == enabled(context)) return
        if (enable) {
            val bytes = ByteArray(16)
            SecureRandom().nextBytes(bytes)
            val code = bytes.joinToString("") { "%02x".format(it) }
            check(prefs(context).edit().putString("token", code).commit())
            if (GadgetService.running) start(context)
        } else {
            stop()
            check(prefs(context).edit().remove("token").commit())
        }
    }

    @Synchronized fun start(context: Context) {
        val app = context.applicationContext
        if (!enabled(app)) return
        listener.start { handleClient(app, it) }
    }

    fun stop() {
        listener.stop()
        DeskReading.stopIfActive()
    }

    private fun handleClient(app: Context, sock: Socket) {
        try {
            sock.soTimeout = 10_000
            val input = BufferedInputStream(sock.getInputStream())
            val output = sock.getOutputStream()

            val headerBytes = ByteArrayOutputStream()
            var prev3 = 0; var prev2 = 0; var prev1 = 0
            while (headerBytes.size() < 16 * 1024) {
                val b = input.read()
                if (b < 0) break
                headerBytes.write(b)
                if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) break
                prev3 = prev2; prev2 = prev1; prev1 = b
            }
            val headStr = headerBytes.toString("ISO-8859-1")
            val lines = headStr.split("\r\n")
            if (lines.isEmpty()) return
            val parts = lines[0].split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase(Locale.US)
            val rawPath = parts[1]
            val path = rawPath.substringBefore('?')
            val query = rawPath.substringAfter('?', "")

            val headers = HashMap<String, String>()
            for (i in 1 until lines.size) {
                val idx = lines[i].indexOf(':')
                if (idx > 0) {
                    headers[lines[i].substring(0, idx).trim().lowercase(Locale.US)] =
                        lines[i].substring(idx + 1).trim()
                }
            }

            if (method == "GET" && path == "/health") {
                val body = JSONObject()
                    .put("ok", true)
                    .put("device", "EddyDesk")
                    .put("ip", sock.localAddress.hostAddress.orEmpty())
                    .put("port", PORT)
                    .put("connected", (DeviceBridge.current?.connection?.optString("state") ?: GadgetService.lastState) == "connected")
                    .put("call_active", CallSession.isActive())
                    .put("approval_api", 1)
                    .put("approval_ack_api", 1)
                    .put("mute_api", 1)
                    .put("saved_api", 1)
                    .put("push_api", 2)
                    .put("link_task_api", 1)
                    .put("link_queue_api", 1)
                    .put("link_history_api", 1)
                    .toString()
                writeResponse(output, 200, "OK", body)
                return
            }

            val expectedToken = token(app) ?: return
            val providedToken = headers["x-eddy-token"]
                ?: headers["x-muse-token"]
                ?: headers["authorization"]?.removePrefix("Bearer ")?.trim()
                ?: ""
            val authed = java.security.MessageDigest.isEqual(providedToken.toByteArray(), expectedToken.toByteArray())

            if (!authed) {
                writeResponse(output, 401, "Unauthorized", JSONObject().put("ok", false).put("error", "invalid token").toString())
                return
            }
            if (method == "GET" && path == "/desk/links") {
                if (app.getSystemService(android.app.KeyguardManager::class.java).isDeviceLocked) {
                    writeResponse(output, 409, "Conflict", JSONObject().put("ok", false).put("error", "Mở khóa điện thoại để xem lịch sử.").toString())
                } else {
                    val result = MuseWork.history(queryParam(query, "id"))
                    writeResponse(output, 200, "OK", result.toString())
                }
                return
            }
            if (method == "GET" && path == "/desk") {
                val status = DeskReading.status(app)
                val rows = MuseWork.rows
                status.put("link_waiting", rows.count { it.state == "queued" }).put("link_speaking", MuseWork.readingLink)
                queryParam(query, "work_id")?.let { id ->
                    val items = rows.filter { it.linkKey.isNotEmpty() && (it.id == id || it.batch == id) }.sortedBy { it.position }
                    if (items.isNotEmpty()) {
                        status.put("work_id", id).put("work_label", items.first().label)
                        status.put("work_items", JSONArray(items.map { job ->
                            JSONObject().put("id", job.id).put("position", job.position).put("label", job.label)
                                .put("voice", job.voice).put("waiting", job.state == "queued")
                                .put("in_queue", job.id in MuseWork.queuedIds)
                                .put("can_sync", job.parent.isNotBlank() && job.result.isBlank() && job.id !in MuseWork.queuedIds)
                                .put("can_read", job.result.isNotBlank() || (job.terminal && job.detail.isNotBlank()))
                        }))
                    }
                }
                writeResponse(output, 200, "OK", status.toString())
                return
            }
            if (method == "GET" && path == "/desk/saved") {
                writeResponse(output, 200, "OK", DeskReading.savedTitles(app).toString())
                return
            }
            if (method == "POST" && path == "/desk/mute") {
                val bodyJson = try {
                    JSONObject(readBody(input, headers))
                } catch (_: Exception) {
                    writeResponse(output, 400, "Bad Request", JSONObject().put("ok", false).put("error", "invalid json").toString())
                    return
                }
                val minutes = bodyJson.optInt("minutes", -1)
                if (minutes !in 0..240) {
                    writeResponse(output, 400, "Bad Request", JSONObject().put("ok", false).put("error", "minutes must be 0..240").toString())
                    return
                }
                if (minutes == 0) WakeWord.unmute() else WakeWord.muteFor(minutes * 60_000L)
                writeResponse(output, 200, "OK", DeskReading.status(app).toString())
                return
            }
            if (path.startsWith("/approval/")) {
                if (method == "GET" && path == "/approval/status") {
                    val id = queryParam(query, "id") ?: ""
                    val wait = queryParam(query, "wait")?.toIntOrNull() ?: 20
                    val res = PcApprovalBroker.status(id, wait)
                    writeResponse(output, 200, "OK", res.toString())
                    return
                }
                if (method == "POST" && path in setOf("/approval/request", "/approval/cancel", "/approval/result")) {
                    val bodyJson = try {
                        JSONObject(readBody(input, headers))
                    } catch (_: Exception) {
                        writeResponse(output, 400, "Bad Request", JSONObject().put("ok", false).put("error", "invalid json").toString())
                        return
                    }
                    val res = when (path) {
                        "/approval/request" -> PcApprovalBroker.request(bodyJson)
                        "/approval/result" -> PcApprovalBroker.reportOutcome(bodyJson)
                        else -> PcApprovalBroker.cancel(bodyJson.optString("id", "").trim())
                    }
                    writeResponse(output, 200, "OK", res.toString())
                    return
                }
                writeResponse(output, 404, "Not Found", JSONObject().put("ok", false).put("error", "not found").toString())
                return
            }

            if (method == "POST" && path in setOf("/push", "/push/control")) {
                val body = try { JSONObject(readBody(input, headers)) } catch (_: Exception) {
                    writeResponse(output, 400, "Bad Request", JSONObject().put("ok", false).put("error", "invalid json").toString())
                    return
                }
                val result = if (path == "/push/control") DeskReading.control(body.optString("id"), body.optString("action"))
                    else DeskReading.receive(app, body)
                if (result.optBoolean("ok")) writeResponse(output, 200, "OK", result.toString())
                else writeResponse(output, 409, "Conflict", result.toString())
                return
            }

            writeResponse(output, 404, "Not Found", JSONObject().put("ok", false).put("error", "not found").toString())
        } catch (e: Exception) {
            Log.w(TAG, "Client error: ${e.javaClass.simpleName}")
        }
    }

    private fun readBody(input: BufferedInputStream, headers: Map<String, String>): String {
        val contentLen = headers["content-length"]?.toIntOrNull() ?: 0
        require(contentLen in 1..MAX_BODY_BYTES)
        val bodyBuf = ByteArray(contentLen)
        var read = 0
        while (read < contentLen) {
            val n = input.read(bodyBuf, read, contentLen - read)
            require(n > 0)
            read += n
        }
        return String(bodyBuf, 0, read, Charsets.UTF_8)
    }

    private fun queryParam(query: String, key: String): String? {
        if (query.isEmpty()) return null
        for (pair in query.split('&')) {
            val idx = pair.indexOf('=')
            if (idx > 0 && pair.substring(0, idx) == key) {
                return java.net.URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
            }
        }
        return null
    }

    private fun writeResponse(out: OutputStream, status: Int, reason: String, body: String) {
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 $status $reason\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ${bodyBytes.size}\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(headers.toByteArray(Charsets.ISO_8859_1))
        if (bodyBytes.isNotEmpty()) out.write(bodyBytes)
        out.flush()
    }

}
