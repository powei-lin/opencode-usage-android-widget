package dev.opencode.usagewidget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant
import java.util.Base64

class UsageFormatTest {

    @Test
    fun remainingPercentIsInvertedAndClamped() {
        assertEquals(70, Meter("ok", 30, Instant.EPOCH).remainingPercent)
        assertEquals(100, Meter("ok", -5, Instant.EPOCH).remainingPercent)
        assertEquals(0, Meter("ok", 140, Instant.EPOCH).remainingPercent)
        assertEquals(0, Meter("rate-limited", 20, Instant.EPOCH).remainingPercent)
    }

    @Test
    fun parsesUsageEndpointResponse() {
        val usage = Usage.parse(
            """
            {"usage":{
              "rolling":{"status":"ok","percent":30,"resetsAt":"2026-11-21T15:00:00.000Z"},
              "weekly":{"status":"rate-limited","percent":100,"resetsAt":"2026-11-23T00:00:00.000Z"},
              "monthly":{"status":"ok","percent":50,"resetsAt":"2026-12-01T00:00:00.000Z"}
            }}
            """.trimIndent(),
        )

        assertEquals(70, usage?.rolling?.remainingPercent)
        assertEquals(Instant.parse("2026-11-21T15:00:00.000Z"), usage?.rolling?.resetsAt)
        assertEquals(true, usage?.weekly?.isLimited)
        assertEquals(0, usage?.weekly?.remainingPercent)
        assertEquals(50, usage?.monthly?.remainingPercent)
        assertEquals(Instant.parse("2026-12-01T00:00:00.000Z"), usage?.monthly?.resetsAt)
        assertEquals(null, Usage.parse("""{"error":"nope"}"""))
    }

    @Test
    fun countdownFormatsDaysHoursAndMinutes() {
        assertEquals("即將重置", formatCountdown(-1))
        assertEquals("即將重置", formatCountdown(0))
        assertEquals("不到 1 分鐘後重置", formatCountdown(59))
        assertEquals("1 分後重置", formatCountdown(60))
        assertEquals("3 小時後重置", formatCountdown(3 * 3600L))
        assertEquals("3 小時 12 分後重置", formatCountdown(3 * 3600L + 12 * 60 + 30))
        assertEquals("2 天後重置", formatCountdown(2 * 86400L))
        assertEquals("2 天 5 小時後重置", formatCountdown(2 * 86400L + 5 * 3600L + 59))
    }

    @Test
    fun parsesUsageStatsCsvForRequestedMonth() {
        val csv = """
            day,user_type,user_id,user_name,provider,model,requests,input_tokens,output_tokens,cache_read_tokens,cache_write_5m_tokens,cache_write_1h_tokens,cost_micro_cents,cost_usd
            2026-12-28,member,user_1,"Doe, Jane",opencode,model-a,3,100,50,1000,20,30,123450000,1.2345
            2026-12-27,member,user_1,"Doe, Jane",opencode-go,model-b,2,10,20,0,0,0,50000000,0.5
            2026-11-30,member,user_1,Doe,opencode,model-b,9,999,999,999,999,999,999000000,9.99
        """.trimIndent()

        val stats = parseUsageStatsCsv(csv, "2026-12")

        assertEquals("2026-12", stats?.month)
        assertEquals(5L, stats?.requests)
        assertEquals(1230L, stats?.tokens)
        assertEquals(1.7345, stats?.costUsd ?: 0.0, 1e-9)
        assertEquals(null, parseUsageStatsCsv("day,requests\n2026-12-28,3", "2026-12"))
        assertEquals(UsageStats("2026-12", 1.25, 10, 12345), UsageStats.fromJson(UsageStats("2026-12", 1.25, 10, 12345).toJson()))
    }

    @Test
    fun formatsStatsCompactly() {
        assertEquals("US$0.00", formatCost(0.0))
        assertEquals("<US$0.01", formatCost(0.004))
        assertEquals("US$0.91", formatCost(0.9065))
        assertEquals("US$1,234.57", formatCost(1234.567))
        assertEquals("1,234", formatRequests(1234))
        assertEquals("999", formatCompactCount(999))
        assertEquals("1.0K", formatCompactCount(1000))
        assertEquals("102.4M", formatCompactCount(102_400_000))
        assertEquals("2.5B", formatCompactCount(2_500_000_000L))
    }

    @Test
    fun parsesOpenAiUsageAndConvertsWindows() {
        val usage = OpenAiUsage.parse(
            """
            {"plan_type":"plus","rate_limit":{"allowed":true,"limit_reached":false,
              "primary_window":{"used_percent":8,"limit_window_seconds":18000,"reset_at":1798680014},
              "secondary_window":{"used_percent":1,"limit_window_seconds":604800,"reset_at":1799266814}}}
            """.trimIndent(),
        )

        assertEquals("plus", usage?.planType)
        assertEquals(8, usage?.primary?.usedPercent)
        assertEquals(Instant.ofEpochSecond(1798680014), usage?.primary?.resetsAt)
        assertEquals(604800L, usage?.secondary?.limitWindowSeconds)
        assertEquals(92, usage?.primary?.let { usage.toMeter(it).remainingPercent })
        assertEquals(99, usage?.secondary?.let { usage.toMeter(it).remainingPercent })
        assertEquals("Plus", openAiPlanLabel(usage?.planType.orEmpty()))
        assertEquals("5 小時", openAiWindowLabel(18_000))
        assertEquals("每週", openAiWindowLabel(604_800))
        assertEquals("30 天", openAiWindowLabel(2_592_000))
        assertEquals("2 天", openAiWindowLabel(172_800))

        val restored = OpenAiUsage.fromJson(usage?.toJson())
        assertEquals(usage, restored)
        assertNull(OpenAiUsage.parse("""{"error":"nope"}"""))

        val limited = OpenAiUsage.parse(
            """
            {"plan_type":"free","rate_limit":{"allowed":true,"limit_reached":true,
              "primary_window":{"used_percent":20,"limit_window_seconds":2592000,"reset_at":1798680014},
              "secondary_window":null}}
            """.trimIndent(),
        )
        val limitedMeter = limited!!.toMeter(limited.primary!!)
        assertEquals(true, limitedMeter.isLimited)
        assertEquals(0, limitedMeter.remainingPercent)
    }

    @Test
    fun extractsOpenAiAccountAndExpiryFromJwt() {
        val payload = """{"exp":1798666659,"https://api.openai.com/auth":{"chatgpt_account_id":"acct-123"}}"""
        val jwt = "e30." + Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toByteArray()) + ".sig"

        assertEquals("acct-123", jwtAccountId(jwt))
        assertEquals(1798666659000L, jwtExpiresAtMillis(jwt))
        assertEquals("", jwtAccountId("not-a-jwt"))
        assertEquals(0L, jwtExpiresAtMillis("not-a-jwt"))
    }
}
