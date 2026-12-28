package tools.fmc.companion

internal class LikesSession(private val clear: () -> Unit) {
    private var owner: String? = null
    private var generation = 0

    fun switchTo(user: String?) {
        if (owner == user) return
        owner = user
        generation++ // Signing back in as the same user starts a new session too.
        clear()
    }

    /** A stale request must neither update hearts nor roll back the current count. */
    suspend fun <T> request(block: suspend () -> T): Result<T>? {
        val gen = generation
        val result = runCatching { block() }
        return result.takeIf { gen == generation }
    }
}
