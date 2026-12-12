package com.smsclassifier.app.data

import androidx.paging.PagingSource
import androidx.room.*
import kotlinx.coroutines.flow.Flow

data class InboxThreadRow(
    @Embedded val latest: MessageEntity,
    val threadSize: Int,
    val unreadTotal: Int
)

// instr treats %, _ and backslashes as literal input. Bind the same predicates in both views.
// Keep categorisation identical on upgrade, on import and on live receipt.
// A message-level choice takes precedence over the optional sender preference.
private const val INBOX_FOLDER = """
    COALESCE(m.folder, (SELECT p.folder FROM sender_prefs p WHERE p.sender=m.sender),
        CASE
        WHEN m.type != 1 THEN 'PERSONAL'
        WHEN m.isOtp = 1 OR m.body LIKE '%debited%' OR m.body LIKE '%credited%'
          OR m.body LIKE '%payment received%' OR m.body LIKE '%bill due%' OR m.body LIKE '%due date%'
          OR m.body LIKE '%mandate%' OR m.body LIKE '%autopay%' OR m.body LIKE '%pre-debit%'
          OR m.body LIKE '%transaction%' OR m.body LIKE '%withdrawn%' OR m.body LIKE '%dispatched%'
          OR m.body LIKE '%delivered%' OR m.body LIKE '%verification code%' THEN 'TRANSACTIONS'
        WHEN m.sender LIKE '%-P' OR m.body LIKE '%unsubscribe%' OR m.body LIKE '%shop now%'
          OR m.body LIKE '%limited time%' OR m.body LIKE '%discount%' OR m.body LIKE '% off %'
          OR m.body LIKE '%promo code%' OR m.body LIKE '%exclusive offer%' THEN 'PROMOTIONS'
        WHEN m.sender LIKE '%-T' OR m.sender LIKE '%-S' OR m.sender LIKE '%-G'
          OR m.sender GLOB '[a-zA-Z][a-zA-Z]-[a-zA-Z]*' THEN 'TRANSACTIONS'
        ELSE 'PERSONAL' END)
"""
private const val INBOX_MATCH = """
    (:term = '' OR instr(lower(m.body), lower(:term)) > 0 OR instr(lower(m.sender), lower(:term)) > 0)
    AND (:unreadOnly = 0 OR (m.read = 0 AND m.type = 1))
    AND (
        :category = 'ALL'
        OR (:category = 'STARRED' AND m.starred = 1)
        OR (:category IN ('PERSONAL','TRANSACTIONS','PROMOTIONS') AND :category = """ + INBOX_FOLDER + """)
        OR (:category = 'UNREAD' AND m.read = 0 AND m.type = 1)
        OR (:category = 'OTP' AND m.isOtp = 1)
        OR (:category = 'PHISHING' AND (m.isPhishing = 1 OR m.phishScore BETWEEN 0.6 AND 1))
        OR (:category = 'NEEDS_REVIEW' AND m.reviewed = 0 AND (m.isPhishing IS NULL OR m.phishScore IS NULL))
        OR (:category = 'GENERAL' AND IFNULL(m.isOtp, 0) = 0 AND IFNULL(m.isPhishing, 0) = 0
            AND IFNULL(m.phishScore, 0) < 0.3)
    )
"""

@Dao
interface MessageDao {
    @Query("SELECT * FROM messages ORDER BY ts DESC")
    fun getAllPaged(): PagingSource<Int, MessageEntity>

    @Query("SELECT * FROM messages WHERE isOtp = 1 ORDER BY ts DESC")
    fun getOtpPaged(): PagingSource<Int, MessageEntity>

    @Query("SELECT * FROM messages WHERE isOtp = 1 AND ts >= :sinceTs ORDER BY ts DESC LIMIT :limit")
    suspend fun getRecentOtps(sinceTs: Long, limit: Int): List<MessageEntity>

