package com.radixrelay.android.nostr

import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.net.ProtocolException

/** A connection to a relay that the test plays */
class FakeSocket(private val request: Request, private val listener: WebSocketListener) : WebSocket {
    val sentText = mutableListOf<String>()

    override fun request() = request
    override fun queueSize() = 0L
    override fun send(text: String) = sentText.add(text)
    override fun send(bytes: ByteString) = true
    override fun close(code: Int, reason: String?) = true
    override fun cancel() = Unit

    fun open() = listener.onOpen(this, response(101))

    fun reject(event: NostrEvent) = listener.onMessage(this, """["OK","${event.id}",false,"blocked"]""")
    fun accept(event: NostrEvent) = listener.onMessage(this, """["OK","${event.id}",true,""]""")
    fun deliver(event: NostrEvent, subscription: String) =
        listener.onMessage(this, """["EVENT","$subscription",${event.toJsonString()}]""")
    fun endStoredEvents(subscription: String) = listener.onMessage(this, """["EOSE","$subscription"]""")
    fun timesSent(event: NostrEvent) = sentText.count { event.id in it }
    fun finishClosing() = listener.onClosed(this, 1000, "")
    fun fail(error: Throwable) = listener.onFailure(this, error, null)

    /** The server answers, but does not open a WebSocket */
    fun refuse() = listener.onFailure(this, ProtocolException("Expected HTTP 101 response"), response(503))

    private fun response(code: Int) =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("").build()
}
