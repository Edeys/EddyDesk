package ai.muse.gadgeteverywhere

import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors

/** A stopped accept loop never owns a later service's socket, even across an immediate restart. */
internal class DeskListener(
    private val address: InetSocketAddress,
    private val onReady: () -> Unit,
    private val onFailure: (Exception) -> Unit,
    private val maxClients: Int = 16,
) {
    private val workers = Executors.newCachedThreadPool { task ->
        Thread(task, "desk-push-worker").apply { isDaemon = true }
    }
    private val clients = mutableSetOf<Socket>()
    private var owner: Thread? = null
    private var server: ServerSocket? = null

    @Synchronized fun start(handle: (Socket) -> Unit) {
        if (owner != null) return
        val thread = Thread({ listen(handle) }, "desk-push-accept").apply { isDaemon = true }
        owner = thread
        thread.start()
    }

    @Synchronized fun stop() {
        owner = null
        runCatching { server?.close() }
        server = null
        clients.forEach { runCatching { it.close() } }
        clients.clear()
    }

    private fun listen(handle: (Socket) -> Unit) {
        val current = Thread.currentThread()
        try {
            ServerSocket().use { listener ->
                synchronized(this) {
                    if (owner !== current) return
                    listener.reuseAddress = true
                    listener.bind(address, maxClients)
                    server = listener
                    onReady()
                }
                while (!listener.isClosed) {
                    val client = listener.accept()
                    val accepted = synchronized(this) {
                        owner === current && clients.size < maxClients && clients.add(client)
                    }
                    if (!accepted) {
                        runCatching { client.close() }
                        continue
                    }
                    workers.execute {
                        try {
                            client.use { if (!it.isClosed) handle(it) }
                        } catch (e: Exception) {
                            synchronized(this) { if (owner === current) onFailure(e) }
                        } finally {
                            synchronized(this) { clients.remove(client) }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            synchronized(this) {
                if (owner === current) {
                    stop()
                    onFailure(e)
                }
            }
        }
    }
}
