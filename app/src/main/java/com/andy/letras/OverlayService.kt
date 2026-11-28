package com.andy.letras

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors

/** Texto blanco con halo oscuro: se lee sobre fondos claros y oscuros. */
class HaloTextView(context: Context) : TextView(context) {
    init {
        setTextColor(Color.WHITE)
        setShadowLayer(8f, 0f, 0f, Color.BLACK)
    }

    override fun onDraw(canvas: Canvas) {
        // Varias pasadas intensifican la sombra y forman el contorno.
        repeat(3) { super.onDraw(canvas) }
    }
}

data class Line(val timeMs: Long, val text: String)

class OverlayService : Service() {

    private lateinit var wm: WindowManager
    private var root: LinearLayout? = null
    private lateinit var currentView: HaloTextView
    private lateinit var nextView: HaloTextView

    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()

    @Volatile private var lines: List<Line> = emptyList()
    @Volatile private var synced = false
    private var loadedKey = ""
    private var statusMessage = ""

    private val tick = object : Runnable {
        override fun run() {
            try {
                update()
            } catch (_: Exception) {
            }
            handler.postDelayed(this, 300)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startAsForeground()
        if (root == null) {
            createOverlay()
            handler.post(tick)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        root?.let { runCatching { wm.removeView(it) } }
        root = null
        executor.shutdownNow()
        super.onDestroy()
    }

    // ---------- Primer plano ----------

    private fun startAsForeground() {
        val channelId = "letras"
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(channelId, "Letras flotantes", NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, channelId)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Letras flotantes activas")
            .setContentIntent(open)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            // 0x40000000 = FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            startForeground(1, n, 0x40000000)
        } else {
            startForeground(1, n)
        }
    }

    // ---------- Ventana flotante ----------

    private fun createOverlay() {
        currentView = HaloTextView(this).apply {
            textSize = 22f
            gravity = Gravity.CENTER
        }
        nextView = HaloTextView(this).apply {
            textSize = 15f
            gravity = Gravity.CENTER
            alpha = 0.7f
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = GradientDrawable().apply {
                setColor(0x30000000) // fondo casi transparente
                cornerRadius = dp(14).toFloat()
            }
            addView(currentView, LinearLayout.LayoutParams(-1, -2))
            addView(nextView, LinearLayout.LayoutParams(-1, -2))
            visibility = android.view.View.GONE
        }
        root = box

        val lp = WindowManager.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM
            y = dp(90)
            x = 0
        }
        wm.addView(box, lp)
    }

    // ---------- Lógica de música ----------

