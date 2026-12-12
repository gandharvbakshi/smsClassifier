package com.smsclassifier.app.util

import com.smsclassifier.app.classification.LinkVerdict
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

object LinkInteractionPolicy {
    fun isAllowed(
        scamLikely: Boolean,
        linkVerdictsJson: String?,
        messageBody: String
    ): Boolean {
        if (scamLikely) return false
        // A legacy row may have no verdicts at all. Never activate an unchecked URL.
        if (linkVerdictsJson == null) return false
        val verdicts = runCatching {
            Json.decodeFromString<List<LinkVerdict>>(linkVerdictsJson)
        }.getOrElse { return false }
        val detectedUrls = MessageLinkParser.findLinks(messageBody)
            .map { it.url }
            .toSet()
        val checkedUrls = verdicts.map { it.url }.toSet()
        return detectedUrls.isNotEmpty() &&
            detectedUrls == checkedUrls &&
            verdicts.all { it.status == "NO_MATCH" }
    }
}
