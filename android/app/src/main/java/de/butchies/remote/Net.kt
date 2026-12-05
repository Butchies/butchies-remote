package de.butchies.remote

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Winzige HTTP-Hilfe ohne Fremdbibliotheken. */
object Net {
    class Err(val code: String, msg: String) : Exception(msg)

    class Res(val status: Int, val text: String, val cookies: List<String>)

    fun call(url: String, body: JSONObject?, headers: Map<String, String> = emptyMap(), timeoutMs: Int = 8000): Res {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = timeoutMs
            c.readTimeout = timeoutMs
            headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            if (body != null) {
                c.requestMethod = "POST"
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            val st = c.responseCode
            val stream = if (st >= 400) c.errorStream else c.inputStream
            val txt = stream?.bufferedReader()?.use { it.readText() } ?: ""
            return Res(st, txt, c.headerFields["Set-Cookie"] ?: emptyList())
        } finally {
            c.disconnect()
        }
    }

    /** Aufruf an den Hub. Wirft Err("login"), Err("code") usw. mit lesbarer Meldung. */
    fun hub(base: String, path: String, body: JSONObject?, token: String): JSONObject {
        val h = if (token.isNotEmpty()) mapOf("Authorization" to "Bearer $token") else emptyMap()
        val r = try {
            call(base.trimEnd('/') + path, body, h)
        } catch (e: Exception) {
            throw Err("net", "Hub nicht erreichbar. Läuft das VPN / bist du im WLAN?")
        }
        val j = try { JSONObject(r.text) } catch (e: Exception) { JSONObject() }
        if (r.status >= 400) {
            val code = j.optString("error", "")
            throw Err(if (code == "login" || code == "code" || code == "device_pending") code else "fehler",
                j.optString("message", code.ifEmpty { "Fehler ${r.status}" }))
        }
        return j
    }
}
