package com.debelu.ytoverlay

import android.app.*
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.view.*
import android.widget.*
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.regex.Pattern

class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val sharedText = if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            intent.getStringExtra(Intent.EXTRA_TEXT)
        } else null

        if (sharedText != null && Settings.canDrawOverlays(this)) {
            startOverlayWithUrl(sharedText)
            finish()
            return
        }

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 80, 48, 48)
            setBackgroundColor(0xFF0B0F0E.toInt())
        }
        val title = TextView(this).apply {
            text = "زیرنویس‌یار شناور یوتیوب"
            textSize = 20f
            setTextColor(0xFF10B981.toInt())
            setPadding(0, 0, 0, 24)
        }
        val permBtn = Button(this).apply {
            text = "۱. فعال‌سازی مجوز نمایش روی برنامه‌ها"
            setBackgroundColor(0xFF1F2937.toInt())
            setTextColor(0xFFFFFFFF.toInt())
            setOnClickListener {
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                } else {
                    Toast.makeText(this@MainActivity, "مجوز فعال است!", Toast.LENGTH_SHORT).show()
                }
            }
        }
        val urlInput = EditText(this).apply {
            hint = "لینک ویدئوی یوتیوب را بچسبانید..."
            setText(sharedText ?: "")
            setTextColor(0xFFFFFFFF.toInt())
            setHintTextColor(0xFF6B7280.toInt())
        }
        val startBtn = Button(this).apply {
            text = "۲. اجرای پنجره شناور"
            setBackgroundColor(0xFF10B981.toInt())
            setTextColor(0xFF000000.toInt())
            setOnClickListener {
                val url = urlInput.text.toString().trim()
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    Toast.makeText(this@MainActivity, "ابتدا مجوز مرحله ۱ را فعال کنید", Toast.LENGTH_SHORT).show()
                } else if (url.isNotEmpty()) {
                    startOverlayWithUrl(url)
                    finish()
                }
            }
        }
        layout.addView(title); layout.addView(permBtn); layout.addView(urlInput); layout.addView(startBtn)
        setContentView(layout)
    }

    private fun startOverlayWithUrl(url: String) {
        val i = Intent(this, OverlayService::class.java).apply { putExtra("YOUTUBE_URL", url) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i) else startService(i)
    }
}

data class SubLine(val startMs: Long, val endMs: Long, val textFa: String)

class OverlayService : Service() {
    private lateinit var windowManager: WindowManager
    private lateinit var overlayView: LinearLayout
    private lateinit var subTextView: TextView
    private lateinit var statusTextView: TextView
    private lateinit var playPauseBtn: Button

    private val client = OkHttpClient()
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val uiHandler = Handler(Looper.getMainLooper())
    private var subtitles: List<SubLine> = emptyList()
    private var currentTimeMs: Long = 0L
    private var isPlaying: Boolean = false
    private var lastTickTime: Long = 0L

    private val ticker = object : Runnable {
        override fun run() {
            if (isPlaying) {
                val now = System.currentTimeMillis()
                currentTimeMs += (now - lastTickTime)
                lastTickTime = now
                updateSubtitleUI()
            }
            uiHandler.postDelayed(this, 150)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel("yt_overlay", "زیرنویس‌یار", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
            val n = Notification.Builder(this, "yt_overlay").setContentTitle("زیرنویس‌یار فعال است").setSmallIcon(android.R.drawable.ic_media_play).build()
            startForeground(101, n)
        }
        setupOverlayWindow()
        uiHandler.post(ticker)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val url = intent?.getStringExtra("YOUTUBE_URL") ?: return START_NOT_STICKY
        val videoId = Pattern.compile("(?:v=|youtu\\.be/|shorts/)([a-zA-Z0-9_-]{11})").matcher(url).let {
            if (it.find()) it.group(1) else null
        }
        if (videoId == null) { subTextView.text = "لینک یوتیوب معتبر نیست."; return START_NOT_STICKY }

        isPlaying = false; currentTimeMs = 0L
        subTextView.text = "در حال دریافت و ترجمه زیرنویس..."

        serviceScope.launch {
            val loaded = fetchAndTranslateSubtitles(videoId)
            withContext(Dispatchers.Main) {
                if (loaded.isEmpty()) subTextView.text = "زیرنویسی پیدا نشد."
                else { subtitles = loaded; subTextView.text = "آماده! هم‌زمان با ویدئو ▶ را بزنید." }
            }
        }
        return START_NOT_STICKY
    }

    private fun setupOverlayWindow() {
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val flag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        val params = WindowManager.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT, flag, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; y = 220
        }
        overlayView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply { setColor(0xE60B0F0E.toInt()); cornerRadius = 28f; setStroke(3, 0xFF10B981.toInt()) }
            setPadding(28, 20, 28, 20)
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        statusTextView = TextView(this).apply { text = "⠿ 00:00"; setTextColor(0xFF10B981.toInt()); textSize = 12f; layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f) }
        val backBtn = miniBtn("-0.5s") { currentTimeMs = (currentTimeMs - 500).coerceAtLeast(0L); updateSubtitleUI() }
        playPauseBtn = miniBtn("▶") { isPlaying = !isPlaying; playPauseBtn.text = if (isPlaying) "⏸" else "▶"; if (isPlaying) lastTickTime = System.currentTimeMillis() }
        val fwdBtn = miniBtn("+0.5s") { currentTimeMs += 500; updateSubtitleUI() }
        val closeBtn = miniBtn("✕") { stopSelf() }

