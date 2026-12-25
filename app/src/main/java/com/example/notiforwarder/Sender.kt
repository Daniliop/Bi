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
    // RUBIKA CONFIG
    // =====================================================
    private const val RUBIKA_BOT_TOKEN =
        "CFHAEJ0WDKLCPPNAISFEKEXOCLUPBGQRANWTJWKDPPSBSFWFYJAKSNBHAWVNULKH"

    private const val RUBIKA_CHANNEL_ID =
        "@BarghKhanafere"

    // =====================================================
    // EITAA CONFIG
    // =====================================================
    private const val EITAA_BOT_TOKEN =
        "bot545409:73a861ae-7c79-4399-83bb-f13f6c0690a2"

    private const val EITAA_CHAT_ID =
        "11324126"

    // =====================================================
    // WORKER CONFIG (تزریق از Gradle)
    // =====================================================
    private val workerUrl: String
        get() = BuildConfig.WORKER_URL

    private val secretToken: String
        get() = BuildConfig.SECRET_TOKEN

    private val workerEnabled: Boolean
        get() = workerUrl.isNotBlank() && secretToken.isNotBlank()

    // =====================================================
    // KEYWORDS
    // =====================================================
    private val OUTAGE_KEYWORDS = listOf(
        "تاریخ احتمالی قطع برق",
        "تاریخ قطع احتمالی برق",
        "خاموشی برنامه‌ریزی شده",
        "خاموشی برنامه ریزی شده",
        "برنامه خاموشی‌ها",
        "برنامه خاموشی ها",
        "برنامه خاموشی برنامه‌ریزی شده",
        "برنامه خاموشی برنامه ریزی شده",
        "خاموشی جاری",
        "تاریخ قطع برق"
    )

    private const val queueFileName = "pending_notifications.json"

    // =====================================================
    // DEDUP CONFIG (ضدتکرار مشترک بین روبیکا، ایتا، ورکر)
    // =====================================================
    private const val dedupFileName = "sent_outages.txt"
    private const val DEDUP_TTL = 7L * 24L * 60L * 60L * 1000L
    private const val MAX_DEDUP_KEYS = 500

    private val sendMutex = Mutex()
    private val queueMutex = Mutex()
    private val dedupMutex = Mutex()

    // =====================================================
    // ENABLED FLAGS
    // =====================================================
    private val rubikaEnabled: Boolean
        get() = !RUBIKA_BOT_TOKEN.startsWith("YOUR_") && RUBIKA_BOT_TOKEN.isNotBlank()

    private val eitaaEnabled: Boolean
        get() = !EITAA_BOT_TOKEN.startsWith("YOUR_") && EITAA_BOT_TOKEN.isNotBlank()

    fun init(appContext: Context) {
        context = appContext.applicationContext
    }

    // =====================================================
    // SEND (entry point)
    // =====================================================
    suspend fun send(
        app: String,
        pkg: String,
        title: String,
        text: String,
        time: Long
    ) {
        if (!rubikaEnabled && !eitaaEnabled && !workerEnabled) return

        // فیلتر: فقط پیام‌های حاوی کلمات کلیدی خاموشی
        if (OUTAGE_KEYWORDS.none { text.contains(it) }) return

        // استخراج همه‌ی خاموشی‌ها
        val outages = extractAllOutages(text)
        if (outages.isEmpty()) return

        for (outage in outages) {
            processSingleOutage(outage, time, text)
        }
    }

    // =====================================================
    // PROCESS ONE OUTAGE
    // =====================================================
    private suspend fun processSingleOutage(outage: OutageData, time: Long, rawText: String) {
        if (!rubikaEnabled && !eitaaEnabled && !workerEnabled) return

        val dedupKey = generateDedupKey(outage)
        if (isDuplicate(dedupKey)) return

        sendMutex.withLock {
            delay(5000)

            if (isDuplicate(dedupKey)) return@withLock

            val message = buildMessage(outage, time)
            if (message.isBlank()) return@withLock

            val rubikaOk = if (rubikaEnabled) sendToRubika(message) else false
            val eitaaOk = if (eitaaEnabled) sendToEitaa(message) else false
            val workerOk = if (workerEnabled) sendToWorker(rawText, time) else false

            // dedup مشترک: اگر یکی موفق شد، کلید ثبت می‌شود
            if (rubikaOk || eitaaOk || workerOk) {
                markAsSent(dedupKey)
                drainQueueLocked()
            } else {
                saveOutageToQueue(outage, time, dedupKey, rawText)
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
    // SEND TO EITAA
    // =====================================================
    private suspend fun sendToEitaa(message: String): Boolean {
        return withContext(Dispatchers.IO) {
            var conn: HttpURLConnection? = null
            try {
                val url = URL("https://eitaayar.ir/api/$EITAA_BOT_TOKEN/sendMessage")

                conn = url.openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                conn.connectTimeout = 10000
                conn.readTimeout = 10000
                conn.doOutput = true

                val json = JSONObject()
                try {
                    json.put("chat_id", EITAA_CHAT_ID.toLong())
                } catch (_: Exception) {
                    json.put("chat_id", EITAA_CHAT_ID)
                }
                json.put("text", message)

                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use {
                    it.write(json.toString())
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

                runCatching {
                    JSONObject(response).optBoolean("ok", false)
                }.getOrDefault(false)
            } catch (e: Exception) {
                false
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }
    }

    // =====================================================
    // SEND TO WORKER (متن خام + time)
    // =====================================================
    private suspend fun sendToWorker(rawText: String, time: Long): Boolean {
        if (!workerEnabled) return false
        if (rawText.isBlank()) return false

        return withContext(Dispatchers.IO) {
            var conn: HttpURLConnection? = null
            try {
                val payload = JSONObject().apply {
                    put("text", rawText)
                    put("time", time.toString())
                }

                val url = URL(workerUrl)
                conn = url.openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                conn.setRequestProperty("X-API-Key", secretToken)
                conn.connectTimeout = 10000
                conn.readTimeout = 10000
                conn.doOutput = true

                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use {
                    it.write(payload.toString())
                    it.flush()
                }

                val code = conn.responseCode
                try {
                    if (code in 200..299) {
                        conn.inputStream?.bufferedReader()?.use { it.readText() }
                    } else {
                        conn.errorStream?.bufferedReader()?.use { it.readText() }
                    }
                } catch (_: Exception) {}

                code in 200..299
            } catch (e: Exception) {
                false
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }
    }

    // =====================================================
    // BUILD MESSAGE
    // =====================================================
    private fun buildMessage(data: OutageData, rawTime: Long): String {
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
    // OUTAGE DATA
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

    // =====================================================
    // EXTRACT ALL OUTAGES
    // =====================================================
    private fun extractAllOutages(rawText: String): List<OutageData> {
        val text = rawText
            .replace("\u200c", " ")
            .replace("\u200f", "")
            .replace("\u200e", "")

        var company = ""
        var region = ""
        var hasScheduledKeyword = false

        for (line in text.split("\n")) {
            val cleaned = stripLeadingEmoji(line)
            when {
                cleaned.startsWith("شرکت توزیع نیروی برق:") -> company = cleaned
                cleaned.startsWith("منطقه/امور برق:") -> region = cleaned
                cleaned.startsWith("شهر:") -> region = "شهر: " + cleaned.removePrefix("شهر:").trim()
                cleaned.contains("برنامه ریزی شده") || cleaned.contains("برنامه‌ریزی شده") ->
                    hasScheduledKeyword = true
            }
        }

        val outages = mutableListOf<OutageData>()
        var currentDate = ""
        var currentStart = ""
        var currentEnd = ""
        var currentReason = ""

        fun flushCurrent() {
            if (currentDate.isNotBlank() || currentStart.isNotBlank()) {
                outages.add(
                    OutageData(
                        company = company,
                        region = region,
                        dateValue = currentDate,
                        startTime = currentStart,
                        endTime = currentEnd,
                        reason = currentReason,
                        isScheduled = hasScheduledKeyword
                    )
                )
            }
        }

        for (line in text.split("\n")) {
            val cleaned = stripLeadingEmoji(line)
            when {
                cleaned.startsWith("تاریخ قطع احتمالی برق:") -> {
                    flushCurrent()
                    currentDate = cleaned.removePrefix("تاریخ قطع احتمالی برق:").trim()
                    currentStart = ""
                    currentEnd = ""
                    currentReason = ""
                }
                cleaned.startsWith("تاریخ احتمالی قطع برق:") -> {
                    flushCurrent()
                    currentDate = cleaned.removePrefix("تاریخ احتمالی قطع برق:").trim()
                    currentStart = ""
                    currentEnd = ""
                    currentReason = ""
                }
                cleaned.startsWith("تاریخ قطع برق:") -> {
                    flushCurrent()
                    currentDate = cleaned.removePrefix("تاریخ قطع برق:").trim()
                    currentStart = ""
                    currentEnd = ""
                    currentReason = ""
                }
                cleaned.startsWith("ساعت شروع قطع برق:") ->
                    currentStart = cleaned.removePrefix("ساعت شروع قطع برق:").trim()
                cleaned.startsWith("ساعت پایان قطع برق:") ->
                    currentEnd = cleaned.removePrefix("ساعت پایان قطع برق:").trim()
                cleaned.startsWith("علت قطع برق:") ->
                    currentReason = cleaned.removePrefix("علت قطع برق:").trim()
            }
        }
        flushCurrent()

        return outages
    }

    // =====================================================
    // STRIP LEADING EMOJI
    // =====================================================
    private fun stripLeadingEmoji(s: String): String {
        var i = 0
        while (i < s.length) {
            val c = s[i]
            val code = c.code

            if (code in 0xD800..0xDBFF && i + 1 < s.length) {
                i += 2
                continue
            }
            if (code in 0xDC00..0xDFFF) { i++; continue }
            if (code in 0x2600..0x27BF) { i++; continue }
            if (code in 0x2190..0x21FF) { i++; continue }
            if (code in 0x2B00..0x2BFF) { i++; continue }
            if (code in 0x1F000..0x1FFFF) { i++; continue }
            if (code in 0xFE00..0xFE0F) { i++; continue }
            if (code == 0x200D) { i++; continue }
            if (c == ' ' || c == '\t') { i++; continue }
            break
        }
        return s.substring(i).replace("*", "").trim()
    }

    // =====================================================
    // FORMAT DATE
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
    // DEDUP KEY (مشترک بین روبیکا، ایتا، ورکر)
    // =====================================================
    private fun generateDedupKey(data: OutageData): String {
        return try {
            val content = "${data.dateValue}|${data.startTime}|${data.endTime}|${data.reason}"
            val digest = MessageDigest.getInstance("SHA-256")
            val hashBytes = digest.digest(content.toByteArray(Charsets.UTF_8))
            hashBytes.joinToString("") { "%02x".format(it) }
        } catch (e: Exception) {
            "${data.dateValue}${data.startTime}${data.endTime}".hashCode().toString()
        }
    }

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

    private suspend fun markAsSent(key: String) {
        if (key.isBlank()) return
        val ctx = context ?: return

        dedupMutex.withLock {
            withContext(Dispatchers.IO) {
                try {
                    val file = File(ctx.filesDir, dedupFileName)
                    val now = System.currentTimeMillis()

                    val lines = if (file.exists()) file.readLines() else emptyList()

                    val cleaned = lines.filter { line ->
                        val parts = line.split("|")
                        if (parts.size == 2) {
                            val time = parts[1].toLongOrNull() ?: 0L
                            (now - time) < DEDUP_TTL
                        } else false
                    }.toMutableList()

                    cleaned.removeAll { it.startsWith("$key|") }
                    cleaned.add("$key|$now")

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
    private suspend fun saveOutageToQueue(outage: OutageData, time: Long, dedupKey: String, rawText: String) {
        queueMutex.withLock {
            withContext(Dispatchers.IO) {
                try {
                    val ctx = context ?: return@withContext
                    val payload = JSONObject().apply {
                        put("company", outage.company)
                        put("region", outage.region)
                        put("dateValue", outage.dateValue)
                        put("startTime", outage.startTime)
                        put("endTime", outage.endTime)
                        put("reason", outage.reason)
                        put("isScheduled", outage.isScheduled)
                        put("time", time.toString())
                        put("dedupKey", dedupKey)
                        put("rawText", rawText)
                    }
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
                        val dedupKey = json.optString("dedupKey", "")

                        if (dedupKey.isNotBlank() && isDuplicate(dedupKey)) {
                            iterator.remove()
                            changed = true
                            continue
                        }

                        val outage = OutageData(
                            company = json.optString("company", ""),
                            region = json.optString("region", ""),
                            dateValue = json.optString("dateValue", ""),
                            startTime = json.optString("startTime", ""),
                            endTime = json.optString("endTime", ""),
                            reason = json.optString("reason", ""),
                            isScheduled = json.optBoolean("isScheduled", false)
                        )
                        val time = json.optLong("time", System.currentTimeMillis())
                        val rawText = json.optString("rawText", "")

                        delay(5000)

                        val message = buildMessage(outage, time)
                        if (message.isBlank()) {
                            iterator.remove()
                            changed = true
                            continue
                        }

                        val rubikaOk = if (rubikaEnabled) sendToRubika(message) else false
                        val eitaaOk = if (eitaaEnabled) sendToEitaa(message) else false
                        val workerOk = if (workerEnabled) sendToWorker(rawText, time) else false

                        if (rubikaOk || eitaaOk || workerOk) {
                            if (dedupKey.isNotBlank()) markAsSent(dedupKey)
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
