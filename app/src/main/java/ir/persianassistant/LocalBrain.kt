package ir.persianassistant
import java.io.File
object LocalBrain {
    init { System.loadLibrary("persianbrain") }
    external fun nativeLoad(path: ByteArray): Boolean
    external fun nativeReply(prompt: ByteArray): ByteArray
    @Synchronized fun reply(path: File, history: String, text: String): String {
        if (!nativeLoad(path.absolutePath.toByteArray())) return ""
        val safeHistory = history.replace("<|im_start|>", "").replace("<|im_end|>", "").takeLast(700)
        val safeText = text.replace("<|im_start|>", "").replace("<|im_end|>", "").take(500)
        val prompt = "<|im_start|>system\nتو دستیار فارسی هستی. فقط به فارسی، دقیق و کوتاه پاسخ بده. اگر نمی‌دانی بگو. /no_think<|im_end|>\n" +
            (if (safeHistory.isBlank()) "" else "<|im_start|>user\nزمینه: " + safeHistory + "<|im_end|>\n") +
            "<|im_start|>user\n" + safeText + "<|im_end|>\n<|im_start|>assistant\n"
        return nativeReply(prompt.toByteArray(Charsets.UTF_8)).toString(Charsets.UTF_8).trim()
    }
}
