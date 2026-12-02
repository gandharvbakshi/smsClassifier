package com.smsclassifier.app.util

import com.smsclassifier.app.data.MessageEntity

/** Resolve from the current stored message, since notifications precede classification. */
object NotificationNavigationPolicy {
    fun opensConversation(message: MessageEntity): Boolean {
        if (ReplyPolicy.recipient(message.sender) == null) return false
        if (ClassificationUtils.isOtpEffective(message) ||
            ClassificationUtils.extractOtpForCopy(message) != null
        ) return false
        if (ReplyPolicy.requiresConfirmation(message)) return false
        // A missing cloud risk result is not a low-risk verdict for a link.
        if (message.isPhishing == null &&
            MessageLinkParser.findLinks(message.body).isNotEmpty()
        ) return false
        return true
    }
}
