package com.smsclassifier.app.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.navigation.compose.*
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.smsclassifier.app.data.AppDatabase
import com.smsclassifier.app.data.MessageEntity
import com.smsclassifier.app.ui.screens.*
import com.smsclassifier.app.ui.theme.SMSClassifierTheme
import com.smsclassifier.app.ui.viewmodel.DetailViewModel
import com.smsclassifier.app.ui.viewmodel.InboxViewModel
import com.smsclassifier.app.upcoming.UpcomingScreen
import java.io.File
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue

/** Capture actual Compose screens. Only synthetic rows in a disposable, isolated package. */
class OrganizerScreensTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun foldersWarningsAndUpcoming() {
        val context = rule.activity.applicationContext
        assumeTrue(context.packageName.endsWith(".activationqa"))
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val inbox = InboxViewModel(db)
        val detail = DetailViewModel(db, context)
        val now = System.currentTimeMillis()
        val due = LocalDate.now().plusDays(3).format(DateTimeFormatter.ISO_LOCAL_DATE)
        val prior = LocalDate.now().minusDays(27).format(DateTimeFormatter.ISO_LOCAL_DATE)
        val examples = listOf(
            "Orchid" to "Your login OTP is 482915. Do not share this code with anyone.",
            "Anika" to "Meet you at the bookshop at 5?",
            "VM-KYCUPD" to "Urgent! Your account will be blocked. Update KYC now at https://verify.example.invalid/login",
            "AX-RIVBNK-T" to "Your RiverBank bill of Rs. 2,450 is due on $due.",
            "Dev" to "I picked up the tickets. See you there!",
            "VM-METRO-T" to "Your metro pass has been renewed for 30 days.",
            "AD-ORCHID-P" to "Weekend discount on fresh flowers. Shop now.",
            "Leela" to "Thanks for sending the pictures!",
            "AX-RIVBNK-T" to "Your RiverBank bill of Rs. 1,950 is due on $prior."
        )
        runBlocking {
            examples.forEachIndexed { i, (sender, body) ->
                db.messageDao().insert(MessageEntity(id = i + 1L, threadId = if (i == 8) 4L else i + 1L,
                    ts = now - (if (i == 8) 30L * 86400000 else i * 180_000L) - 1000, sender = sender, body = body, read = i > 3,
                    isOtp = i == 0, otpIntent = if (i == 0) "LOGIN_OTP" else null,
                    reviewed = true, isPhishing = i == 2, phishScore = if (i == 2) 0.91f else 0.01f))
            }
        }
        rule.setContent {
            SMSClassifierTheme(darkTheme = false) {
                val nav = rememberNavController()
                val open: (Long) -> Unit = { nav.navigate("detail/$it") }
                Scaffold(bottomBar = { MainBottomBar(nav) }) { padding ->
                    NavHost(nav, startDestination = "inbox", modifier = Modifier.padding(padding)) {
                        composable("inbox") { InboxScreen(inbox, open, open, {}, {}) }
                        composable("upcoming") { UpcomingScreen(db, open, pro = true) }
                        composable("flagged") { FlaggedScreen(inbox, open) }
                        composable("detail/{id}") {
                            DetailScreen(it.arguments!!.getString("id")!!.toLong(), detail,
                                onBack = { nav.popBackStack() }, onReply = {})
                        }
                    }
                }
            }
        }
        fun visible(text: String) {
            rule.waitUntil(15000) { rule.onAllNodesWithText(text, substring = true, ignoreCase = true)
                .fetchSemanticsNodes().isNotEmpty() }
            rule.waitForIdle()
        }
        fun capture(name: String) {
            val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
            val bitmap = checkNotNull(automation.takeScreenshot())
            File(context.filesDir, "$name.png").outputStream().use {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
            bitmap.recycle()
        }
        visible("Anika")
        visible("Suspicious")
        capture("01-inbox")
        rule.onNodeWithText("Transactions").performScrollTo().performClick()
        visible("RiverBank bill")
        rule.onNodeWithText("Anika").assertDoesNotExist()
        capture("02-transactions")
        rule.onNodeWithText("All").performScrollTo().performClick()
        visible("Anika")
        rule.onNodeWithText("Suspicious  ·  Review first").performClick()
        visible("Verify independently")
        capture("03-warning")
        rule.onNodeWithContentDescription("Back").performClick()
        visible("Anika")
        rule.onNodeWithText("Upcoming").performClick()
        visible("Remind me")
        visible("higher than last notice")
        capture("04-upcoming")
        rule.onNodeWithText("higher than last notice", substring = true).performClick()
        visible("Watch biller")
        capture("06-history")
        rule.onNodeWithText("Watch biller").performClick()
        visible("Watching")
        rule.onNodeWithContentDescription("Remind me about RiverBank").performClick()
        visible("1 day early")
        rule.onNodeWithText("Not now").performClick()
        rule.onNodeWithText("Protection").performClick()
        visible("Suspicious messages")
        capture("05-protection")
    }
}
