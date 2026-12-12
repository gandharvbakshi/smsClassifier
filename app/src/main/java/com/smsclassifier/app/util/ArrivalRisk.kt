package com.smsclassifier.app.util

/**
 * Bounded offline check for obvious SMS scams. It runs before the notification,
 * after the system SMS row is already stored. A null reason means no
 * high-precision signal; legitimate OTP, bank, and delivery texts stay quiet.
 */
object ArrivalRisk {
    const val SCORE = 0.86f
    const val MAX_CHARS = 4_000
    const val CAUTION_TEXT = "This message looks risky. Open it before you copy, reply, or tap a link."

    const val SHARE_CODE = "Asks you to share a one-time code"
    const val REMOTE_TOOL = "Asks you to install remote-access software"
    const val BANK_SECRET = "Asks for a banking secret through a link"
    const val VERIFY_ACCOUNT = "Asks you to open a link to verify your account"
    const val ACCOUNT_BLOCK = "Pushes you to open a link before your account is blocked"
    const val PRIZE_CLAIM = "Promises a prize and asks you to claim it"
    const val PARCEL_FEE = "Claims money or a parcel is waiting behind a link"

    data class Plan(
        val notify: Boolean,
        val quickActions: Boolean,
        val reason: String?
    )

    fun reason(body: String): String? {
        val text = bounded(body)
        if (text.length < 6) return null
        if (DISCONNECT.containsMatchIn(text) && CALLBACK.containsMatchIn(text)) {
            return "Threatens to cut off electricity and asks you to call a number"
        }
        val sharing = withoutNegatedSharing(text)
        if (SHARE_CODE_PATTERN.containsMatchIn(sharing) || AGENT_CODE_PATTERN.containsMatchIn(sharing)) {
            return SHARE_CODE
        }
        if (REMOTE_TOOL_PATTERN.containsMatchIn(text)) return REMOTE_TOOL
        if (BANK_SECRET_PATTERN.containsMatchIn(text) && hasUrl(text)) return BANK_SECRET
        val riskyLink = suspiciousLink(text) || (CLICK_LINK.containsMatchIn(text) && hasUrl(text))
        if ((ACCOUNT_VERIFY.containsMatchIn(text) || KYC_LURE.containsMatchIn(text)) && riskyLink) {
            return VERIFY_ACCOUNT
        }
        if (ACCOUNT_THREAT.containsMatchIn(text) && riskyLink) return ACCOUNT_BLOCK
        if (PRIZE.containsMatchIn(text) && (riskyLink || PRIZE_FEE.containsMatchIn(text))) return PRIZE_CLAIM
        if (PARCEL_LURE.containsMatchIn(text) && riskyLink) return PARCEL_FEE
        return null
    }

    fun score(body: String): Float? = if (reason(body) != null) SCORE else null

    fun plan(body: String, muted: Boolean): Plan {
        val signal = reason(body)
        return Plan(
            notify = !muted || signal != null,
            quickActions = signal == null,
            reason = signal
        )
    }

    fun blocksQuickCopy(body: String, caution: Boolean): Boolean = caution || reason(body) != null

    /** Dismissed alerts stay dismissed. Updates apply only to a notification that is still posted. */
    fun mayUpdatePostedAlert(alertStillPosted: Boolean): Boolean = alertStillPosted

    fun notificationPreview(body: String): String {
        val signal = reason(body) ?: return body
        val visible = if (body.length > MAX_CHARS) body.take(MAX_CHARS) else body
        return signal + "\n" + hideLinks(visible)
    }

    fun hideLinks(body: String): String {
        val visible = if (body.length > MAX_CHARS) body.take(MAX_CHARS) else body
        return VISIBLE_LINK.replace(visible, "[link hidden]")
    }

    private fun bounded(body: String): String {
        val trimmed = if (body.length <= MAX_CHARS) body.trim() else body
        if (trimmed.length <= MAX_CHARS) return trimmed
        return trimmed.take(3_000) + "\n" + trimmed.takeLast(1_000)
    }

    private fun withoutNegatedSharing(text: String): String {
        return text
            .replace(NEGATED_SHARE, " ")
            .replace(NEGATED_ASK, " ")
    }

    private fun hasUrl(text: String): Boolean {
        return ANY_URL.containsMatchIn(text) || MessageLinkParser.findLinks(text).isNotEmpty()
    }

    private fun suspiciousLink(text: String): Boolean {
        return SHORTENER.containsMatchIn(text) ||
            SUSPICIOUS_TLD.containsMatchIn(text) ||
            IP_URL.containsMatchIn(text) ||
            URL_USERINFO.containsMatchIn(text) ||
            text.contains("xn--", ignoreCase = true) ||
            LOOKALIKE_HOST.containsMatchIn(text)
    }

