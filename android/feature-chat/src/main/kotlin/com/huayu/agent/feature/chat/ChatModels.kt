package com.huayu.agent.feature.chat

import androidx.compose.runtime.Immutable
import com.huayu.agent.bridge.contracts.AuthzPlane
import com.huayu.agent.bridge.contracts.CoreRpcClient
import com.huayu.agent.bridge.contracts.CoreRpcRequest
import com.huayu.agent.bridge.contracts.CredentialRef
import java.net.URI
import java.util.Locale
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

enum class ToolLoopState {
    Requested,
    Dispatching,
    Succeeded,
    Failed,
    TimedOut,
    Cancelled,
}

@Immutable
data class ToolLoopCardModel(
    val callId: String,
    val toolName: String,
    val summary: String,
    val state: ToolLoopState,
    val durationMs: Long? = null,
)

@Immutable
data class ChatMessageItem(
    val id: String,
    val isUser: Boolean,
    val content: String,
    val reasoning: String? = null,
    val isStreaming: Boolean = false,
    val toolCalls: List<ToolLoopCardModel> = emptyList(),
)

@Immutable
data class ChatReplyPayload(
    val text: String,
    val reasoning: String? = null,
    val toolCalls: List<ToolLoopCardModel> = emptyList(),
    val reportedTokens: Long? = null,
)

@Immutable
data class ContextSnapshot(
    val totalMessages: Int,
    val userMessages: Int,
    val assistantMessages: Int,
    val totalBytes: Int,
    val attachmentCount: Int,
    val serverReportedTokens: Long?,
    val contextWindowTokens: Long?,
    val usedRatio: Float?,
)

@Immutable
data class ModelOption(
    val channel: String,
    val modelId: String,
    val displayName: String,
)

@Immutable
data class NamedKeyEntry(
    val id: String,
    val channel: String,
    val alias: String,
    val credentialRef: CredentialRef,
    val endpointUrl: String,
    val modelId: String = "",
    val healthy: Boolean = true,
) {
    val endpointHost: String
        get() = runCatching { URI(endpointUrl).host }.getOrNull().orEmpty()
}

@Immutable
data class KeyPoolPolicy(
    val autoRotateOn429: Boolean = true,
    val enableChannelFallback: Boolean = true,
    /** Experimental context compaction switch: strictly default OFF. */
    val sweetSpotCompactionEnabled: Boolean = false,
)

@Immutable
data class ChatUiState(
    val messages: List<ChatMessageItem> = emptyList(),
    val composerText: String = "",
    val activeChannel: String? = null,
    val activeModel: String? = null,
    val isStreaming: Boolean = false,
    val activeRunId: String? = null,
    val errorMessage: String? = null,
    val attachedFiles: List<String> = emptyList(),
    val keyPool: List<NamedKeyEntry> = emptyList(),
    val policy: KeyPoolPolicy = KeyPoolPolicy(),
    val showAttachSheet: Boolean = false,
    val showModelSheet: Boolean = false,
    val showKeyPoolSheet: Boolean = false,
    val showContextSheet: Boolean = false,
    val contextWindowTokens: Long? = null,
    val serverReportedTokens: Long? = null,
)

internal fun messageUtf8Bytes(item: ChatMessageItem): Int =
    item.content.toByteArray(Charsets.UTF_8).size +
        (item.reasoning?.toByteArray(Charsets.UTF_8)?.size ?: 0)

internal fun formatUtf8Bytes(bytes: Int): String = if (bytes < 1024) {
    "$bytes B"
} else {
    String.format(Locale.US, "%.1f KB", bytes / 1024.0)
}

internal fun formatTokenCount(tokens: Long): String = when {
    tokens >= 1_000_000L -> String.format(Locale.US, "%.1fM", tokens / 1_000_000.0)
    tokens >= 10_000L -> String.format(Locale.US, "%.1fK", tokens / 1_000.0)
    else -> tokens.toString()
}

