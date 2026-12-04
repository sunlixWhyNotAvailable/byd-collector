package com.bydcollector.collector.adb

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.Test

class AdbCancellationTest {
    @Test
    fun cancellationClosesTransportAndReleasesPendingRead() {
        val executor = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { listener ->
                Socket(listener.inetAddress, listener.localPort).use { socket ->
                    listener.accept().use { peer ->
                        val cancellation = AdbCancellation()
                        val lease = cancellation.register(socket)
                        val reading = CountDownLatch(1)
                        val read = executor.submit<Int> {
                            val input = socket.getInputStream()
                            reading.countDown()
                            input.read()
                        }
                        assertTrue(reading.await(5, TimeUnit.SECONDS))
                        cancellation.cancel()
                        cancellation.cancel()
                        val failure = assertFailsWith<ExecutionException> {
                            read.get(5, TimeUnit.SECONDS)
                        }
                        assertTrue(failure.cause is SocketException)
                        assertTrue(socket.isClosed)
                        peer.soTimeout = 5_000
                        assertEquals(-1, peer.getInputStream().read())
                        assertFailsWith<AdbOperationCancelledException> {
                            cancellation.throwIfCancelled()
                        }
                        cancellation.unregister(lease)
                    }
                }
            }
        } finally {
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun concurrentTransportCleanupDoesNotAbortCancellation() {
        val executor = Executors.newFixedThreadPool(2)
        try {
            repeat(5_000) {
                Socket().use { socket ->
                    val cancellation = AdbCancellation()
                    val lease = cancellation.register(socket)
                    val start = CountDownLatch(1)
                    val cancel = executor.submit {
                        check(start.await(5, TimeUnit.SECONDS))
                        cancellation.cancel()
                    }
                    val cleanup = executor.submit {
                        check(start.await(5, TimeUnit.SECONDS))
                        socket.close()
                        cancellation.unregister(lease)
                    }
                    start.countDown()
                    cancel.get(5, TimeUnit.SECONDS)
                    cleanup.get(5, TimeUnit.SECONDS)
                    assertTrue(cancellation.isCancelled)
                    assertTrue(socket.isClosed)
                    assertFailsWith<AdbOperationCancelledException> {
                        cancellation.throwIfCancelled()
                    }
                }
            }
        } finally {
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun retiredCancellationCannotCloseSocketBorrowedByNextOperation() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { listener ->
            Socket(listener.inetAddress, listener.localPort).use { socket ->
                listener.accept().use { peer ->
                    socket.soTimeout = 5_000
                    peer.soTimeout = 5_000
                    val previous = AdbCancellation()
                    val retired = previous.register(socket)
                    previous.unregister(retired)
                    val current = AdbCancellation()
                    val lease = current.register(socket)
                    // Also exercise an already-captured cancellation entry after its owner retired.
                    retired.cancel()
                    previous.cancel()
                    peer.getOutputStream().write(73)
                    assertEquals(73, socket.getInputStream().read())
                    socket.getOutputStream().write(91)
                    assertEquals(91, peer.getInputStream().read())
                    current.cancel()
                    assertTrue(socket.isClosed)
                    assertEquals(-1, peer.getInputStream().read())
                    current.unregister(lease)
                }
            }
        }
    }
}