    @Query("SELECT * FROM messages WHERE (isPhishing = 1 OR phishScore BETWEEN 0.6 AND 1) ORDER BY ts DESC")
    fun getPhishingPaged(): PagingSource<Int, MessageEntity>

    @Query("SELECT * FROM messages WHERE reviewed = 0 AND (isPhishing IS NULL OR phishScore IS NULL) ORDER BY ts DESC")
    fun getNeedsReviewPaged(): PagingSource<Int, MessageEntity>

    @Query("SELECT * FROM messages WHERE (isOtp IS NULL OR isOtp = 0) AND (isPhishing IS NULL OR isPhishing = 0) AND IFNULL(phishScore, 0) < 0.3 ORDER BY ts DESC")
    fun getGeneralPaged(): PagingSource<Int, MessageEntity>

    @Query("SELECT m.* FROM messages AS m WHERE " + INBOX_MATCH + " ORDER BY m.ts DESC, m.id DESC")
    fun inboxPaged(category: String, term: String, unreadOnly: Boolean = false): PagingSource<Int, MessageEntity>

    // One result per thread, showing the newest matching SMS even if it is buried in history.
    // Joining aggregate counts avoids fetching every body and running queries per sender.
    @Query("""
        SELECT matched.*, totals.threadSize, totals.unreadTotal
        FROM (
            SELECT threadId AS tid, COUNT(*) AS threadSize,
                   SUM(CASE WHEN read = 0 AND type = 1 THEN 1 ELSE 0 END) AS unreadTotal
            FROM messages GROUP BY threadId
            HAVING :category != 'GENERAL' OR
                MAX(CASE WHEN isOtp = 1 OR isPhishing = 1 OR phishScore >= 0.3 THEN 1 ELSE 0 END) = 0
        ) AS totals JOIN messages AS matched
        ON matched.id = (
            SELECT m.id FROM messages AS m WHERE m.threadId = totals.tid AND """ + INBOX_MATCH + """
            ORDER BY m.ts DESC, m.id DESC LIMIT 1
        )
        ORDER BY IFNULL((SELECT p.pinned FROM sender_prefs p WHERE p.sender=matched.sender),0) DESC,
                 matched.ts DESC, matched.id DESC
    """)
    fun inboxThreads(category: String, term: String, unreadOnly: Boolean = false): Flow<List<InboxThreadRow>>

    @Query("SELECT * FROM messages WHERE type=1 AND ts >= :since ORDER BY ts DESC, id DESC")
    fun observeUpcoming(since: Long): Flow<List<MessageEntity>>

    @Query("SELECT * FROM messages WHERE type=1 AND isOtp=1 AND ts BETWEEN :since AND :now ORDER BY ts DESC, id DESC LIMIT 1")
    fun latestCode(since: Long, now: Long): Flow<MessageEntity?>

    @Query("SELECT COUNT(*) FROM messages WHERE type=1 AND read=0 AND (isPhishing=1 OR phishScore>=0.6)")
    fun unreadWarnings(): Flow<Int>

    @Query("SELECT * FROM sender_prefs WHERE sender=:sender")
    fun senderPrefs(sender: String): Flow<SenderPrefs?>

    @Query("SELECT sender FROM sender_prefs WHERE pinned=1")
    fun pinned(): Flow<List<String>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun savePrefs(pref: SenderPrefs)

    @Query("UPDATE messages SET starred=:starred WHERE id=:id")
    suspend fun star(id: Long, starred: Boolean)

    @Query("UPDATE messages SET folder=:folder WHERE id=:id")
    suspend fun move(id: Long, folder: String?)

    @Query("SELECT COUNT(DISTINCT threadId) FROM messages WHERE read = 0 AND type = 1")
    fun getUnreadThreadCount(): Flow<Int>

    @Query("SELECT * FROM messages ORDER BY ts DESC LIMIT 1")
    fun getLatestMessage(): Flow<MessageEntity?>