internal fun computeContextSnapshot(state: ChatUiState): ContextSnapshot {
    val userCount = state.messages.count { it.isUser }
    val assistantCount = state.messages.size - userCount
    val totalBytes = state.messages.sumOf { messageUtf8Bytes(it) }
    val window = state.contextWindowTokens?.takeIf { it > 0L }
    val used = state.serverReportedTokens?.takeIf { it >= 0L }
    val ratio = if (used != null && window != null) {
        (used.toFloat() / window.toFloat()).coerceIn(0f, 1f)
    } else {
        null
    }
    return ContextSnapshot(
        totalMessages = state.messages.size,
        userMessages = userCount,
        assistantMessages = assistantCount,
        totalBytes = totalBytes,
        attachmentCount = state.attachedFiles.size,
        serverReportedTokens = used,
        contextWindowTokens = window,
        usedRatio = ratio,
    )
}

internal fun availableModelsForPool(pool: List<NamedKeyEntry>): List<ModelOption> =
    pool.mapNotNull { entry ->
        val channel = entry.channel.trim()
        val modelId = entry.modelId.trim()
        if (channel.isEmpty() || modelId.isEmpty()) {
            null
        } else {
            ModelOption(
                channel = channel,
                modelId = modelId,
                displayName = modelId,
            )
        }
    }.distinctBy { it.channel to it.modelId }

/**
 * Thin `core-rpc` command dispatcher for `feature-chat`.
 * Parses RPC responses at the boundary; never stores plaintext API keys or retries deterministic 4xx.
 */
