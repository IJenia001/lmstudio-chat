package com.eal.lmstudiochat.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

class LmException(message: String, val retryable: Boolean = false) : Exception(message)

data class StreamPiece(
    val content: String = "",
    val reasoning: String = "",
    val finishReason: String? = null,
)

class LmStudioClient {
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        // Tokens must keep arriving. A socket left half-open after the computer sleeps
        // otherwise blocks the reply forever, because a zero timeout never fires.
        .readTimeout(5, TimeUnit.MINUTES)
        .writeTimeout(60, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val shortHttp = http.newBuilder()
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(40, TimeUnit.SECONDS)
        .build()

    private val probeHttp = http.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .build()

    fun listModels(baseUrl: String, apiKey: String): List<RemoteModel> {
        val root = normalizeBaseUrl(baseUrl)
        val native = runCatching { getJson(root, apiKey, "/api/v1/models") }.getOrNull()
        if (native != null && native.has("models")) {
            return parseNativeModels(native)
        }
        val openai = getJson(root, apiKey, "/v1/models")
        return parseOpenAiModels(openai)
    }

    /** Unloads every loaded instance. LM Studio unloads one instance per request. */
    fun unloadAll(baseUrl: String, apiKey: String): Int {
        val root = normalizeBaseUrl(baseUrl)
        if (root.isBlank()) throw LmException("Укажите адрес сервера")
        val native = getJson(root, apiKey, "/api/v1/models")
        if (!native.has("models")) throw LmException("Сервер не поддерживает выгрузку моделей")
        val ids = loadedInstanceIds(native)
        if (ids.isEmpty()) return 0
        var unloaded = 0
        var lastError: String? = null
        for (id in ids) {
            val body = JSONObject().put("instance_id", id).toString().toRequestBody(JSON)
            val request = Request.Builder()
                .url("$root/api/v1/models/unload")
                .header("Authorization", "Bearer ${apiKey.trim()}")
                .post(body)
                .build()
            shortHttp.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (response.isSuccessful) {
                    unloaded += 1
                } else {
                    lastError = errorMessage(text, response.code)
                }
            }
        }
        if (unloaded == 0) throw LmException(lastError ?: "Не удалось выгрузить модели")
        return unloaded
    }

    suspend fun streamChat(
        settings: AppSettings,
        history: List<ChatMessage>,
        imageDataUrl: (String) -> String,
        contextLength: Int = 0,
        onPiece: suspend (StreamPiece) -> Unit,
    ) {
        val root = normalizeBaseUrl(settings.baseUrl)
        if (root.isBlank()) throw LmException("Укажите адрес сервера")
        if (settings.model.isBlank()) throw LmException("Выберите модель")

        val withImages = history.any { it.imagePath != null }
        var emitted = false
        awaitServer(root, settings.apiKey)
        try {
            postChat(root, settings, history, imageDataUrl, rawBase64 = false, contextLength) { piece ->
                emitted = true
                onPiece(piece)
            }
        } catch (error: LmException) {
            val imageRetry = !emitted && withImages &&
                error.message.orEmpty().contains("base64", ignoreCase = true)
            if (imageRetry) {
                postChat(root, settings, history, imageDataUrl, rawBase64 = true, contextLength, onPiece)
                return
            }
            if (!emitted && error.retryable) {
                http.connectionPool.evictAll()
                awaitServer(root, settings.apiKey)
                postChat(root, settings, history, imageDataUrl, rawBase64 = false, contextLength) { piece ->
                    emitted = true
                    onPiece(piece)
                }
                return
            }
            throw error
        }
    }

    /**
     * After the computer wakes, pooled sockets are often already dead.
     * A short probe fails quickly instead of leaving the chat on the spinner.
     */
    private suspend fun awaitServer(root: String, apiKey: String) = withContext(Dispatchers.IO) {
        http.connectionPool.evictAll()
        var last: Exception? = null
        repeat(4) { attempt ->
            try {
                probe(root, apiKey)
                return@withContext
            } catch (error: Exception) {
                last = error
                if (attempt < 3) Thread.sleep(1_500)
            }
        }
        val detail = last?.message?.takeIf { it.isNotBlank() }
        throw LmException(
            detail ?: "Сервер не отвечает. Проверьте, что компьютер вышел из сна и LM Studio запущен.",
        )
    }

    private fun probe(root: String, apiKey: String) {
        val request = Request.Builder()
            .url("$root/api/v1/models")
            .header("Authorization", "Bearer ${apiKey.trim()}")
            .header("Connection", "close")
            .get()
            .build()
        probeHttp.newCall(request).execute().use { response ->
            if (response.isSuccessful) return
            val text = response.body?.string().orEmpty()
            if (response.code == 404) {
                getJson(root, apiKey, "/v1/models")
                return
            }
            throw LmException(errorMessage(text, response.code))
        }
    }

