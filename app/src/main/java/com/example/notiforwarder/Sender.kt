package com.example.notiforwarder

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.*

object Sender {

    private var context: Context? = null

    // =====================================================
    // RUBIKA CONFIG (در کد - بدون Secrets)
    // =====================================================
    private const val RUBIKA_BOT_TOKEN =
        "CFHAEJ0WDKLCPPNAISFEKEXOCLUPBGQRANWTJWKDPPSBSFWFYJAKSNBHAWVNULKH"

    private const val RUBIKA_CHANNEL_ID =
        "@BarghKhanafere"

    // =====================================================
    // KEYWORDS (کپی از Worker)
    // =====================================================
    private val OUTAGE_KEYWORDS = listOf(
        "تاریخ احتمالی قطع برق",
        "خاموشی برنامه‌ریزی شده",
        "برنامه خاموشی‌ها",
        "برنامه خاموشی برنامه‌ریزی شده",
        "خاموشی جاری",
        "تاریخ قطع برق"
    )

    private val START_MARKERS = listOf(
        "برنامه خاموشی برنامه‌ریزی شده",
        "خاموشی جاری",
        "برنامه خاموشی‌ها"
    )

    private const val queueFileName = "pending_notifications.json"

    // =====================================================
    // DEDUP CONFIG (ضدتکرار)
    // =====================================================
    private const val dedupFileName = "sent_outages.txt"
    private const val DEDUP_TTL = 7L * 24L * 60L * 60L * 1000L   // ۷ روز
    private const val MAX_DEDUP_KEYS = 500

    private val sendMutex = Mutex()
    private val queueMutex = Mutex()
    private val dedupMutex = Mutex()

    fun init(appContext: Context) {
        context = appContext.applicationContext
    }

    // =====================================================
    // SEND
    // =====================================================
    suspend fun send(
        app: String,
        pkg: String,
        title: String,
        text: String,
        time: Long
    ) {
        if (RUBIKA_BOT_TOKEN.isBlank() || RUBIKA_CHANNEL_ID.isBlank()) return

        // فیلتر: فقط پیام‌های حاوی کلمات کلیدی خاموشی
        if (OUTAGE_KEYWORDS.none { text.contains(it) }) return

        // =================================================
        // بررسی تکرار (سریع، قبل از هر کاری)
        // =================================================
        val dedupKey = generateDedupKey(text)
        if (isDuplicate(dedupKey)) return

        sendMutex.withLock {
            delay(5000)

            val message = buildMessage(text, time)
            if (message.isBlank()) return@withLock

            // دوباره چک کن (شاید در طول delay ثبت شده باشه)
            if (isDuplicate(dedupKey)) return@withLock

            val success = sendToRubika(message)

            if (!success) {
                val payload = JSONObject().apply {
                    put("text", text)
                    put("time", time.toString())
                    put("dedupKey", dedupKey)
                }
                saveToQueue(payload)
            } else {
                markAsSent(dedupKey)
                drainQueueLocked()
            }
        }
    }

