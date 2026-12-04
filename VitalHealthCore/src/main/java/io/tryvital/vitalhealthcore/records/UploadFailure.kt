package io.tryvital.vitalhealthcore.records

/**
 * A non-2xx response from the Junction API.
 *
 * @property body The raw error body. Junction API errors are `{"detail": ..., "error_type": ...}`.
 */
class UploadFailure(val statusCode: Int, val body: String) : Throwable("code[$statusCode]: $body") {
    /** The `error_type` slug of a Junction API error, if any. */
    val errorType: String? by lazy {
        errorTypePattern.find(body)?.groupValues?.get(1)
    }

    private companion object {
        val errorTypePattern = Regex(""""error_type"\s*:\s*"([^"]+)"""")
    }
}
