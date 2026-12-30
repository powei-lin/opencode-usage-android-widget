package dev.opencode.usagewidget

import android.content.Context
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class OpenAiTokens(
    val accessToken: String,
    val refreshToken: String,
    val accountId: String,
    val expiresAtMillis: Long,
)

enum class OpenAiErrorKind { AUTH, NETWORK, SERVER, BAD_RESPONSE }

sealed interface OpenAiUsageResult {
    data class Success(val usage: OpenAiUsage) : OpenAiUsageResult
    data class Error(val kind: OpenAiErrorKind) : OpenAiUsageResult
}

enum class OpenAiLoginError { CANCELLED, DEVICE_DISABLED, NETWORK, EXPIRED, FAILED }

sealed interface OpenAiLoginResult {
    data class Success(val tokens: OpenAiTokens) : OpenAiLoginResult
    data class Error(val kind: OpenAiLoginError) : OpenAiLoginResult
}

data class OpenAiDeviceCode(
    val deviceAuthId: String,
    val userCode: String,
    val intervalSeconds: Long,
)

private sealed interface DeviceCodeResult {
    data class Success(val code: OpenAiDeviceCode) : DeviceCodeResult
    data class Error(val kind: OpenAiLoginError) : DeviceCodeResult
}

private sealed interface PollResult {
    data object Pending : PollResult
    data class Authorized(val authorizationCode: String, val codeVerifier: String) : PollResult
    data class Error(val kind: OpenAiLoginError) : PollResult
}

sealed interface OpenAiRefreshResult {
    data class Success(val tokens: OpenAiTokens) : OpenAiRefreshResult
    data class Error(val kind: OpenAiErrorKind) : OpenAiRefreshResult
}

private sealed interface HttpResult {
    data class Ok(val body: String) : HttpResult
    data class Error(val code: Int) : HttpResult
}

object OpenAiAuth {
    const val VERIFICATION_URL = "https://auth.openai.com/codex/device"
    private const val CLIENT_ID = "app_EMoamEEZ73f0CkXaXp7hrann"
    private const val API_BASE = "https://auth.openai.com/api/accounts"
    private const val TOKEN_URL = "https://auth.openai.com/oauth/token"
    private const val REDIRECT_URI = "https://auth.openai.com/deviceauth/callback"
    private const val USER_AGENT = "opencode-usage-widget/1.0 (Android)"
    private const val LOGIN_TIMEOUT_MS = 15 * 60 * 1000L

