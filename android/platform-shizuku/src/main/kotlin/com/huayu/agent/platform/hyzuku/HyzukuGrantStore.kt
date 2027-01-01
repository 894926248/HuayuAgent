package com.huayu.agent.platform.hyzuku

import com.huayu.agent.bridge.contracts.AuthzPlane
import com.huayu.agent.bridge.contracts.CoreRpcClient
import com.huayu.agent.bridge.contracts.CoreRpcRequest
import com.huayu.agent.bridge.contracts.CredentialRef
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Persistent privilege authorization record following `global default -> optional project override`.
 *
 * Security invariant: stores only [CredentialRef] keys and grant flags, never plaintext secrets.
 */
data class HyzukuGrantRecord(
    val projectId: String? = null,
    val preferredMode: PrivilegeMode = PrivilegeMode.WirelessAdb,
    val granted: Boolean,
    val keyRef: CredentialRef? = null,
    val updatedAtMs: Long,
) {
    init {
        require(projectId == null || projectId.isNotBlank()) { "projectId must not be blank when set" }
        require(updatedAtMs >= 0L) { "updatedAtMs must be non-negative" }
    }
}

/**
 * Persistence contract for remembering `Hyzuku` authorization state across restarts
 * so users are not prompted repeatedly.
 */
interface HyzukuGrantStore {
    suspend fun loadGlobal(): HyzukuGrantRecord?
    suspend fun loadProjectOverride(projectId: String): HyzukuGrantRecord?
    suspend fun save(record: HyzukuGrantRecord): Boolean
    suspend fun clear(projectId: String? = null): Boolean

    /**
     * Resolves effective policy: project override when present, otherwise global default.
     */
    suspend fun resolveEffective(projectId: String? = null): HyzukuGrantRecord? {
        if (!projectId.isNullOrBlank()) {
            loadProjectOverride(projectId)?.let { return it }
        }
        return loadGlobal()
    }
}

/**
 * In-memory cache + [CoreRpcClient] persistence adapter targeting `core-rpc` (`redb`).
 *
 * Zero direct SQLite or SharedPreferences secret storage; uses `AuthzPlane.Admin` mutations
 * and `AuthzPlane.Pair` status reads strictly through `core-bridge/contracts`.
 */