    @Query("SELECT * FROM messages WHERE id = :id")
    suspend fun getById(id: Long): MessageEntity?

    @Query("SELECT * FROM messages WHERE id = :id")
    fun observeById(id: Long): Flow<MessageEntity?>

    @Query("SELECT COUNT(*) FROM messages")
    fun getTotalCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM messages WHERE isOtp = 1")
    fun getOtpCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM messages WHERE (isPhishing = 1 OR phishScore BETWEEN 0.6 AND 1)")
    fun getPhishingCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM messages WHERE isOtp IS NOT NULL OR isPhishing IS NOT NULL OR phishScore IS NOT NULL")
    fun getClassifiedCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM messages WHERE reviewed = 0 AND (isPhishing IS NULL OR phishScore IS NULL)")
    fun getNeedsReviewCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM messages WHERE (isOtp IS NULL OR isOtp = 0) AND (isPhishing IS NULL OR isPhishing = 0) AND IFNULL(phishScore, 0) < 0.3")
    fun getGeneralCount(): Flow<Int>
    
    // Count distinct threads (conversations) for the "By person" view.
    @Query("SELECT COUNT(DISTINCT threadId) FROM messages")
    suspend fun getTotalThreadCount(): Int

    @Query("SELECT COUNT(DISTINCT threadId) FROM messages WHERE isOtp = 1")
    suspend fun getOtpThreadCount(): Int

    @Query("SELECT COUNT(DISTINCT threadId) FROM messages WHERE (isPhishing = 1 OR phishScore BETWEEN 0.6 AND 1)")
    suspend fun getPhishingThreadCount(): Int

    @Query("SELECT COUNT(DISTINCT threadId) FROM messages WHERE reviewed = 0 AND (isPhishing IS NULL OR phishScore IS NULL)")
    suspend fun getNeedsReviewThreadCount(): Int

    @Query(
        """
        SELECT COUNT(DISTINCT threadId)
        FROM messages
        WHERE threadId NOT IN (
            SELECT DISTINCT threadId
            FROM messages
            WHERE isOtp = 1 OR isPhishing = 1 OR phishScore >= 0.3
        )
        """
    )
    suspend fun getGeneralThreadCount(): Int

    @Query(
        """
        SELECT * FROM messages
        WHERE (otpCorrected = 0 AND (isOtp IS NULL OR (isOtp = 1 AND otpIntent IS NULL)))
           OR (riskCorrected = 0 AND reviewed = 0 AND (isPhishing IS NULL OR phishScore IS NULL))
        ORDER BY ts DESC
        LIMIT :limit
        """
    )
    suspend fun getUnclassified(limit: Int): List<MessageEntity>

    @Query("SELECT * FROM messages ORDER BY ts DESC")
    suspend fun getAllMessages(): List<MessageEntity>

    // A provider import and SMS_DELIVER can race. Serialize the lookup with each insert,
    // matching provider ids only when they represent the same message after a device restore.
    @Query("""
        SELECT id FROM messages WHERE sender=:sender AND body=:body AND ts=:ts AND type=:type
        AND (sourceProviderId=:providerId OR sourceProviderId IS NULL) LIMIT 1
    """)
    suspend fun providerMatch(providerId: Long, sender: String, body: String, ts: Long, type: Int): Long?

    @Query("""
        UPDATE messages SET sourceProviderId=:providerId,
            isPhishing=CASE WHEN :warn AND riskCorrected=0 THEN 1 ELSE isPhishing END,
            reasonsJson=CASE WHEN :warn AND riskCorrected=0 THEN :reasons ELSE reasonsJson END,
            phishScore=CASE WHEN :warn AND riskCorrected=0 THEN MAX(IFNULL(phishScore,0),:score) ELSE phishScore END
        WHERE id=:id
    """)
    suspend fun mergeArrival(id: Long, providerId: Long, warn: Boolean, reasons: String?, score: Float)

