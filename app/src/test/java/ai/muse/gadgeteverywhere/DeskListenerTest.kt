package ai.muse.gadgeteverywhere

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class DeskListenerTest {
    private val host = InetAddress.getLoopbackAddress()
    private val address = InetSocketAddress(host, ServerSocket(0, 1, host).use { it.localPort })
    private val starts = LinkedBlockingQueue<String>()

    private fun listener(limit: Int = 16) = DeskListener(address, { starts.add("ready") },
        { starts.add(it.javaClass.simpleName) }, limit)

    private fun ready() = assertEquals("ready", starts.poll(3, TimeUnit.SECONDS))

    private fun read(): Int = Socket(host, address.port).use {
        it.soTimeout = 2000
        it.getInputStream().read()
    }

    @Test fun oldAcceptCannotStealThePortOrCancelTheNewService() {
        val server = listener()
        try {
            for (generation in 1..12) {
                server.start { it.getOutputStream().write(generation) }
                ready()
                server.start { error("double start") }
                assertEquals(generation, read())
                server.stop()
            }
        } finally { server.stop() }
    }

    @Test fun stoppingDuringStartupDoesNotLeaveAListenerBehind() {
        val server = listener()
        repeat(16) {
            server.start { error("obsolete") }
            server.stop()
        }
        starts.clear()
        try {
            server.start { it.getOutputStream().write(23) }
            ready()
            assertEquals(23, read())
        } finally { server.stop() }
    }

    @Test fun pendingClientsCloseOnStopAndDoNotBlockTheNextRun() {
        val server = listener(1)
        val started = CountDownLatch(1)
        val finished = CountDownLatch(1)
        try {
            server.start {
                started.countDown()
                try { it.getInputStream().read() } finally { finished.countDown() }
            }
            ready()
            Socket(host,address.port).use {
                assertTrue(started.await(2, TimeUnit.SECONDS))
                assertEquals(-1, read())
                server.stop()
                assertTrue(finished.await(2, TimeUnit.SECONDS))
            }
            server.start { it.getOutputStream().write(42) }
            ready()
            assertEquals(42, read())
        } finally { server.stop() }
    }
}
