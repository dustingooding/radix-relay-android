package com.radixrelay.android.services

import com.radixrelay.android.model.BitchatMessage
import com.radixrelay.android.model.DeliveryStatus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Date

class AppStateStoreTest {
    private val peer = "nostr_0123456789abcdef"

    @After
    fun clear() = AppStateStore.clear()

    private fun add(id: String, time: Long = 1, status: DeliveryStatus? = null, to: String = peer) =
        AppStateStore.addPrivateMessage(
            to,
            BitchatMessage(
                id = id, sender = "me", content = id, timestamp = Date(time),
                isRelay = false, deliveryStatus = status
            )
        )

    private fun messages(of: String = peer) = AppStateStore.privateMessages.value.getValue(of)

    @Test
    fun `failure replaces sending but not delivered`() {
        add("unsent", status = DeliveryStatus.Sending)
        add("delivered", status = DeliveryStatus.Delivered("peer", Date(1)))
        val failed = DeliveryStatus.Failed("reason")

        AppStateStore.updatePrivateMessageStatus("unsent", failed)
        AppStateStore.updatePrivateMessageStatus("delivered", failed)

        assertEquals(failed, messages()[0].deliveryStatus)
        assertEquals(DeliveryStatus.Delivered("peer", Date(1)), messages()[1].deliveryStatus)
    }

    @Test
    fun `only relay conversations are ordered by timestamp`() {
        add("second", time = 2)
        add("first", time = 1)
        add("mesh second", time = 2, to = "mesh")
        add("mesh first", time = 1, to = "mesh")

        assertEquals(listOf("first", "second"), messages().map { it.id })
        assertEquals(listOf("mesh second", "mesh first"), messages("mesh").map { it.id })
    }
}
