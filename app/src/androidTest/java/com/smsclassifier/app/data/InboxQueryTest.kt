package com.smsclassifier.app.data

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InboxQueryTest {
    @Test
    fun importAndDeliveryKeepOnePhysicalRowWithoutMergingDistinctProviderIds() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext, AppDatabase::class.java
        ).build()
        try {
            val dao = db.messageDao()
            val original = MessageEntity(sender = "Demo", body = "test", ts = 42, sourceProviderId = 71)
            val id = dao.persistProviderMessage(original, true)
            val arriving = original.copy(isPhishing = true, phishScore = 0.95f)
            assertEquals(id, dao.persistProviderMessage(arriving, false))
            assertEquals(true, dao.getById(id)!!.isPhishing)
            assertEquals(-1L, dao.persistProviderMessage(original, true))
            dao.saveUserDecision(id, null, null, false, 0f, false, true)
            dao.persistProviderMessage(arriving, false)
            assertEquals(false, dao.getById(id)!!.isPhishing)
            assertTrue(dao.persistProviderMessage(arriving.copy(sourceProviderId = 72), true) != id)
            assertEquals(1, dao.countBySourceProviderId(71))
            assertEquals(1, dao.countBySourceProviderId(72))
        } finally {
            db.close()
        }
    }

    @Test
    fun matchingPreviewUnreadAndCorrectionsSurviveBackgroundUpdates() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val dao = db.messageDao()
            val old = MessageEntity(sender = "Shop", body = "old notice 50%_x", ts = 1, threadId = 10)
            val id = dao.insert(old)
            val last = dao.insert(old.copy(body = "receipt", read = true, ts = 2))
            dao.insert(old.copy(sender = "Sam", threadId = 11, type = 2, body = "sent"))
            suspend fun query(filter: String, term: String = "") = dao.inboxThreads(filter, term).first()
            assertEquals(last, query("ALL").first { it.latest.threadId == 10L }.latest.id)
            val result = query("ALL", "OLD notice 50%_").single()
            assertEquals(id, result.latest.id)
            assertEquals(2, result.threadSize)
            assertEquals(1, result.unreadTotal)
            assertTrue(query("OTP", "receipt").isEmpty())
            assertEquals(id, query("UNREAD").single().latest.id)
            dao.markAsRead(id)
            dao.saveClassification(id, false, null, false, 0.1f, null, "[]")
            assertTrue(query("UNREAD").isEmpty())
            dao.update(dao.getById(id)!!.copy(userCorrected = true, isPhishing = true))
            dao.saveClassification(id, false, null, false, 0.1f, null, "[]")
            assertEquals(id, query("PHISHING").single().latest.id)
            assertTrue(query("GENERAL").none { it.latest.threadId == 10L })
            dao.star(last, true)
            dao.move(last, "PERSONAL")
            dao.savePrefs(SenderPrefs("Shop", "PROMOTIONS", pinned = true))
            assertEquals(last, query("STARRED").single().latest.id)
            assertEquals(id, query("PROMOTIONS").single().latest.id)
            assertEquals(last, query("PERSONAL", "receipt").single().latest.id)
            dao.saveUserDecision(last, true, "PAYMENT_OTP", null, null, true, false)
            dao.saveClassification(last, false, null, true, 0.92f, null, null)
            val flagged = dao.getById(last)!!
            assertTrue(flagged.isOtp == true && flagged.isPhishing == true && flagged.starred)
            dao.saveUserDecision(last, null, null, false, 0f, false, true)
            dao.saveClassification(last, false, null, true, 0.96f, null, null)
            assertEquals(false, dao.getById(last)!!.isPhishing)
            dao.restoreRisk(last, true, 0.92f, null, null, true, false)
            assertEquals(true, dao.getById(last)!!.isOtp)
            assertEquals(true, dao.getById(last)!!.isPhishing)
        } finally {
            db.close()
        }
    }
}
