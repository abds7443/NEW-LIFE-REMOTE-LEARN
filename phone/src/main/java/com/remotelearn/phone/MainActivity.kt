package com.remotelearn.phone

import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject

/**
 * Phone side of the prototype:
 *  1. connect to the receiver by IP
 *  2. "learn" mode: asks for each button, stores the key code the receiver reports
 *  3. remote mode: tap a learned button to replay it on the receiver
 */
class MainActivity : Activity(), RemoteClient.Listener {

    private class Key(val id: String, val label: String)

    // Order in which buttons are asked for during learning.
    private val learnOrder = listOf(
        Key("up", "▲ أعلى"), Key("down", "▼ أسفل"), Key("left", "◀ يسار"), Key("right", "▶ يمين"),
        Key("ok", "OK موافق"), Key("back", "↩ رجوع"), Key("home", "⌂ الرئيسية"), Key("menu", "☰ القائمة"),
        Key("vol_up", "🔊 صوت +"), Key("vol_down", "🔉 صوت −"), Key("mute", "🔇 كتم"),
        Key("play", "⏯ تشغيل/إيقاف"), Key("power", "⏻ الطاقة")
    )
    private val byId = learnOrder.associateBy { it.id }

    // On-screen remote layout, 3 columns; "" is an empty cell.
    private val layout = listOf(
        "power", "home", "back",
        "", "up", "",
        "left", "ok", "right",
        "", "down", "",
        "vol_down", "mute", "vol_up",
        "menu", "play", ""
    )

    private val learned = LinkedHashMap<String, Int>()
    private var client: RemoteClient? = null
    private var connected = false
    private var deviceKey = "default"
    private var learnIndex = -1

    private lateinit var prefs: SharedPreferences
    private lateinit var ipField: EditText
    private lateinit var connectBtn: Button
    private lateinit var status: TextView
    private lateinit var prompt: TextView
    private lateinit var learnBtn: Button
    private lateinit var skipBtn: Button
    private lateinit var shareBtn: Button
    private lateinit var grid: GridLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("remotelearn", MODE_PRIVATE)
        val pad = dp(16)

