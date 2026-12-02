package io.tryvital.vitalhealthcore.syncProgress

import android.content.Context
import androidx.core.util.AtomicFile
import com.squareup.moshi.JsonAdapter
import com.squareup.moshi.JsonReader
import com.squareup.moshi.JsonWriter
import com.squareup.moshi.Moshi
import io.tryvital.client.utils.InstantJsonAdapter
import io.tryvital.client.utils.VitalLogger
import java.io.File
import java.io.FileNotFoundException
import java.lang.reflect.Type
import java.time.Instant

internal class VitalGistStorage(private val applicationDataDir: File) {
    // NOTE: Adapters are resolved via the Java [Type] carried by the key, instead of the reified
    // `Moshi.adapter<T>()` extension. The latter uses `typeOf<T>()`, which bootstraps the whole
    // kotlin-reflect runtime when kotlin-reflect is on the host app classpath — this has been
    // observed to cause ANRs during app cold start.

    fun <Value> get(key: VitalGistStorageKey<Value>): Value? {
        try {
            val file = atomicFile(key)
            return moshi.adapter<Value>(key.type).fromJson(file.readFully().decodeToString())
        } catch (exc: FileNotFoundException) {
            return null
        } catch (exc: Throwable) {
            VitalLogger.getOrCreate().exception(exc) { "VitalGistStorage: failed to load ${key.key}" }
            return null
        }
    }

    fun <Value> set(newValue: Value?, key: VitalGistStorageKey<Value>) {
        val file = atomicFile(key)
        val json = moshi.adapter<Value>(key.type).toJson(newValue)

        val out = file.startWrite()
        try {
            out.write(json.encodeToByteArray())
            out.flush()
            file.finishWrite(out)
        } catch (t: Throwable) {
            file.failWrite(out)
            throw t
        }
    }

    private fun atomicFile(key: VitalGistStorageKey<*>) = AtomicFile(
        File(applicationDataDir, "vital_mobile_sdk/${key.key}.json")
    )

    companion object {
        private var shared: VitalGistStorage? = null

        fun getOrCreate(context: Context) = synchronized(this) {
            when (val shared = this.shared) {
                null -> {
                    this.shared = VitalGistStorage(context.applicationContext.dataDir)
                    this.shared!!
                }
                else -> shared
            }
        }

        val moshi: Moshi by lazy {
            Moshi.Builder()
                .add(Instant::class.java, InstantJsonAdapter)
                .add(SyncProgress.SyncStatus::class.java, IntEnumAdapter(SyncProgress.SyncStatus.Companion::of))
                .add(SyncProgress.SystemEventType::class.java, IntEnumAdapter(SyncProgress.SystemEventType.Companion::of))
                .add(SyncProgress.SyncContextTag::class.java, IntEnumAdapter(SyncProgress.SyncContextTag.Companion::of))
                .build()
        }
    }
}

interface RawIntRepresentable {
    val rawValue: Int
}

internal inline fun <reified Enum: RawIntRepresentable> IntEnumAdapter(
    crossinline create: (Int) -> Enum
): JsonAdapter<Enum> = object: JsonAdapter<Enum>() {
    override fun fromJson(reader: JsonReader): Enum = create(reader.nextInt())

    override fun toJson(writer: JsonWriter, value: Enum?) {
        if (value != null) writer.value(value.rawValue) else writer.nullValue()
    }
}

internal open class VitalGistStorageKey<Value>(
    val key: String,
    val type: Type,
)