    private fun activeController(): MediaController? {
        val msm = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
        val sessions = try {
            msm.getActiveSessions(ComponentName(this, MusicListener::class.java))
        } catch (_: SecurityException) {
            return null
        }
        return sessions.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            ?: sessions.firstOrNull { it.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) != null }
    }

    private fun update() {
        val c = activeController()
        val md = c?.metadata
        val rawTitle = md?.getString(MediaMetadata.METADATA_KEY_TITLE)
        if (c == null || md == null || rawTitle.isNullOrBlank()) {
            show("", "")
            return
        }
        val artist = md.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: md.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST) ?: ""
        val album = md.getString(MediaMetadata.METADATA_KEY_ALBUM) ?: ""
        val durMs = md.getLong(MediaMetadata.METADATA_KEY_DURATION)
        val title = cleanTitle(rawTitle)

        val key = "$artist|$title"
        if (key != loadedKey) {
            loadedKey = key
            lines = emptyList()
            statusMessage = "Buscando letra…"
            fetchLyrics(artist, title, album, durMs, key)
        }

        val st = c.playbackState
        var pos = st?.position ?: 0L
        if (st != null && st.state == PlaybackState.STATE_PLAYING) {
            pos += ((SystemClock.elapsedRealtime() - st.lastPositionUpdateTime) * st.playbackSpeed).toLong()
        }

        val l = lines
        if (l.isEmpty()) {
            show(statusMessage, "")
            return
        }
        val idx: Int = if (synced) {
            l.indexOfLast { it.timeMs <= pos + 250 }
        } else if (durMs > 0) {
            ((pos.toDouble() / durMs) * l.size).toInt().coerceIn(0, l.size - 1)
        } else 0

        val cur = if (idx >= 0) l[idx].text else "♪"
        val nxt = l.getOrNull(idx + 1)?.text ?: ""
        show(cur.ifBlank { "♪" }, nxt)
    }

    private fun show(cur: String, next: String) {
        val r = root ?: return
        if (cur.isEmpty() && next.isEmpty()) {
            r.visibility = android.view.View.GONE
            return
        }
        r.visibility = android.view.View.VISIBLE
        if (currentView.text.toString() != cur) currentView.text = cur
        if (nextView.text.toString() != next) nextView.text = next
    }

    /** Quita cosas típicas de YouTube: (Official Video), [Lyrics], etc. */
    private fun cleanTitle(t: String): String =
        t.replace(Regex("""[(\[][^)\]]*(official|lyric|video|audio|visualizer|hd|4k)[^)\]]*[)\]]""", RegexOption.IGNORE_CASE), "")
            .trim()

    // ---------- LRCLIB ----------

    private fun fetchLyrics(artist: String, title: String, album: String, durMs: Long, key: String) {
        executor.execute {
            var result: JSONObject? = null
            try {
                val sec = if (durMs > 0) durMs / 1000 else 0
                if (album.isNotEmpty() && sec > 0) {
                    val u = "https://lrclib.net/api/get?artist_name=${enc(artist)}" +
                        "&track_name=${enc(title)}&album_name=${enc(album)}&duration=$sec"
                    result = getJson(u) as? JSONObject
                }
                if (result == null) {
                    val u = "https://lrclib.net/api/search?track_name=${enc(title)}&artist_name=${enc(artist)}"
                    val arr = getJson(u) as? JSONArray
                    result = arr?.let { pickBest(it) }
                }
            } catch (_: Exception) {
            }

            val syncedText = result?.optString("syncedLyrics").orEmpty()
            val plainText = result?.optString("plainLyrics").orEmpty()
            val parsed: List<Line>
            val isSynced: Boolean
            val msg: String
            if (syncedText.isNotBlank() && syncedText != "null") {
                parsed = parseLrc(syncedText); isSynced = true; msg = ""
            } else if (plainText.isNotBlank() && plainText != "null") {
                parsed = plainText.lines().filter { it.isNotBlank() }.map { Line(0, it.trim()) }
                isSynced = false; msg = ""
            } else {
                parsed = emptyList(); isSynced = false; msg = "Letra no encontrada"
            }

            handler.post {
                if (key == loadedKey) {
                    synced = isSynced
                    lines = parsed
                    statusMessage = msg
                }
            }
        }
    }

    private fun pickBest(arr: JSONArray): JSONObject? {
        var fallback: JSONObject? = null
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("syncedLyrics").let { it.isNotBlank() && it != "null" }) return o
            if (fallback == null) fallback = o
        }
        return fallback
    }

    private fun getJson(url: String): Any? {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 8000
        conn.readTimeout = 8000
        conn.setRequestProperty("User-Agent", "LetrasFlotantes/1.0")
        return try {
            if (conn.responseCode != 200) return null
            val body = conn.inputStream.bufferedReader().use { it.readText() }.trim()
            if (body.startsWith("[")) JSONArray(body) else JSONObject(body)
        } finally {
            conn.disconnect()
        }
    }

    private fun parseLrc(lrc: String): List<Line> {
        val tsRe = Regex("""\[(\d{1,2}):(\d{2}(?:[.:]\d{1,3})?)\]""")
        val out = ArrayList<Line>()
        for (raw in lrc.lines()) {
            val ms = tsRe.findAll(raw).toList()
            if (ms.isEmpty()) continue
            val text = raw.substring(ms.last().range.last + 1).trim()
            for (m in ms) {
                val min = m.groupValues[1].toInt()
                val sec = m.groupValues[2].replace(':', '.').toDouble()
                out.add(Line(((min * 60 + sec) * 1000).toLong(), text))
            }
        }
        return out.sortedBy { it.timeMs }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
