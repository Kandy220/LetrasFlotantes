package com.andy.letras

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo

/** Guarda en qué parte de la pantalla empieza el teclado (-1 si está cerrado). */
object ImeState {
    @Volatile
    var top: Int = -1
}

/**
 * Servicio de accesibilidad opcional. Solo mira la posición de la ventana del
 * teclado; no lee ni guarda el contenido de ninguna pantalla.
 */
class KeyboardWatcher : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        compute()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        compute()
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        ImeState.top = -1
        super.onDestroy()
    }

    private fun compute() {
        var top = -1
        try {
            for (w in windows) {
                if (w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                    val r = Rect()
                    w.getBoundsInScreen(r)
                    if (r.height() > 0) top = r.top
                }
            }
        } catch (_: Exception) {
        }
        ImeState.top = top
    }
}
