package com.remotelearn.receiver

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.net.Inet4Address
import java.net.NetworkInterface

/** Setup screen shown on the TV: IP address, service status, shortcut to settings. */
class MainActivity : Activity() {

    private lateinit var info: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (32 * resources.displayMetrics.density).toInt()

        info = TextView(this).apply {
            textSize = 22f
            gravity = Gravity.CENTER
        }
        val open = Button(this).apply {
            text = "فتح إعدادات إمكانية الوصول"
            textSize = 20f
            setOnClickListener {
                try {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                } catch (_: Exception) {
                    Toast.makeText(
                        this@MainActivity,
                        "تعذّر فتح الإعدادات، فعّل الخدمة عبر ADB (انظر README)",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(pad, pad, pad, pad)
            addView(info)
            addView(
                open,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = pad }
            )
        }
        setContentView(root)
        open.requestFocus()
    }

    override fun onResume() {
        super.onResume()
        val ip = localIp() ?: "غير متصل بالشبكة"
        val status = if (KeyCaptureService.running)
            "الخدمة تعمل ✅  (هواتف متصلة: ${KeyCaptureService.clientCount})"
        else
            "الخدمة متوقفة ❌  فعّل «RemoteLearn» من إمكانية الوصول"
        info.text = "عنوان هذا الجهاز:\n$ip\nالمنفذ: ${KeyCaptureService.PORT}\n\n$status"
    }

    private fun localIp(): String? = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?.hostAddress
    } catch (_: Exception) {
        null
    }
}
