package com.example.notiforwarderPANEL

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

object Sender {

    private var context: Context? = null

    private val WORKER_URL = BuildConfig.WORKER_URL
    private val SECRET_TOKEN = BuildConfig.SECRET_TOKEN

    private const val queueFileName =
        "pending_notifications.json"

    private val mutex = Mutex()
    private val sendMutex = Mutex()

    fun init(appContext: Context) {
        context = appContext.applicationContext
    }

    // ======================================================
    // SEND NEW NOTIFICATION
    // ======================================================

    suspend fun send(
        app: String,
        pkg: String,
        title: String,
        text: String,
        time: Long
    ) {

        sendMutex.withLock {

            // ۵ ثانیه تأخیر
            delay(5000)

            if (
                WORKER_URL.isBlank() ||
                SECRET_TOKEN.isBlank()
            ) {
                return
            }

            val payload =
                JSONObject().apply {

                    put("app", app)
                    put("package", pkg)
                    put("title", title)
                    put("text", text)
                    put("time", time.toString())
                }

            val success =
                sendToServer(payload)

            if (success) {

                // مهم:
                // اینجا drainQueueLocked صدا زده می‌شود
                // تا دوباره sendMutex گرفته نشود.
                drainQueueLocked()

            } else {

                saveToQueue(payload)
            }
        }
    }

    // ======================================================
    // SEND TO WORKER
    // ======================================================

    private suspend fun sendToServer(
        payload: JSONObject
    ): Boolean {

        return withContext(Dispatchers.IO) {

            var conn: HttpURLConnection? = null

            try {

                val url =
                    URL(WORKER_URL)

                conn =
                    url.openConnection()
                        as HttpURLConnection

                conn.requestMethod =
                    "POST"

                conn.setRequestProperty(
                    "Content-Type",
                    "application/json"
                )

                conn.setRequestProperty(
                    "X-API-Key",
                    SECRET_TOKEN
                )

                conn.connectTimeout =
                    10000

                conn.readTimeout =
                    10000

                conn.doOutput =
                    true

                OutputStreamWriter(
                    conn.outputStream
                ).use { writer ->

                    writer.write(
                        payload.toString()
                    )

                    writer.flush()
                }

                val code =
                    conn.responseCode

                // فقط برای Worker فعلی:
                // HTTP 2xx به‌عنوان موفقیت کافی است.
                code in 200..299

            } catch (_: Exception) {

                false

            } finally {

                conn?.disconnect()
            }
        }
    }

    // ======================================================
    // SAVE TO QUEUE
    // ======================================================

    private suspend fun saveToQueue(
        payload: JSONObject
    ) {

        mutex.withLock {

            withContext(Dispatchers.IO) {

                try {

                    val ctx =
                        context
                            ?: return@withContext

                    if (
                        payload.length() <= 2
                    ) {
                        return@withContext
                    }

                    val file =
                        File(
                            ctx.filesDir,
                            queueFileName
                        )

                    file.appendText(
                        payload.toString() + "\n"
                    )

                } catch (_: Exception) {
                }
            }
        }
    }

    // ======================================================
    // DRAIN QUEUE
    // ======================================================

    suspend fun drainQueue() {

        sendMutex.withLock {

            drainQueueLocked()
        }
    }

    // ======================================================
    // DRAIN QUEUE INTERNAL
    // بدون گرفتن دوباره sendMutex
    // ======================================================

    private suspend fun drainQueueLocked() {

        withContext(Dispatchers.IO) {

            try {

                val ctx =
                    context
                        ?: return@withContext

                val file =
                    File(
                        ctx.filesDir,
                        queueFileName
                    )

                if (!file.exists()) {
                    return@withContext
                }

                val lines =
                    file.readLines()
                        .toMutableList()

                val iterator =
                    lines.iterator()

                var changed =
                    false

                while (iterator.hasNext()) {

                    val line =
                        iterator.next()

                    try {

                        val json =
                            JSONObject(line)

                        // ۵ ثانیه قبل از هر ارسال صف
                        delay(5000)

                        val success =
                            sendToServer(json)

                        if (success) {

                            iterator.remove()

                            changed =
                                true

                        } else {

                            // اگر سرور/اینترنت مشکل داشت،
                            // این پیام و پیام‌های بعدی
                            // در صف باقی بمانند.
                            break
                        }

                    } catch (_: Exception) {

                        // پیام خراب:
                        // فقط همان رکورد حذف می‌شود
                        // و صف ادامه پیدا می‌کند.
                        iterator.remove()

                        changed =
                            true

                        continue
                    }
                }

                if (changed) {

                    if (lines.isEmpty()) {

                        file.delete()

                    } else {

                        file.writeText(
                            lines.joinToString(
                                "\n"
                            ) + "\n"
                        )
                    }
                }

            } catch (_: Exception) {
            }
        }
    }
}
