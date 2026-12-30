package dev.opencode.usagewidget

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.view.View
import android.widget.RemoteViews
import java.time.Duration
import java.time.Instant
import java.time.YearMonth
import java.util.concurrent.Executors

class UsageWidgetProvider : AppWidgetProvider() {

    override fun onReceive(context: Context, intent: Intent) {
        val appContext = context.applicationContext
        when (intent.action) {
            ACTION_REFRESH, ACTION_TICK,
            AppWidgetManager.ACTION_APPWIDGET_UPDATE,
            AppWidgetManager.ACTION_APPWIDGET_ENABLED -> {
                scheduleTicks(appContext)
                refreshAsync(appContext)
            }
            AppWidgetManager.ACTION_APPWIDGET_DISABLED -> cancelTicks(appContext)
            else -> super.onReceive(context, intent)
        }
    }

    private fun refreshAsync(context: Context) {
        val pendingResult = goAsync()
        executor.execute {
            try {
                updateAllWidgets(context)
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun updateAllWidgets(context: Context) {
        val manager = AppWidgetManager.getInstance(context)
        val ids = manager.getAppWidgetIds(ComponentName(context, UsageWidgetProvider::class.java))
        if (ids.isEmpty()) return

        val apiKey = UsageStore.apiKey(context)
        val openAiTokens = UsageStore.openAiTokens(context)
        if (apiKey.isEmpty() && openAiTokens == null) {
            renderAll(context, manager, ids)
            return
        }

        renderAll(context, manager, ids, loading = true)

        var limitsError: Failure? = null
        var statsError: Failure? = null
        if (apiKey.isNotEmpty()) {
            val limitsResult = UsageApi.fetchLimits(apiKey)
            val statsResult = when {
                limitsResult is FetchResult.Error &&
                    (limitsResult.failure.kind == FailureKind.INVALID_KEY || limitsResult.failure.kind == FailureKind.NETWORK) ->
                    StatsResult.Error(limitsResult.failure)
                else -> UsageApi.fetchStats(apiKey)
            }

            if (UsageStore.apiKey(context) == apiKey) {
                val fetchedAt = System.currentTimeMillis()
                if (limitsResult is FetchResult.Success) {
                    UsageStore.saveUsage(context, limitsResult.rawJson, fetchedAt)
                }
                if (statsResult is StatsResult.Success) {
                    UsageStore.saveStats(context, statsResult.stats, fetchedAt)
                }
            }
            limitsError = (limitsResult as? FetchResult.Error)?.failure
            statsError = (statsResult as? StatsResult.Error)?.failure
        }

        var openAiError: OpenAiErrorKind? = null
        if (openAiTokens != null) {
            when (val result = OpenAiUsageApi.fetch(context)) {
                is OpenAiUsageResult.Success -> {
                    if (UsageStore.openAiTokens(context)?.accountId == openAiTokens.accountId) {
                        UsageStore.saveOpenAiUsage(context, result.usage, System.currentTimeMillis())
                    }
                }
                is OpenAiUsageResult.Error -> openAiError = result.kind
            }
        }

        renderAll(
            context,
            manager,
            ids,
            limitsError = limitsError,
            statsError = statsError,
            openAiError = openAiError,
        )
    }

    private fun renderAll(
        context: Context,
        manager: AppWidgetManager,
        ids: IntArray,
        loading: Boolean = false,
        limitsError: Failure? = null,
        statsError: Failure? = null,
        openAiError: OpenAiErrorKind? = null,
    ) {
        val hasKey = UsageStore.apiKey(context).isNotEmpty()
        val usage = UsageStore.cachedUsage(context)
        val stats = UsageStore.cachedStats(context)?.takeIf { it.month == YearMonth.now().toString() }
        val hasOpenAi = UsageStore.openAiTokens(context) != null
        val openAiUsage = UsageStore.cachedOpenAiUsage(context)
        val fetchedAt = UsageStore.fetchedAt(context)
        val views = buildViews(
            context, hasKey, usage, stats, hasOpenAi, openAiUsage, fetchedAt, loading,
            limitsError, statsError, openAiError,
        )
        ids.forEach { manager.updateAppWidget(it, views) }
    }

    private fun buildViews(
        context: Context,
        hasKey: Boolean,
        usage: Usage?,
        stats: UsageStats?,
        hasOpenAi: Boolean,
        openAiUsage: OpenAiUsage?,
        fetchedAt: Long,
        loading: Boolean,
        limitsError: Failure?,
        statsError: Failure?,
        openAiError: OpenAiErrorKind?,
    ): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_usage)
        val now = Instant.now()
        val configIntent = PendingIntent.getActivity(
            context,
            REQUEST_CONFIG,
            Intent(context, ConfigActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val refreshIntent = PendingIntent.getBroadcast(
            context,
            REQUEST_REFRESH,
            Intent(context, UsageWidgetProvider::class.java).setAction(ACTION_REFRESH),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        views.setOnClickPendingIntent(R.id.btn_settings, configIntent)
        views.setOnClickPendingIntent(R.id.widget_root, if (hasKey || hasOpenAi) refreshIntent else configIntent)
        views.setViewVisibility(R.id.btn_refresh, if (hasKey || hasOpenAi) View.VISIBLE else View.GONE)
        if (hasKey || hasOpenAi) views.setOnClickPendingIntent(R.id.btn_refresh, refreshIntent)

        val placeholder = context.getString(if (hasKey) R.string.no_data else R.string.not_configured)
        bindMeter(views, context, R.id.rolling_value, R.id.rolling_bar, R.id.rolling_reset, usage?.rolling, placeholder, now)
        bindMeter(views, context, R.id.weekly_value, R.id.weekly_bar, R.id.weekly_reset, usage?.weekly, placeholder, now)
        bindMeter(views, context, R.id.monthly_value, R.id.monthly_bar, R.id.monthly_reset, usage?.monthly, placeholder, now)
        bindStats(views, context, stats)
        bindOpenAi(views, context, hasOpenAi, openAiUsage, openAiError, loading, now)

        val footerText: String
        val footerColorRes: Int
        when {
            loading -> {
                footerText = context.getString(R.string.footer_loading)
                footerColorRes = R.color.text_secondary
            }
            limitsError != null -> {
                footerText = context.getString(R.string.footer_failed, context.getString(errorMessageRes(limitsError)))
                footerColorRes = R.color.danger
            }
            statsError?.kind == FailureKind.FORBIDDEN -> {
                footerText = context.getString(R.string.stats_permission_hint)
                footerColorRes = R.color.accent
            }
            statsError != null -> {
                footerText = context.getString(R.string.footer_stats_failed, context.getString(errorMessageRes(statsError)))
                footerColorRes = R.color.danger
            }
            openAiError != null && openAiError != OpenAiErrorKind.AUTH && openAiUsage != null -> {
                footerText = context.getString(R.string.footer_openai_failed, context.getString(openAiErrorMessageRes(openAiError)))
                footerColorRes = R.color.danger
            }
            !hasKey -> {
                footerText = context.getString(R.string.footer_no_opencode_key)
                footerColorRes = R.color.text_secondary
            }
            fetchedAt > 0 -> {
                footerText = context.getString(R.string.footer_updated, formatUpdatedAt(fetchedAt, now))
                footerColorRes = R.color.text_secondary
            }
            else -> {
                footerText = context.getString(R.string.no_data)
                footerColorRes = R.color.text_secondary
            }
        }
        views.setTextViewText(R.id.footer, footerText)
        views.setTextColor(R.id.footer, context.getColor(footerColorRes))
        return views
    }

    private fun bindMeter(
        views: RemoteViews,
        context: Context,
        valueId: Int,
        barId: Int,
        resetId: Int,
        meter: Meter?,
        placeholder: String,
        now: Instant,
    ) {
        if (meter == null) {
            views.setTextViewText(valueId, context.getString(R.string.value_placeholder))
            views.setTextColor(valueId, context.getColor(R.color.text_muted))
            views.setTextViewText(resetId, placeholder)
            views.setProgressBar(barId, 100, 0, false)
            return
        }

        val remaining = meter.remainingPercent
        val valueText = if (meter.isLimited) {
            context.getString(R.string.remaining_limited)
        } else {
            context.getString(R.string.remaining_format, remaining)
        }
        views.setTextViewText(valueId, valueText)
        val low = meter.isLimited || remaining <= LOW_REMAINING
        views.setTextColor(valueId, context.getColor(if (low) R.color.danger else R.color.text_primary))
        views.setProgressBar(barId, 100, remaining, false)
        views.setTextViewText(resetId, formatCountdown(Duration.between(now, meter.resetsAt).seconds))
    }

    private fun bindStats(views: RemoteViews, context: Context, stats: UsageStats?) {
        views.setTextViewText(
            R.id.stats_cost,
            if (stats != null) formatCost(stats.costUsd) else context.getString(R.string.value_placeholder),
        )
        views.setTextViewText(
            R.id.stats_requests,
            if (stats != null) formatRequests(stats.requests) else context.getString(R.string.value_placeholder),
        )
        views.setTextViewText(
            R.id.stats_tokens,
            if (stats != null) formatCompactCount(stats.tokens) else context.getString(R.string.value_placeholder),
        )
        val colorRes = if (stats != null) R.color.text_primary else R.color.text_muted
        views.setTextColor(R.id.stats_cost, context.getColor(colorRes))
        views.setTextColor(R.id.stats_requests, context.getColor(colorRes))
        views.setTextColor(R.id.stats_tokens, context.getColor(colorRes))
    }

    private fun bindOpenAi(
        views: RemoteViews,
        context: Context,
        hasOpenAi: Boolean,
        usage: OpenAiUsage?,
        error: OpenAiErrorKind?,
        loading: Boolean,
        now: Instant,
    ) {
        val primary = usage?.primary
        val secondary = usage?.secondary
        val showMeters = hasOpenAi && usage != null && error != OpenAiErrorKind.AUTH &&
            (primary != null || secondary != null)

        if (showMeters) {
            val data = usage!!
            val plan = openAiPlanLabel(data.planType)
            views.setTextViewText(R.id.openai_plan, plan)
            views.setViewVisibility(R.id.openai_plan, if (plan.isEmpty()) View.GONE else View.VISIBLE)
            views.setViewVisibility(R.id.openai_status, View.GONE)

            views.setViewVisibility(R.id.openai_primary_block, if (primary != null) View.VISIBLE else View.GONE)
            if (primary != null) {
                views.setTextViewText(R.id.openai_primary_label, openAiWindowLabel(primary.limitWindowSeconds))
                bindMeter(
                    views, context, R.id.openai_primary_value, R.id.openai_primary_bar, R.id.openai_primary_reset,
                    data.toMeter(primary), context.getString(R.string.no_data), now,
                )
            }
            views.setViewVisibility(R.id.openai_secondary_block, if (secondary != null) View.VISIBLE else View.GONE)
            if (secondary != null) {
                views.setTextViewText(R.id.openai_secondary_label, openAiWindowLabel(secondary.limitWindowSeconds))
                bindMeter(
                    views, context, R.id.openai_secondary_value, R.id.openai_secondary_bar, R.id.openai_secondary_reset,
                    data.toMeter(secondary), context.getString(R.string.no_data), now,
                )
            }
            return
        }

        views.setViewVisibility(R.id.openai_plan, View.GONE)
        views.setViewVisibility(R.id.openai_primary_block, View.GONE)
        views.setViewVisibility(R.id.openai_secondary_block, View.GONE)

        val statusText: String
        val statusColorRes: Int
        when {
            !hasOpenAi -> {
                statusText = context.getString(R.string.openai_not_logged_in)
                statusColorRes = R.color.text_secondary
            }
            error == OpenAiErrorKind.AUTH -> {
                statusText = context.getString(R.string.openai_auth_expired)
                statusColorRes = R.color.danger
            }
            loading -> {
                statusText = context.getString(R.string.footer_loading)
                statusColorRes = R.color.text_secondary
            }
            error != null -> {
                statusText = context.getString(
                    R.string.openai_status_failed,
                    context.getString(openAiErrorMessageRes(error)),
                )
                statusColorRes = R.color.danger
            }
            else -> {
                statusText = context.getString(R.string.no_data)
                statusColorRes = R.color.text_secondary
            }
        }
        views.setTextViewText(R.id.openai_status, statusText)
        views.setTextColor(R.id.openai_status, context.getColor(statusColorRes))
        views.setViewVisibility(R.id.openai_status, View.VISIBLE)
    }

    private fun errorMessageRes(failure: Failure): Int = when (failure.kind) {
        FailureKind.INVALID_KEY -> R.string.err_invalid_key
        FailureKind.FORBIDDEN -> R.string.err_forbidden
        FailureKind.RATE_LIMITED -> R.string.err_rate_limited
        FailureKind.NETWORK -> R.string.err_network
        FailureKind.SERVER -> R.string.err_server
        FailureKind.BAD_RESPONSE -> R.string.err_bad_response
    }

    private fun openAiErrorMessageRes(kind: OpenAiErrorKind): Int = when (kind) {
        OpenAiErrorKind.AUTH -> R.string.openai_err_auth
        OpenAiErrorKind.NETWORK -> R.string.err_network
        OpenAiErrorKind.SERVER -> R.string.openai_err_server
        OpenAiErrorKind.BAD_RESPONSE -> R.string.openai_err_bad_response
    }

    companion object {
        const val ACTION_REFRESH = "dev.opencode.usagewidget.action.REFRESH"
        private const val ACTION_TICK = "dev.opencode.usagewidget.action.TICK"
        private const val TICK_INTERVAL_MS = 15 * 60 * 1000L
        private const val REQUEST_REFRESH = 1
        private const val REQUEST_TICK = 2
        private const val REQUEST_CONFIG = 3
        private const val LOW_REMAINING = 10

        private val executor = Executors.newSingleThreadExecutor()

        fun requestRefresh(context: Context) {
            context.sendBroadcast(
                Intent(context, UsageWidgetProvider::class.java).setAction(ACTION_REFRESH),
            )
        }

        private fun scheduleTicks(context: Context) {
            val alarmManager = context.getSystemService(AlarmManager::class.java)
            alarmManager.setInexactRepeating(
                AlarmManager.ELAPSED_REALTIME,
                SystemClock.elapsedRealtime() + TICK_INTERVAL_MS,
                TICK_INTERVAL_MS,
                tickIntent(context),
            )
        }

        private fun cancelTicks(context: Context) {
            context.getSystemService(AlarmManager::class.java).cancel(tickIntent(context))
        }

        private fun tickIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
            context,
            REQUEST_TICK,
            Intent(context, UsageWidgetProvider::class.java).setAction(ACTION_TICK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
