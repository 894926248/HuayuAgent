package com.huayu.agent.feature.chat

import androidx.compose.runtime.Immutable
import com.huayu.agent.bridge.contracts.AuthzPlane
import com.huayu.agent.bridge.contracts.CoreRpcClient
import com.huayu.agent.bridge.contracts.CoreRpcRequest
import com.huayu.agent.bridge.contracts.CredentialRef
import java.util.UUID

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
data class NamedKeyEntry(
    val id: String,
    val channel: String,
    val alias: String,
    val credentialRef: CredentialRef,
    val endpointUrl: String,
    val healthy: Boolean = true,
)

@Immutable
data class KeyPoolPolicy(
    val autoRotateOn429: Boolean = true,
    val enableChannelFallback: Boolean = true,
    /** rd_c* sweet-spot context compaction switch: strictly default OFF. */
    val sweetSpotCompactionEnabled: Boolean = false,
)

@Immutable
data class ChatUiState(
    val messages: List<ChatMessageItem> = emptyList(),
    val composerText: String = "",
    val activeChannel: String = "openai",
    val activeModel: String = "gpt-4.1",
    val isStreaming: Boolean = false,
    val errorMessage: String? = null,
    val attachedFiles: List<String> = emptyList(),
    val keyPool: List<NamedKeyEntry> = defaultKeyPool(),
    val policy: KeyPoolPolicy = KeyPoolPolicy(),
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

/**
 * Thin `core-rpc` command dispatcher for `feature-chat`.
 * Never stores plaintext API keys or retries deterministic 4xx failures.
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
    ): Result<String> {
        val client = rpcClient ?: return Result.success(offlineFallback)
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
            Result.success(response.resultJson ?: offlineFallback)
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
