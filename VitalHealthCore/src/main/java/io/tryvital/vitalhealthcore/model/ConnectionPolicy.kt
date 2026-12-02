package io.tryvital.vitalhealthcore.model

import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass
import io.tryvital.vitalhealthcore.syncProgress.VitalGistStorage.Companion.moshi

@JsonClass(generateAdapter = false)
enum class ConnectionPolicy {
    @Json(name = "autoConnect")
    AutoConnect,
    @Json(name = "explicit")
    Explicit;

    companion object {
        // Lazy: building Moshi in the enum's static initializer puts Moshi setup on the
        // main thread during app cold start, as soon as the enum is first touched.
        val adapter by lazy { moshi.adapter(ConnectionPolicy::class.java) }
    }
}
