package ir.persianassistant

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Assisted message workflow for Bale.
 *
 * The user chooses the exact conversation inside Bale. This service only
 * prepares the message, returns to the assistant for explicit approval, and
 * clicks Send once after approval. It never guesses between same-name contacts.
 */
class VirtualHand : AccessibilityService() {
    enum class Stage { IDLE, WAITING_FOR_CHAT, REVIEW, SENDING, VERIFYING }

    companion object {
        private const val BALE_PACKAGE = "ir.nasim"
        @Volatile var instance: VirtualHand? = null
            private set
        private val main = Handler(Looper.getMainLooper())

        fun isEnabled(): Boolean = instance != null

        fun message(person: String, body: String, callback: (String) -> Unit): Boolean {
            val service = instance ?: return false
            main.post { service.begin(person, body, callback) }
            return true
        }

        fun confirm(): Boolean {
            val service = instance ?: return false
            main.post { service.approveAndSend() }
            return true
        }

        fun perform(action: String, value: String = "", callback: (String) -> Unit): Boolean {
            val service = instance ?: return false
            main.post { service.performUserAction(action, value, callback) }
            return true
        }

        fun stop(): Boolean {
            val service = instance ?: return false
            main.post { service.cancel("عملیات لغو شد؛ پیام ارسال نشد.") }
            return true
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var stage = Stage.IDLE
    private var expectedPerson = ""
    private var messageBody = ""
    private var callback: ((String) -> Unit)? = null
    private var expiresAt = 0L
    private var scanQueued = false
    private var sendClicked = false

    private val timeout = Runnable {
        when (stage) {
            Stage.WAITING_FOR_CHAT -> finish("زمان انتخاب گفتگو تمام شد؛ پیامی ارسال نشد.")
            Stage.REVIEW -> finish("زمان تأیید تمام شد؛ پیش‌نویس ارسال نشد.")
            Stage.SENDING, Stage.VERIFYING ->
                finish("وضعیت ارسال قطعی نیست؛ برای جلوگیری از پیام تکراری، دوباره ارسال نکردم. بله را بررسی کن.")
            else -> Unit
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val packageName = event?.packageName?.toString() ?: return
        if (packageName != BALE_PACKAGE) return
        when (stage) {
            Stage.WAITING_FOR_CHAT -> scheduleScan()
            Stage.SENDING -> scheduleSend()
            Stage.VERIFYING -> scheduleVerify()
            else -> Unit
        }
    }

    override fun onInterrupt() {
        cancel("سرویس دسترس‌پذیری متوقف شد؛ پیام ارسال نشد.")
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        cancel("سرویس دسترس‌پذیری بسته شد.")
        super.onDestroy()
    }

    private fun performUserAction(action: String, value: String, cb: (String) -> Unit) {
        if (stage != Stage.IDLE) {
            cb("دست مجازی مشغول عملیات دیگری است.")
            return
        }
        val result = when (action) {
            "back" -> if (performGlobalAction(GLOBAL_ACTION_BACK)) "بازگشت انجام شد." else "بازگشت ممکن نشد."
            "home" -> if (performGlobalAction(GLOBAL_ACTION_HOME)) "به صفحه اصلی گوشی رفتی." else "رفتن به خانه ممکن نشد."
            "scroll_down", "scroll_up" -> {
                val root = rootInActiveWindow
                val scrollable = root?.let { allNodes(it).firstOrNull { node -> node.isVisibleToUser && node.isScrollable } }
                val direction = if (action == "scroll_down") AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                if (scrollable?.performAction(direction) == true) "پیمایش صفحه انجام شد." else "عنصر قابل پیمایش پیدا نشد."
            }
            "tap" -> {
                val query = normalize(value)
                if (query.isBlank()) "نام دکمه مشخص نیست."
                else if (listOf("ارسال", "send", "پرداخت", "pay", "حذف", "delete", "پاک کردن", "خرید", "انتقال", "تایید", "تأیید").any { query.contains(it) }) {
                    "این دکمه عملیات حساس انجام می‌دهد؛ برای جلوگیری از اجرای ناخواسته، لمس عمومی آن مجاز نیست."
                } else {
                    val root = rootInActiveWindow
                    val matches = root?.let { allNodes(it).filter { node ->
                        node.isVisibleToUser && (
                            normalize(node.text?.toString().orEmpty()) == query ||
                            normalize(node.contentDescription?.toString().orEmpty()) == query
                        )
                    } }.orEmpty()
                    when {
                        matches.isEmpty() -> "عنصر «$value» در صفحه پیدا نشد."
                        matches.size > 1 -> "چند عنصر با نام «$value» پیدا شد؛ نام دقیق‌تری بگو."
                        click(matches.first()) -> "روی «$value» زده شد."
                        else -> "عنصر پیدا شد اما لمس آن انجام نشد."
                    }
                }
            }
            "type" -> {
                val text = value
                val root = rootInActiveWindow
                val editors = root?.let { allNodes(it).filter { node -> node.isVisibleToUser && node.isEnabled && node.isEditable && node.isFocused } }.orEmpty()
                when {
                    text.isBlank() -> "متن برای تایپ خالی است."
                    editors.size != 1 -> "یک کادر متنی فعال و مشخص پیدا نشد؛ ابتدا کادر موردنظر را لمس کن."
                    !editors.first().text.isNullOrBlank() && editors.first().text.toString() != text -> "کادر از قبل متن دارد؛ برای جلوگیری از جایگزینی، چیزی تغییر ندادم."
                    setText(editors.first(), text) -> "متن در کادر فعال نوشته شد؛ هنوز ارسال نشده است."
                    else -> "نوشتن متن در کادر فعال ممکن نشد."
                }
            }
            else -> "این فرمان دست مجازی پشتیبانی نمی‌شود."
        }
        cb(result)
    }

    private fun begin(person: String, body: String, cb: (String) -> Unit) {
        if (stage != Stage.IDLE) {
            cb("یک عملیات دست مجازی در حال اجراست؛ ابتدا آن را متوقف کن.")
            return
        }
        if (person.isBlank() || body.isBlank()) {
            cb("نام مخاطب و متن پیام باید مشخص باشند.")
            return
        }
        expectedPerson = person.trim()
        messageBody = body.trim()
        callback = cb
        stage = Stage.WAITING_FOR_CHAT
        sendClicked = false
        expiresAt = SystemClock.elapsedRealtime() + 180_000L
        handler.removeCallbacks(timeout)
        handler.postDelayed(timeout, 180_000L)

        val launchIntent = packageManager.getLaunchIntentForPackage(BALE_PACKAGE)
        if (launchIntent == null) {
            finish("برنامه بله نصب نیست یا قابل بازشدن نیست.")
            return
        }
        try {
            startActivity(launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            notify("بله باز شد. گفتگو با «$expectedPerson» را خودت انتخاب و باز کن؛ دست مجازی نام مخاطب را حدس نمی‌زند.")
        } catch (_: Exception) {
            finish("بازکردن بله ممکن نشد.")
        }
    }

    private fun scheduleScan() {
        if (scanQueued || stage != Stage.WAITING_FOR_CHAT) return
        scanQueued = true
        handler.postDelayed({
            scanQueued = false
            inspectChatAndPrepare()
        }, 450L)
    }

    private fun inspectChatAndPrepare() {
        if (stage != Stage.WAITING_FOR_CHAT) return
        if (SystemClock.elapsedRealtime() >= expiresAt) {
            finish("زمان انتخاب گفتگو تمام شد؛ پیامی ارسال نشد.")
            return
        }
        val root = rootInActiveWindow ?: return
        if (root.packageName?.toString() != BALE_PACKAGE) return

        val editor = findComposer(root) ?: return
        if (!editor.isEnabled || !editor.isEditable) return
        val existing = editor.text?.toString().orEmpty()
        if (existing.isNotBlank() && existing != messageBody) {
            finish("کادر پیام از قبل متن دیگری داشت؛ برای جلوگیری از جایگزینی، کاری انجام ندادم.")
            return
        }
        if (existing != messageBody && !setText(editor, messageBody)) {
            finish("کادر پیام شناسایی شد اما نوشتن متن ممکن نشد.")
            return
        }

        val refreshed = rootInActiveWindow
        val updatedEditor = refreshed?.let { findComposer(it) }
        if (refreshed?.packageName?.toString() != BALE_PACKAGE ||
            updatedEditor?.text?.toString() != messageBody) {
            finish("متن در کادر پیام تأیید نشد؛ چیزی ارسال نشده است.")
            return
        }

        stage = Stage.REVIEW
        expiresAt = SystemClock.elapsedRealtime() + 60_000L
        handler.removeCallbacks(timeout)
        handler.postDelayed(timeout, 60_000L)
        returnToAssistant(
            "پیام آماده بازبینی است. در بله گفتگوی «$expectedPerson» را خودت انتخاب کرده‌ای؛ نام مخاطب را بررسی کن. متن هنوز ارسال نشده است:\n$messageBody"
        )
    }

    private fun approveAndSend() {
        if (stage != Stage.REVIEW) {
            notify("مرحله تأیید فعال نیست؛ عملیات تازه‌ای انجام نشد.")
            return
        }
        if (SystemClock.elapsedRealtime() > expiresAt) {
            finish("زمان تأیید تمام شده؛ پیام ارسال نشد.")
            return
        }
        stage = Stage.SENDING
        expiresAt = SystemClock.elapsedRealtime() + 20_000L
        handler.removeCallbacks(timeout)
        handler.postDelayed(timeout, 20_000L)

        val launchIntent = packageManager.getLaunchIntentForPackage(BALE_PACKAGE)
        if (launchIntent == null) {
            finish("بله در دسترس نیست؛ پیام ارسال نشد.")
            return
        }
        try {
            startActivity(launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            scheduleSend()
        } catch (_: Exception) {
            finish("بازگشت به بله ممکن نشد؛ پیام ارسال نشد.")
        }
    }

    private fun scheduleSend() {
        if (stage != Stage.SENDING) return
        handler.postDelayed({ performApprovedSend() }, 500L)
    }

    private fun performApprovedSend() {
        if (stage != Stage.SENDING || sendClicked) return
        val root = rootInActiveWindow ?: return
        if (root.packageName?.toString() != BALE_PACKAGE) return
        val editor = findComposer(root)
        if (editor?.text?.toString() != messageBody) {
            finish("متن یا صفحه گفتگو تغییر کرده است؛ ارسال انجام نشد.")
            return
        }
        val sendButton = findSendButton(root)
        if (sendButton == null || !click(sendButton)) {
            finish("دکمه ارسال به‌طور مطمئن شناسایی نشد؛ پیام ارسال نشد.")
            return
        }

        // Never retry a click. A timeout is reported as uncertain, not resent.
        sendClicked = true
        stage = Stage.VERIFYING
        expiresAt = SystemClock.elapsedRealtime() + 10_000L
        handler.removeCallbacks(timeout)
        handler.postDelayed(timeout, 10_000L)
        scheduleVerify()
    }

    private fun scheduleVerify() {
        if (stage != Stage.VERIFYING) return
        handler.postDelayed({ verifySendResult() }, 650L)
    }

    private fun verifySendResult() {
        if (stage != Stage.VERIFYING) return
        val root = rootInActiveWindow
        if (root?.packageName?.toString() != BALE_PACKAGE) return
        val editor = findComposer(root)
        val bubbleVisible = allNodes(root).any {
            !it.isEditable && normalize(it.text?.toString().orEmpty()) == normalize(messageBody)
        }
        val editorCleared = editor != null && editor.text.isNullOrEmpty()
        if (bubbleVisible && editorCleared) {
            finish("پیام در گفتگوی بله نمایش داده شد. تحویل یا خواندن آن توسط مخاطب قابل تأیید نیست.")
        } else if (SystemClock.elapsedRealtime() >= expiresAt) {
            finish("نتیجه ارسال قابل تأیید نیست؛ برای جلوگیری از پیام تکراری دوباره ارسال نکردم. بله را بررسی کن.")
        } else {
            scheduleVerify()
        }
    }

    private fun findComposer(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val nodes = allNodes(root)
        val sendAvailable = nodes.any { isSendControl(it) }
        val candidates = nodes.filter { node ->
            node.isVisibleToUser && node.isEnabled && node.isEditable &&
                !looksLikeSearch(node)
        }
        // Prefer fields explicitly identified as message composers.
        val explicit = candidates.filter { node ->
            val id = node.viewIdResourceName.orEmpty().lowercase()
            val hint = node.hintText?.toString().orEmpty()
            id.contains("message") || id.contains("composer") ||
                id.contains("chat_input") || id.contains("input_message") ||
                hint.contains("پیام") || hint.contains("message", true)
        }
        return when {
            explicit.size == 1 -> explicit.first()
            explicit.size > 1 -> null
            sendAvailable && candidates.size == 1 -> candidates.first()
            else -> null
        }
    }

    private fun looksLikeSearch(node: AccessibilityNodeInfo): Boolean {
        val id = node.viewIdResourceName.orEmpty().lowercase()
        val hint = node.hintText?.toString().orEmpty().lowercase()
        val label = node.contentDescription?.toString().orEmpty().lowercase()
        return id.contains("search") || hint.contains("جست") ||
            hint.contains("search") || label.contains("جست")
    }

    private fun findSendButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val matches = allNodes(root).filter { it.isVisibleToUser && isSendControl(it) && it.isEnabled }
        return if (matches.size == 1) matches.first() else null
    }

    private fun isSendControl(node: AccessibilityNodeInfo): Boolean {
        val label = listOfNotNull(
            node.text?.toString(),
            node.contentDescription?.toString(),
            node.viewIdResourceName
        ).joinToString(" ").lowercase()
        return node.isClickable && (
            label.contains("ارسال") || label.contains("send_message") ||
                label.contains("btn_send") || label.contains("sendbutton")
        )
    }

    private fun allNodes(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val result = ArrayList<AccessibilityNodeInfo>()
        val queue = java.util.ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty() && result.size < 500) {
            val node = queue.removeFirst()
            result.add(node)
            for (index in 0 until node.childCount) {
                node.getChild(index)?.let { queue.add(it) }
            }
        }
        return result
    }

    private fun click(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        repeat(6) {
            val item = current ?: return false
            if (item.isEnabled && item.isClickable &&
                item.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            current = item.parent
        }
        return false
    }

    private fun setText(node: AccessibilityNodeInfo, value: String): Boolean =
        node.performAction(
            AccessibilityNodeInfo.ACTION_SET_TEXT,
            android.os.Bundle().apply {
                putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    value
                )
            }
        )

    private fun normalize(value: String): String =
        value.replace('ي', 'ی').replace('ك', 'ک').trim().lowercase()

    private fun returnToAssistant(result: String) {
        try {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            startActivity(intent)
            handler.postDelayed({ notify(result) }, 700L)
        } catch (_: Exception) {
            finish("پیش‌نویس آماده است اما بازگشت به دستیار ممکن نشد؛ پیام ارسال نشده است.")
        }
    }

    private fun notify(text: String) {
        callback?.invoke(text)
    }

    private fun finish(result: String) {
        handler.removeCallbacks(timeout)
        stage = Stage.IDLE
        scanQueued = false
        sendClicked = false
        val cb = callback
        callback = null
        expectedPerson = ""
        messageBody = ""
        cb?.invoke(result)
    }

    private fun cancel(result: String) {
        finish(result)
    }
}