    @Transaction
    suspend fun persistProviderMessage(message: MessageEntity, importing: Boolean): Long {
        val providerId = message.sourceProviderId ?: return insert(message)
        val match = providerMatch(providerId, message.sender, message.body, message.ts, message.type)
            ?: return insert(message)
        mergeArrival(match, providerId, message.isPhishing == true, message.reasonsJson, message.phishScore ?: 0f)
        return if (importing) -1L else match
    }

    @Query("SELECT COUNT(*) FROM messages WHERE sourceProviderId = :sourceProviderId")
    suspend fun countBySourceProviderId(sourceProviderId: Long): Int

    @Query("SELECT COUNT(*) FROM messages WHERE sender = :sender AND body = :body AND ts = :ts AND type = :type")
    suspend fun countEquivalent(sender: String, body: String, ts: Long, type: Int): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(message: MessageEntity): Long

    @Query("""
        UPDATE messages SET reviewed = 0, reasonsJson = NULL, linkVerdictsJson = NULL
        WHERE id = :id AND riskCorrected = 0 AND isPhishing IS NULL
    """)
    suspend fun queueRiskRetry(id: Long)

    // Classification can finish after the message is read, sent, deleted or corrected.
    // Never replace the whole row with the worker's old snapshot.
    @Query("""
        UPDATE messages SET isOtp = CASE WHEN otpCorrected THEN isOtp ELSE :otp END,
            otpIntent = CASE WHEN otpCorrected THEN otpIntent ELSE :intent END,
            isPhishing = CASE WHEN riskCorrected THEN isPhishing ELSE :phishing END,
            phishScore = CASE WHEN riskCorrected THEN phishScore ELSE :score END,
            reasonsJson = CASE WHEN riskCorrected THEN reasonsJson ELSE :reasons END,
            linkVerdictsJson = CASE WHEN riskCorrected THEN linkVerdictsJson ELSE :links END, reviewed = 1
        WHERE id = :id AND (userCorrected = 0 OR otpCorrected = 1 OR riskCorrected = 1)
    """)
    suspend fun saveClassification(
        id: Long, otp: Boolean?, intent: String?, phishing: Boolean?, score: Float?,
        reasons: String?, links: String?
    )

    @Query("""
        UPDATE messages SET userCorrected=1,
            isOtp=CASE WHEN :otpChanged THEN :otp ELSE isOtp END,
            otpIntent=CASE WHEN :otpChanged THEN :intent ELSE otpIntent END,
            otpCorrected=CASE WHEN :otpChanged THEN 1 ELSE otpCorrected END,
            isPhishing=CASE WHEN :riskChanged THEN :phishing ELSE isPhishing END,
            phishScore=CASE WHEN :riskChanged THEN :score ELSE phishScore END,
            reasonsJson=CASE WHEN :riskChanged THEN NULL ELSE reasonsJson END,
            riskCorrected=CASE WHEN :riskChanged THEN 1 ELSE riskCorrected END,
            reviewed=CASE WHEN :riskChanged THEN 1 ELSE reviewed END
        WHERE id=:id
    """)
    suspend fun saveUserDecision(id: Long, otp: Boolean?, intent: String?, phishing: Boolean?,
        score: Float?, otpChanged: Boolean, riskChanged: Boolean)

    @Query("""
        UPDATE messages SET isPhishing=:phishing, phishScore=:score, reasonsJson=:reasons,
            linkVerdictsJson=:links, reviewed=:reviewed, riskCorrected=:riskEdited,
            userCorrected=CASE WHEN otpCorrected THEN 1 ELSE :riskEdited END
        WHERE id=:id AND riskCorrected=1
    """)
    suspend fun restoreRisk(id: Long, phishing: Boolean?, score: Float?, reasons: String?,
        links: String?, reviewed: Boolean, riskEdited: Boolean)

    @Update
    suspend fun update(message: MessageEntity)

    @Query("UPDATE messages SET reviewed = 1 WHERE id = :id")
    suspend fun markReviewed(id: Long)