    private suspend fun postChat(
        root: String,
        settings: AppSettings,
        history: List<ChatMessage>,
        imageDataUrl: (String) -> String,
        rawBase64: Boolean,
        contextLength: Int,
        onPiece: suspend (StreamPiece) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val sized = sizeRequest(
            messagesJson(settings, history, imageDataUrl, rawBase64),
            contextLength,
            settings.maxTokens,
        )
        val payload = JSONObject()
            .put("model", settings.model)
            .put("stream", true)
            .put("temperature", 0.7)
            .put("max_tokens", sized.maxTokens)
            .put("messages", sized.messages)
        if (!settings.showReasoning) {
            payload.put("reasoning_effort", "none")
        }

        val request = Request.Builder()
            .url("$root/v1/chat/completions")
            .header("Authorization", "Bearer ${settings.apiKey.trim()}")
            .header("Accept", "text/event-stream")
            .header("Connection", "close")
            .post(payload.toString().toRequestBody(JSON))
            .build()

        val call = http.newCall(request)
        coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        try {
            call.execute().use { response ->
                val body = response.body ?: throw LmException("Пустой ответ сервера")
                if (!response.isSuccessful) {
                    throw LmException(errorMessage(body.string(), response.code))
                }
                val contentType = body.contentType()?.toString().orEmpty()
                if (!contentType.contains("event-stream") && !contentType.contains("text/plain")) {
                    val text = body.string()
                    val json = JSONObject(text)
                    if (json.has("error")) throw LmException(errorMessage(text, response.code))
                    onPiece(parsePiece(json))
                    return@use
                }
                val source = body.source()
                while (isActive) {
                    val line = source.readUtf8Line() ?: break
                    val trimmed = line.trim()
                    if (!trimmed.startsWith("data:")) continue
                    val data = trimmed.removePrefix("data:").trim()
                    if (data.isEmpty()) continue
                    if (data == "[DONE]") break
                    val json = runCatching { JSONObject(data) }.getOrNull() ?: continue
                    if (json.has("error")) throw LmException(errorMessage(data, response.code))
                    onPiece(parsePiece(json))
                }
            }
        } catch (error: IOException) {
            if (!isActive) throw CancellationException("Запрос остановлен")
            throw LmException(networkMessage(error), retryable = true)
        }
    }

