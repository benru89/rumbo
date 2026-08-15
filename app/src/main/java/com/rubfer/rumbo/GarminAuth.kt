package com.rubfer.rumbo

import android.content.Context
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Logs in to Garmin Connect from the watch, so no PC is needed to get set up.
 *
 * Garmin has five login paths. Two of them are plain JSON APIs and are implemented here; the
 * rest need curl_cffi TLS-fingerprint impersonation to clear Cloudflare, which HttpURLConnection
 * cannot do, so they stay on the PC.
 *
 *   1. POST /mobile/api/login   (clientId GCM_IOS_DARK)  -> serviceTicketId
 *   2. POST /portal/api/login   (clientId GarminConnect) -> serviceTicketId   [fallback]
 *   3. POST /{flow}/api/mfa/verifyCode                   -> serviceTicketId   [only with MFA]
 *   4. POST diauth …/oauth/token                         -> di_token + di_refresh_token
 *
 * Step 4 is the same endpoint [GarminUploader] uses to refresh, just with a different grant.
 *
 * The fallback matters: Garmin rate-limits **per clientId**, so a throttled iOS login (429) says
 * nothing about the portal one. That's exactly what the Python client's third strategy exploits.
 * The portal path primes cookies with a GET and waits ~12 s before posting, because its WAF
 * treats an instant submit as a bot.
 *
 * Cloudflare can still refuse both (403, or CAPTCHA_REQUIRED). That isn't fixable from here, so
 * it's reported plainly and `push-garmin-config.sh` remains the last resort — the Python client
 * has three more strategies.
 *
 * The password is used for this exchange and never stored; only the resulting tokens are.
 */
object GarminAuth {

    private const val TAG = "GNSS"
    private const val SSO = "https://sso.garmin.com"
    private const val IOS_CLIENT_ID = "GCM_IOS_DARK"
    private const val IOS_SERVICE = "https://mobile.integration.garmin.com/gcm/ios"
    private const val IOS_UA =
        "Mozilla/5.0 (iPhone; CPU iPhone OS 18_7 like Mac OS X) " +
                "AppleWebKit/605.1.15 (KHTML, like Gecko) Mobile/15E148"

    private const val DESKTOP_UA =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private const val PORTAL_CLIENT_ID = "GarminConnect"
    private const val PORTAL_SERVICE = "https://connect.garmin.com/app"

    /**
     * Garmin rate-limits per clientId, so when the iOS app's id is throttled the desktop
     * portal's id usually still works. Same JSON API, different front door.
     */
    private enum class Flow(
        val clientId: String, val service: String, val loginPath: String, val mfaPath: String
    ) {
        IOS(IOS_CLIENT_ID, IOS_SERVICE, "/mobile/api/login", "/mobile/api/mfa/verifyCode"),
        PORTAL(PORTAL_CLIENT_ID, PORTAL_SERVICE, "/portal/api/login", "/portal/api/mfa/verifyCode"),
    }

    private var flow = Flow.IOS

    private const val TOKEN_URL = "https://diauth.garmin.com/di-oauth2-service/oauth/token"
    private const val GRANT_TYPE =
        "https://connectapi.garmin.com/di-oauth2-service/oauth/grant/service_ticket"

    /** Tried in order; Garmin retires these periodically. */
    private val DI_CLIENT_IDS = listOf(
        "GARMIN_CONNECT_MOBILE_ANDROID_DI_2025Q2",
        "GARMIN_CONNECT_MOBILE_ANDROID_DI_2024Q4",
        "GARMIN_CONNECT_MOBILE_ANDROID_DI",
        "GARMIN_CONNECT_MOBILE_IOS_DI",
    )

    sealed class Result {
        object Success : Result()
        /** Garmin wants a one-time code; call [submitMfa] with it. */
        data class MfaRequired(val method: String) : Result()
        /** @param retryable true when another login flow might still succeed. */
        data class Failed(val message: String, val retryable: Boolean = false) : Result()
    }

    /** SSO cookies from the login step; the MFA step is only valid within the same session. */
    private var cookies = LinkedHashMap<String, String>()
    private var mfaMethod = "email"

    // ---------------------------------------------------------------- steps

