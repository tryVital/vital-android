package io.tryvital.vitalhealthcore.ext

private val convertPayloadMessage = Regex("""Unable to convert .*? to RequestBody""", RegexOption.DOT_MATCHES_ALL)

/**
 * [stackTraceToString], with request payloads redacted.
 *
 * Retrofit's converter error message ("Unable to convert <payload> to RequestBody") embeds the
 * payload's `toString()`, i.e. health data, which must not end up in logs or telemetry.
 */
fun Throwable.redactedStackTrace(): String =
    stackTraceToString().replace(convertPayloadMessage, "Unable to convert <redacted> to RequestBody")
