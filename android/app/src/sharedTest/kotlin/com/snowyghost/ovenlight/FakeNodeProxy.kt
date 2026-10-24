package com.snowyghost.ovenlight

import java.net.InetAddress
import java.net.ServerSocket
import java.util.Collections
import kotlin.concurrent.thread

/**
 * The Go proxy, faked for the device tests: it listens on loopback, writes down the target of
 * every CONNECT (or the line of any other request), and refuses each with 502, as the proxy
 * refuses a key whose route is cleared.
 */
class FakeNodeProxy : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val address = "127.0.0.1:${server.localPort}"

    /** Every request line that reached the proxy, CONNECTs among them. */
    val requests: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val connects get() = synchronized(requests) { requests.filter { it.startsWith("CONNECT ") } }

    init {
        thread(isDaemon = true, name = "FakeNodeProxy") {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    socket.use {
                        val reader = it.getInputStream().bufferedReader()
                        val line = runCatching { reader.readLine() }.getOrNull() ?: return@use
                        requests += line
                        // The rest of the head, then the refusal.
                        while (runCatching { reader.readLine() }.getOrNull()?.isNotEmpty() == true) continue
                        it.getOutputStream().write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    }
                }
            }
        }
    }

    override fun close() = server.close()
}
