package ir.persianassistant

import android.Manifest
import android.app.Activity
import android.media.projection.MediaProjectionManager
import org.json.JSONObject
import java.net.URL
import java.io.File
import javax.net.ssl.HttpsURLConnection
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.RecognitionListener
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.view.View
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.widget.*
import org.json.JSONArray
import java.util.Locale

class MainActivity : Activity() {
    private lateinit var root: LinearLayout
    private lateinit var status: TextView
    private lateinit var input: EditText
    private lateinit var history: TextView
    private lateinit var mic: Button
    private var tts: TextToSpeech? = null
    private var voiceReady = false
    private var setupVisible = true
    private var recognizer: SpeechRecognizer? = null
    private val handler = Handler(Looper.getMainLooper())
    private var listening = false
    private var listeningNow = false
    private var oneShot = false
    @Volatile private var speaking = false
    private var awake = false
    private val prefs by lazy { getSharedPreferences("assistant", MODE_PRIVATE) }
    private val messages = mutableListOf<String>()
    private val voiceRequest = 20
    private val screenRequest = 21
    private var preview: ImageView? = null
    private var endpoint: EditText? = null
    private var frameTask: Runnable? = null
    private val modelFile by lazy { File(filesDir, "persian-brain.gguf") }
    private var importingModel = false
    private var localBusy = false
    private var modelDownloadActive = false
    private var pendingPromptAfterDownload: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        loadHistory()
        tts = TextToSpeech(this) { result ->
            if (result == TextToSpeech.SUCCESS) {
                voiceReady = tts?.setLanguage(Locale.forLanguageTag("fa-IR"))?.let { it >= 0 } == true
                if (!setupVisible) status.text = if (voiceReady) "آماده" else "موتور گفتار فارسی در دسترس نیست"
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) { speaking = true }
                    override fun onDone(id: String?) { resumeVoice() }
                    @Deprecated("Platform callback")
                    override fun onError(id: String?) { resumeVoice() }
                })
            }
        }
        if (prefs.getBoolean("setup", false)) showChat() else showSetup()
    }

    private fun resumeVoice() { speaking = false; handler.post { if (listening) restartListening() } }
    private fun speakReply(reply: String) {
        if (!voiceReady) { if (listening) handler.postDelayed({ restartListening() }, 500); return }
        speaking = true
        try { recognizer?.cancel() } catch (_: Exception) {}
        listeningNow = false
        if (tts?.speak(reply, TextToSpeech.QUEUE_FLUSH, null, "reply") == TextToSpeech.ERROR) resumeVoice()
    }
    private fun surface(color: Int, radius: Float = 28f) = GradientDrawable().apply { setColor(color); cornerRadius = radius }
    private inner class Orb : View(this@MainActivity) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        init { contentDescription = "گوی فرمان صوتی"; setOnClickListener { startContinuous() } }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx=width/2f; val cy=height/2f; val t=System.currentTimeMillis()/1000f
            val radius=minOf(width,height)*0.29f
            for(i in 0..2) {
                paint.style=Paint.Style.STROKE; paint.strokeWidth=1.5f; paint.color=Color.argb(110,180+i*20,184+i*18,190+i*15)
                canvas.save(); canvas.rotate(t*(20+i*13),cx,cy)
                canvas.drawOval(cx-radius*(1.25f+i*.13f),cy-radius*(.72f+i*.13f),cx+radius*(1.25f+i*.13f),cy+radius*(.72f+i*.13f),paint)
                canvas.restore()
            }
            val pulse=if(listening) 1f+0.06f*kotlin.math.sin(t*5) else 1f
            val r=radius*pulse; paint.style=Paint.Style.FILL
            paint.shader=RadialGradient(cx-r*.25f,cy-r*.3f,r*1.5f,intArrayOf(Color.WHITE,0xffaeb2bc.toInt(),0xff292b33.toInt()),null,Shader.TileMode.CLAMP)
            canvas.drawCircle(cx,cy,r,paint); paint.shader=null
            if(isAttachedToWindow) postInvalidateDelayed(33)
        }
    }
    private fun label(s: String, size: Float = 17f) = TextView(this).apply {
        text = s; textSize = size; setTextColor(-1); gravity = Gravity.RIGHT
    }
    private fun button(s: String, action: () -> Unit) = Button(this).apply {
        text = s; setTextColor(Color.WHITE); textSize=14f; isAllCaps=false; background=surface(0xff292b33.toInt(),24f); setOnClickListener { action() }
    }
    private fun layout(): LinearLayout {
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 32, 28, 24)
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setBackgroundColor(0xff151515.toInt())
        }
        setContentView(root)
        return root
    }
    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
    private fun notificationsGranted() = Build.VERSION.SDK_INT < 33 || granted(Manifest.permission.POST_NOTIFICATIONS)

    private fun showSetup() {
        setupVisible = true
        val r = layout()
        r.addView(label("راه‌اندازی دستیار فارسی", 26f))
        r.addView(label("برای فرمان صوتی، دسترسی میکروفون لازم است. اعلان‌ها برای قابلیت‌های آینده اختیاری هستند. دسترسی صفحه فقط هنگام شروع اشتراک‌گذاری درخواست می‌شود."))
        r.addView(label("میکروفون: " + if (granted(Manifest.permission.RECORD_AUDIO)) "فعال" else "غیرفعال"))
        r.addView(button("درخواست مجوز میکروفون") {
            if (granted(Manifest.permission.RECORD_AUDIO)) showSetup()
            else requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
        })
        r.addView(label("اعلان‌ها: " + if (notificationsGranted()) "فعال" else "غیرفعال"))
        if (Build.VERSION.SDK_INT >= 33) r.addView(button("درخواست مجوز اعلان‌ها") {
            if (!notificationsGranted()) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        })
        r.addView(button("ادامه به دستیار") {
            prefs.edit().putBoolean("setup", true).apply()
            showChat()
        })
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (setupVisible) showSetup()
    }

    private fun showChat() {
        setupVisible = false
        val r = layout()
        val header=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL; gravity=Gravity.CENTER_VERTICAL }
        header.addView(label("دستیار هوشمند فارسی",25f),LinearLayout.LayoutParams(0,-2,1f))
        header.addView(button("☰") { tools() },LinearLayout.LayoutParams(90,90))
        r.addView(header)
        val orb=Orb()
        r.addView(orb,LinearLayout.LayoutParams(-1,220))
        status=label("آماده شنیدن دستور شما",15f).apply { gravity=Gravity.CENTER; setTextColor(0xffbfc3ce.toInt()) }
        r.addView(status)
        preview = ImageView(this).apply { adjustViewBounds = true }

        frameTask?.let { handler.removeCallbacks(it) }
        val updateFrame = object : Runnable {
            override fun run() { if (preview != null) { preview?.setImageBitmap(ScreenService.frame); handler.postDelayed(this, 1000) } }
        }
        frameTask = updateFrame
        handler.post(updateFrame)

        val scroll=ScrollView(this).apply { isFillViewport=true }
        history=label("").apply { setPadding(24,24,24,24); background=surface(0xff202127.toInt()); setTextIsSelectable(true) }
        scroll.addView(history)
        r.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
        input=EditText(this).apply { hint="دستور یا پرسش فارسی..."; setTextColor(Color.WHITE); setHintTextColor(0xffa0a3ad.toInt()); background=surface(0xff292b33.toInt()); setPadding(24,12,24,12) }
        r.addView(input,LinearLayout.LayoutParams(-1,100))
        val actions=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL }
        actions.addView(button("ارسال") { send() },LinearLayout.LayoutParams(0,100,1f))
        mic=button("🎙 گفتار") { listen() }
        actions.addView(mic,LinearLayout.LayoutParams(0,100,1f))
        r.addView(actions)
        refreshHistory()
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }
    private fun tools() {
        val installed = ModelManager.isInstalled(filesDir)
        val items=arrayOf(
            if (installed) "مغز آفلاین نصب شده — بررسی/دانلود مجدد" else "دانلود مغز هوشمند آفلاین (۱٫۲۸ گیگابایت)",
            "انتخاب فایل مدل GGUF از گوشی",
            "مرورگر داخلی","شروع گوش‌دادن پیوسته",
            "توقف گوش‌دادن","تنظیم سرویس هوش مصنوعی","نمایش صفحه",
            "توقف نمایش صفحه","پاک‌کردن تاریخچه","مجوزها","اشتراک متن",
            "دست مجازی: " + if (VirtualHand.isEnabled()) "فعال" else "فعال‌سازی دسترسی",
            "وضعیت مغز و فضای ذخیره‌سازی"
        )
        android.app.AlertDialog.Builder(this).setTitle("مغز و ابزارهای دستیار").setItems(items) { _, i ->
            when(i) {
                0 -> confirmBrainDownload()
                1 -> importModel()
                11 -> startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
                12 -> showBrainStatus()
                else -> oldTool(i - 2)
            }
        }.show()
    }

    private fun oldTool(i: Int) {
        when(i) {
            0 -> internalBrowser()
            1 -> startContinuous()
            2 -> stopContinuous()
            3 -> configureBrain()
            4 -> startActivityForResult(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent(),screenRequest)
            5 -> { stopService(Intent(this,ScreenService::class.java)); preview?.setImageDrawable(null) }
            6 -> { messages.clear(); saveHistory(); refreshHistory() }
            7 -> showSetup()
            8 -> share()
        }
    }

    private fun showBrainStatus() {
        val installed = ModelManager.isInstalled(filesDir)
        val model = ModelManager.modelFile(filesDir)
        val free = filesDir.usableSpace / 1_000_000_000.0
        val message = buildString {
            append(if (installed) "مغز هوشمند آفلاین نصب شده است." else "مغز هوشمند هنوز نصب نشده است.")
            append("\\nمدل: Qwen3-1.7B Q4_K_M")
            append("\\nاندازه مدل: ۱٫۲۸ گیگابایت")
            if (model.exists()) append("\\nحجم فایل فعلی: %.2f گیگابایت".format(model.length() / 1_000_000_000.0))
            append("\\nفضای آزاد پارتیشن برنامه: %.2f گیگابایت".format(free))
            append("\\nپردازش: کاملاً محلی پس از نصب مدل")
        }
        android.app.AlertDialog.Builder(this).setTitle("وضعیت مغز").setMessage(message)
            .setPositiveButton("باشه", null)
            .setNeutralButton("دانلود/نصب مغز") { _, _ -> confirmBrainDownload() }.show()
    }

    private fun confirmBrainDownload(promptAfterInstall: String? = null) {
        if (modelDownloadActive) {
            if (!promptAfterInstall.isNullOrBlank()) pendingPromptAfterDownload = promptAfterInstall
            status.text = "دانلود مغز در حال انجام است."
            return
        }
        if (localBusy || importingModel) {
            status.text = "تا پایان عملیات فعلی صبر کن."
            return
        }
        if (ModelManager.isInstalled(filesDir)) {
            status.text = "مغز هوشمند آفلاین نصب و آماده است."
            if (!promptAfterInstall.isNullOrBlank()) requestLocal(promptAfterInstall)
            return
        }
        pendingPromptAfterDownload = promptAfterInstall
        android.app.AlertDialog.Builder(this)
            .setTitle("نصب مغز هوشمند آفلاین")
            .setMessage(
                "مدل زبانی واقعی Qwen3-1.7B با حجم ۱٫۲۸ گیگابایت دریافت می‌شود.\\n\\n" +
                "پس از نصب، پاسخ‌گویی روی خود گوشی و بدون اتصال به سرویس هوش مصنوعی انجام می‌شود. " +
                "برای دانلود، اینترنت پایدار و فضای خالی کافی لازم است؛ وای‌فای پیشنهاد می‌شود. " +
                "دانلود قابل ادامه است و فایل با SHA-256 بررسی می‌شود."
            )
            .setNegativeButton("فعلاً نه", null)
            .setPositiveButton("شروع دانلود ۱٫۲۸ گیگابایتی") { _, _ -> downloadBrainModel() }
            .show()
    }

    private fun downloadBrainModel() {
        if (modelDownloadActive || localBusy || importingModel) return
        modelDownloadActive = true
        LocalBrain.unload()

        val progressText = TextView(this).apply {
            text = "در حال اتصال به مخزن رسمی مدل..."
            textSize = 14f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(20, 18, 20, 18)
        }
        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progress = 0
            setPadding(20, 8, 20, 12)
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 12, 24, 8)
            addView(progressText)
            addView(progressBar, LinearLayout.LayoutParams(-1, 64))
        }
        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle("دریافت مغز آفلاین")
            .setView(panel)
            .setNegativeButton("لغو دانلود", null)
            .create()
        dialog.setCancelable(false)
        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                ModelManager.cancel()
                progressText.text = "در حال توقف امن دانلود؛ بخش دریافت‌شده برای ادامه نگه داشته می‌شود..."
            }
        }
        dialog.show()

        Thread {
            var error: String? = null
            var installed = false
            try {
                val file = ModelManager.download(filesDir) { current, total ->
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed && dialog.isShowing) {
                            val percent = if (total > 0L) ((current * 1000L) / total).toInt().coerceIn(0, 1000) else 0
                            progressBar.progress = percent
                            progressText.text = "%d%%  •  %.2f از ۱٫۲۸ گیگابایت".format(
                                percent / 10,
                                current / 1_000_000_000.0
                            )
                        }
                    }
                }
                LocalBrain.unload()
                installed = file.isFile && ModelManager.isInstalled(filesDir)
                if (!installed) error = "مدل نصب شد اما بررسی نهایی فایل موفق نبود."
            } catch (e: Exception) {
                error = e.message ?: "دانلود مغز ناموفق بود."
            }
            runOnUiThread {
                modelDownloadActive = false
                if (!isFinishing && !isDestroyed) {
                    if (dialog.isShowing) dialog.dismiss()
                    if (installed) {
                        status.text = "مغز ۱٫۲۸ گیگابایتی نصب شد؛ آمادهٔ پاسخ‌گویی آفلاین است."
                        Toast.makeText(this, "مغز هوشمند آفلاین نصب شد.", Toast.LENGTH_LONG).show()
                        val pending = pendingPromptAfterDownload
                        pendingPromptAfterDownload = null
                        if (!pending.isNullOrBlank()) requestLocal(pending)
                    } else {
                        status.text = error ?: "دانلود کامل نشد؛ می‌توانی دوباره ادامه بدهی."
                        Toast.makeText(this, status.text, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }.start()
    }

    private fun configureBrain() {
        val field=EditText(this).apply { hint="https://..."; setText(prefs.getString("endpoint","")) }
        android.app.AlertDialog.Builder(this).setTitle("آدرس سرویس گفتگو").setView(field).setNegativeButton("لغو",null).setPositiveButton("ذخیره") { _,_ ->
            val url=field.text.toString().trim()
            if(url.isEmpty() || url.startsWith("https://")) prefs.edit().putString("endpoint",url).apply()
            else Toast.makeText(this,"فقط HTTPS مجاز است",Toast.LENGTH_SHORT).show()
        }.show()
    }

    private fun internalBrowser() {
        val web = android.webkit.WebView(this)
        val address = EditText(this).apply { hint = "آدرس HTTPS"; setSingleLine(true); setText("https://") }
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        panel.addView(address)
        panel.addView(button("برو") {
            val url = address.text.toString().trim()
            if (url.startsWith("https://", ignoreCase = true)) web.loadUrl(url)
            else Toast.makeText(this, "فقط آدرس HTTPS مجاز است", Toast.LENGTH_SHORT).show()
        })
        panel.addView(web, LinearLayout.LayoutParams(-1, 0, 1f))
        val dialog = android.app.AlertDialog.Builder(this).setTitle("مرورگر داخلی").setView(panel).setPositiveButton("بستن", null).create()
        dialog.setOnDismissListener { web.stopLoading(); web.destroy() }
        dialog.show()
    }

    private fun send() {
        val text = input.text.toString().trim()
        if (text.isEmpty()) { status.text = "ابتدا متن وارد کنید"; return }
        addMessage("شما: $text")
        input.text.clear()
        val normalized = text.replace("ي", "ی").replace("ك", "ک")
        if (normalized == "بس کن" || normalized == "توقف دست مجازی") { status.text = if (VirtualHand.stop()) "درخواست توقف ثبت شد" else "دست مجازی فعال نیست"; return }
        if (normalized.contains("بله") && (normalized.contains("پیام") || normalized.contains("بگو") || normalized.contains("بنویس"))) { handMessage(normalized); return }
        when {
            normalized in listOf("بازگشت", "برگرد", "برو عقب", "یک صفحه عقب") -> { runHandAction("back"); return }
            normalized in listOf("خانه", "صفحه اصلی گوشی", "برو خانه") -> { runHandAction("home"); return }
            normalized.contains("پایین برو") || normalized.contains("اسکرول پایین") -> { runHandAction("scroll_down"); return }
            normalized.contains("بالا برو") || normalized.contains("اسکرول بالا") -> { runHandAction("scroll_up"); return }
            normalized.startsWith("روی ") && normalized.endsWith(" بزن") -> {
                runHandAction("tap", normalized.removePrefix("روی ").removeSuffix(" بزن").trim()); return
            }
            normalized.startsWith("بنویس ") -> { runHandAction("type", normalized.removePrefix("بنویس ").trim()); return }
        }
        if (normalized.contains(" سپس ")) { runSequence(normalized); return }
        if (!normalized.startsWith("باز کن ") && !normalized.startsWith("برو به ") && !normalized.endsWith(" را باز کن") && !normalized.startsWith("توقف گوش")) { requestLocal(text); return }
        val reply = when {
            normalized.contains("توقف گوش دادن") || normalized.contains("توقف گوش‌دادن") -> { stopContinuous(); "گوش‌دادن متوقف شد" }
            normalized.startsWith("باز کن ") || normalized.startsWith("برو به ") || normalized.endsWith(" را باز کن") -> openApp(normalized)
            normalized.contains("سلام") -> "سلام! چطور می‌توانم کمک کنم؟"
            normalized.contains("ساعت") -> java.text.SimpleDateFormat("HH:mm", Locale.getDefault()).format(java.util.Date())
            normalized.contains("تاریخ") -> java.text.SimpleDateFormat("yyyy/MM/dd", Locale.forLanguageTag("fa-IR")).format(java.util.Date())
            else -> "برای پاسخ هوش مصنوعی، متن را با برنامه هوش مصنوعی به اشتراک بگذارید. پاسخ خودکار برگشتی هنوز پشتیبانی نمی‌شود."
        }
        addMessage("دستیار: $reply")
        status.text = "پاسخ محلی"
        speakReply(reply)
    }

    private fun runHandAction(action: String, value: String = "") {
        if (!VirtualHand.perform(action, value) { result ->
            if (!isFinishing && !isDestroyed) {
                status.text = result
                addMessage("دست مجازی: " + result)
                speakReply(result)
            }
        }) {
            status.text = "برای کنترل صفحه، دست مجازی را در تنظیمات دسترس‌پذیری فعال کن."
            startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
    }

    private fun handMessage(command: String) {
        val normalized = command.replace('ي', 'ی').replace('ك', 'ک').trim()
            .removePrefix("برو ").trim()
        val patterns = listOf(
            Regex("""^(?:به|برای)\s+(.+?)\s+(?:در|توی)\s+بله\s+(?:بگو|بنویس|پیام\s+بده|پیام\s+بفرست)\s*[:،]?\s*(.+)$"""),
            Regex("""^(?:به|برای)\s+(.+?)\s+در\s+بله\s+(?:بگو|پیام\s+بده)\s*[:،]?\s*(.+)$""")
        )
        val match = patterns.firstNotNullOfOrNull { it.find(normalized) }
        if (match == null) {
            status.text = "نام مخاطب یا متن پیام مشخص نیست. مثال: برو به علی در بله پیام بده: سلام"
            return
        }
        val person = match.groupValues[1].trim().trim('«', '»', '"')
        val body = match.groupValues[2].trim().trim('«', '»', '"')
        if (person.isBlank() || body.isBlank()) {
            status.text = "نام مخاطب و متن پیام را کامل بگو."
            return
        }
        status.text = "بله باز می‌شود؛ دست مجازی مخاطب را خودکار جست‌وجو می‌کند..."
        if (!VirtualHand.message(person, body) { result ->
            prefs.edit().putString("pending_hand_result", result).apply()
            if (!isFinishing && !isDestroyed) {
                status.text = result
                addMessage("دست مجازی: " + result)
                prefs.edit().remove("pending_hand_result").apply()
                if (result.startsWith("مخاطب «") || result.startsWith("پیام آماده بازبینی است")) {
                    android.app.AlertDialog.Builder(this)
                        .setTitle("بازبینی پیش از ارسال")
                        .setMessage(result + "\n\nتوجه: نام مخاطب به‌صورت خودکار جست‌وجو و انتخاب شده است؛ نام نمایش‌داده‌شده و متن پیام را یک بار بررسی کن و فقط در صورت درست بودن تأیید کن.")
                        .setNegativeButton("لغو؛ ارسال نشود") { _, _ -> VirtualHand.stop() }
                        .setPositiveButton("مخاطب و متن درست است؛ ارسال شود") { _, _ ->
                            if (VirtualHand.confirm()) {
                                status.text = "در حال ارسال و بررسی نتیجه..."
                                finish()
                            } else status.text = "مرحله تأیید دیگر فعال نیست."
                        }
                        .setOnCancelListener { VirtualHand.stop() }
                        .show()
                }
            } else {
                try {
                    startActivity(Intent(this, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    })
                } catch (_: Exception) {}
            }
        }) {
            status.text = "ابتدا دست مجازی را در تنظیمات دسترس‌پذیری فعال کن."
            startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
    }

    private fun runSequence(command: String) {
        val steps = command.split(" سپس ").map { it.trim() }.filter { it.isNotEmpty() }.take(5)
        if (steps.isEmpty()) { status.text = "فرمانی وجود ندارد"; return }
        steps.forEachIndexed { i, step ->
            handler.postDelayed({
                val result = if (step.contains("باز کن")) openApp(step) else "این مرحله پشتیبانی نمی‌شود"
                addMessage("مرحله " + (i + 1) + ": " + result)
            }, i * 1500L)
        }
    }
    private fun importModel() {
        if (importingModel || localBusy || modelDownloadActive) { status.text = "مغز در حال کار است"; return }
        try {
            startActivityForResult(
                Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    type = "*/*"
                    addCategory(Intent.CATEGORY_OPENABLE)
                },
                77
            )
        } catch (_: Exception) { status.text = "انتخاب فایل در دسترس نیست" }
    }
    private fun requestLocal(text: String) {
        if (importingModel || localBusy || modelDownloadActive) {
            status.text = "لطفاً تا پایان عملیات مغز صبر کن."
            return
        }
        if (!ModelManager.isInstalled(filesDir)) {
            confirmBrainDownload(text)
            return
        }
        val memoryInfo = android.app.ActivityManager.MemoryInfo()
        (getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager).getMemoryInfo(memoryInfo)
        if (memoryInfo.availMem < 450L * 1024L * 1024L) {
            status.text = "RAM آزاد گوشی کم است؛ برنامه‌های اضافی را ببند و دوباره تلاش کن."
            return
        }
        localBusy = true
        status.text = "مغز محلی در حال تحلیل درخواست است..."
        val context = messages.dropLast(1).takeLast(8).joinToString("\n").takeLast(2800)
        Thread {
            val reply = try {
                LocalBrain.reply(modelFile, context, text)
            } catch (e: Throwable) {
                ""
            }
            runOnUiThread {
                localBusy = false
                if (!isFinishing && !isDestroyed) {
                    if (reply.isBlank()) {
                        status.text = "پاسخ ساخته نشد. فضای RAM را آزاد کن یا بررسی کن فایل مغز کامل نصب شده باشد."
                    } else {
                        addMessage("دستیار: " + reply)
                        status.text = "پاسخ با مغز هوشمند محلی ساخته شد"
                        speakReply(reply)
                    }
                }
            }
        }.start()
    }

    private fun requestReply(text: String) {
        val address = prefs.getString("endpoint", "").orEmpty()
        status.text = "در انتظار پاسخ سرویس"
        Thread {
            var conn: HttpsURLConnection? = null
            try {
                conn = URL(address).openConnection() as HttpsURLConnection
                conn.requestMethod = "POST"
                conn.connectTimeout = 15000; conn.readTimeout = 30000
                conn.setRequestProperty("Content-Type", "application/json")
                conn.doOutput = true
                val context = messages.dropLast(1).takeLast(12).joinToString("\n").takeLast(8000)
                val instruction = "تو دستیار فارسی هستی. به فارسی طبیعی پاسخ بده، در صورت ندانستن صادق باش. تاریخچه فقط زمینه است.\\n" + context + "\\nکاربر: " + text
                conn.outputStream.bufferedWriter().use { it.write(JSONObject().put("message", instruction).toString()) }
                if (conn.responseCode !in 200..299) throw IllegalStateException("HTTP " + conn.responseCode)
                val reply = JSONObject(conn.inputStream.bufferedReader().use { it.readText() }).optString("reply").take(10000)
                if (reply.isBlank()) throw IllegalStateException("پاسخ خالی")
                runOnUiThread { if (!isFinishing) { addMessage("دستیار: " + reply); status.text = "پاسخ سرویس"; speakReply(reply) } }
            } catch (e: Exception) {
                runOnUiThread { if (!isFinishing) status.text = "خطای سرویس: " + (e.message ?: "نامشخص") }
            } finally { conn?.disconnect() }
        }.start()
    }

    private fun listen() {
        if (listening) { status.text = "گوش‌دادن پیوسته فعال است"; return }
        oneShot = true
        startContinuous()
    }

    @Deprecated("Platform recognition activity result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 77 && resultCode == RESULT_OK && data?.data != null) {
            if (importingModel || localBusy) return
            importingModel = true; status.text = "در حال نصب و بررسی مغز..."
            val uri = data.data!!
            Thread {
                val temp = File(filesDir, "brain-install.tmp")
                val error = try {
                    var count = 0L
                    contentResolver.openInputStream(uri)!!.use { source -> temp.outputStream().use { dest ->
                        val buffer = ByteArray(1024 * 1024)
                        while (true) { val n = source.read(buffer); if (n < 0) break; count += n; require(count <= 8_000_000_000L); dest.write(buffer,0,n) }
                    } }
                    require(count == ModelManager.MODEL_BYTES) { "اندازه فایل با مدل رسمی ۱٫۲۸ گیگابایتی برابر نیست" }
                    require(ModelManager.validate(temp, true)) { "فایل مدل معتبر نیست یا SHA-256 آن با نسخه رسمی تطابق ندارد" }
                    LocalBrain.unload()
                    if (modelFile.exists()) check(modelFile.delete()) { "حذف مدل قبلی ممکن نشد" }
                    if (!temp.renameTo(modelFile)) {
                        temp.copyTo(modelFile, overwrite = true)
                        temp.delete()
                    }
                    null
                } catch (e: Exception) { temp.delete(); e.message ?: "خطای نصب" }
                runOnUiThread { importingModel = false; if (!isFinishing && !isDestroyed) status.text = error ?: "مغز آفلاین نصب شد" }
            }.start()
        }
        if (requestCode == screenRequest && resultCode == RESULT_OK && data != null) {
            try { startForegroundService(Intent(this, ScreenService::class.java).putExtra("data", data)); status.text = "نمایش صفحه در حال شروع" }
            catch (_: Exception) { status.text = "شروع نمایش صفحه ممکن نشد" }
        }
        if (requestCode == voiceRequest) {
            val result = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (resultCode == RESULT_OK && !result.isNullOrBlank()) {
                input.setText(result); send()
            } else status.text = "گفتار دریافت نشد؛ دوباره تلاش کنید"
        }
    }

    private fun share() {
        val text = input.text.toString().trim().ifEmpty {
            messages.lastOrNull { it.startsWith("شما:") }?.removePrefix("شما:")?.trim().orEmpty()
        }
        if (text.isEmpty()) { status.text = "متنی برای ارسال وجود ندارد"; return }
        val intent = Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, text) }
        try { startActivity(Intent.createChooser(intent, "انتخاب برنامه هوش مصنوعی")) }
        catch (e: Exception) { status.text = "برنامه اشتراک‌گذاری پیدا نشد" }
    }

    private fun openApp(command: String): String {
        val aliases = mapOf(
            "بله" to "ir.nasim",
            "تلگرام" to "org.telegram.messenger",
            "واتساپ" to "com.whatsapp",
            "شاد" to "ir.medu.shad",
            "کروم" to "com.android.chrome",
            "یوتیوب" to "com.google.android.youtube",
            "تنظیمات" to "com.android.settings",
            "دوربین" to "com.android.camera2"
        )
        val target = command.replace("را باز کن", "")
            .removePrefix("باز کن").removePrefix("برو به").trim()
            .replace('ي', 'ی').replace('ك', 'ک')
        if (target.isBlank()) return "نام برنامه مشخص نیست."
        val alias = aliases.entries.firstOrNull { target.contains(it.key) }
        val packageName = alias?.value
        val launch = try {
            if (packageName != null) packageManager.getLaunchIntentForPackage(packageName)
            else {
                val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                val candidates = packageManager.queryIntentActivities(launcher, 0)
                val match = candidates.firstOrNull {
                    it.loadLabel(packageManager).toString().trim().equals(target, ignoreCase = true)
                } ?: candidates.firstOrNull {
                    it.loadLabel(packageManager).toString().contains(target, ignoreCase = true)
                }
                match?.let {
                    Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                        .setClassName(it.activityInfo.packageName, it.activityInfo.name)
                }
            }
        } catch (_: Exception) { null }
        if (launch == null) return "برنامه «$target» نصب نیست یا در فهرست برنامه‌های قابل اجرا پیدا نشد."
        return try {
            startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            "برنامه «$target» باز شد."
        } catch (_: Exception) { "بازکردن برنامه «$target» ممکن نشد." }
    }

    private fun startContinuous() {
        if (!granted(Manifest.permission.RECORD_AUDIO)) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 3); return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            status.text = "تشخیص گفتار روی این دستگاه در دسترس نیست"; return
        }
        if (listening) return
        listening = true; awake = false
        status.text = "گوش‌دادن فعال؛ بگویید «دستیار»"
        recognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() { listeningNow = false }
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
                override fun onError(error: Int) {
                    listeningNow = false
                    if (oneShot) { oneShot = false; stopContinuous(); status.text = "گفتار دریافت نشد؛ دوباره تلاش کنید" }
                    else if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS || error == SpeechRecognizer.ERROR_CLIENT) { stopContinuous(); status.text = "گوش‌دادن متوقف شد؛ مجوز یا سرویس را بررسی کنید" }
                    else if (listening) handler.postDelayed({ restartListening() }, if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 2500 else 1200)
                }
                override fun onResults(results: Bundle?) {
                    listeningNow = false
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                    if (oneShot) {
                        oneShot = false; stopContinuous()
                        if (text.isNotBlank()) { input.setText(text); send() } else status.text = "گفتار دریافت نشد"
                    } else {
                        if (text.isNotBlank()) handleContinuous(text)
                        if (listening) handler.postDelayed({ restartListening() }, 4500)
                    }
                }
            })
        }
        restartListening()
    }
    private fun handleContinuous(text: String) {
        if (!awake) {
            if (text.contains("دستیار")) {
                val command = text.substringAfter("دستیار").trim()
                if (command.isNotEmpty()) { input.setText(command); send() }
                else { awake = true; status.text = "فرمان بعدی را بگویید" }
            }
        } else {
            awake = false; input.setText(text); send()
        }
    }
    private fun restartListening() {
        if (!listening || listeningNow || speaking) return
        try {
            listeningNow = true
            recognizer?.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "fa-IR")
            })
        } catch (_: Exception) {
            listeningNow = false; status.text = "گوش‌دادن متوقف شد؛ دوباره شروع کنید"; listening = false
        }
    }
    private fun stopContinuous() {
        listening = false; listeningNow = false; awake = false; oneShot = false
        
        try { recognizer?.cancel(); recognizer?.destroy() } catch (_: Exception) {}
        recognizer = null
        if (::status.isInitialized) status.text = "گوش‌دادن متوقف شد"
    }

    private fun addMessage(s: String) {
        messages.add(s)
        while (messages.size > 60) messages.removeAt(0)
        saveHistory(); refreshHistory()
    }
    private fun refreshHistory() { if (::history.isInitialized) history.text = messages.joinToString("\n\n") }
    private fun saveHistory() {
        val a = JSONArray()
        messages.forEach { a.put(it) }
        prefs.edit().putString("history", a.toString()).apply()
    }
    private fun loadHistory() {
        try {
            val a = JSONArray(prefs.getString("history", "[]"))
            for (i in 0 until a.length()) messages.add(a.getString(i))
        } catch (_: Exception) { messages.clear() }
    }
    override fun onDestroy() {
        preview = null; stopService(Intent(this, ScreenService::class.java)); stopContinuous(); tts?.stop(); tts?.shutdown(); super.onDestroy()
    }
}
