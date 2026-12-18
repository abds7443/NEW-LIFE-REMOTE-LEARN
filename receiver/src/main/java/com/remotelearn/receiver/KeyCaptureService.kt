package com.remotelearn.receiver

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * Runs on the receiver / TV box.
 *
 * - Captures every key press coming from the original remote (onKeyEvent)
 *   and forwards it to connected phones as a JSON line.
 * - Receives "press" commands from the phone and replays them.
 *
 * Protocol (one JSON object per line, TCP port 8765):
 *   box  -> phone : {"t":"hello","model":"..","brand":"..","sdk":30}
 *   box  -> phone : {"t":"key","code":19,"scan":103,"name":"KEYCODE_DPAD_UP","dev":".."}
 *   box  -> phone : {"t":"result","code":19,"ok":true,"via":"global"}
 *   phone -> box  : {"t":"learn","on":true}      // swallow keys while learning
 *   phone -> box  : {"t":"press","code":19}
 */
class KeyCaptureService : AccessibilityService() {

    companion object {
        const val PORT = 8765
        @Volatile var running = false
        @Volatile var clientCount = 0
    }

    @Volatile private var learning = false
    @Volatile private var server: ServerSocket? = null
    private val clients = CopyOnWriteArrayList<Client>()
    private val injector = Executors.newSingleThreadExecutor()

    override fun onServiceConnected() {
        super.onServiceConnected()
        running = true
        thread(name = "rl-server", isDaemon = true) { serve() }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    override fun onDestroy() {
        running = false
        learning = false
        try { server?.close() } catch (_: Exception) {}
        clients.forEach { it.close() }
        injector.shutdownNow()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- capture

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (clients.isEmpty()) return false
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            val msg = JSONObject()
                .put("t", "key")
                .put("code", event.keyCode)
                .put("scan", event.scanCode)
                .put("name", KeyEvent.keyCodeToString(event.keyCode))
                .put("dev", event.device?.name ?: "")
            clients.forEach { it.send(msg) }
        }
        // While learning, swallow the key so it does not act on the box.
        return learning
    }

    // ---------------------------------------------------------------- network

    private fun serve() {
        try {
            val s = ServerSocket(PORT)
            s.reuseAddress = true
            server = s
            while (running) {
                val socket = s.accept()
                socket.tcpNoDelay = true
                val c = Client(socket)
                clients.add(c)
                clientCount = clients.size
                c.start()
            }
        } catch (_: Exception) {
            // socket closed on destroy, or port busy
        }
    }

    private inner class Client(private val socket: Socket) {
        private val out = Executors.newSingleThreadExecutor()
        private val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))

        fun start() {
            send(
                JSONObject()
                    .put("t", "hello")
                    .put("model", Build.MODEL)
                    .put("brand", Build.MANUFACTURER)
                    .put("sdk", Build.VERSION.SDK_INT)
            )
            thread(name = "rl-client", isDaemon = true) {
                try {
                    val reader = socket.getInputStream().bufferedReader(Charsets.UTF_8)
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isBlank()) continue
                        try { handle(JSONObject(line)) } catch (_: Exception) {}
                    }
                } catch (_: Exception) {
                } finally {
                    close()
                }
            }
        }

        private fun handle(msg: JSONObject) {
            when (msg.optString("t")) {
                "learn" -> {
                    learning = msg.optBoolean("on", false)
                    send(JSONObject().put("t", "learn").put("on", learning))
                }
                "press" -> {
                    val code = msg.optInt("code", -1)
                    if (code < 0) return
                    injector.execute {
                        val via = inject(code)
                        send(
                            JSONObject().put("t", "result").put("code", code)
                                .put("ok", via != null).put("via", via ?: "none")
                        )
                    }
                }
                "ping" -> send(JSONObject().put("t", "pong"))
            }
        }

        fun send(obj: JSONObject) {
            try {
                out.execute {
                    try {
                        writer.write(obj.toString())
                        writer.write("\n")
                        writer.flush()
                    } catch (_: Exception) {
                        close()
                    }
                }
            } catch (_: Exception) {
                // executor already shut down
            }
        }

        fun close() {
            try { socket.close() } catch (_: Exception) {}
            out.shutdown()
            if (clients.remove(this)) {
                clientCount = clients.size
                // Never leave the box stuck swallowing keys.
                if (clients.isEmpty()) learning = false
            }
        }
    }

    // ---------------------------------------------------------------- replay

    /** Returns the name of the method that worked, or null if none did. */
    private fun inject(code: Int): String? {
        // 1) Accessibility global actions (no special permission needed).
        globalActionFor(code)?.let { if (performGlobalAction(it)) return "global" }

        // 2) Volume and media keys through AudioManager.
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        when (code) {
            KeyEvent.KEYCODE_VOLUME_UP -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                return "audio"
            }
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                return "audio"
            }
            KeyEvent.KEYCODE_VOLUME_MUTE -> if (Build.VERSION.SDK_INT >= 23) {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, AudioManager.FLAG_SHOW_UI)
                return "audio"
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_MEDIA_STOP, KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_PREVIOUS,
            KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
                am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
                return "media"
            }
        }

        // 3) Shell "input keyevent": works for any key, but only when the app
        //    is allowed to inject (rooted boxes, or system-signed builds).
        if (shell("sh", "-c", "input keyevent $code")) return "shell"
        if (shell("su", "-c", "input keyevent $code")) return "root"
        return null
    }

    private fun globalActionFor(code: Int): Int? {
        when (code) {
            KeyEvent.KEYCODE_BACK -> return GLOBAL_ACTION_BACK
            KeyEvent.KEYCODE_HOME -> return GLOBAL_ACTION_HOME
            KeyEvent.KEYCODE_APP_SWITCH -> return GLOBAL_ACTION_RECENTS
        }
        if (Build.VERSION.SDK_INT >= 33) {
            when (code) {
                KeyEvent.KEYCODE_DPAD_UP -> return GLOBAL_ACTION_DPAD_UP
                KeyEvent.KEYCODE_DPAD_DOWN -> return GLOBAL_ACTION_DPAD_DOWN
                KeyEvent.KEYCODE_DPAD_LEFT -> return GLOBAL_ACTION_DPAD_LEFT
                KeyEvent.KEYCODE_DPAD_RIGHT -> return GLOBAL_ACTION_DPAD_RIGHT
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> return GLOBAL_ACTION_DPAD_CENTER
            }
        }
        return null
    }

    private fun shell(vararg cmd: String): Boolean = try {
        val p = Runtime.getRuntime().exec(cmd)
        val err = p.errorStream.bufferedReader().readText()
        p.inputStream.bufferedReader().readText()
        p.waitFor() == 0 && !err.contains("Exception") && !err.contains("denied")
    } catch (_: Exception) {
        false
    }
}
