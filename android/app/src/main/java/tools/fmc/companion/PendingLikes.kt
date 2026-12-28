package tools.fmc.companion

/** Like and unlike share a key even when the optimistic update removes the heart. */
internal class PendingLikes {
    private val pending = mutableSetOf<Pair<String, String>>()

    suspend fun runOnce(userId: String, faceId: String, toggle: suspend () -> Unit) {
        val key = userId to faceId
        if (!pending.add(key)) return
        try {
            toggle()
        } finally {
            pending.remove(key)
        }
    }
}
