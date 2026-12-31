package ir.persianassistant

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Bale helper:
 * 1) Opens Bale and searches for the exact requested contact automatically.
 * 2) Selects only one unique exact result.
 * 3) Prepares the text in the message field.
 * 4) Requires the user to review and approve before clicking Send once.
 *
 * It stops rather than guessing whenever the UI or recipient is ambiguous.
 */
class VirtualHand : AccessibilityService() {
    enum class Stage {
        IDLE, WAITING_SEARCH, WAITING_SEARCH_FIELD, WAITING_RESULT,
        WAITING_COMPOSER, REVIEW, SENDING, VERIFYING
    }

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
            Stage.WAITING_SEARCH, Stage.WAITING_SEARCH_FIELD ->
                finish("کادر جست‌وجوی بله پیدا نشد؛ پیام ارسال نشد.")
            Stage.WAITING_RESULT ->
                finish("مخاطب دقیق و یکتا پیدا نشد؛ پیام ارسال نشد.")
            Stage.WAITING_COMPOSER ->
                finish("گفتگو باز شد اما کادر پیام مطمئن پیدا نشد؛ متن ارسال نشد.")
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
        if (event?.packageName?.toString() != BALE_PACKAGE) return
        when (stage) {
            Stage.WAITING_SEARCH, Stage.WAITING_SEARCH_FIELD,
            Stage.WAITING_RESULT, Stage.WAITING_COMPOSER -> scheduleScan()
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
        stage = Stage.WAITING_SEARCH
        sendClicked = false
        expiresAt = SystemClock.elapsedRealtime() + 90_000L
        handler.removeCallbacks(timeout)
        handler.postDelayed(timeout, 90_000L)

        val launchIntent = packageManager.getLaunchIntentForPackage(BALE_PACKAGE)
        if (launchIntent == null) {
            finish("برنامه بله نصب نیست یا قابل بازشدن نیست.")
            return
        }
        try {
            startActivity(launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            notify("بله باز شد؛ دست مجازی در حال جست‌وجوی مخاطب «$expectedPerson» است.")
            handler.postDelayed({ scheduleScan() }, 900L)
        } catch (_: Exception) {
            finish("بازکردن بله ممکن نشد.")
        }
    }

    private fun scheduleScan() {
        if (scanQueued || stage !in listOf(
                Stage.WAITING_SEARCH, Stage.WAITING_SEARCH_FIELD,
                Stage.WAITING_RESULT, Stage.WAITING_COMPOSER
            )) return
        scanQueued = true
        handler.postDelayed({
            scanQueued = false
            inspectCurrentPage()
            if (stage in listOf(
                    Stage.WAITING_SEARCH, Stage.WAITING_SEARCH_FIELD,
                    Stage.WAITING_RESULT, Stage.WAITING_COMPOSER
                )) {
                handler.postDelayed({ scheduleScan() }, 700L)
            }
        }, 400L)
    }

    private fun inspectCurrentPage() {
        if (stage !in listOf(
                Stage.WAITING_SEARCH, Stage.WAITING_SEARCH_FIELD,
                Stage.WAITING_RESULT, Stage.WAITING_COMPOSER
            )) return

        if (SystemClock.elapsedRealtime() >= expiresAt) {
            timeout.run()
            return
        }
        val root = rootInActiveWindow ?: return
        if (root.packageName?.toString() != BALE_PACKAGE) return

        when (stage) {
            Stage.WAITING_SEARCH -> {
                val searchEditor = findSearchEditor(root)
                if (searchEditor != null) {
                    stage = Stage.WAITING_SEARCH_FIELD
                    enterSearchQuery(searchEditor)
                    return
                }
                val searchButton = findSearchButton(root)
                if (searchButton != null && click(searchButton)) {
                    stage = Stage.WAITING_SEARCH_FIELD
                    scheduleScan()
                }
            }
            Stage.WAITING_SEARCH_FIELD -> {
                val editor = findSearchEditor(root) ?: return
                enterSearchQuery(editor)
            }
            Stage.WAITING_RESULT -> selectExactContact(root)
            Stage.WAITING_COMPOSER -> prepareMessage(root)
            else -> Unit
        }
    }

    private fun enterSearchQuery(editor: AccessibilityNodeInfo) {
        if (!editor.isEnabled || !editor.isEditable) return
        val oldQuery = editor.text?.toString().orEmpty()
        if (oldQuery != expectedPerson && !setText(editor, expectedPerson)) {
            finish("نوشتن نام مخاطب در جست‌وجوی بله ممکن نشد.")
            return
        }
        val refreshed = rootInActiveWindow ?: return
        val freshEditor = findSearchEditor(refreshed)
        if (freshEditor?.text?.toString() != expectedPerson) return
        stage = Stage.WAITING_RESULT
        expiresAt = SystemClock.elapsedRealtime() + 30_000L
        handler.removeCallbacks(timeout)
        handler.postDelayed(timeout, 30_000L)
        notify("در حال یافتن نتیجهٔ دقیق برای «$expectedPerson»...")
    }

    private fun selectExactContact(root: AccessibilityNodeInfo) {
        val matches = LinkedHashMap<String, AccessibilityNodeInfo>()
        for (node in allNodes(root)) {
            if (!node.isVisibleToUser || node.isEditable || looksLikeSearch(node)) continue
            val textMatches = normalize(node.text?.toString().orEmpty()) == normalize(expectedPerson)
            val descriptionMatches = normalize(node.contentDescription?.toString().orEmpty()) == normalize(expectedPerson)
            if (!textMatches && !descriptionMatches) continue
            val row = clickableAncestor(node) ?: continue
            val bounds = Rect().also { row.getBoundsInScreen(it) }
            val key = bounds.toShortString() + "|" + row.viewIdResourceName.orEmpty()
            matches[key] = row
        }

        when {
            matches.isEmpty() -> return
            matches.size > 1 -> finish("چند مخاطب با نام دقیق «$expectedPerson» پیدا شد؛ برای جلوگیری از انتخاب اشتباه، عملیات متوقف شد. نام خانوادگی یا شناسهٔ دقیق‌تری لازم است.")
            else -> {
                val selected = matches.values.first()
                if (!click(selected)) {
                    finish("مخاطب پیدا شد اما بازکردن گفتگوی او ممکن نشد.")
                    return
                }
                stage = Stage.WAITING_COMPOSER
                expiresAt = SystemClock.elapsedRealtime() + 25_000L
                handler.removeCallbacks(timeout)
                handler.postDelayed(timeout, 25_000L)
                notify("مخاطب دقیق پیدا و انتخاب شد؛ در حال آماده‌کردن پیام...")
            }
        }
    }

    private fun prepareMessage(root: AccessibilityNodeInfo) {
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
            "مخاطب «$expectedPerson» به‌صورت خودکار پیدا و انتخاب شد. پیام آماده بازبینی است؛ هنوز ارسال نشده است:\n$messageBody"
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

        // MainActivity finishes after the user approves, revealing the exact
        // previously selected Bale conversation underneath it. Do not relaunch
        // Bale from its launcher intent: that could open a different screen.
        handler.postDelayed({ performApprovedSend() }, 850L)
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

    private fun findSearchButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val matches = allNodes(root).filter { node ->
            if (!node.isVisibleToUser || !node.isEnabled || node.isEditable) return@filter false
            val label = listOfNotNull(
                node.text?.toString(), node.contentDescription?.toString(),
                node.viewIdResourceName
            ).joinToString(" ").lowercase()
            node.isClickable && (label.contains("جست") || label.contains("search"))
        }
        val unique = matches.mapNotNull { clickableAncestor(it) }.distinctBy { nodeKey(it) }
        return if (unique.size == 1) unique.first() else null
    }

    private fun findSearchEditor(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val matches = allNodes(root).filter { node ->
            if (!node.isVisibleToUser || !node.isEnabled || !node.isEditable) return@filter false
            val id = node.viewIdResourceName.orEmpty().lowercase()
            val hint = node.hintText?.toString().orEmpty().lowercase()
            val label = node.contentDescription?.toString().orEmpty().lowercase()
            id.contains("search") || hint.contains("جست") || hint.contains("search") ||
                label.contains("جست") || label.contains("search")
        }
        return if (matches.size == 1) matches.first() else null
    }

    private fun findComposer(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val nodes = allNodes(root)
        val sendAvailable = nodes.any { isSendControl(it) }
        val candidates = nodes.filter { node ->
            node.isVisibleToUser && node.isEnabled && node.isEditable &&
                !looksLikeSearch(node)
        }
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
        val matches = allNodes(root).filter {
            it.isVisibleToUser && isSendControl(it) && it.isEnabled
        }
        val unique = matches.mapNotNull { clickableAncestor(it) }.distinctBy { nodeKey(it) }
        return if (unique.size == 1) unique.first() else null
    }

    private fun isSendControl(node: AccessibilityNodeInfo): Boolean {
        val label = listOfNotNull(
            node.text?.toString(), node.contentDescription?.toString(),
            node.viewIdResourceName
        ).joinToString(" ").lowercase()
        return node.isClickable && (
            label.contains("ارسال") || label.contains("send_message") ||
                label.contains("btn_send") || label.contains("sendbutton")
        )
    }

    private fun clickableAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val rootBounds = Rect().also { root.getBoundsInScreen(it) }
        val rootArea = (rootBounds.width().toLong() * rootBounds.height().toLong()).coerceAtLeast(1L)
        var current: AccessibilityNodeInfo? = node
        repeat(7) {
            val item = current ?: return null
            if (item.isVisibleToUser && item.isEnabled && item.isClickable) {
                val bounds = Rect().also { item.getBoundsInScreen(it) }
                val area = bounds.width().toLong() * bounds.height().toLong()
                // Never click a whole screen/list container as a substitute for a row/button.
                if (area > 0L && area <= rootArea * 35L / 100L) return item
            }
            current = item.parent
        }
        return null
    }

    private fun nodeKey(node: AccessibilityNodeInfo): String {
        val bounds = Rect().also { node.getBoundsInScreen(it) }
        return bounds.toShortString() + "|" + node.viewIdResourceName.orEmpty()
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
        val target = clickableAncestor(node) ?: return false
        return target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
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
        value.replace('ي', 'ی').replace('ك', 'ک')
            .replace("ۀ", "ه").replace("ة", "ه").trim().lowercase()

    private fun returnToAssistant(result: String) {
        try {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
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