    private fun getJson(root: String, apiKey: String, path: String): JSONObject {
        val request = Request.Builder()
            .url(root + path)
            .header("Authorization", "Bearer ${apiKey.trim()}")
            .get()
            .build()
        shortHttp.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw LmException(errorMessage(text, response.code))
            return JSONObject(text.ifBlank { "{}" })
        }
    }

    private fun messagesJson(
        settings: AppSettings,
        history: List<ChatMessage>,
        imageDataUrl: (String) -> String,
        rawBase64: Boolean,
    ): JSONArray {
        val messages = JSONArray()
        settings.systemPrompt()?.let { prompt ->
            messages.put(
                JSONObject()
                    .put("role", "system")
                    .put("content", prompt),
            )
        }
        history.filter { !it.error }.forEach { message ->
            val role = if (message.role == Role.User) "user" else "assistant"
            val image = message.imagePath
            if (image != null && message.role == Role.User) {
                val dataUrl = imageDataUrl(image)
                val url = if (rawBase64) dataUrl.substringAfter("base64,", dataUrl) else dataUrl
                val parts = JSONArray()
                val text = message.promptText().ifBlank { "Посмотри на изображение." }
                parts.put(JSONObject().put("type", "text").put("text", text))
                parts.put(
                    JSONObject()
                        .put("type", "image_url")
                        .put("image_url", JSONObject().put("url", url)),
                )
                messages.put(JSONObject().put("role", role).put("content", parts))
            } else {
                val content = when (message.role) {
                    Role.User -> message.promptText()
                    Role.Assistant -> message.text.ifBlank { message.reasoning }
                }
                if (content.isBlank()) return@forEach
                messages.put(
                    JSONObject()
                        .put("role", role)
                        .put("content", content),
                )
            }
        }
        return alternateRoles(messages)
    }

    /**
     * Gemma and similar chat templates reject a history where two user or two
     * assistant messages follow each other. Failed replies are omitted, so the
     * next user message has to be merged into the previous one.
     */
    private fun alternateRoles(messages: JSONArray): JSONArray {
        val out = JSONArray()
        val dialog = mutableListOf<JSONObject>()
        for (i in 0 until messages.length()) {
            val message = messages.getJSONObject(i)
            val role = message.optString("role")
            if (role == "system" && dialog.isEmpty() && out.length() == 0) {
                out.put(message)
                continue
            }
            if (role != "user" && role != "assistant") continue
            if (dialog.isEmpty()) {
                if (role == "assistant") continue
                dialog += message
                continue
            }
            val previous = dialog.last()
            if (previous.optString("role") == role) {
                dialog[dialog.lastIndex] = mergeMessages(previous, message)
            } else {
                dialog += message
            }
        }
        dialog.forEach { out.put(it) }
        return out
    }

    private fun mergeMessages(left: JSONObject, right: JSONObject): JSONObject {
        val leftContent = left.get("content")
        val rightContent = right.get("content")
        val content = if (leftContent is String && rightContent is String) {
            leftContent.trimEnd() + "\n\n" + rightContent.trimStart()
        } else {
            val parts = JSONArray()
            appendContent(parts, leftContent)
            appendContent(parts, rightContent)
            parts
        }
        return JSONObject()
            .put("role", left.optString("role"))
            .put("content", content)
    }

    private fun appendContent(parts: JSONArray, content: Any) {
        when (content) {
            is JSONArray -> {
                for (i in 0 until content.length()) parts.put(content.get(i))
            }
            else -> parts.put(JSONObject().put("type", "text").put("text", content.toString()))
        }
    }

    private data class SizedRequest(val messages: JSONArray, val maxTokens: Int)

    /**
     * A long file plus the chat history can be larger than the loaded context.
     * Ministral then fails inside its chat template instead of answering.
     */
    private fun sizeRequest(messages: JSONArray, contextLength: Int, requestedMaxTokens: Int): SizedRequest {
        val context = if (contextLength >= 2048) contextLength else 8192
        val requested = requestedMaxTokens.coerceIn(64, 32768)
        val replyReserve = minOf(requested, maxOf(512, context / 3)).coerceAtMost(context - 512)
        val promptBudget = (context - replyReserve - 128).coerceAtLeast(512)
        val fitted = fitMessages(messages, promptBudget)
        val reply = minOf(requested, (context - estimateMessages(fitted) - 64).coerceAtLeast(256))
        return SizedRequest(fitted, reply)
    }

    private fun fitMessages(messages: JSONArray, budget: Int): JSONArray {
        if (estimateMessages(messages) <= budget) return messages
        val system = messages.optJSONObject(0)?.takeIf { it.optString("role") == "system" }
        val start = if (system != null) 1 else 0
        val dialog = (start until messages.length()).map { messages.getJSONObject(it) }
        var used = system?.let { estimateMessage(it) } ?: 0
        val kept = ArrayDeque<JSONObject>()
        for (index in dialog.indices.reversed()) {
            val message = dialog[index]
            val cost = estimateMessage(message)
            if (kept.isEmpty()) {
                val room = (budget - used).coerceAtLeast(256)
                val fitted = if (cost <= room) message else truncateMessage(message, room)
                kept.addFirst(fitted)
                used += estimateMessage(fitted)
                continue
            }
            if (used + cost > budget) continue
            kept.addFirst(message)
            used += cost
        }
        while (kept.isNotEmpty() && kept.first().optString("role") != "user") {
            used -= estimateMessage(kept.removeFirst())
        }
        val out = JSONArray()
        system?.let { out.put(it) }
        kept.forEach { out.put(it) }
        return out
    }

    private fun truncateMessage(message: JSONObject, tokenBudget: Int): JSONObject {
        val note = "\n\n[Текст обрезан: в контекст модели поместилась только часть.]"
        val charBudget = (tokenBudget * 2 - note.length).coerceAtLeast(400)
        val content = message.opt("content")
        val shortened = when (content) {
            is String -> content.take(charBudget) + note
            is JSONArray -> JSONArray().apply {
                for (index in 0 until content.length()) {
                    val part = content.optJSONObject(index) ?: continue
                    val text = part.optString("text")
                    if (part.optString("type") == "text" && text.length > charBudget) {
                        put(JSONObject(part.toString()).put("text", text.take(charBudget) + note))
                    } else {
                        put(part)
                    }
                }
            }
            else -> return message
        }
        return JSONObject().put("role", message.optString("role")).put("content", shortened)
    }

    private fun estimateMessages(messages: JSONArray): Int {
        var total = 0
        for (index in 0 until messages.length()) {
            total += estimateMessage(messages.getJSONObject(index))
        }
        return total
    }

    private fun estimateMessage(message: JSONObject): Int {
        val content = message.opt("content")
        val chars = when (content) {
            is String -> content.length
            is JSONArray -> {
                var sum = 0
                for (index in 0 until content.length()) {
                    val part = content.optJSONObject(index) ?: continue
                    sum += if (part.optString("type") == "text") part.optString("text").length else 256
                }
                sum
            }
            else -> content?.toString()?.length ?: 0
        }
        return chars / 2 + 8
    }

    private fun loadedInstanceIds(json: JSONObject): List<String> {
        val models = json.optJSONArray("models") ?: return emptyList()
        return buildList {
            for (i in 0 until models.length()) {
                val instances = models.optJSONObject(i)?.optJSONArray("loaded_instances") ?: continue
                for (j in 0 until instances.length()) {
                    val id = instances.optJSONObject(j)?.optString("id").orEmpty()
                    if (id.isNotBlank()) add(id)
                }
            }
        }
    }

    private fun parseNativeModels(json: JSONObject): List<RemoteModel> {
        val array = json.optJSONArray("models") ?: JSONArray()
        return buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val id = item.optString("key")
                if (item.optString("type") != "llm" || id.isBlank()) continue
                val instances = item.optJSONArray("loaded_instances")
                val loaded = (instances?.length() ?: 0) > 0
                val loadedContext = instances?.optJSONObject(0)
                    ?.optJSONObject("config")
                    ?.optInt("context_length", 0) ?: 0
                val vision = item.optJSONObject("capabilities")?.optBoolean("vision") == true
                add(
                    RemoteModel(
                        id = id,
                        name = item.optString("display_name").ifBlank { id },
                        vision = vision,
                        loaded = loaded,
                        contextLength = if (loadedContext > 0) loadedContext else item.optInt("max_context_length", 0),
                    ),
                )
            }
        }.sortedWith(compareByDescending<RemoteModel> { it.loaded }.thenBy { it.name })
    }

    private fun parseOpenAiModels(json: JSONObject): List<RemoteModel> {
        val array = json.optJSONArray("data") ?: JSONArray()
        return buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val id = item.optString("id")
                if (id.isBlank() || id.contains("embed", ignoreCase = true)) continue
                add(RemoteModel(id = id, name = id, vision = false, loaded = false))
            }
        }
    }

    private fun parsePiece(json: JSONObject): StreamPiece {
        val choice = json.optJSONArray("choices")?.optJSONObject(0)
        val payload = choice?.optJSONObject("delta")
            ?: choice?.optJSONObject("message")
            ?: JSONObject()
        return StreamPiece(
            content = payload.stringOrEmpty("content"),
            reasoning = payload.stringOrEmpty("reasoning_content"),
            finishReason = choice?.stringOrEmpty("finish_reason")?.ifBlank { null },
        )
    }

    private fun networkMessage(error: IOException): String {
        val raw = error.message.orEmpty()
        if (raw.contains("timeout", ignoreCase = true) || raw.contains("timed out", ignoreCase = true)) {
            return "Сервер не ответил вовремя. Проверьте, что компьютер вышел из сна и LM Studio запущен."
        }
        return raw.ifBlank { "Сеть недоступна" }
    }

    private fun errorMessage(body: String, code: Int): String {
        val fromJson = runCatching {
            val json = JSONObject(body)
            when (val error = json.opt("error")) {
                is JSONObject -> error.stringOrEmpty("message")
                is String -> error
                else -> json.stringOrEmpty("message")
            }
        }.getOrNull().orEmpty()
        if (fromJson.isNotBlank()) return readableError(fromJson)
        if (code == 401) return "Сервер отклонил API-key"
        return "Ошибка сервера ($code)"
    }

    private fun readableError(raw: String): String {
        val text = raw
            .replace("\\r\\n", "\n")
            .replace("\\n", "\n")
            .replace("\\t", " ")
        if (text.contains("exceeds the available context size", ignoreCase = true)) {
            return "Запрос не помещается в контекст модели. Файл или история слишком длинные."
        }
        val jinja = Regex("Jinja Exception: ([^\"\\n]+)").find(text)?.groupValues?.get(1)?.trim()
        if (!jinja.isNullOrBlank()) return jinja
        val errorLine = text.lineSequence()
            .map { it.trim().trim('"', '\'', ',', ' ') }
            .lastOrNull { it.startsWith("Error:") || it.contains("Exception:") }
            ?.removePrefix("Error:")
            ?.trim()
            .orEmpty()
        val message = errorLine.ifBlank { text.trim() }
        return message
            .replace(Regex("\\s+"), " ")
            .take(400)
    }

    private fun JSONObject.stringOrEmpty(key: String): String {
        if (!has(key) || isNull(key)) return ""
        return optString(key, "")
    }

    private companion object {
        val JSON = "application/json; charset=utf-8".toMediaType()
    }
}
