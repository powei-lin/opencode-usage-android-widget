package dev.opencode.usagewidget

import android.content.Context
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.YearMonth

object UsageStore {
    private const val PREFS = "usage_widget"
    private const val KEY_API_KEY = "api_key"
    private const val KEY_USAGE_JSON = "usage_json"
    private const val KEY_STATS_JSON = "stats_json"
    private const val KEY_FETCHED_AT = "fetched_at"
    private const val KEY_OPENAI_ACCESS = "openai_access_token"
    private const val KEY_OPENAI_REFRESH = "openai_refresh_token"
    private const val KEY_OPENAI_ACCOUNT = "openai_account_id"
    private const val KEY_OPENAI_EXPIRES = "openai_expires_at"
    private const val KEY_OPENAI_USAGE = "openai_usage_json"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun apiKey(context: Context): String = prefs(context).getString(KEY_API_KEY, "").orEmpty()

    fun cachedUsage(context: Context): Usage? =
        prefs(context).getString(KEY_USAGE_JSON, null)?.let(Usage::parse)

    fun cachedStats(context: Context): UsageStats? =
        UsageStats.fromJson(prefs(context).getString(KEY_STATS_JSON, null))

    fun fetchedAt(context: Context): Long = prefs(context).getLong(KEY_FETCHED_AT, 0L)

    fun saveApiKey(context: Context, key: String) {
        val prefs = prefs(context)
        val editor = prefs.edit().putString(KEY_API_KEY, key)
        if (prefs.getString(KEY_API_KEY, "") != key) {
            editor.remove(KEY_USAGE_JSON).remove(KEY_STATS_JSON).remove(KEY_FETCHED_AT)
        }
        editor.apply()
    }

    fun saveUsage(context: Context, rawJson: String, fetchedAt: Long) {
        prefs(context).edit()
            .putString(KEY_USAGE_JSON, rawJson)
            .putLong(KEY_FETCHED_AT, fetchedAt)
            .apply()
    }

    fun saveStats(context: Context, stats: UsageStats, fetchedAt: Long) {
        prefs(context).edit()
            .putString(KEY_STATS_JSON, stats.toJson())
            .putLong(KEY_FETCHED_AT, fetchedAt)
            .apply()
    }

    fun clearOpenCode(context: Context) {
        prefs(context).edit()
            .remove(KEY_API_KEY).remove(KEY_USAGE_JSON).remove(KEY_STATS_JSON).remove(KEY_FETCHED_AT)
            .apply()
    }

    fun openAiTokens(context: Context): OpenAiTokens? {
        val prefs = prefs(context)
        val access = prefs.getString(KEY_OPENAI_ACCESS, "").orEmpty()
        val refresh = prefs.getString(KEY_OPENAI_REFRESH, "").orEmpty()
        val account = prefs.getString(KEY_OPENAI_ACCOUNT, "").orEmpty()
        if (access.isEmpty() || refresh.isEmpty() || account.isEmpty()) return null
        return OpenAiTokens(access, refresh, account, prefs.getLong(KEY_OPENAI_EXPIRES, 0L))
    }

    fun saveOpenAiTokens(context: Context, tokens: OpenAiTokens, clearUsage: Boolean = false) {
        val editor = prefs(context).edit()
            .putString(KEY_OPENAI_ACCESS, tokens.accessToken)
            .putString(KEY_OPENAI_REFRESH, tokens.refreshToken)
            .putString(KEY_OPENAI_ACCOUNT, tokens.accountId)
            .putLong(KEY_OPENAI_EXPIRES, tokens.expiresAtMillis)
        if (clearUsage) editor.remove(KEY_OPENAI_USAGE)
        editor.apply()
    }

    fun replaceOpenAiTokens(context: Context, expectedRefreshToken: String, tokens: OpenAiTokens) {
        if (openAiTokens(context)?.refreshToken == expectedRefreshToken) {
            saveOpenAiTokens(context, tokens)
        }
    }

