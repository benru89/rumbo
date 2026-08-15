package com.rubfer.rumbo

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Uploads a run to Garmin Connect straight from the watch, which then forwards it to Strava.
 *
 * Why this exists: Strava's own upload API now answers 403 Application/Status/Inactive unless
 * you pay for it. Garmin Connect accepts activity files for free, and once Strava is linked in
 * Garmin's account settings, Garmin re-exports new activities to Strava on its own. So Garmin
 * does the part Strava charges for.
 *
 * Authentication is deliberately *not* implemented here. Garmin's login is an SSO flow with
 * MFA and bot protection that has no business running on a watch; instead you log in once on
 * the PC (`./push-garmin-config.sh`) and the resulting OAuth2 tokens land in `garmin.json`:
 *
 *     {"di_token":"…","di_refresh_token":"…","di_client_id":"…"}
 *
 * From there the watch only ever needs two plain HTTP calls — refresh the bearer token, and
 * POST the file. The refresh token is long-lived, so this survives indefinitely in practice.
 *
 * These are Garmin's private mobile-app endpoints, not a published developer API. They work,
 * they're what every open-source Garmin tool uses, and Garmin can change them without notice.
 */
object GarminUploader {

    private const val TAG = "GNSS"
    private const val TOKEN_URL = "https://diauth.garmin.com/di-oauth2-service/oauth/token"
    private const val UPLOAD_URL = "https://connectapi.garmin.com/upload-service/upload"

    fun configFile(ctx: Context) = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "garmin.json")

    fun isConfigured(ctx: Context) = configFile(ctx).exists()

    fun isUploaded(gpx: File) = RunStore.uploadMarker(gpx).exists()

    /** Garmin's Android app identifies itself with these; the API is picky about it. */
    private fun HttpURLConnection.nativeHeaders() {
        setRequestProperty("User-Agent", "GCM-Android-5.23")
        setRequestProperty(
            "X-Garmin-User-Agent",
            "com.garmin.android.apps.connectmobile/5.23; ; Google/sdk_gphone64_arm64/google; " +
                    "Android/33; Dalvik/2.1.0"
        )
        setRequestProperty("X-Garmin-Paired-App-Version", "10861")
        setRequestProperty("X-Garmin-Client-Platform", "Android")
        setRequestProperty("X-App-Ver", "10861")
        setRequestProperty("X-Lang", "en")
        setRequestProperty("X-GCExperience", "GC5")
        setRequestProperty("Accept-Language", "en-US,en;q=0.9")
    }

    /**
     * Blocking — call off the main thread.
     *
     * Converts the run to TCX, uploads it, and marks the GPX on success. Retries once after
     * refreshing the token, since the bearer expires roughly hourly and a stale one is by far
     * the most likely failure.
     */
    fun upload(ctx: Context, gpx: File, log: (String) -> Unit): Boolean {
        val cfgFile = configFile(ctx)
        if (!cfgFile.exists()) {
            log("Garmin: not connected — run ./push-garmin-config.sh from the PC")
            return false
        }

        val tcx = try {
            TcxWriter.fromGpx(gpx) ?: run { log("Garmin: ${gpx.name} has no usable track"); return false }
        } catch (e: Exception) {
            log("Garmin: could not convert ${gpx.name}: ${e.javaClass.simpleName}")
            return false
        }

        return try {
            var cfg = JSONObject(cfgFile.readText())
            var result = post(cfg.optString("di_token"), tcx, log)

            if (result == 401) {
                log("Garmin: token expired, refreshing")
                cfg = refresh(ctx, cfg, log) ?: return false
                result = post(cfg.optString("di_token"), tcx, log)
            }

            val ok = result in 200..299
            if (ok) {
                RunStore.uploadMarker(gpx).writeText(System.currentTimeMillis().toString())
                log("Garmin: uploaded ${gpx.name} — Strava sync follows within a few minutes")
            }
            ok
        } catch (e: Exception) {
            Log.w(TAG, "Garmin upload failed", e)
            log("Garmin: ${e.javaClass.simpleName}: ${e.message}")
            false
        } finally {
            tcx.delete()   // the GPX is the record; the TCX is just wire format
        }
    }

    /** @return the HTTP status, so the caller can tell "expired" from "broken". */
    private fun post(token: String, file: File, log: (String) -> Unit): Int {
        if (token.isEmpty()) return 401
        val boundary = "----rumbo${System.currentTimeMillis()}"
        val conn = (URL(UPLOAD_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 30_000
            readTimeout = 120_000
            nativeHeaders()
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        }

        conn.outputStream.buffered().use { out ->
            out.write((
                "--$boundary\r\nContent-Disposition: form-data; name=\"file\"; " +
                        "filename=\"${file.name}\"\r\nContent-Type: application/octet-stream\r\n\r\n"
                ).toByteArray())
            file.inputStream().use { it.copyTo(out) }
            out.write("\r\n--$boundary--\r\n".toByteArray())
        }

        val code = conn.responseCode
        if (code !in 200..299) {
            val body = runCatching {
                conn.errorStream?.bufferedReader()?.use { it.readText() }
            }.getOrNull().orEmpty()
            Log.w(TAG, "Garmin HTTP $code: $body")
            if (code != 401) {
                log("Garmin HTTP $code ${conn.responseMessage}")
                if (body.isNotBlank()) log(body.take(400))
            }
            return code
        }

        // A 2xx can still mean "accepted but rejected": Garmin reports per-file outcomes in
        // detailedImportResult, including the duplicate case, which is the common surprise.
        runCatching {
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val det = JSONObject(body).optJSONObject("detailedImportResult")
            val failures = det?.optJSONArray("failures")
            if (failures != null && failures.length() > 0) {
                log("Garmin rejected it: ${failures.optJSONObject(0)?.toString()?.take(300)}")
                return 422
            }
            det?.optString("uploadId")?.takeIf { it.isNotBlank() }?.let { log("Garmin upload id $it") }
        }
        return code
    }

    /** Trades the refresh token for a fresh bearer and rewrites garmin.json. */
    private fun refresh(ctx: Context, cfg: JSONObject, log: (String) -> Unit): JSONObject? {
        val clientId = cfg.optString("di_client_id")
        val refreshToken = cfg.optString("di_refresh_token")
        if (clientId.isEmpty() || refreshToken.isEmpty()) {
            log("Garmin: no refresh token stored — re-run ./push-garmin-config.sh")
            return null
        }

        val basic = android.util.Base64.encodeToString(
            "$clientId:".toByteArray(), android.util.Base64.NO_WRAP
        )
        val conn = (URL(TOKEN_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 20_000
            readTimeout = 20_000
            nativeHeaders()
            setRequestProperty("Authorization", "Basic $basic")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            setRequestProperty("Cache-Control", "no-cache")
        }
        val body = "grant_type=refresh_token&client_id=$clientId&refresh_token=$refreshToken"
        conn.outputStream.use { it.write(body.toByteArray()) }

        if (conn.responseCode !in 200..299) {
            val err = runCatching {
                conn.errorStream?.bufferedReader()?.use { it.readText() }
            }.getOrNull().orEmpty()
            log("Garmin: token refresh failed (HTTP ${conn.responseCode}) ${err.take(200)}")
            return null
        }

        val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        val updated = JSONObject()
            .put("di_token", json.getString("access_token"))
            .put("di_refresh_token", json.optString("refresh_token", refreshToken))
            .put("di_client_id", clientId)
        configFile(ctx).writeText(updated.toString())
        return updated
    }
}
