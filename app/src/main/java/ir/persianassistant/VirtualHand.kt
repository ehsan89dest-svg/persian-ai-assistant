package ir.persianassistant

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class VirtualHand : AccessibilityService() {
    companion object {
        @Volatile var instance: VirtualHand? = null
        private val main = Handler(Looper.getMainLooper())
        fun message(name: String, body: String, callback: (String) -> Unit): Boolean {
            val service = instance ?: return false
            main.post { service.start(name, body, callback) }
            return true
        }
        fun confirm(): Boolean {
            val service = instance ?: return false
            main.post { service.approved = true; service.attemptSend() }
            return true
        }
        fun stop(): Boolean {
            val service = instance ?: return false
            main.post { service.finish("عملیات متوقف شد.") }
            return true
        }
    }
    private val handler = Handler(Looper.getMainLooper())
    private var generation = 0
    private var name = ""
    private var body = ""
    private var callback: ((String) -> Unit)? = null
    private var approved = false
    private var deadline = 0L
    private var baseline = 0

    override fun onServiceConnected() { instance = this }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() { finish("سرویس متوقف شد.") }
    override fun onDestroy() { if (instance === this) instance = null; finish("سرویس قطع شد."); super.onDestroy() }

    private fun start(person: String, text: String, cb: (String) -> Unit) {
        if (callback != null) { cb("یک عملیات دیگر فعال است."); return }
        if (person.isBlank() || text.isBlank()) { cb("نام مخاطب یا متن خالی است."); return }
        name = person; body = text; callback = cb; approved = false; generation++
        val launch = packageManager.getLaunchIntentForPackage("ir.nasim")
        if (launch == null) { finish("برنامه بله با شناسه ir.nasim پیدا نشد؛ بسته نصب‌شده را بررسی کنید."); return }
        try { startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        catch (_: Exception) { finish("باز کردن بله ممکن نشد."); return }
        waitFor("جست‌وجوی بله پیدا نشد.", {
            if (!inBale()) return@waitFor false
            val search = find(listOf("جستجو", "جست‌وجو", "search")) { it.isClickable || it.isEditable }
            if (search != null && search.isEditable) setText(search, name)
            else if (search != null) click(search) else false
        }) {
            waitFor("فیلد جست‌وجو پیدا نشد.", {
                inBale() && find(listOf("جستجو", "جست‌وجو", "search")) { it.isEditable }?.let { setText(it, name) } == true
            }) {
                waitFor("مخاطب با نام دقیق پیدا نشد.", {
                    if (!inBale()) return@waitFor false
                    val exact = find(listOf(name)) { normalize(it.text?.toString().orEmpty()) == normalize(name) }
                    exact?.let { click(it) } == true
                }) {
                    waitFor("کادر پیام پیدا نشد.", {
                        inBale() && find(emptyList()) { it.isEditable }?.let { setText(it, body) } == true
                    }) {
                        deadline = SystemClock.elapsedRealtime() + 60000
                        handler.postDelayed({ if (!approved) finish("زمان تأیید تمام شد؛ پیامی ارسال نشد.") }, 60000)
                        cb("پیام برای $name آماده است: $body\nبرای ارسال، دکمه تأیید را بزنید.")
                    }
                }
            }
        }
    }
    private fun waitFor(error: String, condition: () -> Boolean, next: () -> Unit) {
        val token = generation
        val end = SystemClock.elapsedRealtime() + 12000
        fun poll() {
            if (token != generation || callback == null) return
            if (condition()) { next(); return }
            if (SystemClock.elapsedRealtime() >= end) { finish(error); return }
            handler.postDelayed({ poll() }, 400)
        }
        handler.postDelayed({ poll() }, 400)
    }
    private fun attemptSend() {
        if (!approved || callback == null) return
        if (!inBale()) { finish("صفحه بله در دسترس نیست؛ ارسال انجام نشد."); return }
        val editor = find(emptyList()) { it.isEditable }
        if (editor == null || editor.text?.toString() != body) { finish("متن کادر تغییر کرده؛ ارسال انجام نشد."); return }
        val before = rootInActiveWindow ?: return finish("صفحه خوانده نشد.")
        baseline = count(before, body)
        val send = find(listOf("ارسال", "send")) { it.isClickable }
        if (send == null || !click(send)) { finish("دکمه ارسال قابل تشخیص نبود؛ ارسال انجام نشد."); return }
        waitFor("ارسال تأیید نشد؛ احتمال ارسال نامشخص است، دوباره خودکار نفرستادم.", {
            if (!inBale()) false else {
                val root = rootInActiveWindow
                val field = find(emptyList()) { it.isEditable }
                root != null && field != null && field.text.isNullOrEmpty() && count(root, body) > baseline
            }
        }) { finish("پیام در گفتگو دیده شد؛ تحویل به مخاطب تأیید نشده است.") }
    }
    private fun inBale() = rootInActiveWindow?.packageName?.toString() == "ir.nasim"
    private fun normalize(s: String) = s.replace('ي','ی').replace('ك','ک').trim()
    private fun find(words: List<String>, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val queue = java.util.ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root); var visited = 0
        while (queue.isNotEmpty() && visited++ < 400) {
            val node = queue.removeFirst()
            val label = listOfNotNull(node.text?.toString(), node.contentDescription?.toString(), node.viewIdResourceName).joinToString(" ")
            if (predicate(node) && (words.isEmpty() || words.any { label.contains(it, true) })) return node
            for (i in 0 until node.childCount) node.getChild(i)?.let { queue.add(it) }
        }
        return null
    }
    private fun click(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        repeat(5) {
            val n = current ?: return false
            if (n.isClickable && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            current = n.parent
        }
        return false
    }
    private fun setText(node: AccessibilityNodeInfo, text: String): Boolean =
        node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, android.os.Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        })
    private fun count(node: AccessibilityNodeInfo, text: String): Int {
        var total = if (node.text?.toString() == text) 1 else 0
        for (i in 0 until node.childCount) node.getChild(i)?.let { total += count(it, text) }
        return total
    }
    private fun finish(result: String) {
        generation++; approved = false
        val cb = callback; callback = null
        cb?.invoke(result)
    }
}
