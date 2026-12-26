package com.radixrelay.android.model

/** Adds a message after those that were sent before it, because relays deliver out of order */
fun List<BitchatMessage>.insertByTimestamp(message: BitchatMessage): List<BitchatMessage> {
    val index = indexOfLast { it.timestamp <= message.timestamp } + 1
    return subList(0, index) + message + subList(index, size)
}

/** Interleaves two conversations by timestamp without reordering either of them */
fun List<BitchatMessage>.mergeByTimestamp(other: List<BitchatMessage>): List<BitchatMessage> {
    val merged = ArrayList<BitchatMessage>(size + other.size)
    var next = 0
    for (message in this) {
        while (next < other.size && other[next].timestamp < message.timestamp) {
            merged.add(other[next++])
        }
        merged.add(message)
    }
    return merged + other.drop(next)
}
