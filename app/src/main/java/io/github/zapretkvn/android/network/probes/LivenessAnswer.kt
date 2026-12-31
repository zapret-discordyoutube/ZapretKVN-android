package io.github.zapretkvn.android.network.probes

/**
 * What the HTTPS status of a check site says about the line. The site proved itself by its certificate, so any answer of its own went there and back:
 * Cloudflare asks the address of many exits for a proof of a person (403, «Just a moment…», 9 of our 19 exits on 2026-12-31). Until 0.7.52 that counted as
 * no answer: one of the three sites of the check was silent for ever, a single slow one more took a working server out for an hour. A 5xx may be an
 * outage of the site and proves nothing. The Windows twin is `ConnectionSession.LineStatus`.
 */
internal object LivenessAnswer {
    /** null: the line works; otherwise a short name of the refusal. */
    fun reason(status: Int): String? = if (status in 200..499) null else "http$status"
}
