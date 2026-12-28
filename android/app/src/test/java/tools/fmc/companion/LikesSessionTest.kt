package tools.fmc.companion

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LikesSessionTest {
    private var hearts = emptyMap<String, String>()
    private val session = LikesSession { hearts = emptyMap() }

    @Test fun failedRefreshKeepsOnlyTheCurrentAccountsHearts() = runBlocking {
        session.switchTo("a")
        hearts = mapOf("face" to "like-a")
        session.switchTo("a")
        assertTrue(session.request { error("offline") }!!.isFailure)
        assertEquals("like-a", hearts["face"])
        session.switchTo("b")
        assertTrue(hearts.isEmpty())
        assertTrue(session.request { error("offline") }!!.isFailure)
        assertTrue(hearts.isEmpty())
    }

    @Test fun signOutDropsPendingLoad() = runBlocking {
        session.switchTo("a")
        val reply = CompletableDeferred<Map<String, String>>()
        val load = async(start = CoroutineStart.UNDISPATCHED) { session.request { reply.await() } }
        session.switchTo(null)
        reply.complete(mapOf("face" to "like-a"))
        assertNull(load.await())
    }

    @Test fun signingBackInDropsPreviousCreate() = runBlocking {
        session.switchTo("a")
        val reply = CompletableDeferred<String>()
        val create = async(start = CoroutineStart.UNDISPATCHED) { session.request { reply.await() } }
        session.switchTo(null)
        session.switchTo("a")
        reply.complete("old-like")
        assertNull(create.await())
        assertEquals("new-like", session.request { "new-like" }?.getOrThrow())
    }

    @Test fun failedUnlikeCannotRollBackAnotherAccount() = runBlocking {
        session.switchTo("a")
        val reply = CompletableDeferred<Unit>()
        val unlike = async(start = CoroutineStart.UNDISPATCHED) { session.request { reply.await() } }
        session.switchTo("b")
        reply.completeExceptionally(IllegalStateException("refused"))
        assertNull(unlike.await())
    }
}
