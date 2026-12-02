package com.maven.notafraud.voice

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.maven.notafraud.Graph
import com.maven.notafraud.core.voice.VoiceLog
import com.maven.notafraud.core.voice.VoiceStatus
import com.maven.notafraud.notify.Notifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URL
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection

/** The API key lives in private prefs, not in data.json, so a backup export never carries it. */
object VoicePrefs {
    private fun p(ctx: Context) = ctx.getSharedPreferences("voice", Context.MODE_PRIVATE)
    fun apiKey(ctx: Context): String? = p(ctx).getString("apiKey", null)?.trim()?.ifBlank { null }
    fun setApiKey(ctx: Context, key: String?) = p(ctx).edit().putString("apiKey", key?.trim()).apply()
}

/** One-shot call to the Claude Messages API. */
object ClaudeClient {
    sealed interface Reply {
        data class Ok(val text: String) : Reply
        data class Err(val message: String, val retry: Boolean) : Reply
    }

    private const val SYSTEM =
        "You are answering a quick question that was spoken into smart glasses and turned into text by speech " +
            "recognition, so a word may be misheard: go with the most likely meaning. Answer briefly and directly in " +
            "plain text with no markdown; it is read in a phone notification. Use a short list only when it really helps."

    fun ask(key: String, model: String, prompt: String): Reply = try {
        val body = JSONObject()
            .put("model", model)
            .put("max_tokens", 1024)
            .put("system", SYSTEM)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", prompt)))
        val c = URL("https://api.anthropic.com/v1/messages").openConnection() as HttpsURLConnection
        c.requestMethod = "POST"
        c.connectTimeout = 15_000
        c.readTimeout = 120_000
        c.doOutput = true
        c.setRequestProperty("content-type", "application/json")
        c.setRequestProperty("x-api-key", key)
        c.setRequestProperty("anthropic-version", "2023-06-01")
        c.outputStream.use { it.write(body.toString().toByteArray()) }
        val code = c.responseCode
        val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
        c.disconnect()
        if (code in 200..299) {
            val content = JSONObject(text).getJSONArray("content")
            val out = (0 until content.length()).map { content.getJSONObject(it) }
                .filter { it.optString("type") == "text" }.joinToString("\n") { it.optString("text") }.trim()
            if (out.isBlank()) Reply.Err("Empty answer", retry = false) else Reply.Ok(out)
        } else {
            val msg = runCatching { JSONObject(text).getJSONObject("error").getString("message") }.getOrNull() ?: "HTTP $code"
            val hint = when (code) {
                401 -> "API key rejected: $msg"
                404 -> "Model not found ($model): $msg"
                else -> msg
            }
            Reply.Err(hint, retry = code == 429 || code >= 500)
        }
    } catch (e: IOException) {
        Reply.Err("No connection (${e.javaClass.simpleName})", retry = true)
    } catch (e: Exception) {
        Reply.Err(e.message ?: e.javaClass.simpleName, retry = false)
    }
}

/** Sends a waiting prompt to Claude, saves the answer and posts it as a notification. Survives the listener closing. */
class ClaudeWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val ctx = applicationContext
        Graph.init(ctx)
        val id = inputData.getString(KEY_ID) ?: return Result.success()
        val entry = Graph.data.voice.firstOrNull { it.id == id } ?: return Result.success()
        if (entry.status == VoiceStatus.DONE) return Result.success()
        val key = VoicePrefs.apiKey(ctx)
        if (key == null) {
            fail(ctx, id, entry.text, "No Claude API key yet. Add it in More → Voice assistant.")
            return Result.success()
        }
        return when (val r = withContext(Dispatchers.IO) { ClaudeClient.ask(key, Graph.data.settings.voiceModel, entry.text) }) {
            is ClaudeClient.Reply.Ok -> {
                Graph.update { VoiceLog.answered(it, id, r.text, Graph.now()) }
                Notifier.postClaude(ctx, id, entry.text, r.text)
                if (Graph.data.settings.voiceReadAnswers) runCatching { Speaker.say(ctx, r.text, Graph.data.settings) }
                Result.success()
            }
            is ClaudeClient.Reply.Err -> if (r.retry && runAttemptCount < 3) Result.retry() else {
                fail(ctx, id, entry.text, r.message)
                Result.success()
            }
        }
    }

    private fun fail(ctx: Context, id: String, prompt: String, msg: String) {
        Graph.update { VoiceLog.failed(it, id, msg, Graph.now()) }
        Notifier.postClaude(ctx, id, prompt, "Couldn't get an answer: $msg", failed = true)
    }

    companion object {
        const val KEY_ID = "id"

        fun enqueue(ctx: Context, id: String) {
            val req = OneTimeWorkRequestBuilder<ClaudeWorker>()
                .setInputData(workDataOf(KEY_ID to id))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(ctx).enqueueUniqueWork("claude-$id", ExistingWorkPolicy.REPLACE, req)
        }
    }
}
