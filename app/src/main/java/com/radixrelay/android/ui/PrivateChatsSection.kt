package com.radixrelay.android.ui

import android.text.format.DateUtils
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Public
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.radixrelay.android.R
import com.radixrelay.android.services.PrivateChatEntry

private val UnreadColor = Color(0xFFFF9500)
private val RelayColor = Color(0xFF9C27B0)

/** Lists everyone who wrote to us over Nostr, also before a restart */
@Composable
fun PrivateChatsSection(viewModel: ChatViewModel) {
    val entries by viewModel.privateChatEntries.collectAsStateWithLifecycle()
    val unreadChats by viewModel.unreadPrivateMessages.collectAsStateWithLifecycle()
    var entryToRemove by remember { mutableStateOf<PrivateChatEntry?>(null) }
    if (entries.isEmpty()) return

    Column(modifier = Modifier.padding(top = 16.dp)) {
        Text(
            text = stringResource(R.string.private_chats).uppercase(),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp)
        )
        entries.forEach { entry ->
            PrivateChatRow(
                entry = entry,
                name = viewModel.nameOf(entry),
                hasUnread = entry.conversationKey in unreadChats,
                onClick = { viewModel.openPrivateChat(entry) },
                onRemove = { entryToRemove = entry }
            )
        }
    }

    entryToRemove?.let { entry ->
        RemoveChatDialog(
            name = viewModel.nameOf(entry),
            onConfirm = {
                viewModel.removePrivateChat(entry)
                entryToRemove = null
            },
            onDismiss = { entryToRemove = null }
        )
    }
}

@Composable
private fun RemoveChatDialog(name: String, onConfirm: () -> Unit, onDismiss: () -> Unit) = AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(stringResource(R.string.private_chat_remove, name), style = MaterialTheme.typography.titleMedium) },
    text = { Text(stringResource(R.string.private_chat_remove_explanation)) },
    confirmButton = { TextButton(onClick = onConfirm) { Text(stringResource(R.string.private_chat_remove_confirm)) } },
    dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } }
)

@Composable
private fun PrivateChatRow(
    entry: PrivateChatEntry,
    name: String,
    hasUnread: Boolean,
    onClick: () -> Unit,
    onRemove: () -> Unit
) {
    val time = DateUtils.getRelativeTimeSpanString(entry.lastMessageAtMs).toString()
    val details = entry.geohash
        ?.let { stringResource(R.string.private_chat_location, it, time) }
        ?: time

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(start = 40.dp, end = 24.dp, top = 8.dp, bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        PrivateChatIcon(hasUnread, isLocationChat = entry.geohash != null)
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = name,
                style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = details,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
            )
        }
        IconButton(onClick = onRemove, modifier = Modifier.size(24.dp)) {
            Icon(
                imageVector = Icons.Filled.Delete,
                contentDescription = stringResource(R.string.private_chat_remove, name),
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
            )
        }
    }
}

@Composable
private fun PrivateChatIcon(hasUnread: Boolean, isLocationChat: Boolean) = Icon(
    imageVector = when {
        hasUnread -> Icons.Filled.Email
        isLocationChat -> Icons.Filled.LocationOn
        else -> Icons.Filled.Public
    },
    contentDescription = if (hasUnread) stringResource(R.string.cd_unread_message) else null,
    modifier = Modifier.size(16.dp),
    tint = if (hasUnread) UnreadColor else RelayColor
)
