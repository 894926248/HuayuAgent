package com.huayu.agent.feature.chat

import androidx.compose.runtime.Immutable
import com.huayu.agent.bridge.contracts.AuthzPlane
import com.huayu.agent.bridge.contracts.CoreRpcClient
import com.huayu.agent.bridge.contracts.CoreRpcRequest
import com.huayu.agent.bridge.contracts.CredentialRef
import java.net.URI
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
    val activeChannel: String = "openai",
    val activeModel: String = "gpt-4.1",
    val autoRoute: Boolean = true,
    val isStreaming: Boolean = false,
    val activeRunId: String? = null,
    val errorMessage: String? = null,
    val attachedFiles: List<String> = emptyList(),
    val keyPool: List<NamedKeyEntry> = defaultKeyPool(),
    val policy: KeyPoolPolicy = KeyPoolPolicy(),
    val showAttachSheet: Boolean = false,
    val showModelSheet: Boolean = false,
    val showKeyPoolSheet: Boolean = false,
)

private fun defaultKeyPool(): List<NamedKeyEntry> = listOf(
    NamedKeyEntry(
        id = "key_openai_primary",
        channel = "openai",
        alias = "primary",
        credentialRef = CredentialRef("vault/openai/primary"),
        endpointUrl = "https://api.openai.com/v1",
        healthy = true,
    ),
    NamedKeyEntry(
        id = "key_anthropic_main",
        channel = "anthropic",
        alias = "workspace",
        credentialRef = CredentialRef("vault/anthropic/workspace"),
        endpointUrl = "https://api.anthropic.com/v1",
        healthy = true,
    ),
    NamedKeyEntry(
        id = "key_gemini_backup",
        channel = "gemini",
        alias = "fallback",
        credentialRef = CredentialRef("vault/gemini/fallback"),
        endpointUrl = "https://generativelanguage.googleapis.com/v1beta",
        healthy = true,
    ),
)

internal fun defaultModelForChannel(channel: String): String = when (channel.lowercase()) {
    "anthropic" -> "claude-sonnet-4"
    "gemini" -> "gemini-2.5-pro"
    else -> "gpt-4.1"
}

internal fun displayModelName(modelId: String): String = when (modelId) {
    "gpt-4.1" -> "GPT-4.1"
    "claude-sonnet-4" -> "Claude Sonnet 4"
    "gemini-2.5-pro" -> "Gemini 2.5 Pro"
    else -> modelId
}

internal fun availableModelsForPool(pool: List<NamedKeyEntry>): List<ModelOption> {
    val channels = pool.map { it.channel.trim() }.filter { it.isNotEmpty() }.distinct()
    return channels.map { channel ->
        val modelId = defaultModelForChannel(channel)
        ModelOption(
            channel = channel,
            modelId = modelId,
            displayName = displayModelName(modelId),
        )
    }
}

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
        return ChatReplyPayload(text = text, reasoning = reasoning, toolCalls = calls)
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