class ChatRpcGateway(
    private val rpcClient: CoreRpcClient? = null,
) {
    suspend fun sendMessage(
        prompt: String,
        channel: String,
        model: String,
        compactionEnabled: Boolean,
        offlineFallback: String,
    ): Result<ChatReplyPayload> {
        val client = rpcClient ?: return Result.success(ChatReplyPayload(text = offlineFallback))
        val escapedPrompt = escapeJson(prompt)
        val response = client.call(
            CoreRpcRequest(
                requestId = "chat_${UUID.randomUUID()}",
                plane = AuthzPlane.Data,
                method = "chat.send",
                idempotencyKey = "idem-chat-${UUID.randomUUID()}",
                paramsJson = """{"prompt":"$escapedPrompt","channel":"${escapeJson(channel)}","model":"${escapeJson(model)}","rdCompaction":$compactionEnabled}""",
            ),
        )
        return if (response.ok) {
            val raw = response.resultJson
            Result.success(
                if (raw.isNullOrBlank()) {
                    ChatReplyPayload(text = offlineFallback)
                } else {
                    parseReplyPayload(raw)
                },
            )
        } else {
            val problem = response.problem
            Result.failure(
                ChatRpcFailure(
                    code = problem?.code ?: "INTERNAL_ERROR",
                    detail = problem?.detail ?: "",
                    retryable = problem?.retryable == true,
                ),
            )
        }
    }

    suspend fun cancelRun(runId: String) {
        val client = rpcClient ?: return
        client.call(
            CoreRpcRequest(
                requestId = "cancel_${UUID.randomUUID()}",
                plane = AuthzPlane.Data,
                method = "run.cancel",
                paramsJson = """{"runId":"${escapeJson(runId)}"}""",
            ),
        )
    }

    suspend fun upsertKeyRef(entry: NamedKeyEntry): Boolean {
        val client = rpcClient ?: return true
        val response = client.call(
            CoreRpcRequest(
                requestId = "prov_${UUID.randomUUID()}",
                plane = AuthzPlane.Admin,
                method = "provider.upsert",
                idempotencyKey = "idem-prov-${entry.id}",
                paramsJson = """{"channel":"${escapeJson(entry.channel)}","alias":"${escapeJson(entry.alias)}","credentialRef":"${escapeJson(entry.credentialRef.key)}","endpointUrl":"${escapeJson(entry.endpointUrl)}"}""",
            ),
        )
        return response.ok
    }

    suspend fun probeChannel(entry: NamedKeyEntry): Boolean {
        val client = rpcClient ?: return true
        val response = client.call(
            CoreRpcRequest(
                requestId = "probe_${UUID.randomUUID()}",
                plane = AuthzPlane.Admin,
                method = "provider.probe",
                paramsJson = """{"channel":"${escapeJson(entry.channel)}","credentialRef":"${escapeJson(entry.credentialRef.key)}"}""",
            ),
        )
        return response.ok
    }

    suspend fun fetchContextWindowTokens(modelId: String): Long? {
        val target = modelId.trim()
        if (target.isEmpty()) return null
        val client = rpcClient ?: return null
        val response = runCatching {
            client.call(
                CoreRpcRequest(
                    requestId = "cat_${UUID.randomUUID()}",
                    plane = AuthzPlane.Admin,
                    method = "catalog.list",
                    paramsJson = "{}",
                ),
            )
        }.getOrNull() ?: return null
        if (!response.ok) return null
        val raw = response.resultJson ?: return null
        return parseContextWindowTokens(raw, target)
    }

    private fun parseContextWindowTokens(raw: String, modelId: String): Long? {
        val root = runCatching { JSONObject(raw.trim()) }.getOrNull() ?: return null
        val models = root.optJSONArray("models") ?: return null
        for (index in 0 until models.length()) {
            val item = models.optJSONObject(index) ?: continue
            val id = item.optString("id").trim()
            if (id.equals(modelId, ignoreCase = true) || id.endsWith("/$modelId", ignoreCase = true)) {
                val fields = item.optJSONObject("fields") ?: continue
                val ctx = fields.optLong("context", -1L)
                if (ctx > 0L) return ctx
            }
        }
        return null
    }

    private fun parseReplyPayload(raw: String): ChatReplyPayload {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("{")) {
            return ChatReplyPayload(text = trimmed)
        }
        val obj = runCatching { JSONObject(trimmed) }.getOrNull()
            ?: return ChatReplyPayload(text = trimmed)

        val text = listOf("reply", "content", "text", "message")
            .firstNotNullOfOrNull { key ->
                obj.optString(key).takeIf { it.isNotBlank() }
            }
            ?: trimmed
        val reasoning = listOf("reasoning", "thinking")
            .firstNotNullOfOrNull { key ->
                obj.optString(key).takeIf { it.isNotBlank() }
            }
        val calls = parseToolCalls(obj.optJSONArray("toolCalls") ?: obj.optJSONArray("steps"))
        val reportedTokens = parseReportedTokens(obj)
        return ChatReplyPayload(
            text = text,
            reasoning = reasoning,
            toolCalls = calls,
            reportedTokens = reportedTokens,
        )
    }

    private fun parseReportedTokens(obj: JSONObject): Long? {
        val usage = obj.optJSONObject("usage")
        if (usage != null) {
            listOf("total_tokens", "prompt_tokens", "input_tokens").forEach { key ->
                val value = usage.optLong(key, -1L)
                if (value > 0L) return value
            }
        }
        val rootTotal = obj.optLong("totalTokens", -1L)
        return rootTotal.takeIf { it > 0L }
    }

    private fun parseToolCalls(array: JSONArray?): List<ToolLoopCardModel> {
        if (array == null || array.length() == 0) return emptyList()
        return buildList(array.length()) {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val label = item.optString("label")
                    .ifBlank { item.optString("summary") }
                    .ifBlank { item.optString("toolName") }
                if (label.isBlank()) continue
                val state = when (item.optString("state").lowercase()) {
                    "requested", "queued", "pending" -> ToolLoopState.Requested
                    "dispatching", "running" -> ToolLoopState.Dispatching
                    "failed", "error" -> ToolLoopState.Failed
                    "timed_out", "timeout" -> ToolLoopState.TimedOut
                    "cancelled", "canceled" -> ToolLoopState.Cancelled
                    else -> ToolLoopState.Succeeded
                }
                add(
                    ToolLoopCardModel(
                        callId = item.optString("callId").ifBlank { "tc_$index" },
                        toolName = item.optString("toolName").ifBlank { label },
                        summary = label,
                        state = state,
                        durationMs = item.optLong("durationMs").takeIf { it > 0L },
                    ),
                )
            }
        }
    }

    private fun escapeJson(raw: String): String = buildString(raw.length) {
        for (ch in raw) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
    }
}

class ChatRpcFailure(
    val code: String,
    val detail: String,
    val retryable: Boolean,
) : Exception(code)