    @Query("DELETE FROM messages WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("SELECT * FROM messages WHERE id IN (:ids)")
    suspend fun getByIds(ids: List<Long>): List<MessageEntity>

    @Query("SELECT * FROM messages WHERE threadId IN (:threadIds)")
    suspend fun getByThreadIds(threadIds: List<Long>): List<MessageEntity>

    @Query("""
        SELECT id FROM messages
        WHERE sourceProviderId = :providerId
           OR (sourceProviderId IS NULL AND sender = :sender AND body = :body AND ts = :ts
               AND (type = :type OR (type IN (2, 4, 5) AND :type IN (2, 4, 5))))
    """)
    suspend fun getProviderAliasIds(providerId: Long, sender: String, body: String, ts: Long, type: Int): List<Long>

    @Query("""
        UPDATE messages SET sourceProviderId = :providerId,
          type = CASE WHEN type = 4 THEN 2 ELSE type END,
          status = CASE WHEN type = 4 THEN 0 ELSE status END
        WHERE id = :id
    """)
    suspend fun markSent(id: Long, providerId: Long?)

    @Query("UPDATE messages SET type = 5, status = :status WHERE id = :id")
    suspend fun markSendFailed(id: Long, status: Int)

    @Query("SELECT EXISTS(SELECT 1 FROM messages WHERE threadId = :threadId AND type = 1)")
    suspend fun hasIncomingMessage(threadId: Long): Boolean

    @Query("""
        DELETE FROM messages WHERE id = :id AND threadId = :threadId AND sender = :sender
          AND body = :body AND ts = :ts AND type = :type AND sourceProviderId IS :providerId
    """)
    suspend fun deleteExact(id: Long, threadId: Long, sender: String, body: String, ts: Long, type: Int, providerId: Long?): Int

    @Query("SELECT * FROM messages WHERE threadId = :threadId ORDER BY ts ASC, id ASC")
    fun observeThread(threadId: Long): Flow<List<MessageEntity>>
    
    // Thread/Conversation queries
    @Query("SELECT * FROM messages WHERE threadId = :threadId ORDER BY ts ASC")
    suspend fun getMessagesByThread(threadId: Long): List<MessageEntity>
    
    @Query("SELECT * FROM messages WHERE threadId = :threadId ORDER BY ts ASC")
    fun getMessagesByThreadPaged(threadId: Long): PagingSource<Int, MessageEntity>
    
    @Query("SELECT threadId FROM messages GROUP BY threadId ORDER BY MAX(ts) DESC")
    suspend fun getAllThreadIds(): List<Long>
    
    @Query("SELECT * FROM messages WHERE threadId = :threadId ORDER BY ts DESC LIMIT 1")
    suspend fun getLatestMessageByThread(threadId: Long): MessageEntity?
    
    @Query("SELECT COUNT(*) FROM messages WHERE threadId = :threadId")
    suspend fun getMessageCountForThread(threadId: Long): Int
    
    @Query("SELECT * FROM messages WHERE threadId = :threadId AND read = 0")
    suspend fun getUnreadMessagesByThread(threadId: Long): List<MessageEntity>
    
    @Query("UPDATE messages SET read = 1, seen = 1 WHERE threadId = :threadId")
    suspend fun markThreadAsRead(threadId: Long)
    
    @Query("UPDATE messages SET read = 1, seen = 1 WHERE id = :id")
    suspend fun markAsRead(id: Long)
    
    @Query("SELECT COUNT(*) FROM messages WHERE read = 0 AND type = 1")
    fun getUnreadCount(): Flow<Int>
    
    @Query("SELECT COUNT(*) FROM messages WHERE threadId = :threadId AND read = 0")
    suspend fun getUnreadCountForThread(threadId: Long): Int
    
    @Query("DELETE FROM messages WHERE threadId = :threadId")
    suspend fun deleteThread(threadId: Long)
}

