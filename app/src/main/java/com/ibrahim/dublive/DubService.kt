package com.ibrahim.dublive

import android.annotation.SuppressLint
import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.media.*
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import android.util.Base64
import android.view.*
import android.widget.TextView
import okhttp3.*
import okio.ByteString
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class DubService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val client = OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).build()
    private val player = Executors.newSingleThreadExecutor()
    @Volatile private var running = false
    @Volatile private var ready = false
    @Volatile private var socket: WebSocket? = null
    private var projection: MediaProjection? = null
    private var recorder: AudioRecord? = null
    private var track: AudioTrack? = null
    private var overlay: TextView? = null
    private var line = ""
    private var mode = "both"
    @Volatile private var gotText = false
    @Volatile private var paused = false
    private var hidden = false
    private var controls: View? = null
    private var retries = 0
    private var free: FreeEngine? = null

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (running) return START_NOT_STICKY
        @Suppress("DEPRECATION")
        val data = intent?.getParcelableExtra<Intent>("data") ?: run { stopSelf(); return START_NOT_STICKY }
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("dub", "DubLive", NotificationManager.IMPORTANCE_LOW))
        val note = Notification.Builder(this, "dub").setContentTitle("الترجمة تعمل")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now).build()
        startForeground(1, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        try {
            val p = getSystemService(MediaProjectionManager::class.java)
                .getMediaProjection(intent.getIntExtra("code", 0), data)!!
            p.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() = stopSelf()
            }, main)
            projection = p
            running = true
            mode = getSharedPreferences("cfg", MODE_PRIVATE).getString("mode", "both")!!
            showOverlay()
            val cfg = getSharedPreferences("cfg", MODE_PRIVATE)
            if (cfg.getBoolean("free", false)) {
                free = FreeEngine(this, cfg.getString("lang", "en")!!, mode != "sub",
                    Corrector.config(cfg),
                    onStatus = { show(it) }, onText = { subtitle(it) },
                    onReady = { ready = true; show("جاهز، شغّل الفيلم") }).also { it.prepare() }
            } else {
                createPlayer()
                connect()
            }
            capture(p)
        } catch (e: Exception) {
            android.widget.Toast.makeText(this, "تعذر البدء: ${e.message}", 1).show()
            stopSelf()
        }
        return START_NOT_STICKY
    }

    @SuppressLint("MissingPermission")
    private fun capture(p: MediaProjection) {
        val config = AudioPlaybackCaptureConfiguration.Builder(p)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build()
        val format = AudioFormat.Builder().setSampleRate(16000)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO).build()
        val r = AudioRecord.Builder().setAudioFormat(format).setBufferSizeInBytes(32000)
            .setAudioPlaybackCaptureConfig(config).build()
        recorder = r
        r.startRecording()
        thread {
            val buf = ByteArray(3200) // 100ms
            var lastSound = SystemClock.elapsedRealtime()
            var state = 0 // 1 صمت، 2 صوت
            while (running) {
                val n = r.read(buf, 0, buf.size)
                if (n < 0) break
                // تشخيص حتى ظهور أول ترجمة
                if (ready && !paused && !gotText) {
                    val now = SystemClock.elapsedRealtime()
                    var loud = false
                    for (i in 1 until n step 2) if (Math.abs(buf[i].toInt()) > 1) { loud = true; break }
                    if (loud) lastSound = now
                    val next = if (loud) 2 else if (now - lastSound > 5000) 1 else state
                    if (next != state) {
                        state = next
                        main.post {
                            if (running && !gotText) show(if (next == 2) "يصل الصوت، أتعرف على الكلام…"
                                else "لا يصل صوت من الفيديو، قد يمنع التطبيق التقاطه")
                        }
                    }
                }
                if (n > 0 && ready && !paused && free != null) free?.feed(buf, n)
                else if (n > 0 && ready && !paused) {
                    val audio = JSONObject().put("data", Base64.encodeToString(buf, 0, n, Base64.NO_WRAP))
                        .put("mimeType", "audio/pcm;rate=16000")
                    socket?.send(JSONObject().put("realtimeInput", JSONObject().put("audio", audio)).toString())
                }
            }
            r.release()
        }
    }

    // USAGE_ASSISTANT: الدبلجة لا تُلتقط مرة أخرى
    private fun createPlayer() {
        track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(24000)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(48000).build().apply { play() }
    }

    private fun connect() {
        val key = getSharedPreferences("cfg", MODE_PRIVATE).getString("key", "")!!
        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage" +
            ".v1beta.GenerativeService.BidiGenerateContent"
        val request = Request.Builder().url(url).header("x-goog-api-key", key).build()
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val gen = JSONObject("""{"responseModalities":["AUDIO"],
                    "translationConfig":{"targetLanguageCode":"ar","echoTargetLanguage":false}}""")
                webSocket.send(JSONObject().put("setup", JSONObject()
                    .put("model", "models/gemini-3.5-live-translate-preview")
                    .put("generationConfig", gen)
                    .put("outputAudioTranscription", JSONObject())).toString())
            }
            override fun onMessage(webSocket: WebSocket, text: String) = handle(text)
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = handle(bytes.utf8())
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null); retry(reason)
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
                retry(t.message ?: "خطأ في الاتصال")
        })
    }

    private fun retry(reason: String) {
        ready = false
        main.post {
            if (!running) return@post
            if (retries++ < 5) {
                show("إعادة الاتصال…")
                main.postDelayed({ if (running) connect() }, 2000)
            } else show("توقف الاتصال: $reason")
        }
    }

    private fun handle(text: String) {
        val msg = JSONObject(text)
        if (msg.has("setupComplete")) {
            ready = true
            main.post { retries = 0; show("جاهز، شغّل الفيلم") }
        }
        if (paused) return
        val content = msg.optJSONObject("serverContent") ?: return
        content.optJSONObject("outputTranscription")?.optString("text")?.let {
            main.post { line = (line + it).takeLast(120); subtitle(line) }
        }
        val parts = content.optJSONObject("modelTurn")?.optJSONArray("parts") ?: return
        if (mode == "sub") return
        for (i in 0 until parts.length()) {
            val b64 = parts.getJSONObject(i).optJSONObject("inlineData")?.optString("data") ?: continue
            val pcm = Base64.decode(b64, Base64.DEFAULT)
            if (running) player.execute { if (running) track?.write(pcm, 0, pcm.size) }
        }
    }

    private fun applyStyle(view: TextView) {
        val cfg = getSharedPreferences("cfg", MODE_PRIVATE)
        view.textSize = cfg.getFloat("size", 18f)
        view.setTextColor(cfg.getInt("color", Color.WHITE))
        view.setBackgroundColor(Color.argb((cfg.getFloat("alpha", 0.7f) * 255).toInt(), 0, 0, 0))
    }

    private fun show(s: String) {
        overlay?.let {
            applyStyle(it)
            it.text = s
            it.visibility = if (hidden) View.GONE else View.VISIBLE
        }
    }

    private fun subtitle(s: String) {
        if (paused) return
        gotText = true
        if (mode == "dub") overlay?.visibility = View.GONE else show(s)
    }

    private fun togglePause() {
        paused = !paused
        free?.paused = paused
        if (paused) {
            player.execute { runCatching { track?.pause(); track?.flush(); track?.play() } }
            line = ""
            show("متوقف مؤقتاً")
        } else show("جارٍ الاستماع…")
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showControls() {
        val wm = getSystemService(WindowManager::class.java)
        fun button(label: String) = TextView(this).apply {
            text = label; textSize = 15f; gravity = Gravity.CENTER
            setTextColor(Color.WHITE); setBackgroundColor(0xCC333333.toInt()); setPadding(28, 22, 28, 22)
        }
        val main = button("☰")
        val pause = button("إيقاف مؤقت")
        val hide = button("إخفاء")
        val panel = android.widget.LinearLayout(this).apply { addView(main); addView(pause); addView(hide) }
        pause.visibility = View.GONE; hide.visibility = View.GONE
        val lp = WindowManager.LayoutParams(-2, -2, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT)
        lp.gravity = Gravity.TOP or Gravity.LEFT; lp.x = 0; lp.y = 200
        var downX = 0f; var downY = 0f; var baseX = 0; var baseY = 0; var moved = false
        main.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; baseX = lp.x; baseY = lp.y; moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - downX).toInt(); val dy = (e.rawY - downY).toInt()
                    if (moved || Math.abs(dx) > 16 || Math.abs(dy) > 16) {
                        moved = true; lp.x = baseX + dx; lp.y = baseY + dy
                        wm.updateViewLayout(panel, lp)
                    }
                }
                MotionEvent.ACTION_UP -> if (!moved) {
                    val v = if (pause.visibility == View.GONE) View.VISIBLE else View.GONE
                    pause.visibility = v; hide.visibility = v
                }
            }
            true
        }
        pause.setOnClickListener {
            togglePause()
            pause.text = if (paused) "متابعة" else "إيقاف مؤقت"
        }
        hide.setOnClickListener {
            hidden = !hidden
            hide.text = if (hidden) "إظهار" else "إخفاء"
            overlay?.visibility = if (hidden || mode == "dub") View.GONE else View.VISIBLE
        }
        wm.addView(panel, lp)
        controls = panel
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showOverlay() {
        val wm = getSystemService(WindowManager::class.java)
        val view = TextView(this).apply {
            text = "جارٍ الاتصال…"; textSize = 18f; gravity = Gravity.CENTER; maxLines = 4
            textDirection = View.TEXT_DIRECTION_RTL
            setTextColor(Color.WHITE); setBackgroundColor(0xB0000000.toInt()); setPadding(24, 12, 24, 12)
        }
        val lp = WindowManager.LayoutParams(-1, -2, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT)
        lp.gravity = Gravity.BOTTOM; lp.y = 120
        var startY = 0f; var baseY = 0
        view.setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_DOWN) { startY = e.rawY; baseY = lp.y }
            if (e.action == MotionEvent.ACTION_MOVE) {
                lp.y = baseY + (startY - e.rawY).toInt(); wm.updateViewLayout(view, lp)
            }
            true
        }
        wm.addView(view, lp)
        overlay = view
        applyStyle(view)
        showControls()
    }

    override fun onDestroy() {
        running = false; ready = false
        main.removeCallbacksAndMessages(null)
        socket?.cancel()
        runCatching { recorder?.stop() }
        projection?.stop()
        free?.close()
        runCatching { track?.pause(); track?.flush() }
        player.execute { track?.release() }
        player.shutdown()
        overlay?.let { getSystemService(WindowManager::class.java).removeView(it) }
        overlay = null
        controls?.let { getSystemService(WindowManager::class.java).removeView(it) }
        controls = null
        super.onDestroy()
    }
}