    // =====================================================
    // SEND TO RUBIKA
    // =====================================================
    private suspend fun sendToRubika(message: String): Boolean {
        return withContext(Dispatchers.IO) {
            var conn: HttpURLConnection? = null
            try {
                val url = URL("https://botapi.rubika.ir/v3/$RUBIKA_BOT_TOKEN/sendMessage")
                val payload = JSONObject().apply {
                    put("chat_id", RUBIKA_CHANNEL_ID)
                    put("text", message)
                    put("random_id", UUID.randomUUID().toString())
                }

                conn = url.openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                conn.connectTimeout = 10000
                conn.readTimeout = 10000
                conn.doOutput = true

                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use {
                    it.write(payload.toString())
                    it.flush()
                }

                val code = conn.responseCode
                val response = try {
                    if (code in 200..399) {
                        conn.inputStream?.bufferedReader()?.use { it.readText() } ?: ""
                    } else {
                        conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                    }
                } catch (_: Exception) { "" }

                val jsonResp = runCatching { JSONObject(response) }.getOrNull()
                val status = jsonResp?.optString("status") ?: ""
                status == "OK"
            } catch (e: Exception) {
                false
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }
    }

    // =====================================================
    // BUILD MESSAGE (دقیقاً مطابق buildPlainText در Worker)
    // =====================================================
    private fun buildMessage(rawText: String, rawTime: Long): String {
        val data = extractOutageData(rawText)
        if (data.dateValue.isBlank() && data.startTime.isBlank()) return ""

        val lines = mutableListOf<String>()

        val title = if (data.isScheduled) {
            "⚡ برنامه خاموشی برنامه‌ریزی‌شده"
        } else {
            "⚡ خاموشی جاری"
        }
        lines.add(title)

        if (data.company.isNotBlank()) lines.add(data.company)
        if (data.region.isNotBlank()) lines.add(data.region)

        lines.add("شهرستان: شادگان")
        lines.add("بخش: خنافره – مسیر جنوبی")

        if (data.dateValue.isNotBlank()) lines.add("📅 تاریخ احتمالی قطع برق: ${data.dateValue}")
        if (data.startTime.isNotBlank()) lines.add("🕗 ساعت احتمالی شروع: ${data.startTime}")
        if (data.endTime.isNotBlank()) lines.add("🕙 ساعت احتمالی پایان: ${data.endTime}")
        if (data.reason.isNotBlank()) lines.add("🔧 علت اعلام‌شده: ${data.reason}")

        val dateStr = formatDate(rawTime)
        val links = "\nhttps://t.me/BarghKhanafere\nhttps://rubika.ir/BarghKhanafere"
        val dateLine = if (dateStr.isNotBlank()) "\n$dateStr" else ""

        return lines.joinToString("\n") + links + dateLine
    }

    // =====================================================
    // EXTRACT DATA (کپی از Worker)
    // =====================================================
    private data class OutageData(
        val company: String,
        val region: String,
        val dateValue: String,
        val startTime: String,
        val endTime: String,
        val reason: String,
        val isScheduled: Boolean
    )

    private fun extractOutageData(rawText: String): OutageData {
        var startIndex = -1
        for (marker in START_MARKERS) {
            val idx = rawText.indexOf(marker)
            if (idx != -1 && (startIndex == -1 || idx < startIndex)) {
                startIndex = idx
            }
        }
        val text = if (startIndex != -1) rawText.substring(startIndex) else rawText

        var company = ""
        var region = ""
        var dateValue = ""
        var startTime = ""
        var endTime = ""
        var reason = ""

        val isScheduled = text.contains("خاموشی برنامه‌ریزی شده") ||
                          text.contains("برنامه خاموشی برنامه‌ریزی شده")

        for (line in text.split("\n").map { it.trim() }.filter { it.isNotEmpty() }) {
            when {
                line.startsWith("شرکت توزیع نیروی برق:") -> company = line
                line.startsWith("منطقه/امور برق:") -> region = line
                line.startsWith("تاریخ احتمالی قطع برق:") ->
                    dateValue = line.replace("تاریخ احتمالی قطع برق:", "").trim()
                line.startsWith("تاریخ قطع برق:") ->
                    dateValue = line.replace("تاریخ قطع برق:", "").trim()
                line.startsWith("ساعت شروع قطع برق:") ->
                    startTime = line.replace("ساعت شروع قطع برق:", "").trim()
                line.startsWith("ساعت پایان قطع برق:") ->
                    endTime = line.replace("ساعت پایان قطع برق:", "").trim()
                line.startsWith("علت قطع برق:") ->
                    reason = line.replace("علت قطع برق:", "").trim()
            }
        }

        return OutageData(company, region, dateValue, startTime, endTime, reason, isScheduled)
    }

    // =====================================================
    // FORMAT DATE (تاریخ شمسی مطابق Worker)
    // =====================================================
    private fun formatDate(time: Long): String {
        return try {
            val sdf = SimpleDateFormat("yyyy/MM/dd", Locale("fa", "IR"))
            sdf.timeZone = TimeZone.getTimeZone("Asia/Tehran")
            sdf.format(Date(time))
        } catch (e: Exception) {
            ""
        }
    }

    // =====================================================
    // DEDUP: ساخت کلید یکتا از محتوای پیام (روش الف)
    // =====================================================
    private fun generateDedupKey(rawText: String): String {
        return try {
            // از محتوای استخراج‌شده استفاده می‌کنیم (ثابت‌تره)
            val data = extractOutageData(rawText)
            val content = "${data.dateValue}|${data.startTime}|${data.endTime}|${data.reason}|${data.isScheduled}"

            // SHA-256 hash
            val digest = MessageDigest.getInstance("SHA-256")
            val hashBytes = digest.digest(content.toByteArray(Charsets.UTF_8))
            hashBytes.joinToString("") { "%02x".format(it) }
        } catch (e: Exception) {
            // در صورت خطا، از hash متن خام استفاده کن
            rawText.hashCode().toString()
        }
    }

    // =====================================================
    // DEDUP: بررسی تکراری بودن
    // =====================================================
    private suspend fun isDuplicate(key: String): Boolean {
        val ctx = context ?: return false
        return dedupMutex.withLock {
            withContext(Dispatchers.IO) {
                try {
                    val file = File(ctx.filesDir, dedupFileName)
                    if (!file.exists()) return@withContext false

                    val now = System.currentTimeMillis()
                    val lines = file.readLines()

                    lines.any { line ->
                        val parts = line.split("|")
                        if (parts.size == 2) {
                            val savedKey = parts[0]
                            val savedTime = parts[1].toLongOrNull() ?: 0L
                            savedKey == key && (now - savedTime) < DEDUP_TTL
                        } else false
                    }
                } catch (_: Exception) {
                    false
                }
            }
        }
    }

    // =====================================================
    // DEDUP: علامت‌گذاری + پاک‌سازی کلیدهای قدیمی
    // =====================================================
    private suspend fun markAsSent(key: String) {
        if (key.isBlank()) return
        val ctx = context ?: return

        dedupMutex.withLock {
            withContext(Dispatchers.IO) {
                try {
                    val file = File(ctx.filesDir, dedupFileName)
                    val now = System.currentTimeMillis()

                    val lines = if (file.exists()) file.readLines() else emptyList()

                    // حذف کلیدهای منقضی (قدیمی‌تر از ۷ روز)
                    val cleaned = lines.filter { line ->
                        val parts = line.split("|")
                        if (parts.size == 2) {
                            val time = parts[1].toLongOrNull() ?: 0L
                            (now - time) < DEDUP_TTL
                        } else false
                    }.toMutableList()

                    // حذف کلید قدیمی اگه وجود داشت (جلوگیری از تکرار)
                    cleaned.removeAll { it.startsWith("$key|") }

                    // افزودن کلید جدید
                    cleaned.add("$key|$now")

                    // نگه‌داری فقط N کلید آخر
                    val final = if (cleaned.size > MAX_DEDUP_KEYS) {
                        cleaned.takeLast(MAX_DEDUP_KEYS)
                    } else {
                        cleaned
                    }

                    file.writeText(final.joinToString("\n"))
                } catch (_: Exception) {}
            }
        }
    }

    // =====================================================
    // QUEUE
    // =====================================================
    private suspend fun saveToQueue(payload: JSONObject) {
        queueMutex.withLock {
            withContext(Dispatchers.IO) {
                try {
                    val ctx = context ?: return@withContext
                    val file = File(ctx.filesDir, queueFileName)
                    file.appendText(payload.toString() + "\n")
                } catch (_: Exception) {}
            }
        }
    }

    suspend fun drainQueue() {
        sendMutex.withLock {
            drainQueueLocked()
        }
    }

    private suspend fun drainQueueLocked() {
        withContext(Dispatchers.IO) {
            try {
                val ctx = context ?: return@withContext
                val file = File(ctx.filesDir, queueFileName)
                if (!file.exists()) return@withContext

                val lines = file.readLines().toMutableList()
                val iterator = lines.iterator()
                var changed = false

                while (iterator.hasNext()) {
                    val line = iterator.next()
                    try {
                        val json = JSONObject(line)
                        val text = json.getString("text")
                        val time = json.getLong("time")
                        val dedupKey = json.optString("dedupKey", "")

                        // بررسی تکرار
                        if (dedupKey.isNotBlank() && isDuplicate(dedupKey)) {
                            iterator.remove()
                            changed = true
                            continue
                        }

                        delay(5000)

                        val message = buildMessage(text, time)
                        if (message.isBlank()) {
                            iterator.remove()
                            changed = true
                            continue
                        }

                        val success = sendToRubika(message)
                        if (success) {
                            if (dedupKey.isNotBlank()) {
                                markAsSent(dedupKey)
                            }
                            iterator.remove()
                            changed = true
                        } else {
                            break
                        }
                    } catch (_: Exception) {
                        iterator.remove()
                        changed = true
                        continue
                    }
                }

                if (changed) {
                    if (lines.isEmpty()) {
                        file.delete()
                    } else {
                        file.writeText(lines.joinToString("\n") + "\n")
                    }
                }
            } catch (_: Exception) {}
        }
    }
}