        ipField = EditText(this).apply {
            hint = "IP الرسيفر، مثال 192.168.1.50"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine()
            setText(prefs.getString("ip", ""))
        }
        connectBtn = Button(this).apply { setOnClickListener { toggleConnection() } }
        status = TextView(this).apply { textSize = 14f }
        prompt = TextView(this).apply {
            textSize = 20f
            gravity = Gravity.CENTER
            setPadding(0, pad, 0, pad)
        }
        learnBtn = Button(this).apply {
            setOnClickListener { if (learnIndex >= 0) finishLearning() else startLearning() }
        }
        skipBtn = Button(this).apply {
            text = "تخطَّ هذا الزر"
            setOnClickListener { if (learnIndex >= 0) advance() }
        }
        shareBtn = Button(this).apply {
            text = "مشاركة ملف التعريف"
            setOnClickListener { shareProfile() }
        }
        grid = GridLayout(this).apply { columnCount = 3 }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(ipField)
            addView(connectBtn)
            addView(status)
            addView(learnBtn)
            addView(prompt)
            addView(skipBtn)
            addView(grid)
            addView(shareBtn)
        }
        setContentView(ScrollView(this).apply { addView(root) })

        loadProfile()
        refreshUi()
        setStatus("غير متصل")
    }

    override fun onDestroy() {
        if (learnIndex >= 0) sendLearn(false)
        client?.close()
        client = null
        super.onDestroy()
    }

    // ------------------------------------------------------------ connection

    private fun toggleConnection() {
        val current = client
        if (current != null) {
            if (learnIndex >= 0) finishLearning()
            client = null
            connected = false
            current.close()
            setStatus("غير متصل")
            refreshUi()
            return
        }
        val ip = ipField.text.toString().trim()
        if (ip.isEmpty()) {
            toast("اكتب عنوان IP الظاهر على شاشة الرسيفر")
            return
        }
        prefs.edit().putString("ip", ip).apply()
        setStatus("جارٍ الاتصال بـ $ip …")
        client = RemoteClient(ip, 8765, this).also { it.connect() }
        refreshUi()
    }

    override fun onConnected(client: RemoteClient) {
        if (client !== this.client) return
        connected = true
        setStatus("متصل بـ ${client.host}")
        refreshUi()
    }

    override fun onDisconnected(client: RemoteClient, reason: String?) {
        if (client !== this.client) return
        this.client = null
        connected = false
        learnIndex = -1
        setStatus("انقطع الاتصال" + (reason?.let { ": $it" } ?: ""))
        refreshUi()
    }

    override fun onMessage(client: RemoteClient, msg: JSONObject) {
        if (client !== this.client) return
        when (msg.optString("t")) {
            "hello" -> {
                val model = msg.optString("model", "default")
                deviceKey = "${msg.optString("brand")}_$model".replace(' ', '_')
                loadProfile()
                setStatus("متصل: $model (Android SDK ${msg.optInt("sdk")}) – أزرار محفوظة: ${learned.size}")
                refreshUi()
            }
            "key" -> onRemoteKey(msg.optInt("code"), msg.optString("name"))
            "result" -> {
                val via = msg.optString("via")
                setStatus(
                    if (msg.optBoolean("ok")) "نُفّذ الزر ✅ (الطريقة: $via)"
                    else "لم يُنفَّذ الزر ❌ – هذا الزر يحتاج روت أو ADB على هذا الجهاز"
                )
            }
        }
    }

    // -------------------------------------------------------------- learning

    private fun startLearning() {
        if (!connected) {
            toast("اتصل بالرسيفر أولاً")
            return
        }
        learnIndex = 0
        sendLearn(true)
        refreshUi()
    }

    private fun onRemoteKey(code: Int, name: String) {
        if (learnIndex < 0) {
            setStatus("ضغطة من الريموت الأصلي: $name ($code)")
            return
        }
        val key = learnOrder[learnIndex]
        learned[key.id] = code
        setStatus("تم تعلّم «${key.label}» = $name ($code)")
        advance()
    }

    private fun advance() {
        learnIndex++
        if (learnIndex >= learnOrder.size) finishLearning() else refreshUi()
    }

    private fun finishLearning() {
        learnIndex = -1
        sendLearn(false)
        saveProfile()
        refreshUi()
    }

    private fun sendLearn(on: Boolean) {
        client?.send(JSONObject().put("t", "learn").put("on", on))
    }

    // --------------------------------------------------------------- profile

    private fun profileJson(): JSONObject {
        val keys = JSONObject()
        learned.forEach { (id, code) -> keys.put(id, code) }
        return JSONObject().put("device", deviceKey).put("keys", keys)
    }

    private fun saveProfile() {
        prefs.edit().putString("profile_$deviceKey", profileJson().toString()).apply()
    }

    private fun loadProfile() {
        learned.clear()
        val raw = prefs.getString("profile_$deviceKey", null) ?: return
        try {
            val keys = JSONObject(raw).getJSONObject("keys")
            learnOrder.forEach { k -> if (keys.has(k.id)) learned[k.id] = keys.getInt(k.id) }
        } catch (_: Exception) {
        }
    }

    private fun shareProfile() {
        if (learned.isEmpty()) {
            toast("لا توجد أزرار محفوظة بعد")
            return
        }
        val send = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, profileJson().toString(2))
        startActivity(Intent.createChooser(send, "مشاركة ملف التعريف"))
    }

    // -------------------------------------------------------------------- ui

    private fun refreshUi() {
        connectBtn.text = if (client != null) "قطع الاتصال" else "اتصال"
        ipField.isEnabled = client == null

        val isLearning = learnIndex >= 0
        learnBtn.text = if (isLearning) "إنهاء التعلّم وحفظ" else "بدء تعلّم الأزرار"
        learnBtn.isEnabled = connected
        skipBtn.visibility = if (isLearning) View.VISIBLE else View.GONE
        prompt.visibility = if (isLearning) View.VISIBLE else View.GONE
        if (isLearning) {
            val key = learnOrder[learnIndex]
            prompt.text = "(${learnIndex + 1}/${learnOrder.size})\nاضغط زر «${key.label}» في الريموت الأصلي"
        }

        grid.removeAllViews()
        for (id in layout) {
            val key = byId[id]
            val cell: View = if (key == null) {
                View(this)
            } else {
                Button(this).apply {
                    text = key.label
                    val code = learned[id]
                    isEnabled = code != null && connected && !isLearning
                    setOnClickListener {
                        if (code != null) client?.send(JSONObject().put("t", "press").put("code", code))
                    }
                }
            }
            val lp = GridLayout.LayoutParams(
                GridLayout.spec(GridLayout.UNDEFINED, 1f),
                GridLayout.spec(GridLayout.UNDEFINED, 1f)
            ).apply {
                width = 0
                height = dp(64)
            }
            grid.addView(cell, lp)
        }
    }

    private fun setStatus(text: String) {
        status.text = text
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