        row.addView(statusTextView); row.addView(backBtn); row.addView(playPauseBtn); row.addView(fwdBtn); row.addView(closeBtn)
        subTextView = TextView(this).apply { text = "در انتظار..."; setTextColor(0xFFFFFFFF.toInt()); textSize = 16f; gravity = Gravity.CENTER; setPadding(0, 14, 0, 6) }
        overlayView.addView(row); overlayView.addView(subTextView)

        overlayView.setOnTouchListener(object : View.OnTouchListener {
            var initY = 0; var touchY = 0f
            override fun onTouch(v: View?, e: MotionEvent): Boolean {
                if (e.action == MotionEvent.ACTION_DOWN) { initY = params.y; touchY = e.rawY; return true }
                if (e.action == MotionEvent.ACTION_MOVE) { params.y = initY + (e.rawY - touchY).toInt(); windowManager.updateViewLayout(overlayView, params); return true }
                return false
            }
        })
        windowManager.addView(overlayView, params)
    }

    private fun miniBtn(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label; textSize = 11f; setTextColor(0xFFFFFFFF.toInt()); setBackgroundColor(0xFF1F2937.toInt())
        setPadding(16, 4, 16, 4); layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, 84).apply { setMargins(6, 0, 6, 0) }
        setOnClickListener { onClick() }
    }

    private fun updateSubtitleUI() {
        val sec = currentTimeMs / 1000
        statusTextView.text = String.format("⠿ %02d:%02d", sec / 60, sec % 60)
        subtitles.find { currentTimeMs in it.startMs..it.endMs }?.let { subTextView.text = it.textFa }
    }

    private fun fetchAndTranslateSubtitles(videoId: String): List<SubLine> = try {
        val html = client.newCall(Request.Builder().url("https://www.youtube.com/watch?v=$videoId").header("User-Agent", "Mozilla/5.0").build()).execute().body?.string() ?: return emptyList()
        val idx = html.indexOf("\"captionTracks\":")
        if (idx == -1) return emptyList()
        val arr = JSONArray(html.substring(html.indexOf("[", idx), html.indexOf("]", idx) + 1))
        if (arr.length() == 0) return emptyList()
        val subJson = client.newCall(Request.Builder().url(arr.getJSONObject(0).getString("baseUrl") + "&fmt=json3").build()).execute().body?.string() ?: return emptyList()
        val events = JSONObject(subJson).getJSONArray("events")
        val raw = mutableListOf<Triple<Long, Long, String>>()
        for (i in 0 until events.length()) {
            val ev = events.getJSONObject(i)
            if (!ev.has("segs")) continue
            val st = ev.optLong("tStartMs", 0L); val dur = ev.optLong("dDurationMs", 2500L)
            val segs = ev.getJSONArray("segs"); val sb = StringBuilder()
            for (j in 0 until segs.length()) sb.append(segs.getJSONObject(j).optString("utf8", ""))
            val txt = sb.toString().replace("\n", " ").trim()
            if (txt.isNotEmpty()) raw.add(Triple(st, st + dur, txt))
        }
        val res = mutableListOf<SubLine>()
        for (chunk in raw.chunked(15)) {
            val tr = translateToFa(chunk.joinToString("\n") { it.third }).split("\n")
            chunk.forEachIndexed { i, it -> res.add(SubLine(it.first, it.second, tr.getOrElse(i) { it.third })) }
        }
        res
    } catch (e: Exception) { emptyList() }

    private fun translateToFa(text: String): String = try {
        val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=fa&dt=t&q=${URLEncoder.encode(text, "UTF-8")}"
        val arr = JSONArray(client.newCall(Request.Builder().url(url).build()).execute().body?.string() ?: return text).getJSONArray(0)
        buildString { for (i in 0 until arr.length()) append(arr.getJSONArray(i).getString(0)) }
    } catch (e: Exception) { text }

    override fun onDestroy() {
        super.onDestroy(); uiHandler.removeCallbacks(ticker); serviceScope.cancel()
        if (::overlayView.isInitialized) windowManager.removeView(overlayView)
    }
}
