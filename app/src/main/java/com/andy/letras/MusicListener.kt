package com.andy.letras

import android.service.notification.NotificationListenerService

/**
 * Servicio vacío a propósito: tener "Acceso a notificaciones" activado
 * es lo que permite a OverlayService leer las sesiones de música activas.
 */
class MusicListener : NotificationListenerService()
