package io.tryvital.client

import com.squareup.moshi.Moshi
import io.tryvital.client.services.data.TeamDataPullPreferences
import io.tryvital.client.services.data.UserSDKSyncStateResponse
import io.tryvital.client.utils.InstantJsonAdapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant

class TeamDataPullPreferencesTest {
    private val adapter = Moshi.Builder()
        .add(Instant::class.java, InstantJsonAdapter)
        .build()
        .adapter(UserSDKSyncStateResponse::class.java)

    private fun decode(pullPreferences: String?): TeamDataPullPreferences? {
        val field = pullPreferences?.let { ""","pull_preferences":$it""" } ?: ""
        return adapter.fromJson("""{"status":"active","request_start_date":null,"request_end_date":null$field}""")!!
            .pullPreferences
    }

    @Test
    fun `Decode pull preferences with overrides`() {
        assertEquals(
            TeamDataPullPreferences(
                historicalDaysToPull = 14,
                backfillTypeOverrides = mapOf("heartrate" to 7, "sleep" to 30),
            ),
            decode("""{"historical_days_to_pull":14,"backfill_type_overrides":{"heartrate":{"historical_days_to_pull":7},"sleep":{"historical_days_to_pull":30}}}"""),
        )
    }

    @Test
    fun `Decode pull preferences without overrides`() {
        assertEquals(TeamDataPullPreferences(historicalDaysToPull = 14), decode("""{"historical_days_to_pull":14}"""))
        assertEquals(
            TeamDataPullPreferences(historicalDaysToPull = 14),
            decode("""{"historical_days_to_pull":14,"backfill_type_overrides":null}"""),
        )
    }

    @Test
    fun `Absent or malformed pull preferences decode as null`() {
        assertNull(decode(null))
        assertNull(decode("null"))
        assertNull(decode("[]"))
        assertNull(decode("{}"))
        assertNull(decode("""{"historical_days_to_pull":"14"}"""))
        assertNull(decode("""{"historical_days_to_pull":1.5}"""))
        assertNull(decode("""{"historical_days_to_pull":-1}"""))
    }

    @Test
    fun `Malformed overrides are dropped`() {
        assertEquals(
            TeamDataPullPreferences(historicalDaysToPull = 14, backfillTypeOverrides = mapOf("steps" to 3)),
            decode("""{"historical_days_to_pull":14,"backfill_type_overrides":{"heartrate":7,"sleep":{},"workouts":{"historical_days_to_pull":"x"},"steps":{"historical_days_to_pull":3}}}"""),
        )
    }
}