class CoreRpcHyzukuGrantStore(
    private val rpcClient: CoreRpcClient,
) : HyzukuGrantStore {
    private val globalCache = ConcurrentHashMap<String, HyzukuGrantRecord>()
    private val projectCache = ConcurrentHashMap<String, HyzukuGrantRecord>()

    override suspend fun loadGlobal(): HyzukuGrantRecord? {
        globalCache[GLOBAL_KEY]?.let { return it }
        val response = rpcClient.call(
            CoreRpcRequest(
                requestId = nextRequestId(),
                plane = AuthzPlane.Pair,
                method = METHOD_GET_GRANT,
                paramsJson = """{"scope":"global"}""",
            ),
        )
        val resultJson = response.resultJson
        if (!response.ok || resultJson.isNullOrBlank()) return null
        val parsed = parseRecordJson(resultJson, projectId = null) ?: return null
        globalCache[GLOBAL_KEY] = parsed
        return parsed
    }

    override suspend fun loadProjectOverride(projectId: String): HyzukuGrantRecord? {
        require(projectId.isNotBlank()) { "projectId must not be blank" }
        projectCache[projectId]?.let { return it }
        val response = rpcClient.call(
            CoreRpcRequest(
                requestId = nextRequestId(),
                plane = AuthzPlane.Pair,
                method = METHOD_GET_GRANT,
                paramsJson = """{"scope":"project","projectId":"${escapeJson(projectId)}"}""",
            ),
        )
        val resultJson = response.resultJson
        if (!response.ok || resultJson.isNullOrBlank()) return null
        val parsed = parseRecordJson(resultJson, projectId = projectId) ?: return null
        projectCache[projectId] = parsed
        return parsed
    }

    override suspend fun save(record: HyzukuGrantRecord): Boolean {
        val projectField = record.projectId?.let { ""","projectId":"${escapeJson(it)}"""" }.orEmpty()
        val keyRefField = record.keyRef?.let { ""","keyRef":"${escapeJson(it.key)}"""" }.orEmpty()
        val payload = """{"granted":${record.granted},"preferredMode":"${record.preferredMode.name}","updatedAtMs":${record.updatedAtMs}$projectField$keyRefField}"""
        val response = rpcClient.call(
            CoreRpcRequest(
                requestId = nextRequestId(),
                plane = AuthzPlane.Admin,
                method = METHOD_UPSERT_GRANT,
                paramsJson = payload,
                idempotencyKey = "hyzuku-grant-${record.projectId ?: GLOBAL_KEY}-${record.updatedAtMs}",
            ),
        )
        if (response.ok) {
            if (record.projectId == null) {
                globalCache[GLOBAL_KEY] = record
            } else {
                projectCache[record.projectId] = record
            }
        }
        return response.ok
    }

    override suspend fun clear(projectId: String?): Boolean {
        val params = if (projectId.isNullOrBlank()) {
            """{"scope":"global"}"""
        } else {
            """{"scope":"project","projectId":"${escapeJson(projectId)}"}"""
        }
        val response = rpcClient.call(
            CoreRpcRequest(
                requestId = nextRequestId(),
                plane = AuthzPlane.Admin,
                method = METHOD_CLEAR_GRANT,
                paramsJson = params,
                idempotencyKey = "hyzuku-grant-clear-${projectId ?: GLOBAL_KEY}-${System.currentTimeMillis()}",
            ),
        )
        if (response.ok) {
            if (projectId.isNullOrBlank()) {
                globalCache.remove(GLOBAL_KEY)
            } else {
                projectCache.remove(projectId)
            }
        }
        return response.ok
    }

    private fun parseRecordJson(json: String, projectId: String?): HyzukuGrantRecord? {
        val grantedMatch = GRANTED_REGEX.find(json) ?: return null
        val granted = grantedMatch.groupValues[1].toBooleanStrictOrNull() ?: return null
        val mode = MODE_REGEX.find(json)?.groupValues?.get(1)
            ?.let { raw -> runCatching { PrivilegeMode.valueOf(raw) }.getOrNull() }
            ?: PrivilegeMode.WirelessAdb
        val updatedAtMs = UPDATED_AT_REGEX.find(json)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val keyRef = KEY_REF_REGEX.find(json)?.groupValues?.get(1)
            ?.takeIf { it.isNotBlank() }
            ?.let { raw -> runCatching { CredentialRef(raw) }.getOrNull() }
        return HyzukuGrantRecord(
            projectId = projectId,
            preferredMode = mode,
            granted = granted,
            keyRef = keyRef,
            updatedAtMs = updatedAtMs,
        )
    }

    private fun nextRequestId(): String = "hyzuku_${UUID.randomUUID()}"

    private fun escapeJson(value: String): String = buildString(value.length) {
        for (ch in value) {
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

    companion object {
        private const val GLOBAL_KEY = "__global__"
        const val METHOD_GET_GRANT: String = "privilege.hyzuku.grant.get"
        const val METHOD_UPSERT_GRANT: String = "privilege.hyzuku.grant.upsert"
        const val METHOD_CLEAR_GRANT: String = "privilege.hyzuku.grant.clear"

        private val GRANTED_REGEX = Regex(""""granted"\s*:\s*(true|false)""")
        private val MODE_REGEX = Regex(""""preferredMode"\s*:\s*"([^"]+)"""")
        private val UPDATED_AT_REGEX = Regex(""""updatedAtMs"\s*:\s*(\d+)""")
        private val KEY_REF_REGEX = Regex(""""keyRef"\s*:\s*"([^"]+)"""")
    }
}
