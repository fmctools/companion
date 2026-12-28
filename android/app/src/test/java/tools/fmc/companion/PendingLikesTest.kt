package tools.fmc.companion

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingLikesTest {
    private val pending = PendingLikes()

    @Test fun ignoresRepeatTapsUntilTheRequestFinishes() = runBlocking {
        val calls = mutableListOf<String>()
        val finish = CompletableDeferred<Unit>()
        val request = launch(start = CoroutineStart.UNDISPATCHED) {
            pending.runOnce("alice", "a") {
                calls += "unlike"
                finish.await()
            }
        }
        repeat(2) { pending.runOnce("alice", "a") { calls += "duplicate" } }
        pending.runOnce("alice", "b") { calls += "other face" }
        pending.runOnce("bob", "a") { calls += "other user" }
        finish.complete(Unit)
        request.join()
        pending.runOnce("alice", "a") { calls += "like" }
        assertEquals(listOf("unlike", "other face", "other user", "like"), calls)
    }

    @Test fun canRetryAfterFailureOrCancellation() = runBlocking {
        val failure = runCatching {
            pending.runOnce("alice", "a") { error("failed") }
        }
        assertTrue(failure.exceptionOrNull() is IllegalStateException)
        val request = launch(start = CoroutineStart.UNDISPATCHED) {
            pending.runOnce("alice", "a") { awaitCancellation() }
        }
        assertTrue(request.isActive)
        request.cancelAndJoin()
        var retries = 0
        pending.runOnce("alice", "a") { retries++ }
        assertEquals(1, retries)
    }
}
