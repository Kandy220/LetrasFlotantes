package com.andy.letras

import android.animation.ValueAnimator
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
import android.graphics.drawable.Icon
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
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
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

    companion object {
        const val ACTION_TOGGLE_MOVE = "com.andy.letras.TOGGLE_MOVE"
    }

    private lateinit var wm: WindowManager
    private lateinit var lp: WindowManager.LayoutParams
    private var root: LinearLayout? = null
    private lateinit var bg: GradientDrawable
    private lateinit var currentView: HaloTextView
    private lateinit var nextView: HaloTextView

    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()

    @Volatile private var lines: List<Line> = emptyList()
    @Volatile private var synced = false
    private var loadedKey = ""
    private var statusMessage = ""

    // posición / modo mover
    private var editMode = false
    private var savedX = 0
    private var savedY = 0
    private var shown = false
    private var moveAnim: ValueAnimator? = null
    private var downRawX = 0f
    private var downRawY = 0f
    private var startX = 0
    private var startY = 0

    private val tick = object : Runnable {
        override fun run() {
            try {
                update()
                followKeyboard()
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
        if (intent?.action == ACTION_TOGGLE_MOVE) setEditMode(!editMode)
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        moveAnim?.cancel()
        root?.let {
            it.animate().cancel()
            runCatching { wm.removeView(it) }
        }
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
        val toggle = PendingIntent.getForegroundService(
            this, 1,
            Intent(this, OverlayService::class.java).setAction(ACTION_TOGGLE_MOVE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val action = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_menu_mylocation),
            "Mover / bloquear",
            toggle
        ).build()
        val n = Notification.Builder(this, channelId)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Letras flotantes activas")
            .setContentIntent(open)
            .addAction(action)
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
        bg = GradientDrawable().apply {
            setColor(0x30000000) // fondo casi transparente
            cornerRadius = dp(14).toFloat()
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = bg
            addView(currentView, LinearLayout.LayoutParams(-1, -2))
            addView(nextView, LinearLayout.LayoutParams(-1, -2))
            visibility = View.GONE
            alpha = 0f
        }
        root = box

        val dm = resources.displayMetrics
        val width = (dm.widthPixels * 0.92f).toInt()
        val prefs = getSharedPreferences("pos", Context.MODE_PRIVATE)
        savedX = if (prefs.contains("x")) prefs.getInt("x", 0) else (dm.widthPixels - width) / 2
        savedY = if (prefs.contains("y")) prefs.getInt("y", 0) else dm.heightPixels - dp(260)

        lp = WindowManager.LayoutParams(
            width,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = savedX
            y = savedY
        }

        box.setOnTouchListener { _, ev ->
            if (!editMode) return@setOnTouchListener false
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    moveAnim?.cancel()
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startX = lp.x
                    startY = lp.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dm2 = resources.displayMetrics
                    val maxX = (dm2.widthPixels - lp.width).coerceAtLeast(0)
                    val maxY = (dm2.heightPixels - box.height).coerceAtLeast(0)
                    lp.x = (startX + (ev.rawX - downRawX).toInt()).coerceIn(0, maxX)
                    lp.y = (startY + (ev.rawY - downRawY).toInt()).coerceIn(0, maxY)
                    savedX = lp.x
                    savedY = lp.y
                    wm.updateViewLayout(box, lp)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    getSharedPreferences("pos", Context.MODE_PRIVATE).edit()
                        .putInt("x", savedX).putInt("y", savedY).apply()
                    true
                }
                else -> false
            }
        }

        wm.addView(box, lp)
    }

    private fun setEditMode(on: Boolean) {
        val box = root ?: return
        editMode = on
        lp.flags = if (on) {
            lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        } else {
            lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        bg.setColor(if (on) 0x80000000.toInt() else 0x30000000)
        bg.setStroke(if (on) dp(2) else 0, Color.WHITE)
        wm.updateViewLayout(box, lp)
    }

    // ---------- Teclado ----------

    private fun targetY(): Int {
        var y = savedY
        val ime = ImeState.top
        val box = root
        if (!editMode && ime > 0 && box != null) {
            val maxY = ime - box.height - dp(8)
            if (y > maxY) y = maxY
        }
        return y.coerceAtLeast(0)
    }

    private fun followKeyboard() {
        val box = root ?: return
        if (editMode || !shown) return
        val ty = targetY()
        if (ty == lp.y) return
        if (moveAnim?.isRunning == true && (moveAnim?.animatedValue as? Int) == ty) return
        moveAnim?.cancel()
        moveAnim = ValueAnimator.ofInt(lp.y, ty).apply {
            duration = 220
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                lp.y = it.animatedValue as Int
                runCatching { wm.updateViewLayout(box, lp) }
            }
            start()
        }
    }

    // ---------- Animaciones ----------

    private fun animateIn(v: View, fromY: Float, toAlpha: Float, delay: Long) {
        v.animate().cancel()
        v.alpha = 0f
        v.translationY = fromY
        v.animate()
            .alpha(toAlpha)
            .translationY(0f)
            .setStartDelay(delay)
            .setDuration(260)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    private fun showBox(r: View) {
        if (shown) return
        shown = true
        r.animate().cancel()
        r.visibility = View.VISIBLE
        r.animate().alpha(1f).setDuration(250).start()
    }

    private fun hideBox(r: View) {
        if (!shown) return
        shown = false
        r.animate().cancel()
        r.animate().alpha(0f).setDuration(250).withEndAction {
            if (!shown) r.visibility = View.GONE
        }.start()
    }

    private fun show(curIn: String, nextIn: String) {
        val r = root ?: return
        var cur = curIn
        var next = nextIn
        if (editMode && cur.isEmpty() && next.isEmpty()) {
            cur = "Arrástrame para moverme"
            next = "Usa Mover en la notificación para bloquear"
        }
        if (cur.isEmpty() && next.isEmpty()) {
            hideBox(r)
            return
        }
        showBox(r)
        if (currentView.text.toString() != cur) {
            currentView.text = cur
            animateIn(currentView, dp(12).toFloat(), 1f, 0L)
        }
        if (nextView.text.toString() != next) {
            nextView.text = next
            animateIn(nextView, dp(8).toFloat(), 0.7f, 90L)
        }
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