    private val DISCONNECT = Regex("""(?i)electric(?:ity)?[\s\S]{0,75}(?:disconnect|cut off|cut today)""")
    private val CALLBACK = Regex("""(?i)(?:call|contact)[^0-9]{0,28}(?:[+]91[ -]?)?[6-9][0-9]{9}\b""")
    private val NEGATED_SHARE = Regex(
        """\b(?:do\s+not|don't|dont|never|cannot|can\s+not)\s+(?:share|give|tell|forward)\b""",
        RegexOption.IGNORE_CASE
    )
    private val NEGATED_ASK = Regex(
        """\b(?:will\s+never|won't|will\s+not|does\s+not)\s+ask\b""",
        RegexOption.IGNORE_CASE
    )
    private val SHARE_CODE_PATTERN = Regex(
        """(?<!not )(?<!never )(?<!don't )(?<!dont )\b(?:share|forward|give|tell|dictate)\s+(?:me\s+|us\s+|him\s+|her\s+|them\s+)?(?:this\s+|the\s+|your\s+|an\s+)?(?:otp|o\.t\.p\.?|one[\s-]?time\s+(?:password|pin|code)|verification\s+code|secure\s+code)\b""",
        RegexOption.IGNORE_CASE
    )
    private val AGENT_CODE_PATTERN = Regex(
        """\b(?:executive|agent|caller|representative)\b[\s\S]{0,50}\b(?:share|give|tell|read)\b[\s\S]{0,40}\b(?:otp|one[\s-]?time\s+(?:password|code)|verification\s+code|pin)\b|\b(?:share|give|tell|read)\b[\s\S]{0,40}\b(?:otp|one[\s-]?time\s+(?:password|code)|verification\s+code)\b[\s\S]{0,50}\b(?:executive|agent|caller|representative)\b""",
        RegexOption.IGNORE_CASE
    )
    private val REMOTE_TOOL_PATTERN = Regex(
        """\b(?:anydesk|teamviewer|aeroadmin)\b|\.apk\b""",
        RegexOption.IGNORE_CASE
    )
    private val BANK_SECRET_PATTERN = Regex(
        """\b(?:cvv|upi\s+pin|net\s*banking\s+password|card\s+pin|debit\s+card\s+pin|atm\s+pin)\b""",
        RegexOption.IGNORE_CASE
    )
    private val ACCOUNT_VERIFY = Regex(
        """\b(?:verify|update|confirm|reactivate)\s+(?:your\s+)?(?:account|identity|debit\s+card|credit\s+card|bank\s+details)\b""",
        RegexOption.IGNORE_CASE
    )
    private val KYC_LURE = Regex(
        """\b(?:kyc|pan\s*card|aadhaar)\b[\s\S]{0,40}\b(?:pending|expired|suspended|incomplete|update|verify)\b|\b(?:update|verify|complete)\s+(?:your\s+)?(?:kyc|aadhaar)\b""",
        RegexOption.IGNORE_CASE
    )
    private val ACCOUNT_THREAT = Regex(
        """\b(?:account|card|wallet|sim|kyc)\b[\s\S]{0,48}\b(?:blocked|suspended|locked|deactivated)\b|\bwill\s+be\s+(?:blocked|suspended|closed|deactivated)\b""",
        RegexOption.IGNORE_CASE
    )
    private val PRIZE = Regex(
        """\byou(?:\s+have|'ve)?\s+won\b|\blottery\b|\bjackpot\b|\bprize\s+of\b|\bclaim\s+your\s+(?:prize|reward|winnings)\b""",
        RegexOption.IGNORE_CASE
    )
    private val PRIZE_FEE = Regex(
        """\bprocessing\s+fee\b|\bpay\s+(?:a\s+)?fee\b""",
        RegexOption.IGNORE_CASE
    )
    private val PARCEL_LURE = Regex(
        """\bcustoms\b|\bparcel\s+(?:is\s+)?(?:held|stuck|detained|seized)\b|\btax\s+refund\b|\brefund\s+(?:is\s+)?pending\b|\bunclaimed\s+(?:fund|amount|refund)\b|\b(?:delivery|shipping)\s+fee\b""",
        RegexOption.IGNORE_CASE
    )
    private val CLICK_LINK = Regex(
        """\b(?:click|tap|open)\s+(?:this\s+|the\s+|on\s+this\s+)?(?:link|url)\b""",
        RegexOption.IGNORE_CASE
    )
    private val ANY_URL = Regex("""https?://|www\.""", RegexOption.IGNORE_CASE)
    private val SHORTENER = Regex(
        """\b(?:bit\.ly|tinyurl\.com|tiny\.cc|t\.co|rb\.gy|cutt\.ly|shorturl\.at|is\.gd|ow\.ly|goo\.gl|s\.id|rebrand\.ly)\b""",
        RegexOption.IGNORE_CASE
    )
    private val SUSPICIOUS_TLD = Regex(
        """\b[\w.-]+\.(?:xyz|top|click|gq|tk|ml|cf|ga|loan|icu)\b""",
        RegexOption.IGNORE_CASE
    )
    private val IP_URL = Regex("""https?://(?:\d{1,3}\.){3}\d{1,3}\b""")
    private val URL_USERINFO = Regex("""https?://[^\s/@]+@[^\s]+""", RegexOption.IGNORE_CASE)
    private val LOOKALIKE_HOST = Regex(
        """\b(?:sbi|hdfc|icici|paypal|amazon|paytm|phonepe|google|whatsapp|dhl|fedex|bluedart)[\w.-]*-(?:verify|secure|login|update|alert)[\w.-]*\.[a-z]{2,}\b""",
        RegexOption.IGNORE_CASE
    )
    private val VISIBLE_LINK = Regex(
        """https?://\S+|www\.\S+|\b(?:bit\.ly|tinyurl\.com|tiny\.cc|t\.co|rb\.gy|cutt\.ly|is\.gd|ow\.ly|goo\.gl)/\S+""",
        RegexOption.IGNORE_CASE
    )
}
