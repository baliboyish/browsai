package io.github.baliboyish.browsai

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * HTTP client for the sealed local Go control plane (127.0.0.1:19788).
 */
object ControlClient {
    private const val BASE = "http://127.0.0.1:${BridgeService.CONTROL_PORT}"

    fun status(): JSONObject? = request("GET", "/control/status", null)

    fun setPaused(paused: Boolean): JSONObject? =
        request("POST", "/control/pause", JSONObject().put("paused", paused).toString())

    fun revokeAll(): JSONObject? = request("POST", "/control/revoke-all", "{}")

    fun rotateCode(): JSONObject? = request("POST", "/control/rotate-code", "{}")

    fun recheckFunnel(): JSONObject? = request("POST", "/control/recheck-funnel", "{}")

    fun setPolicy(mode: String, blocklist: Collection<String>): JSONObject? {
        val arr = JSONArray()
        blocklist.forEach { arr.put(it) }
        return request(
            "POST",
            "/control/policy",
            JSONObject()
                .put("mode", mode)
                .put("blocklist", arr)
                .toString(),
        )
    }

    @Volatile var lastError: String = ""

    private fun request(method: String, path: String, body: String?): JSONObject? {
        val secret = BridgeHub.launchSecret
        if (secret.isEmpty()) {
            lastError = "BridgeService secret not ready yet"
            return null
        }
        return try {
            val conn = (URL("$BASE$path").openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 2000
                readTimeout = 3000
                setRequestProperty("X-BrowsAI-Secret", secret)
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                }
            }
            if (body != null) {
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: "{}"
            conn.disconnect()
            if (code in 200..299) {
                lastError = ""
                JSONObject(text)
            } else {
                lastError = "HTTP $code from control plane"
                null
            }
        } catch (e: Exception) {
            lastError = e.message ?: e.javaClass.simpleName
            null
        }
    }
}
