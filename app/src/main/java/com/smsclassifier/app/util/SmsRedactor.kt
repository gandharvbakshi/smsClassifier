package com.smsclassifier.app.util

import kotlin.math.abs

/**
 * Deterministic redaction for opt-in uploads. The same device and same SMS
 * always produce the same tokens. Tokens are letters only so a later pass
 * cannot mistake them for OTP digits.
 */
object SmsRedactor {

    private val digitRun = Regex("\\d{4,}")
    private val splitOtp = Regex("(?<!\\d)\\d{3}[\\s.\\-]\\d{3}(?!\\d)")
    private val email = Regex("(?i)\\b[A-Z0-9._%+-]+@[A-Z0-9.-]+\\.[A-Z]{2,}\\b")
    private val upi = Regex("(?i)\\b[a-z0-9._-]{2,}@[a-z]{2,}\\b")
    private val pan = Regex("\\b[A-Z]{5}\\d{4}[A-Z]\\b")
    private val ipv4 = Regex("\\b(?:\\d{1,3}\\.){3}\\d{1,3}\\b")
    private val longHex = Regex("\\b[a-fA-F0-9]{32,}\\b")
    private val bearer = Regex("(?i)\\bbearer\\s+[A-Za-z0-9\\-._~+/]+=*")
    private val jwt = Regex("\\beyJ[A-Za-z0-9_\\-]{10,}\\.[A-Za-z0-9_\\-]{10,}\\.[A-Za-z0-9_\\-]{5,}")
    private val schemeUrl = Regex("(?i)\\b[a-z][a-z0-9+.-]{1,16}://\\S+")
    private val labeledSecret = Regex(
        "(?i)\\b(password|passwd|pwd|passcode|pin|cvv|cvc|secret|api[\\s_-]?key|token)\\b" +
            "(\\s*[:=\\-]?\\s*)([A-Za-z0-9@#$%^&*._+/=\\-]{3,64})"
    )
    private val labeledOtp = Regex(
        "(?i)\\b(?:otp|o\\.t\\.p|one[\\s-]?time(?:[\\s-](?:password|pin|code))?)\\b" +
            "(?:\\s+[a-z]{1,12}){0,4}\\s*[:=\\-]?\\s*(\\d{3,8}(?:[\\s.\\-]\\d{2,8})?)"
    )
    private val trailingUrlPunctuation = setOf(
        '.', ',', '!', '?', ':', ';', ')', ']', '}', '>', '"', '\''
    )

    const val TRAINING_REDACTION_SCHEME = "training_redaction_v4"

    fun redactForTraining(body: String, salt: String): String {
        var text = redactSchemeUrls(body, salt)
        text = redactLinks(text, salt)
        text = replaceWhole(text, bearer, salt, "SECRET")
        text = replaceWhole(text, jwt, salt, "SECRET")
        text = email.replace(text) { "<EMAIL:${stableAlphaToken(it.value, salt, 8)}>" }
        text = upi.replace(text) { "<ID:${stableAlphaToken(it.value, salt, 8)}>" }
        text = pan.replace(text) { "<ID:${stableAlphaToken(it.value, salt, 8)}>" }
        text = redactLabeledSecrets(text, salt)
        text = redactLabeledOtps(text, salt)
        text = splitOtp.replace(text) { digitsToken(it.value, salt) }
        text = replaceWhole(text, longHex, salt, "SECRET")
        text = ipv4.replace(text) { "<IP:${stableAlphaToken(it.value, salt, 8)}>" }
        return replaceDigitRuns(text, salt)
    }

    fun redactSenderForTraining(sender: String, salt: String): String {
        val trimmed = sender.trim()
        if (trimmed.isEmpty()) return trimmed
        val hasLetter = trimmed.any { it.isLetter() }
        if (!hasLetter || trimmed.contains('@')) {
            return "<SENDER:${stableAlphaToken(trimmed, salt, 8)}>"
        }
        return redactForTraining(trimmed, salt).take(200)
    }

    private fun redactSchemeUrls(body: String, salt: String): String =
        schemeUrl.replace(body) { match ->
            var raw = match.value
            var suffix = ""
            while (raw.isNotEmpty() && raw.last() in trailingUrlPunctuation) {
                suffix = raw.last() + suffix
                raw = raw.dropLast(1)
            }
            if (raw.isEmpty()) match.value else "<URL:${stableAlphaToken(raw, salt, 8)}>$suffix"
        }

    private fun redactLinks(body: String, salt: String): String {
        val redacted = StringBuilder(body)
        MessageLinkParser.findLinks(body).asReversed().forEach { link ->
            val raw = body.substring(link.start, link.endExclusive)
            redacted.replace(
                link.start,
                link.endExclusive,
                "<URL:${stableAlphaToken(raw, salt, 8)}>"
            )
        }
        return redacted.toString()
    }

    private fun redactLabeledSecrets(text: String, salt: String): String =
        labeledSecret.replace(text) { match ->
            val keyword = match.groupValues[1]
            val gap = match.groupValues[2]
            val secret = match.groupValues[3]
            keyword + gap + "<SECRET:${stableAlphaToken(secret, salt, 8)}>"
        }

    private fun redactLabeledOtps(text: String, salt: String): String =
        labeledOtp.replace(text) { match ->
            val raw = match.groupValues[1]
            val prefix = match.value.dropLast(raw.length)
            prefix + digitsToken(raw, salt)
        }

    private fun replaceWhole(text: String, pattern: Regex, salt: String, kind: String): String =
        pattern.replace(text) { "<$kind:${stableAlphaToken(it.value, salt, 8)}>" }

    private fun digitsToken(raw: String, salt: String): String {
        val length = raw.count { it.isDigit() }.coerceAtLeast(1).coerceAtMost(32)
        return "<DIGITS:$length:d${stableAlphaToken(raw, salt, 7)}>"
    }

    private fun replaceDigitRuns(text: String, salt: String): String =
        digitRun.replace(text) { digitsToken(it.value, salt) }

    private fun stableToken(raw: String, salt: String, length: Int): String {
        val seed = abs((salt.hashCode().toLong() * 37L + raw.hashCode().toLong()).toInt())
        return seed.toString(36).padStart(length, '0').takeLast(length)
    }

    private fun stableAlphaToken(raw: String, salt: String, length: Int): String =
        stableToken(raw, salt, length).map { char ->
            if (char.isDigit()) ('k'.code + char.digitToInt()).toChar() else char
        }.joinToString("")
}
