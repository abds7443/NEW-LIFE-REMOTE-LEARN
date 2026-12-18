package com.remotelearn.phone

import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/** One TCP connection to one receiver. All callbacks arrive on the main thread. */
class RemoteClient(
    val host: String,
    private val port: Int,
    private val listener: Listener
) {
    interface Listener {
        fun onConnected(client: RemoteClient)
        fun onMessage(client: RemoteClient, msg: JSONObject)
        fun onDisconnected(client: RemoteClient, reason: String?)
    }

    private val main = Handler(Looper.getMainLooper())
    private val out = Executors.newSingleThreadExecutor()
    @Volatile private var socket: Socket? = null
    @Volatile private var writer: BufferedWriter? = null

    fun connect() {
        thread(name = "rl-conn", isDaemon = true) {
            var reason: String? = null
            try {
                val s = Socket()
                s.connect(InetSocketAddress(host, port), 4000)
                s.tcpNoDelay = true
                socket = s
                writer = BufferedWriter(OutputStreamWriter(s.getOutputStream(), Charsets.UTF_8))
                main.post { listener.onConnected(this) }

                val reader = s.getInputStream().bufferedReader(Charsets.UTF_8)
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isBlank()) continue
                    val msg = try { JSONObject(line) } catch (_: Exception) { null } ?: continue
                    main.post { listener.onMessage(this, msg) }
                }
            } catch (e: Exception) {
                reason = e.message
            } finally {
                close()
                main.post { listener.onDisconnected(this, reason) }
            }
        }
    }

    fun send(obj: JSONObject) {
        try {
            out.execute {
                try {
                    val w = writer ?: return@execute
                    w.write(obj.toString())
                    w.write("\n")
                    w.flush()
                } catch (_: Exception) {
                    close()
                }
            }
        } catch (_: Exception) {
            // executor already shut down
        }
    }

    fun close() {
        try { socket?.close() } catch (_: Exception) {}
        out.shutdown()
    }
}
