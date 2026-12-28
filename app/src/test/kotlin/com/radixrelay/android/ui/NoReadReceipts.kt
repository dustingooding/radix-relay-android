package com.radixrelay.android.ui

import com.radixrelay.android.services.SeenMessageStore

fun noReadReceipts() = ReadReceiptSender(SeenMessageStore({ null }, { }), { _, _ -> }, { _, _ -> })
