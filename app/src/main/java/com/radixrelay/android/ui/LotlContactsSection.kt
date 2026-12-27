package com.radixrelay.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.radixrelay.android.R
import com.radixrelay.android.lotl.LotlContact
import com.radixrelay.android.lotl.RadixProtocol

private val UnreadColor = Color(0xFFFF9500)
private val RelayColor = Color(0xFF9C27B0)

/** Lists contacts who are known only by their fingerprint. Others appear among the favorites. */
@Composable
fun LotlContactsSection(viewModel: ChatViewModel) {
    val contacts by viewModel.lotlContacts.collectAsStateWithLifecycle()
    val unreadChats by viewModel.unreadPrivateMessages.collectAsStateWithLifecycle()
    var isAddingContact by remember { mutableStateOf(false) }
    val listedContacts = contacts
        .filter { !it.understandsPackets }
        .sortedWith(compareBy({ it.conversationKey !in unreadChats }, { it.displayName.lowercase() }))

    Column(modifier = Modifier.padding(top = 16.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.lotl_contacts).uppercase(),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                fontWeight = FontWeight.Bold
            )
            IconButton(onClick = { isAddingContact = true }) {
                Icon(
                    imageVector = Icons.Filled.PersonAdd,
                    contentDescription = stringResource(R.string.lotl_add_contact),
                    modifier = Modifier.size(18.dp)
                )
            }
        }
        if (listedContacts.isEmpty()) {
            Text(
                text = stringResource(R.string.lotl_contacts_empty),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                modifier = Modifier.padding(horizontal = 40.dp, vertical = 12.dp)
            )
        }
        listedContacts.forEach { contact ->
            LotlContactRow(
                contact = contact,
                hasUnread = contact.conversationKey in unreadChats,
                onClick = { viewModel.openLotlChat(contact) }
            )
        }
    }

    if (isAddingContact) {
        AddLotlContactDialog(viewModel, onDismiss = { isAddingContact = false })
    }
}

@Composable
private fun LotlContactRow(contact: LotlContact, hasUnread: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 40.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = if (hasUnread) Icons.Filled.Email else Icons.Filled.Public,
            contentDescription = stringResource(
                if (hasUnread) R.string.cd_unread_message else R.string.cd_reachable_via_nostr
            ),
            modifier = Modifier.size(16.dp),
            tint = if (hasUnread) UnreadColor else RelayColor
        )
        Text(
            text = contact.displayName,
            style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace)
        )
    }
}

@Composable
private fun AddLotlContactDialog(viewModel: ChatViewModel, onDismiss: () -> Unit) {
    val discovered by viewModel.discoveredFingerprints.collectAsStateWithLifecycle()
    val contacts by viewModel.lotlContacts.collectAsStateWithLifecycle()
    val ourFingerprint by produceState<String?>(null) { value = viewModel.ourLotlFingerprint() }
    var fingerprintInput by remember { mutableStateOf("") }
    var nickname by remember { mutableStateOf("") }
    LaunchedEffect(Unit) { viewModel.discoverLotlContacts() }

    val fingerprint = RadixProtocol.parseFingerprint(fingerprintInput)
    val canAdd = fingerprint in discovered || contacts.any { it.fingerprint == fingerprint && fingerprint != null }
    val matches = discovered.filter { it.contains(fingerprintInput.trim(), ignoreCase = true) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.lotl_add_contact), style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ourFingerprint?.let { OurFingerprint(it) }
                OutlinedTextField(
                    value = fingerprintInput,
                    onValueChange = { fingerprintInput = it },
                    label = { Text(stringResource(R.string.lotl_their_fingerprint)) },
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                )
                OutlinedTextField(
                    value = nickname,
                    onValueChange = { nickname = it },
                    label = { Text(stringResource(R.string.lotl_nickname)) },
                    singleLine = true
                )
                Text(
                    text = stringResource(
                        if (matches.isEmpty() && !canAdd) R.string.lotl_searching
                        else R.string.lotl_compare_fingerprints
                    ),
                    style = MaterialTheme.typography.bodySmall
                )
                LazyColumn(modifier = Modifier.heightIn(max = 160.dp)) {
                    items(matches, key = { it }) { match ->
                        FingerprintText(
                            fingerprint = match,
                            modifier = Modifier
                                .clickable { fingerprintInput = match }
                                .padding(vertical = 6.dp)
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = canAdd,
                onClick = {
                    fingerprint?.let { viewModel.addLotlContact(it, nickname) }
                    onDismiss()
                }
            ) {
                Text(stringResource(R.string.lotl_start_chat))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        }
    )
}

@Composable
private fun OurFingerprint(fingerprint: String) {
    val clipboard = LocalClipboardManager.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            Text(stringResource(R.string.lotl_your_fingerprint), style = MaterialTheme.typography.labelMedium)
            FingerprintText(fingerprint)
        }
        TextButton(onClick = { clipboard.setText(AnnotatedString(fingerprint)) }) {
            Text(stringResource(R.string.fingerprint_copy))
        }
    }
}

@Composable
private fun FingerprintText(fingerprint: String, modifier: Modifier = Modifier) {
    Text(
        text = fingerprint,
        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
        modifier = modifier.fillMaxWidth()
    )
}

/** Shown in a chat until the user accepts the contact's new key */
@Composable
fun ChangedKeyBanner(onAccept: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.errorContainer) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Filled.Warning, contentDescription = null, modifier = Modifier.size(18.dp))
            Text(
                text = stringResource(R.string.lotl_key_changed),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = onAccept) { Text(stringResource(R.string.lotl_accept_key)) }
        }
    }
}
