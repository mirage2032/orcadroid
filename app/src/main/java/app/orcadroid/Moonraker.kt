package app.orcadroid

import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/** Klipper's Moonraker API: https://moonraker.readthedocs.io/en/latest/web_api/. Blocking; call off the main thread. */
class Moonraker(baseUrl: String, private val apiKey: String) {
    private companion object { const val STALL_MS = 60_000L }

    private val base = baseUrl.trim().trimEnd('/').let { if ("://" in it) it else "http://$it" }

    /** Klippy state and hostname, e.g. "ready (voron)". Throws on failure. */
    fun info(): String {
        val r = JSONObject(request("GET", "/printer/info")).getJSONObject("result")
        return "${r.optString("state")} (${r.optString("hostname")})"
    }

    /**
     * Uploads G-code to the gcodes root, optionally starting the print. Returns the stored file name and whether
     * Moonraker only queued the job (printer off or busy). As Orca's Moonraker::upload: when Moonraker neither started
     * nor queued it, the print is started with /printer/print/start.
     */
    fun upload(gcode: File, name: String, print: Boolean): Pair<String, Boolean> {
        val boundary = "----orcadroid" + UUID.randomUUID()
        val body = { out: java.io.OutputStream ->
            fun part(header: String) = out.write("--$boundary\r\n$header\r\n\r\n".toByteArray())
            part("Content-Disposition: form-data; name=\"print\"")
            out.write("$print\r\n".toByteArray())
            part("Content-Disposition: form-data; name=\"file\"; filename=\"${name.replace(Regex("[\"\r\n]"), "")}\"\r\nContent-Type: application/octet-stream")
            gcode.inputStream().use { it.copyTo(out) }
            out.write("\r\n--$boundary--\r\n".toByteArray())
        }
        val r = JSONObject(request("POST", "/server/files/upload", "multipart/form-data; boundary=$boundary", body))
        val path = r.optJSONObject("item")?.optString("path") ?: name
        val queued = !r.optBoolean("print_started") && r.optBoolean("print_queued")
        if (print && !r.optBoolean("print_started") && !queued) {
            val start = JSONObject().put("filename", path).toString().toByteArray()
            request("POST", "/printer/print/start", "application/json") { it.write(start) }
        }
        return path to queued
    }

    private fun request(method: String, path: String, contentType: String? = null, body: ((java.io.OutputStream) -> Unit)? = null): String {
        val c = URL(base + path).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 5000
            c.readTimeout = 60000
            if (apiKey.isNotBlank()) c.setRequestProperty("X-Api-Key", apiKey.trim())
            if (body != null) {
                c.doOutput = true
                c.setChunkedStreamingMode(64 * 1024) // stream large G-code instead of buffering it
                c.setRequestProperty("Content-Type", contentType)
                // Writes have no timeout: a printer that drops off Wi-Fi mid-upload would block here for many minutes
                // with no way to cancel. Disconnecting unblocks the write; STALL_MS without progress counts as a drop.
                // shortcut: Orca's upload dialog has a Cancel button instead.
                val last = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
                val stalled = java.util.concurrent.atomic.AtomicBoolean(false)
                val watchdog = java.util.Timer(true)
                watchdog.schedule(object : java.util.TimerTask() {
                    override fun run() { if (System.currentTimeMillis() - last.get() > STALL_MS) { stalled.set(true); c.disconnect() } }
                }, 1000, 1000)
                try {
                    object : java.io.FilterOutputStream(c.outputStream) {
                        override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); last.set(System.currentTimeMillis()) }
                    }.use(body)
                } catch (e: java.io.IOException) {
                    throw if (stalled.get()) RuntimeException("the printer stopped receiving data for ${STALL_MS / 1000} s") else e
                } finally {
                    watchdog.cancel()
                }
            }
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val msg = runCatching { JSONObject(text).getJSONObject("error").getString("message") }.getOrNull()
                throw RuntimeException("HTTP $code" + (msg?.let { ": $it" } ?: ""))
            }
            return text
        } finally {
            c.disconnect()
        }
    }
}
