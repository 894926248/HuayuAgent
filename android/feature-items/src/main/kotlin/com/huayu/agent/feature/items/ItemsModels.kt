package com.huayu.agent.feature.items

import androidx.compose.runtime.Immutable
import com.huayu.agent.bridge.contracts.AuthzPlane
import com.huayu.agent.bridge.contracts.CoreRpcClient
import com.huayu.agent.bridge.contracts.CoreRpcRequest
import java.util.UUID

enum class ItemsTab {
    Projects,
    Templates,
    Tasks,
    Decisions,
}

enum class ItemTaskState {
    Draft,
    Queued,
    Running,
    Blocked,
    AwaitingDecision,
    Done,
    Failed,
    Cancelled,
}

@Immutable
data class LocalProjectRecord(
    val id: String,
    val name: String,
    val workspacePath: String,
    val rulesSummary: String,
    val gitEnabled: Boolean = true,
    val buildEnabled: Boolean = true,
)

@Immutable
data class BotTemplateSlot(
    val slotId: String,
    val roleLabel: String,
    val modelId: String,
    val contextWindow: String?,
    val maxOutput: String?,
    val refPrice: String?,
    val userOverridden: Boolean = false,
    val revision: Int = 1,
    val endpointUnverified: Boolean = true,
)

@Immutable
data class BilingualTodoItem(
    val id: String,
    val zhText: String,
    val enText: String,
    val done: Boolean = false,
)

@Immutable
data class ItemTaskCardModel(
    val id: String,
    val title: String,
    val state: ItemTaskState,
    val todos: List<BilingualTodoItem>,
)

@Immutable
data class DecisionOption(
    val id: String,
    val label: String,
    val recommended: Boolean = false,
)

@Immutable
data class DecisionQuestion(
    val id: String,
    val prompt: String,
    val multiSelect: Boolean,
    val options: List<DecisionOption>,
)

@Immutable
data class DecisionCardModel(
    val id: String,
    val title: String,
    val questions: List<DecisionQuestion>,
    val answered: Boolean = false,
)

/**
 * Safe workspace path check rejecting parent-directory traversal (`..`) and NUL bytes.
 */
fun isSafeWorkspacePath(raw: String): Boolean {
    val trimmed = raw.trim()
    if (trimmed.isEmpty() || trimmed.contains('\u0000')) return false
    val normalized = trimmed.replace('\\', '/')
    if (normalized.split('/').any { it == ".." }) return false
    return true
}

/**
 * Catalog fill logic matching HuayuAgent BotTemplate rules:
 * fills only missing/managed fields, preserves explicit user overrides, bumps revision,
 * and keeps `endpointSupport: unverified` intact.
 */
fun applyCatalogAutoFill(slots: List<BotTemplateSlot>): List<BotTemplateSlot> {
    val catalog = mapOf(
        "gpt-4.1" to Triple("1M", "32K", "$2 / $8"),
        "claude-sonnet-4" to Triple("200K", "16K", "$3 / $15"),
        "gemini-2.5-pro" to Triple("1M", "64K", "$1.25 / $10"),
    )
    return slots.map { slot ->
        if (slot.userOverridden) return@map slot
        val spec = catalog[slot.modelId] ?: Triple("128K", "16K", "n/a")
        slot.copy(
            contextWindow = slot.contextWindow ?: spec.first,
            maxOutput = slot.maxOutput ?: spec.second,
            refPrice = slot.refPrice ?: spec.third,
            revision = slot.revision + 1,
            endpointUnverified = true,
        )
    }
}

class ItemsRpcGateway(
    private val rpcClient: CoreRpcClient? = null,
) {
    suspend fun answerDecision(
        decisionId: String,
        selectedOptionIds: List<String>,
        customText: String,
    ): Boolean {
        val client = rpcClient ?: return true
        val optionsJson = selectedOptionIds.joinToString(",") { "\"${escapeJson(it)}\"" }
        val response = client.call(
            CoreRpcRequest(
                requestId = "dec_${UUID.randomUUID()}",
                plane = AuthzPlane.Data,
                method = "decision.answer",
                idempotencyKey = "idem-dec-$decisionId-${selectedOptionIds.hashCode()}",
                paramsJson = """{"decisionId":"${escapeJson(decisionId)}","selectedOptions":[$optionsJson],"customText":"${escapeJson(customText)}"}""",
            ),
        )
        return response.ok
    }

    suspend fun transitionItem(itemId: String, nextState: ItemTaskState): Boolean {
        val client = rpcClient ?: return true
        val response = client.call(
            CoreRpcRequest(
                requestId = "item_${UUID.randomUUID()}",
                plane = AuthzPlane.Data,
                method = "item.transition",
                idempotencyKey = "idem-item-$itemId-${nextState.name}",
                paramsJson = """{"itemId":"${escapeJson(itemId)}","state":"${nextState.name}"}""",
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
