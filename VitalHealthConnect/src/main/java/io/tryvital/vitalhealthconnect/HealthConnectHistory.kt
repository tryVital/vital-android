package io.tryvital.vitalhealthconnect

internal const val DEFAULT_HEALTH_CONNECT_BACKFILL_DAYS = 30
private const val MAX_HEALTH_CONNECT_BACKFILL_DAYS = 365

internal fun healthConnectBackfillDays(configuredDays: Int, hasHistoryPermission: Boolean): Long {
    val limit = if (hasHistoryPermission) {
        MAX_HEALTH_CONNECT_BACKFILL_DAYS
    } else {
        DEFAULT_HEALTH_CONNECT_BACKFILL_DAYS
    }
    return configuredDays.coerceIn(0, limit).toLong()
}

internal fun shouldRequestHealthConnectHistory(configuredDays: Int, featureAvailable: () -> Boolean): Boolean =
    configuredDays > DEFAULT_HEALTH_CONNECT_BACKFILL_DAYS && featureAvailable()
