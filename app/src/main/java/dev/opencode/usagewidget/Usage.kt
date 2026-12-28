package dev.opencode.usagewidget

import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

data class Meter(
    val status: String,
    val percentUsed: Int,
    val resetsAt: Instant,
) {
    val isLimited: Boolean get() = status == "rate-limited"
    val remainingPercent: Int get() = if (isLimited) 0 else (100 - percentUsed).coerceIn(0, 100)
}

data class Usage(
    val rolling: Meter,
    val weekly: Meter,
    val monthly: Meter,
) {
    companion object {
        fun parse(raw: String): Usage? = runCatching {
            val usage = JSONObject(raw).getJSONObject("usage")
            Usage(
                rolling = parseMeter(usage.getJSONObject("rolling")),
                weekly = parseMeter(usage.getJSONObject("weekly")),
                monthly = parseMeter(usage.getJSONObject("monthly")),
            )
        }.getOrNull()

        private fun parseMeter(json: JSONObject) = Meter(
            status = json.optString("status", "ok"),
            percentUsed = json.optDouble("percent", 0.0).roundToInt().coerceIn(0, 100),
            resetsAt = Instant.parse(json.getString("resetsAt")),
        )
    }
}

data class UsageStats(
    val month: String,
    val costUsd: Double,
    val requests: Long,
    val tokens: Long,
) {
    fun toJson(): String = JSONObject()
        .put("month", month)
        .put("cost_usd", costUsd)
        .put("requests", requests)
        .put("tokens", tokens)
        .toString()

    companion object {
        fun fromJson(raw: String?): UsageStats? = raw?.let {
            runCatching {
                val json = JSONObject(it)
                UsageStats(
                    month = json.getString("month"),
                    costUsd = json.getDouble("cost_usd"),
                    requests = json.getLong("requests"),
                    tokens = json.getLong("tokens"),
                )
            }.getOrNull()
        }
    }
}

fun formatCountdown(secondsUntilReset: Long): String {
    if (secondsUntilReset <= 0) return "即將重置"

    val totalMinutes = secondsUntilReset / 60
    val days = totalMinutes / (24 * 60)
    val hours = (totalMinutes % (24 * 60)) / 60
    val minutes = totalMinutes % 60

    return when {
        days > 0 && hours > 0 -> "${days} 天 ${hours} 小時後重置"
        days > 0 -> "${days} 天後重置"
        hours > 0 && minutes > 0 -> "${hours} 小時 ${minutes} 分後重置"
        hours > 0 -> "${hours} 小時後重置"
        minutes > 0 -> "${minutes} 分後重置"
        else -> "不到 1 分鐘後重置"
    }
}

fun formatUpdatedAt(fetchedAtMillis: Long, now: Instant = Instant.now()): String {
    val zone = ZoneId.systemDefault()
    val time = Instant.ofEpochMilli(fetchedAtMillis).atZone(zone)
    val pattern = if (time.toLocalDate() == now.atZone(zone).toLocalDate()) "HH:mm" else "M/d HH:mm"
    return DateTimeFormatter.ofPattern(pattern).format(time)
}

fun formatCost(costUsd: Double): String = when {
    costUsd <= 0.0 -> "US$0.00"
    costUsd < 0.01 -> "<US$0.01"
    else -> String.format(Locale.US, "US$%,.2f", costUsd)
}

fun formatRequests(requests: Long): String = String.format(Locale.US, "%,d", requests)

fun formatCompactCount(value: Long): String = when {
    value >= 1_000_000_000L -> String.format(Locale.US, "%.1fB", value / 1_000_000_000.0)
    value >= 1_000_000L -> String.format(Locale.US, "%.1fM", value / 1_000_000.0)
    value >= 1_000L -> String.format(Locale.US, "%.1fK", value / 1_000.0)
    else -> value.toString()
}

/** Sums usage-export CSV rows whose UTC day falls in [month] (format yyyy-MM). */
fun parseUsageStatsCsv(csv: String, month: String): UsageStats? {
    val lines = csv.removePrefix("\uFEFF").lineSequence().filter { it.isNotBlank() }.iterator()
    if (!lines.hasNext()) return null

    val header = parseCsvLine(lines.next())
    val dayCol = header.indexOf("day")
    val requestsCol = header.indexOf("requests")
    val costCol = header.indexOf("cost_usd")
    val tokenCols = listOf(
        "input_tokens",
        "output_tokens",
        "cache_read_tokens",
        "cache_write_5m_tokens",
        "cache_write_1h_tokens",
    ).map(header::indexOf)
    if (dayCol < 0 || requestsCol < 0 || costCol < 0 || tokenCols.any { it < 0 }) return null

    var requests = 0L
    var tokens = 0L
    var costUsd = 0.0
    while (lines.hasNext()) {
        val fields = parseCsvLine(lines.next())
        if (fields.getOrNull(dayCol)?.startsWith(month) != true) continue
        requests += fields.getOrNull(requestsCol)?.toLongOrNull() ?: 0L
        tokens += tokenCols.sumOf { fields.getOrNull(it)?.toLongOrNull() ?: 0L }
        costUsd += fields.getOrNull(costCol)?.toDoubleOrNull() ?: 0.0
    }
    return UsageStats(month, costUsd, requests, tokens)
}

fun parseCsvLine(line: String): List<String> {
    val fields = ArrayList<String>()
    val field = StringBuilder()
    var inQuotes = false
    var i = 0
    while (i < line.length) {
        val c = line[i]
        if (inQuotes) {
            if (c == '"') {
                if (i + 1 < line.length && line[i + 1] == '"') {
                    field.append('"')
                    i++
                } else {
                    inQuotes = false
                }
            } else {
                field.append(c)
            }
        } else {
            when (c) {
                '"' -> inQuotes = true
                ',' -> {
                    fields.add(field.toString())
                    field.setLength(0)
                }
                else -> field.append(c)
            }
        }
        i++
    }
    fields.add(field.toString())
    return fields
}