    fun clearOpenAi(context: Context) {
        prefs(context).edit()
            .remove(KEY_OPENAI_ACCESS).remove(KEY_OPENAI_REFRESH).remove(KEY_OPENAI_ACCOUNT)
            .remove(KEY_OPENAI_EXPIRES).remove(KEY_OPENAI_USAGE)
            .apply()
    }

    fun cachedOpenAiUsage(context: Context): OpenAiUsage? =
        OpenAiUsage.fromJson(prefs(context).getString(KEY_OPENAI_USAGE, null))

    fun saveOpenAiUsage(context: Context, usage: OpenAiUsage, fetchedAt: Long) {
        prefs(context).edit()
            .putString(KEY_OPENAI_USAGE, usage.toJson())
            .putLong(KEY_FETCHED_AT, fetchedAt)
            .apply()
    }
}

enum class FailureKind { INVALID_KEY, FORBIDDEN, RATE_LIMITED, NETWORK, SERVER, BAD_RESPONSE }

data class Failure(val kind: FailureKind)

sealed interface FetchResult {
    data class Success(val rawJson: String, val usage: Usage) : FetchResult
    data class Error(val failure: Failure) : FetchResult
}

sealed interface StatsResult {
    data class Success(val stats: UsageStats) : StatsResult
    data class Error(val failure: Failure) : StatsResult
}

object UsageApi {
    private const val LIMITS_URL = "https://opencode.ai/inference/go/v1/usage"
    private const val STATS_URL = "https://opencode.ai/console/api/v2/usage/export?range=90d"

    fun fetchLimits(apiKey: String): FetchResult = when (val response = get(apiKey, LIMITS_URL, "application/json")) {
        is HttpResponse.Ok -> {
            val usage = Usage.parse(response.body)
            if (usage == null) {
                FetchResult.Error(Failure(FailureKind.BAD_RESPONSE))
            } else {
                FetchResult.Success(response.body, usage)
            }
        }
        is HttpResponse.Error -> FetchResult.Error(Failure(mapKind(response.code)))
    }

    fun fetchStats(apiKey: String, month: String = YearMonth.now().toString()): StatsResult =
        when (val response = get(apiKey, STATS_URL, "text/csv")) {
            is HttpResponse.Ok -> {
                val stats = parseUsageStatsCsv(response.body, month)
                if (stats == null) {
                    StatsResult.Error(Failure(FailureKind.BAD_RESPONSE))
                } else {
                    StatsResult.Success(stats)
                }
            }
            is HttpResponse.Error -> StatsResult.Error(Failure(mapKind(response.code)))
        }

    private sealed interface HttpResponse {
        data class Ok(val body: String) : HttpResponse
        data class Error(val code: Int) : HttpResponse
    }

    private fun get(apiKey: String, url: String, accept: String): HttpResponse {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5_000
                readTimeout = 5_000
                instanceFollowRedirects = false
                useCaches = false
                setRequestProperty("Authorization", "Bearer $apiKey")
                setRequestProperty("Accept", accept)
                setRequestProperty("User-Agent", "opencode-usage-widget/1.0 (Android)")
            }
            val code = connection.responseCode
            if (code in 200..299) {
                HttpResponse.Ok(connection.inputStream.bufferedReader().use { it.readText() })
            } else {
                HttpResponse.Error(code)
            }
        } catch (_: IOException) {
            HttpResponse.Error(0)
        } catch (_: Exception) {
            HttpResponse.Error(0)
        } finally {
            connection?.disconnect()
        }
    }

    private fun mapKind(code: Int): FailureKind = when (code) {
        0 -> FailureKind.NETWORK
        401 -> FailureKind.INVALID_KEY
        403 -> FailureKind.FORBIDDEN
        429 -> FailureKind.RATE_LIMITED
        else -> FailureKind.SERVER
    }
}
