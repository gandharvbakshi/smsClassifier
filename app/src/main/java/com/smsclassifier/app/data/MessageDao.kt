package com.smsclassifier.app.data

import androidx.paging.PagingSource
import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Dao
interface MessageDao {
    @Query("SELECT * FROM messages ORDER BY ts DESC")
    fun getAllPaged(): PagingSource<Int, MessageEntity>

    @Query("SELECT * FROM messages WHERE isOtp = 1 ORDER BY ts DESC")
    fun getOtpPaged(): PagingSource<Int, MessageEntity>

    @Query("SELECT * FROM messages WHERE isOtp = 1 AND ts >= :sinceTs ORDER BY ts DESC LIMIT :limit")
    suspend fun getRecentOtps(sinceTs: Long, limit: Int): List<MessageEntity>

    @Query("SELECT * FROM messages WHERE isPhishing = 1 ORDER BY ts DESC")
    fun getPhishingPaged(): PagingSource<Int, MessageEntity>

    @Query("SELECT * FROM messages WHERE reviewed = 0 AND (isPhishing IS NULL OR phishScore IS NULL) ORDER BY ts DESC")
    fun getNeedsReviewPaged(): PagingSource<Int, MessageEntity>

    @Query("SELECT * FROM messages WHERE (isOtp IS NULL OR isOtp = 0) AND (isPhishing IS NULL OR isPhishing = 0) ORDER BY ts DESC")
    fun getGeneralPaged(): PagingSource<Int, MessageEntity>

    @Query("SELECT * FROM messages WHERE body LIKE :query OR sender LIKE :query ORDER BY ts DESC")
    fun searchPaged(query: String): PagingSource<Int, MessageEntity>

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

    @Query("SELECT COUNT(*) FROM messages WHERE isPhishing = 1")
    fun getPhishingCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM messages WHERE isOtp IS NOT NULL OR isPhishing IS NOT NULL OR phishScore IS NOT NULL")
    fun getClassifiedCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM messages WHERE reviewed = 0 AND (isPhishing IS NULL OR phishScore IS NULL)")
    fun getNeedsReviewCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM messages WHERE (isOtp IS NULL OR isOtp = 0) AND (isPhishing IS NULL OR isPhishing = 0)")
    fun getGeneralCount(): Flow<Int>
    
    // Count distinct threads (conversations) for the "By person" view.
    @Query("SELECT COUNT(DISTINCT threadId) FROM messages")
    suspend fun getTotalThreadCount(): Int

    @Query("SELECT COUNT(DISTINCT threadId) FROM messages WHERE isOtp = 1")
    suspend fun getOtpThreadCount(): Int

    @Query("SELECT COUNT(DISTINCT threadId) FROM messages WHERE isPhishing = 1")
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
            WHERE isOtp = 1 OR isPhishing = 1
        )
        """
    )
    suspend fun getGeneralThreadCount(): Int

    @Query(
        """
        SELECT * FROM messages
        WHERE isOtp IS NULL
           OR (isOtp = 1 AND otpIntent IS NULL AND userCorrected = 0)
           OR (reviewed = 0 AND (isPhishing IS NULL OR phishScore IS NULL))
        ORDER BY ts DESC
        LIMIT :limit
        """
    )
    suspend fun getUnclassified(limit: Int): List<MessageEntity>

    @Query("SELECT * FROM messages ORDER BY ts DESC")
    suspend fun getAllMessages(): List<MessageEntity>

    @Query("SELECT COUNT(*) FROM messages WHERE sourceProviderId = :sourceProviderId")
    suspend fun countBySourceProviderId(sourceProviderId: Long): Int

    @Query("SELECT COUNT(*) FROM messages WHERE sender = :sender AND body = :body AND ts = :ts AND type = :type")
    suspend fun countEquivalent(sender: String, body: String, ts: Long, type: Int): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(message: MessageEntity): Long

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
    
    @Query("SELECT COUNT(*) FROM messages WHERE read = 0")
    fun getUnreadCount(): Flow<Int>
    
    @Query("SELECT COUNT(*) FROM messages WHERE threadId = :threadId AND read = 0")
    suspend fun getUnreadCountForThread(threadId: Long): Int
    
    @Query("DELETE FROM messages WHERE threadId = :threadId")
    suspend fun deleteThread(threadId: Long)
}

