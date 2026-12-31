package ir.persianassistant

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

/**
 * Downloads and verifies the offline Qwen3 GGUF model.
 * A .part file is kept after interruption so a later run can resume with HTTP Range.
 */
object ModelManager {
    const val MODEL_BYTES = 1_282_439_552L
    const val MODEL_GB_LABEL = "1.28 GB"
    const val MODEL_URL = "https://huggingface.co/ggml-org/Qwen3-1.7B-GGUF/resolve/main/Qwen3-1.7B-Q4_K_M.gguf"
    const val MODEL_SHA256 = "d2387ca2dbfee2ffabce7120d3770dadca0b293052bc2f0e138fdc940d9bc7b5"
    private const val MAX_ATTEMPTS = 5
    @Volatile private var cancelled = false

    fun modelFile(directory: File): File = File(directory, "persian-brain.gguf")

    fun cancel() {
        cancelled = true
    }

    fun isInstalled(directory: File): Boolean {
        val file = modelFile(directory)
        return file.isFile && file.length() == MODEL_BYTES && hasGgufMagic(file)
    }

    fun validate(file: File, verifyHash: Boolean = true): Boolean {
        if (!file.isFile || file.length() != MODEL_BYTES || !hasGgufMagic(file)) return false
        return !verifyHash || sha256(file).equals(MODEL_SHA256, ignoreCase = true)
    }

    fun download(directory: File, onProgress: (Long, Long) -> Unit): File {
        cancelled = false
        if (isInstalled(directory)) {
            val installed = modelFile(directory)
            if (validate(installed, true)) return installed
        }

        val partial = File(directory, "persian-brain.gguf.part")
        val target = modelFile(directory)
        directory.mkdirs()
        if (target.exists() && !validate(target, true)) {
            if (!target.delete()) throw IllegalStateException("مدل خراب قبلی پاک نشد؛ فضای برنامه را بررسی کن.")
        }
        val remainingBytes = (MODEL_BYTES - partial.length()).coerceAtLeast(0L)
        val requiredSpace = remainingBytes + 96L * 1024L * 1024L
        if (directory.usableSpace < requiredSpace) {
            throw IllegalStateException("فضای خالی کافی نیست؛ دست‌کم %.2f گیگابایت فضای آزاد لازم است.".format(requiredSpace / 1_000_000_000.0))
        }

        var lastError: Exception? = null
        for (attempt in 1..MAX_ATTEMPTS) {
            checkCancelled()
            try {
                var offset = partial.length()
                if (offset > MODEL_BYTES) {
                    partial.delete()
                    offset = 0L
                }

                val connection = (URL(MODEL_URL).openConnection() as HttpsURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 30_000
                    readTimeout = 60_000
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", "PersianAssistant-OfflineBrain/1.0")
                    setRequestProperty("Accept-Encoding", "identity")
                    if (offset > 0L) setRequestProperty("Range", "bytes=$offset-")
                }

                try {
                    val code = connection.responseCode
                    if (code == 416 &&
                        offset == MODEL_BYTES) {
                        // A previous attempt completed the bytes but was interrupted during verification.
                    } else {
                        val append = code == HttpURLConnection.HTTP_PARTIAL
                        if (append) {
                            val contentRange = connection.getHeaderField("Content-Range").orEmpty()
                            if (!contentRange.startsWith("bytes $offset-")) {
                                throw IllegalStateException("پاسخ ادامه دانلود معتبر نبود.")
                            }
                        } else if (code == HttpURLConnection.HTTP_OK) {
                            // Server ignored Range: safely restart rather than corrupting the partial file.
                            offset = 0L
                        } else {
                            throw IllegalStateException("خطای دریافت مدل: HTTP $code")
                        }

                        val expectedStart = if (append) partial.length() else 0L
                        FileOutputStream(partial, append).use { output ->
                            connection.inputStream.use { input ->
                                val buffer = ByteArray(1024 * 1024)
                                var downloaded = expectedStart
                                var lastReport = 0L
                                while (true) {
                                    checkCancelled()
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    downloaded += count
                                    if (downloaded > MODEL_BYTES) {
                                        throw IllegalStateException("اندازه فایل دریافت‌شده از مقدار مورد انتظار بیشتر است.")
                                    }
                                    output.write(buffer, 0, count)
                                    if (downloaded - lastReport >= 2L * 1024L * 1024L) {
                                        onProgress(downloaded, MODEL_BYTES)
                                        lastReport = downloaded
                                    }
                                }
                                output.fd.sync()
                            }
                        }
                    }
                } finally {
                    connection.disconnect()
                }

                checkCancelled()
                onProgress(partial.length(), MODEL_BYTES)
                if (partial.length() != MODEL_BYTES) {
                    throw IllegalStateException("دانلود کامل نشده است؛ دریافت بعدی از ادامه همین فایل انجام می‌شود.")
                }
                if (!validate(partial, true)) {
                    partial.delete()
                    throw IllegalStateException("بررسی SHA-256 مدل ناموفق بود؛ فایل ناقص یا دستکاری‌شده حذف شد.")
                }

                if (target.exists() && !target.delete()) {
                    throw IllegalStateException("جایگزینی مدل قبلی ممکن نشد.")
                }
                if (!partial.renameTo(target)) {
                    FileInputStream(partial).use { input ->
                        FileOutputStream(target).use { output -> input.copyTo(output); output.fd.sync() }
                    }
                    if (!partial.delete()) partial.deleteOnExit()
                }
                if (!validate(target, false)) {
                    target.delete()
                    throw IllegalStateException("فایل نهایی مدل معتبر نیست.")
                }
                onProgress(MODEL_BYTES, MODEL_BYTES)
                return target
            } catch (e: InterruptedIOException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                if (cancelled) throw InterruptedIOException("دانلود به درخواست کاربر لغو شد.")
                if (partial.length() > MODEL_BYTES) partial.delete()
                if (attempt == MAX_ATTEMPTS) break
                Thread.sleep((attempt * 1500L).coerceAtMost(6000L))
            }
        }
        throw IllegalStateException(
            (lastError?.message ?: "دانلود مغز ناموفق بود.") +
                " فایل ناقص برای ادامه دانلود نگه داشته شد."
        )
    }

    private fun checkCancelled() {
        if (cancelled || Thread.currentThread().isInterrupted) {
            throw InterruptedIOException("دانلود به درخواست کاربر لغو شد.")
        }
    }

    private fun hasGgufMagic(file: File): Boolean = try {
        FileInputStream(file).use { input ->
            input.read() == 0x47 && input.read() == 0x47 &&
                input.read() == 0x55 && input.read() == 0x46
        }
    } catch (_: Exception) { false }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
