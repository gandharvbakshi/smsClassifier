package com.smsclassifier.app.ui.screens

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import com.smsclassifier.app.ui.components.InfoCard
import com.smsclassifier.app.ui.components.SecondaryButton

@Composable
internal fun OnboardingDemoSamples() {
    val clipboard = LocalClipboardManager.current
    var copiedOtp by rememberSaveable { mutableStateOf(false) }
    var showScamWarning by rememberSaveable { mutableStateOf(false) }

    InfoCard {
        Text("OTP example", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Text(
            "Your sample sign-in code is 482731. Never share it with anyone.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        OutlinedButton(onClick = {
            clipboard.setText(AnnotatedString("482731"))
            copiedOtp = true
        }) {
            Text(if (copiedOtp) "Copied 482731" else "Copy code")
        }
    }
    InfoCard {
        Text("Scam warning example", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Text(
            "Your parcel is held. Pay a small fee today to release it.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        OutlinedButton(onClick = { showScamWarning = true }) { Text("Why this looks risky") }
    }

    if (showScamWarning) {
        AlertDialog(
            onDismissRequest = { showScamWarning = false },
            title = { Text("Why this message looks risky") },
            text = {
                Text("It creates urgency, mentions an unexpected parcel fee, and asks for payment. Check delivery updates in the carrier’s official app or website instead of following a message’s instructions.")
            },
            confirmButton = {
                SecondaryButton(text = "Got it", onClick = { showScamWarning = false })
            }
        )
    }
}