    fun loginWithDeviceCode(
        onCode: (OpenAiDeviceCode) -> Unit,
        isCancelled: () -> Boolean,
    ): OpenAiLoginResult {
        if (isCancelled()) return OpenAiLoginResult.Error(OpenAiLoginError.CANCELLED)
        val code = when (val result = requestDeviceCode()) {
            is DeviceCodeResult.Success -> result.code
            is DeviceCodeResult.Error -> return OpenAiLoginResult.Error(result.kind)
        }
        onCode(code)

        val deadline = System.currentTimeMillis() + LOGIN_TIMEOUT_MS
        while (true) {
            if (isCancelled()) return OpenAiLoginResult.Error(OpenAiLoginError.CANCELLED)
            if (System.currentTimeMillis() >= deadline) return OpenAiLoginResult.Error(OpenAiLoginError.EXPIRED)
            try {
                Thread.sleep(code.intervalSeconds.coerceIn(1L, 30L) * 1000L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return OpenAiLoginResult.Error(OpenAiLoginError.CANCELLED)
            }
            if (isCancelled()) return OpenAiLoginResult.Error(OpenAiLoginError.CANCELLED)
            when (val poll = pollForAuthorization(code)) {
                PollResult.Pending -> continue
                is PollResult.Error -> return OpenAiLoginResult.Error(poll.kind)
                is PollResult.Authorized -> {
                    if (isCancelled()) return OpenAiLoginResult.Error(OpenAiLoginError.CANCELLED)
                    return exchangeCode(poll.authorizationCode, poll.codeVerifier)
                }
            }
        }
    }

    fun refresh(tokens: OpenAiTokens): OpenAiRefreshResult {
        val body = JSONObject()
            .put("grant_type", "refresh_token")
            .put("client_id", CLIENT_ID)
            .put("refresh_token", tokens.refreshToken)
            .put("refresh_reason", "proactive_expiry")
            .toString()
        return when (val response = post(TOKEN_URL, "application/json", body)) {
            is HttpResult.Ok -> {
                val refreshed = runCatching {
                    tokensFromResponse(JSONObject(response.body), tokens.refreshToken, tokens.accountId)
                }.getOrNull()
                if (refreshed == null) {
                    OpenAiRefreshResult.Error(OpenAiErrorKind.BAD_RESPONSE)
                } else {
                    OpenAiRefreshResult.Success(refreshed)
                }
            }
            is HttpResult.Error -> OpenAiRefreshResult.Error(
                when (response.code) {
                    0 -> OpenAiErrorKind.NETWORK
                    400, 401, 403 -> OpenAiErrorKind.AUTH
                    else -> OpenAiErrorKind.SERVER
                },
            )
        }
    }

    private fun requestDeviceCode(): DeviceCodeResult {
        val body = JSONObject().put("client_id", CLIENT_ID).toString()
        return when (val response = post("$API_BASE/deviceauth/usercode", "application/json", body)) {
            is HttpResult.Error -> DeviceCodeResult.Error(
                when (response.code) {
                    0 -> OpenAiLoginError.NETWORK
                    404 -> OpenAiLoginError.DEVICE_DISABLED
                    else -> OpenAiLoginError.FAILED
                },
            )
            is HttpResult.Ok -> {
                val json = runCatching { JSONObject(response.body) }.getOrNull() ?: return DeviceCodeResult.Error(OpenAiLoginError.FAILED)
                val deviceAuthId = json.optString("device_auth_id", "")
                val userCode = json.optString("user_code", "").ifEmpty { json.optString("usercode", "") }
                if (deviceAuthId.isEmpty() || userCode.isEmpty()) return DeviceCodeResult.Error(OpenAiLoginError.FAILED)
                val interval = json.opt("interval")?.toString()?.toLongOrNull() ?: 5L
                DeviceCodeResult.Success(OpenAiDeviceCode(deviceAuthId, userCode, interval))
            }
        }
    }

    private fun pollForAuthorization(code: OpenAiDeviceCode): PollResult {
        val body = JSONObject()
            .put("device_auth_id", code.deviceAuthId)
            .put("user_code", code.userCode)
            .toString()
        return when (val response = post("$API_BASE/deviceauth/token", "application/json", body)) {
            is HttpResult.Error -> when (response.code) {
                403, 404 -> PollResult.Pending
                0 -> PollResult.Error(OpenAiLoginError.NETWORK)
                else -> PollResult.Error(OpenAiLoginError.FAILED)
            }
            is HttpResult.Ok -> {
                val json = runCatching { JSONObject(response.body) }.getOrNull()
                    ?: return PollResult.Error(OpenAiLoginError.FAILED)
                val authorizationCode = json.optString("authorization_code", "")
                val codeVerifier = json.optString("code_verifier", "")
                if (authorizationCode.isEmpty() || codeVerifier.isEmpty()) {
                    PollResult.Error(OpenAiLoginError.FAILED)
                } else {
                    PollResult.Authorized(authorizationCode, codeVerifier)
                }
            }
        }
    }

    private fun exchangeCode(authorizationCode: String, codeVerifier: String): OpenAiLoginResult {
        val form = listOf(
            "grant_type" to "authorization_code",
            "client_id" to CLIENT_ID,
            "code" to authorizationCode,
            "code_verifier" to codeVerifier,
            "redirect_uri" to REDIRECT_URI,
        ).joinToString("&") { (key, value) -> "${encode(key)}=${encode(value)}" }
        return when (val response = post(TOKEN_URL, "application/x-www-form-urlencoded", form)) {
            is HttpResult.Error -> OpenAiLoginResult.Error(
                if (response.code == 0) OpenAiLoginError.NETWORK else OpenAiLoginError.FAILED,
            )
            is HttpResult.Ok -> {
                val tokens = runCatching { tokensFromResponse(JSONObject(response.body)) }.getOrNull()
                if (tokens == null) {
                    OpenAiLoginResult.Error(OpenAiLoginError.FAILED)
                } else {
                    OpenAiLoginResult.Success(tokens)
                }
            }
        }
    }

    private fun tokensFromResponse(
        json: JSONObject,
        fallbackRefresh: String = "",
        fallbackAccountId: String = "",
    ): OpenAiTokens? {
        val access = json.optString("access_token", "")
        if (access.isEmpty()) return null
        val refresh = json.optString("refresh_token", "").ifEmpty { fallbackRefresh }
        if (refresh.isEmpty()) return null
        val idToken = json.optString("id_token", "")
        val accountId = jwtAccountId(idToken).ifEmpty { jwtAccountId(access) }.ifEmpty { fallbackAccountId }
        if (accountId.isEmpty()) return null
        return OpenAiTokens(access, refresh, accountId, jwtExpiresAtMillis(access))
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun post(urlString: String, contentType: String, body: String): HttpResult {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(urlString).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 5_000
                readTimeout = 8_000
                instanceFollowRedirects = false
                useCaches = false
                setRequestProperty("Content-Type", contentType)
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", USER_AGENT)
            }
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            if (code in 200..299) {
                HttpResult.Ok(connection.inputStream.bufferedReader().use { it.readText() })
            } else {
                HttpResult.Error(code)
            }
        } catch (_: IOException) {
            HttpResult.Error(0)
        } catch (_: Exception) {
            HttpResult.Error(0)
        } finally {
            connection?.disconnect()
        }
    }
}

