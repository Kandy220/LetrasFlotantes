package com.andy.letras

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val pad = dp(24)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        layout.addView(TextView(this).apply {
            text = "Letras Flotantes"
            textSize = 26f
        })

        status = TextView(this).apply {
            textSize = 15f
            setPadding(0, dp(12), 0, dp(12))
        }
        layout.addView(status)

        layout.addView(button("1. Permiso: mostrar sobre otras apps") {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        })
        layout.addView(button("2. Permiso: acceso a notificaciones") {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        })
        layout.addView(button("3. Opcional: subir con el teclado") {
            Toast.makeText(
                this,
                "Activa \"Letras Flotantes (teclado)\". Solo detecta si el teclado está abierto.",
                Toast.LENGTH_LONG
            ).show()
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        layout.addView(button("Iniciar letras") {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "Falta el permiso 1", Toast.LENGTH_SHORT).show()
            } else if (!listenerEnabled()) {
                Toast.makeText(this, "Falta el permiso 2", Toast.LENGTH_SHORT).show()
            } else {
                startForegroundService(Intent(this, OverlayService::class.java))
            }
        })
        layout.addView(button("Mover / bloquear posición") {
            if (!Settings.canDrawOverlays(this) || !listenerEnabled()) {
                Toast.makeText(this, "Faltan permisos", Toast.LENGTH_SHORT).show()
            } else {
                startForegroundService(
                    Intent(this, OverlayService::class.java).setAction(OverlayService.ACTION_TOGGLE_MOVE)
                )
            }
        })
        layout.addView(button("Detener") {
            stopService(Intent(this, OverlayService::class.java))
        })

        setContentView(layout)

        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    override fun onResume() {
        super.onResume()
        fun mark(ok: Boolean) = if (ok) "✔" else "✘"
        status.text = "Sobre otras apps: ${mark(Settings.canDrawOverlays(this))}\n" +
            "Acceso a notificaciones: ${mark(listenerEnabled())}\n" +
            "Subir con teclado (opcional): ${mark(accessibilityEnabled())}"
    }

    private fun listenerEnabled(): Boolean {
        val flat = Settings.Secure.getString(contentResolver, "enabled_notification_listeners")
        return flat?.contains(packageName) == true
    }

    private fun accessibilityEnabled(): Boolean {
        val flat = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        return flat?.contains("$packageName/") == true
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
