package io.tryvital.vitalhealthcore.workers

/**
 * Each resource syncs in two lanes, mirroring vital-ios#375:
 *
 * - [Daily]: recent data. The incremental stage, or, while the historical stage is still pending,
 *   a catch-up of the recent days ([DAILY_LANE_LOOKBACK_DAYS]) that leaves the sync state untouched.
 * - [Historical]: the historical stage only.
 *
 * A sync runs the daily lane of every resource before any historical lane, so a slow or failing
 * historical backfill never delays recent data, and time limits (e.g. the Android 14+ shortService
 * FGS deadline) cut into history rather than into recent data.
 *
 * Syncs of the two lanes log separately in the sync progress (historical ones are tagged
 * `historicalStage`), and their shared sync state transitions are guarded by [stateLock], so that
 * the lanes of a resource stay correct if they ever run concurrently.
 */
enum class SyncLane {
    Daily, Historical;

    companion object {
        /** The daily lane's look-back while the historical stage is pending. */
        const val DAILY_LANE_LOOKBACK_DAYS = 7L

        /** How far the daily lane re-reads before its last catch-up end, for late-written data. */
        const val DAILY_LANE_OVERLAP_DAYS = 1L

        /**
         * Guards the sync state transitions the lanes share: the historical lane leaving the
         * historical stage, and the daily lane recording its catch-up watermark (which only
         * applies while the historical stage is pending).
         */
        val stateLock = Any()
    }
}
