package dev.feiniumusicgo.data

import java.io.EOFException
import java.io.IOException
import java.net.SocketException
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkRecoveryTest {
    @Test fun truncatedReadRecoversOnce() = runBlocking {
        var calls = 0
        val result = withNetworkRecovery("GET", { true }) {
            if (++calls == 1) throw EOFException()
            "complete"
        }
        assertEquals("complete", result)
        assertEquals(2, calls)
    }

    @Test fun persistentFailureIsBoundedAndSanitized() = runBlocking {
        var calls = 0
        val failure = runCatching {
            withNetworkRecovery("GET", { true }) {
                calls++
                throw SocketException("private details")
            }
        }.exceptionOrNull()
        assertTrue(failure is ApiException && failure.retryableNetwork)
        assertEquals("网络连接中断，请检查网络后重试", failure?.message)
        assertEquals(2, calls)
    }

    @Test fun neverReplayWritesOrPermanentErrors() = runBlocking {
        for ((method, error) in listOf(
            "POST" to SocketException(),
            "GET" to SSLHandshakeException("certificate"),
            "GET" to IOException("Canceled"),
            "GET" to ApiException("服务器返回的数据无效"),
            "GET" to ApiException("登录状态已失效", authentication = true),
            "GET" to ApiException("请求过于频繁", retryAfterSeconds = 15),
        )) {
            var calls = 0
            val failure = runCatching {
                withNetworkRecovery(method, { true }) { calls++; throw error }
            }.exceptionOrNull()
            assertTrue(failure is ApiException)
            assertEquals(1, calls)
        }
    }

    @Test fun accountChangeAndCancellationStopRetry() = runBlocking {
        var calls = 0
        val failure = runCatching {
            withNetworkRecovery("GET", { calls == 0 }) { calls++; throw EOFException() }
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(1, calls)

        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            withNetworkRecovery("GET", { true }) { calls++; throw SocketException() }
        }
        job.cancelAndJoin()
        assertEquals(2, calls)
    }
}