    /**
     * Signs in, falling back to the portal flow when the iOS clientId is throttled.
     *
     * [progress] reports the fallback, because that path deliberately waits ~12 s before
     * posting credentials — Garmin's WAF treats an instant submit as a bot — and a silent
     * 12-second freeze looks like a hang.
     */
    fun login(
        ctx: Context, email: String, password: String, progress: (String) -> Unit = {}
    ): Result {
        val first = attempt(ctx, Flow.IOS, email, password)
        if (first !is Result.Failed || !first.retryable) return first

        progress("Garmin is throttling the app login — trying the slower web path…")
        Log.i(TAG, "iOS login unavailable (${first.message}); falling back to portal")
        val second = attempt(ctx, Flow.PORTAL, email, password, primeAndWait = true, notify = progress)
        // If both fail, the first message is usually the more informative one.
        return if (second is Result.Failed && second.retryable) first else second
    }

    private fun attempt(
        ctx: Context, which: Flow, email: String, password: String,
        primeAndWait: Boolean = false, notify: (String) -> Unit = {}
    ): Result {
        flow = which
        cookies = LinkedHashMap()
        return try {
            if (primeAndWait) {
                // Fetch the sign-in page for cookies, then pause: the portal endpoint 429s
                // an immediate POST from a fresh session.
                primeSignInPage()
                notify("Waiting ~12 s so Garmin doesn't treat this as a bot…")
                Thread.sleep(12_000)
            }

            val body = JSONObject()
                .put("username", email)
                .put("password", password)
                .put("rememberMe", true)
                .put("captchaToken", "")
                .toString()

            val (code, text) = postJson("$SSO${which.loginPath}?${loginParams()}", body,
                referer = if (which == Flow.PORTAL) signInUrl() else null)

            when {
                code == 429 -> retryable("Garmin is rate-limiting this IP (429)")
                code == 403 -> retryable("Blocked by Garmin's bot protection (403)")
                text.isBlank() || !text.trimStart().startsWith("{") ->
                    retryable("Unexpected reply from Garmin (HTTP $code)")
                else -> interpretLogin(ctx, JSONObject(text))
            }
        } catch (e: Exception) {
            Log.w(TAG, "Garmin login failed on $which", e)
            retryable("${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun signInUrl() =
        "$SSO/portal/sso/en-US/sign-in?clientId=$PORTAL_CLIENT_ID&service=${enc(PORTAL_SERVICE)}"

    /** GET the sign-in page purely to collect the cookies the POST is expected to carry. */
    private fun primeSignInPage() {
        val conn = (URL(signInUrl()).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 30_000
            readTimeout = 30_000
            setRequestProperty("User-Agent", DESKTOP_UA)
            setRequestProperty(
                "Accept",
                "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
            )
            setRequestProperty("Accept-Language", "en-US,en;q=0.9")
        }
        runCatching {
            harvestCookies(conn)
            conn.inputStream.use { it.readBytes() }
        }
    }

    fun submitMfa(ctx: Context, code: String): Result = try {
        val body = JSONObject()
            .put("mfaMethod", mfaMethod)
            .put("mfaVerificationCode", code.trim())
            .put("rememberMyBrowser", true)
            .put("reconsentList", org.json.JSONArray())
            .put("mfaSetup", false)
            .toString()

        val (status, text) = postJson("$SSO${flow.mfaPath}?${loginParams()}", body,
            referer = if (flow == Flow.PORTAL) signInUrl() else null)
        when {
            status == 429 -> Failedf("Too many attempts (429). Wait a few minutes.")
            text.isBlank() || !text.trimStart().startsWith("{") ->
                Failedf("Unexpected reply to the MFA code (HTTP $status).")
            else -> interpretLogin(ctx, JSONObject(text))
        }
    } catch (e: Exception) {
        Log.w(TAG, "Garmin MFA failed", e)
        Failedf("${e.javaClass.simpleName}: ${e.message}")
    }

    private fun interpretLogin(ctx: Context, json: JSONObject): Result {
        val type = json.optJSONObject("responseStatus")?.optString("type").orEmpty()
        return when (type) {
            "SUCCESSFUL" -> {
                val ticket = json.optString("serviceTicketId")
                if (ticket.isBlank()) Failedf("Garmin returned no service ticket")
                else exchangeTicket(ctx, ticket)
            }
            "MFA_REQUIRED" -> {
                mfaMethod = json.optJSONObject("customerMfaInfo")
                    ?.optString("mfaLastMethodUsed")?.ifBlank { "email" } ?: "email"
                Result.MfaRequired(mfaMethod)
            }
            "INVALID_USERNAME_PASSWORD" -> Failedf("Wrong email or password")
            "CAPTCHA_REQUIRED" -> Failedf("Garmin wants a CAPTCHA. Use ./push-garmin-config.sh.")
            else -> Failedf("Garmin said: ${type.ifBlank { "unknown response" }}")
        }
    }

    /** Trades the CAS service ticket for the OAuth2 tokens the uploader uses. */
    private fun exchangeTicket(ctx: Context, ticket: String): Result {
        var lastError = "no client id accepted the ticket"
        for (clientId in DI_CLIENT_IDS) {
            try {
                val basic = Base64.encodeToString("$clientId:".toByteArray(), Base64.NO_WRAP)
                val conn = (URL(TOKEN_URL).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 30_000
                    readTimeout = 30_000
                    nativeHeaders()
                    setRequestProperty("Authorization", "Basic $basic")
                    setRequestProperty("Accept", "application/json,text/html;q=0.9,*/*;q=0.8")
                    setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                    setRequestProperty("Cache-Control", "no-cache")
                }
                // service_url must match the flow that issued the ticket, or the exchange 400s.
                val form = "client_id=${enc(clientId)}&service_ticket=${enc(ticket)}" +
                        "&grant_type=${enc(GRANT_TYPE)}&service_url=${enc(flow.service)}"
                conn.outputStream.use { it.write(form.toByteArray()) }

                if (conn.responseCode !in 200..299) {
                    lastError = "HTTP ${conn.responseCode} for $clientId"
                    continue
                }
                val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                val access = json.optString("access_token")
                val refresh = json.optString("refresh_token")
                if (access.isBlank()) { lastError = "no access_token for $clientId"; continue }

                GarminUploader.configFile(ctx).writeText(
                    JSONObject()
                        .put("di_token", access)
                        .put("di_refresh_token", refresh)
                        // Prefer the id embedded in the token; the refresh call must match it.
                        .put("di_client_id", clientIdFromJwt(access) ?: clientId)
                        .toString()
                )
                cookies = LinkedHashMap()
                return Result.Success
            } catch (e: Exception) {
                lastError = "${e.javaClass.simpleName} for $clientId"
            }
        }
        return Failedf("Token exchange failed: $lastError")
    }

    /** The DI token is a JWT whose payload names the client id the refresh must use. */
    private fun clientIdFromJwt(token: String): String? = runCatching {
        val payload = token.split(".").getOrNull(1) ?: return null
        val json = JSONObject(String(Base64.decode(payload, Base64.URL_SAFE or Base64.NO_PADDING)))
        json.optString("client_id").ifBlank { null }
    }.getOrNull()

    // ---------------------------------------------------------------- plumbing

    private fun loginParams() =
        "clientId=${flow.clientId}&locale=en-US&service=${enc(flow.service)}"

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun Failedf(msg: String) = Result.Failed(msg)
    private fun retryable(msg: String) = Result.Failed(msg, retryable = true)

    private fun HttpURLConnection.nativeHeaders() {
        setRequestProperty("User-Agent", "GCM-Android-5.23")
        setRequestProperty(
            "X-Garmin-User-Agent",
            "com.garmin.android.apps.connectmobile/5.23; ; Google/sdk_gphone64_arm64/google; " +
                    "Android/33; Dalvik/2.1.0"
        )
        setRequestProperty("X-App-Ver", "10861")
        setRequestProperty("X-Garmin-Client-Platform", "Android")
        setRequestProperty("X-Lang", "en")
    }

    /** Keep every cookie Garmin sets: the MFA verify is only valid in the same SSO session. */
    private fun harvestCookies(conn: HttpURLConnection) {
        conn.headerFields["Set-Cookie"]?.forEach { raw ->
            val pair = raw.substringBefore(';')
            val i = pair.indexOf('=')
            if (i > 0) cookies[pair.substring(0, i).trim()] = pair.substring(i + 1).trim()
        }
    }

    /** POSTs JSON as the iOS app, or as a desktop browser when [referer] is set. */
    private fun postJson(url: String, body: String, referer: String? = null): Pair<Int, String> {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            instanceFollowRedirects = false
            connectTimeout = 30_000
            readTimeout = 30_000
            setRequestProperty("User-Agent", if (referer != null) DESKTOP_UA else IOS_UA)
            setRequestProperty("Accept", "application/json, text/plain, */*")
            setRequestProperty("Accept-Language", "en-US,en;q=0.9")
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Origin", SSO)
            if (referer != null) setRequestProperty("Referer", referer)
            if (cookies.isNotEmpty()) {
                setRequestProperty("Cookie", cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
            }
        }
        conn.outputStream.use { it.write(body.toByteArray()) }

        val code = conn.responseCode
        harvestCookies(conn)

        val text = runCatching {
            (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
        }.getOrDefault("")
        return code to text
    }
}
