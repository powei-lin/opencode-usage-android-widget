package dev.opencode.usagewidget

import org.json.JSONObject
import java.time.Instant
import java.util.Base64
import kotlin.math.roundToInt

data class OpenAiWindow(
    val usedPercent: Int,
    val limitWindowSeconds: Long,
    val resetsAt: Instant,
)

data class OpenAiUsage(
    val planType: String,
    val allowed: Boolean,
    val limitReached: Boolean,
    val primary: OpenAiWindow?,
    val secondary: OpenAiWindow?,
) {
    fun toMeter(window: OpenAiWindow): Meter = Meter(
        status = if (allowed && !limitReached) "ok" else "rate-limited",
        percentUsed = window.usedPercent,
        resetsAt = window.resetsAt,
    )

    fun toJson(): String = JSONObject().apply {
        put("plan_type", planType)
        put("allowed", allowed)
        put("limit_reached", limitReached)
        primary?.let { put("primary", it.toJson()) }
        secondary?.let { put("secondary", it.toJson()) }
    }.toString()

    companion object {
        fun parse(raw: String): OpenAiUsage? = runCatching {
            val json = JSONObject(raw)
            val rate = json.optJSONObject("rate_limit") ?: return null
            OpenAiUsage(
                planType = json.optString("plan_type", ""),
                allowed = rate.optBoolean("allowed", true),
                limitReached = rate.optBoolean("limit_reached", false),
                primary = parseWindow(rate.optJSONObject("primary_window")),
                secondary = parseWindow(rate.optJSONObject("secondary_window")),
            )
        }.getOrNull()

        fun fromJson(raw: String?): OpenAiUsage? = raw?.let {
            runCatching {
                val json = JSONObject(it)
                OpenAiUsage(
                    planType = json.optString("plan_type", ""),
                    allowed = json.optBoolean("allowed", true),
                    limitReached = json.optBoolean("limit_reached", false),
                    primary = json.optJSONObject("primary")?.let(::windowFromJson),
                    secondary = json.optJSONObject("secondary")?.let(::windowFromJson),
                )
            }.getOrNull()
        }

        private fun parseWindow(json: JSONObject?): OpenAiWindow? {
            if (json == null) return null
            val used = json.optDouble("used_percent", Double.NaN)
            if (used.isNaN()) return null
            val resetAt = json.optLong("reset_at", 0L).takeIf { it > 0L }
                ?.let(Instant::ofEpochSecond)
                ?: Instant.now().plusSeconds(json.optLong("reset_after_seconds", 0L).coerceAtLeast(0L))
            return OpenAiWindow(
                usedPercent = used.roundToInt().coerceIn(0, 100),
                limitWindowSeconds = json.optLong("limit_window_seconds", 0L).coerceAtLeast(0L),
                resetsAt = resetAt,
            )
        }
    }
}

private fun OpenAiWindow.toJson(): JSONObject = JSONObject()
    .put("used_percent", usedPercent)
    .put("limit_window_seconds", limitWindowSeconds)
    .put("resets_at", resetsAt.epochSecond)

private fun windowFromJson(json: JSONObject): OpenAiWindow? = runCatching {
    OpenAiWindow(
        usedPercent = json.getInt("used_percent").coerceIn(0, 100),
        limitWindowSeconds = json.getLong("limit_window_seconds"),
        resetsAt = Instant.ofEpochSecond(json.getLong("resets_at")),
    )
}.getOrNull()

fun openAiWindowLabel(seconds: Long): String = when (seconds) {
    18_000L -> "5 小時"
    604_800L -> "每週"
    2_592_000L -> "30 天"
    else -> when {
        seconds > 0 && seconds % 86_400L == 0L -> "${seconds / 86_400L} 天"
        seconds > 0 && seconds % 3_600L == 0L -> "${seconds / 3_600L} 小時"
        seconds >= 60L -> "${seconds / 60L} 分鐘"
        else -> "限額"
    }
}

fun openAiPlanLabel(planType: String): String =
    planType.trim().replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }

fun jwtPayload(jwt: String): JSONObject? {
    val part = jwt.split('.').getOrNull(1) ?: return null
    return runCatching {
        JSONObject(String(Base64.getUrlDecoder().decode(part), Charsets.UTF_8))
    }.getOrNull()
}

fun jwtAccountId(jwt: String): String =
    jwtPayload(jwt)?.optJSONObject("https://api.openai.com/auth")
        ?.optString("chatgpt_account_id", "")
        .orEmpty()

fun jwtExpiresAtMillis(jwt: String): Long {
    val exp = jwtPayload(jwt)?.optLong("exp", 0L) ?: 0L
    return if (exp > 0L) exp * 1000L else 0L
}