object OpenAiUsageApi {
    private const val USAGE_URL = "https://chatgpt.com/backend-api/wham/usage"
    private const val REFRESH_MARGIN_MS = 2 * 60 * 1000L

    fun fetch(context: Context): OpenAiUsageResult {
        var tokens = UsageStore.openAiTokens(context) ?: return OpenAiUsageResult.Error(OpenAiErrorKind.AUTH)
        val now = System.currentTimeMillis()
        if (tokens.expiresAtMillis > 0L && tokens.expiresAtMillis - now < REFRESH_MARGIN_MS) {
            when (val refreshed = OpenAiAuth.refresh(tokens)) {
                is OpenAiRefreshResult.Success -> {
                    val previousRefresh = tokens.refreshToken
                    tokens = refreshed.tokens
                    UsageStore.replaceOpenAiTokens(context, previousRefresh, refreshed.tokens)
                }
                is OpenAiRefreshResult.Error -> return OpenAiUsageResult.Error(refreshed.kind)
            }
        }

        var response = requestUsage(tokens)
        if (response == UsageHttp.Unauthorized) {
            when (val refreshed = OpenAiAuth.refresh(tokens)) {
                is OpenAiRefreshResult.Success -> {
                    val previousRefresh = tokens.refreshToken
                    tokens = refreshed.tokens
                    UsageStore.replaceOpenAiTokens(context, previousRefresh, refreshed.tokens)
                }
                is OpenAiRefreshResult.Error -> return OpenAiUsageResult.Error(refreshed.kind)
            }
            response = requestUsage(tokens)
        }

        return when (response) {
            is UsageHttp.Ok -> {
                val usage = OpenAiUsage.parse(response.body)
                if (usage == null) OpenAiUsageResult.Error(OpenAiErrorKind.BAD_RESPONSE) else OpenAiUsageResult.Success(usage)
            }
            is UsageHttp.Error -> OpenAiUsageResult.Error(response.kind)
            UsageHttp.Unauthorized -> OpenAiUsageResult.Error(OpenAiErrorKind.AUTH)
        }
    }

    private sealed interface UsageHttp {
        data class Ok(val body: String) : UsageHttp
        data class Error(val kind: OpenAiErrorKind) : UsageHttp
        data object Unauthorized : UsageHttp
    }

    private fun requestUsage(tokens: OpenAiTokens): UsageHttp {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(USAGE_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5_000
                readTimeout = 5_000
                instanceFollowRedirects = false
                useCaches = false
                setRequestProperty("Authorization", "Bearer ${tokens.accessToken}")
                setRequestProperty("chatgpt-account-id", tokens.accountId)
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "codex-cli/0.0.0")
            }
            val code = connection.responseCode
            when {
                code in 200..299 -> UsageHttp.Ok(connection.inputStream.bufferedReader().use { it.readText() })
                code == 401 -> UsageHttp.Unauthorized
                else -> UsageHttp.Error(
                    when (code) {
                        0 -> OpenAiErrorKind.NETWORK
                        403 -> OpenAiErrorKind.AUTH
                        else -> OpenAiErrorKind.SERVER
                    },
                )
            }
        } catch (_: IOException) {
            UsageHttp.Error(OpenAiErrorKind.NETWORK)
        } catch (_: Exception) {
            UsageHttp.Error(OpenAiErrorKind.NETWORK)
        } finally {
            connection?.disconnect()
        }
    }
}
