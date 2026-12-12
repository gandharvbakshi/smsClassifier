package com.smsclassifier.app.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.smsclassifier.app.data.AppDatabase
import com.smsclassifier.app.data.MessageEntity
import com.smsclassifier.app.data.SenderPrefs
import com.smsclassifier.app.util.InboxPrefs
import kotlinx.coroutines.launch

@Composable
fun OrganizeMessage(message: MessageEntity) {
    val context = LocalContext.current
    val dao = remember { AppDatabase.getDatabase(context).messageDao() }
    val current by remember(message.id) { dao.observeById(message.id) }.collectAsState(initial = message)
    val item = current ?: return
    val saved by remember(item.sender) { dao.senderPrefs(item.sender) }.collectAsState(initial = null)
    val prefs = saved ?: SenderPrefs(item.sender)
    val scope = rememberCoroutineScope()
    var show by remember(item.id) { mutableStateOf(false) }
    var similar by remember(item.id) { mutableStateOf(false) }
    var muted by remember(item.sender) { mutableStateOf(InboxPrefs.muted(context, item.sender)) }
    var restore by remember(item.id) { mutableStateOf<Pair<String?, SenderPrefs>?>(null) }
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { scope.launch { dao.star(item.id, !item.starred) } }) {
                Text(if (item.starred) "Unstar" else "Star")
            }
            TextButton(onClick = { scope.launch { dao.savePrefs(prefs.copy(pinned = !prefs.pinned)) } }) {
                Text(if (prefs.pinned) "Unpin" else "Pin chat")
            }
            TextButton(onClick = { show = true }) { Text("Organise") }
        }
        restore?.let { (old, prior) ->
            TextButton(onClick = {
                scope.launch {
                    dao.move(item.id, old)
                    dao.savePrefs(prefs.copy(folder = prior.folder))
                    restore = null
                }
            }) { Text("Folder changed  ·  Undo") }
        }
    }
    if (show) AlertDialog(
        onDismissRequest = { show = false },
        title = { Text("Organise messages") },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                Text("Move this message", style = MaterialTheme.typography.titleSmall)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = similar, onCheckedChange = { similar = it })
                    Text("Also use for this sender")
                }
                listOf("Personal", "Transactions", "Promotions", "Automatic").forEach { name ->
                    val value = name.takeUnless { it == "Automatic" }?.uppercase()
                    TextButton(onClick = {
                        scope.launch {
                            restore = item.folder to prefs
                            dao.move(item.id, if (similar) null else value)
                            if (similar) dao.savePrefs(prefs.copy(folder = value))
                            show = false
                        }
                    }, modifier = Modifier.fillMaxWidth()) {
                        Text(if ((item.folder ?: prefs.folder) == value) "✓  $name" else name)
                    }
                }
                HorizontalDivider()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Mute sender", Modifier.weight(1f))
                    Switch(checked = muted, onCheckedChange = {
                        InboxPrefs.mute(context, item.sender, it)
                        muted = it
                    })
                }
                Text("Muted messages stay in your inbox. Folder choices never turn off scam checks.",
                    style = MaterialTheme.typography.bodyMedium)
            }
        },
        confirmButton = { TextButton(onClick = { show = false }) { Text("Done") } }
    )
}
