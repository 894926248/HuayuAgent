package com.huayu.agent.bridge.runtime

import com.huayu.agent.bridge.contracts.AlarmScheduleResult
import com.huayu.agent.bridge.contracts.AlarmPrecision
import com.huayu.agent.bridge.contracts.AlarmSchedulerPort
import com.huayu.agent.bridge.contracts.CredentialRef
import com.huayu.agent.bridge.contracts.ExternalBridgeCommand
import com.huayu.agent.bridge.contracts.ExternalBridgeKind
import com.huayu.agent.bridge.contracts.ExternalBridgePort
import com.huayu.agent.bridge.contracts.ExternalBridgeStatus
import com.huayu.agent.bridge.contracts.HostBridgePort
import com.huayu.agent.bridge.contracts.ScheduledAlarmRequest
import com.huayu.agent.bridge.contracts.SecretStore
import com.huayu.agent.bridge.contracts.WakeLockPort
import com.huayu.agent.bridge.contracts.WakeLockToken
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/**
 * Real host callback adapter dispatching `alarm.*`, `wakelock.*`, `secret.*`, and
 * `external_bridge.*` directly onto registered platform ports, and delegating `exec.*`,
 * `vm.*`, and `browser.*` to optional injected handlers with structured, secret-free errors.
 */
class AndroidHostBridge(
    override val secretStore: SecretStore,
    override val alarmScheduler: AlarmSchedulerPort,
    override val wakeLockPort: WakeLockPort,
    override val externalBridges: Map<ExternalBridgeKind, ExternalBridgePort> = emptyMap(),
    private val execHandler: ((action: String, payload: JSONObject) -> JSONObject)? = null,
    private val vmHandler: ((action: String, payload: JSONObject) -> JSONObject)? = null,
    private val browserHandler: ((action: String, payload: JSONObject) -> JSONObject)? = null,
) : HostBridgePort {

    override fun resolveSecret(credentialRef: String): String? {
        val chars = runBlocking { secretStore.resolve(CredentialRef(credentialRef)) } ?: return null
        return try {
            chars.concatToString()
        } finally {
            chars.fill('\u0000')
        }
    }

    override fun scheduleAlarm(automationId: String, triggerAtMs: Long): AlarmScheduleResult =
        alarmScheduler.schedule(ScheduledAlarmRequest(automationId, triggerAtMs))

    override fun acquireWakeLock(tag: String): Long = wakeLockPort.acquire(tag).id

    override fun releaseWakeLock(token: Long): Boolean = wakeLockPort.release(WakeLockToken(token))

    override fun execExternalBridgeJson(kind: String, payloadJson: String): String {
        val normalizedKind = kind.trim().lowercase(Locale.ROOT)
        if (normalizedKind.isEmpty()) {
            return errorJson("INVALID_KIND", "Bridge kind must not be blank")
        }

        val payload = parsePayloadObject(payloadJson)
            ?: return errorJson("INVALID_PAYLOAD", "Payload must be a valid JSON object")

        return try {
            val response = dispatch(normalizedKind, payload)
            response.toString()
        } catch (_: IllegalArgumentException) {
            errorJson("INVALID_ARGUMENT", "Invalid request argument")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            errorJson("BRIDGE_INTERRUPTED", "Host bridge operation interrupted")
        } catch (_: Exception) {
            errorJson("BRIDGE_EXECUTION_FAILED", "Host bridge operation failed")
        }
    }

    override fun toString(): String =
        "AndroidHostBridge(" +
            "externalBridges=${externalBridges.keys.map { it.name }}, " +
            "execWired=${execHandler != null}, " +
            "vmWired=${vmHandler != null}, " +
            "browserWired=${browserHandler != null})"

    private fun dispatch(normalizedKind: String, payload: JSONObject): JSONObject {
        parseExternalBridgeKind(normalizedKind)?.let { bridgeKind ->
            return handleExternalBridgeExec(bridgeKind, payload)
        }

        val dotIndex = normalizedKind.indexOf('.')
        if (dotIndex <= 0 || dotIndex == normalizedKind.lastIndex) {
            return errorJsonObject("UNKNOWN_BRIDGE_KIND", "Unsupported bridge kind")
        }

        val domain = normalizedKind.substring(0, dotIndex)
        val action = normalizedKind.substring(dotIndex + 1)
        return when (domain) {
            "alarm" -> handleAlarm(action, payload)
            "wakelock" -> handleWakeLock(action, payload)
            "secret" -> handleSecret(action, payload)
            "external_bridge" -> handleExternalBridge(action, payload)
            "exec" -> delegateHandler("EXEC_UNAVAILABLE", "Exec handler is not wired", execHandler, action, payload)
            "vm" -> delegateHandler("VM_UNAVAILABLE", "VM handler is not wired", vmHandler, action, payload)
            "browser" -> delegateHandler("BROWSER_UNAVAILABLE", "Browser handler is not wired", browserHandler, action, payload)
            else -> errorJsonObject("UNKNOWN_BRIDGE_KIND", "Unsupported bridge kind")
        }
    }

    private fun handleAlarm(action: String, payload: JSONObject): JSONObject = when (action) {
        "schedule" -> {
            val automationId = payload.requireNonBlankString("automationId")
            val triggerAtMs = payload.requirePositiveLong("triggerAtMs")
            val precision = payload.optionalNonBlankString("precision")?.let { raw ->
                AlarmPrecision.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
                    ?: return errorJsonObject("INVALID_ARGUMENT", "Unsupported alarm precision")
            } ?: AlarmPrecision.Exact
            val runOnce = payload.optBoolean("runOnce", false)
            when (
                val result = alarmScheduler.schedule(
                    ScheduledAlarmRequest(
                        automationId = automationId,
                        triggerAtMs = triggerAtMs,
                        precision = precision,
                        runOnce = runOnce,
                    ),
                )
            ) {
                is AlarmScheduleResult.Scheduled -> JSONObject()
                    .put("ok", true)
                    .put("status", "scheduled")
                    .put("precision", result.precision.name)
                    .put("effectiveTriggerAtMs", result.effectiveTriggerAtMs)

                is AlarmScheduleResult.PermissionRequired -> JSONObject()
                    .put("ok", false)
                    .put("code", "PERMISSION_REQUIRED")
                    .put("reasonCode", result.reasonCode)

                is AlarmScheduleResult.Rejected -> JSONObject()
                    .put("ok", false)
                    .put("code", "ALARM_REJECTED")
                    .put("reasonCode", result.reasonCode)
            }
        }

        "cancel" -> {
            val automationId = payload.requireNonBlankString("automationId")
            alarmScheduler.cancel(automationId)
            JSONObject()
                .put("ok", true)
                .put("status", "cancelled")
                .put("automationId", automationId)
        }

        "can_schedule_exact" -> JSONObject()
            .put("ok", true)
            .put("canScheduleExact", alarmScheduler.canScheduleExactAlarms())

        else -> errorJsonObject("UNSUPPORTED_ACTION", "Unsupported alarm action")
    }

    private fun handleWakeLock(action: String, payload: JSONObject): JSONObject = when (action) {
        "acquire" -> {
            val tag = payload.requireNonBlankString("tag")
            val timeoutMs = if (payload.has("timeoutMs") && !payload.isNull("timeoutMs")) {
                payload.requirePositiveLong("timeoutMs")
            } else {
                WakeLockPort.DEFAULT_TIMEOUT_MS
            }
            val token = wakeLockPort.acquire(tag, timeoutMs)
            JSONObject()
                .put("ok", true)
                .put("token", token.id)
                .put("activeHoldCount", wakeLockPort.activeHoldCount())
        }

        "release" -> {
            val tokenId = payload.requirePositiveLong("token")
            val released = wakeLockPort.release(WakeLockToken(tokenId))
            JSONObject()
                .put("ok", true)
                .put("released", released)
                .put("activeHoldCount", wakeLockPort.activeHoldCount())
        }

        "active_count" -> JSONObject()
            .put("ok", true)
            .put("activeHoldCount", wakeLockPort.activeHoldCount())

        "release_all_for_tag" -> {
            val tag = payload.requireNonBlankString("tag")
            val releasedCount = wakeLockPort.releaseAllForTag(tag)
            JSONObject()
                .put("ok", true)
                .put("releasedCount", releasedCount)
                .put("activeHoldCount", wakeLockPort.activeHoldCount())
        }

        else -> errorJsonObject("UNSUPPORTED_ACTION", "Unsupported wakelock action")
    }

    private fun handleSecret(action: String, payload: JSONObject): JSONObject = when (action) {
        "contains", "exists" -> {
            val ref = CredentialRef(payload.requireNonBlankString("credentialRef"))
            val exists = runBlocking { secretStore.contains(ref) }
            JSONObject()
                .put("ok", true)
                .put("exists", exists)
        }

        "delete" -> {
            val ref = CredentialRef(payload.requireNonBlankString("credentialRef"))
            runBlocking { secretStore.delete(ref) }
            JSONObject()
                .put("ok", true)
                .put("deleted", true)
        }

        "put" -> {
            val ref = CredentialRef(payload.requireNonBlankString("credentialRef"))
            val secretChars = payload.requireNonEmptySecretChars("secret")
            try {
                runBlocking { secretStore.put(ref, secretChars) }
            } finally {
                secretChars.fill('\u0000')
            }
            JSONObject()
                .put("ok", true)
                .put("stored", true)
        }

        "resolve", "get" -> errorJsonObject(
            "SECRET_READ_FORBIDDEN",
            "Plaintext secret export via JSON bridge is disabled",
        )

        else -> errorJsonObject("UNSUPPORTED_ACTION", "Unsupported secret action")
    }

    private fun handleExternalBridge(action: String, payload: JSONObject): JSONObject = when (action) {
        "list" -> JSONObject()
            .put("ok", true)
            .put("bridges", JSONArray(externalBridges.keys.map { it.name }))

        "probe" -> {
            val bridgeKind = resolveBridgeKindFromPayload(payload)
                ?: return errorJsonObject("INVALID_ARGUMENT", "Missing or unsupported external bridge kind")
            val port = externalBridges[bridgeKind]
                ?: return errorJsonObject("BRIDGE_UNAVAILABLE", "External bridge is not registered")
            when (val status = runBlocking { port.probeStatus() }) {
                is ExternalBridgeStatus.Available -> JSONObject()
                    .put("ok", true)
                    .put("kind", bridgeKind.name)
                    .put("status", "available")
                    .apply {
                        if (status.version != null) put("version", status.version)
                    }

                ExternalBridgeStatus.NotInstalled -> JSONObject()
                    .put("ok", true)
                    .put("kind", bridgeKind.name)
                    .put("status", "not_installed")

                is ExternalBridgeStatus.PermissionDenied -> JSONObject()
                    .put("ok", true)
                    .put("kind", bridgeKind.name)
                    .put("status", "permission_denied")
                    .apply {
                        if (status.reasonCode != null) put("reasonCode", status.reasonCode)
                    }

                is ExternalBridgeStatus.Unavailable -> JSONObject()
                    .put("ok", true)
                    .put("kind", bridgeKind.name)
                    .put("status", "unavailable")
                    .put("reasonCode", status.reasonCode)
            }
        }

        "execute", "exec" -> {
            val bridgeKind = resolveBridgeKindFromPayload(payload)
                ?: return errorJsonObject("INVALID_ARGUMENT", "Missing or unsupported external bridge kind")
            handleExternalBridgeExec(bridgeKind, payload)
        }

        "cancel" -> {
            val bridgeKind = resolveBridgeKindFromPayload(payload)
                ?: return errorJsonObject("INVALID_ARGUMENT", "Missing or unsupported external bridge kind")
            val port = externalBridges[bridgeKind]
                ?: return errorJsonObject("BRIDGE_UNAVAILABLE", "External bridge is not registered")
            val commandId = payload.optionalNonBlankString("commandId")
            port.cancelActive(commandId)
            JSONObject()
                .put("ok", true)
                .put("kind", bridgeKind.name)
                .put("status", "cancel_requested")
        }

        else -> errorJsonObject("UNSUPPORTED_ACTION", "Unsupported external bridge action")
    }

    private fun handleExternalBridgeExec(bridgeKind: ExternalBridgeKind, payload: JSONObject): JSONObject {
        val port = externalBridges[bridgeKind]
            ?: return errorJsonObject("BRIDGE_UNAVAILABLE", "External bridge is not registered")
        val command = payload.requireNonBlankString("command")
        val args = payload.optionalStringList("args")
        val workingDir = payload.optionalNonBlankString("workingDir")
        val commandId = payload.optionalNonBlankString("commandId")
        val timeoutMs = if (payload.has("timeoutMs") && !payload.isNull("timeoutMs")) {
            payload.requirePositiveLong("timeoutMs")
        } else {
            ExternalBridgeCommand.DEFAULT_TIMEOUT_MS
        }
        val maxOutputBytes = if (payload.has("maxOutputBytes") && !payload.isNull("maxOutputBytes")) {
            payload.requirePositiveInt("maxOutputBytes")
        } else {
            ExternalBridgeCommand.DEFAULT_MAX_OUTPUT_BYTES
        }
        val result = runBlocking {
            port.execute(
                ExternalBridgeCommand(
                    kind = bridgeKind,
                    command = command,
                    args = args,
                    workingDir = workingDir,
                    commandId = commandId,
                    timeoutMs = timeoutMs,
                    maxOutputBytes = maxOutputBytes,
                ),
            )
        }
        return JSONObject()
            .put("ok", true)
            .put("kind", bridgeKind.name)
            .put("exitCode", result.exitCode)
            .put("stdout", result.stdout)
            .put("stderr", result.stderr)
            .put("truncated", result.truncated)
            .put("timedOut", result.timedOut)
            .put("durationMs", result.durationMs)
    }

    private fun delegateHandler(
        unavailableCode: String,
        unavailableMessage: String,
        handler: ((action: String, payload: JSONObject) -> JSONObject)?,
        action: String,
        payload: JSONObject,
    ): JSONObject {
        if (handler == null) {
            return errorJsonObject(unavailableCode, unavailableMessage)
        }
        return handler.invoke(action, payload)
    }

    private fun parsePayloadObject(payloadJson: String): JSONObject? {
        if (payloadJson.isBlank()) return JSONObject()
        return runCatching { JSONObject(payloadJson) }.getOrNull()
    }

    private fun resolveBridgeKindFromPayload(payload: JSONObject): ExternalBridgeKind? {
        val raw = payload.optionalNonBlankString("bridge")
            ?: payload.optionalNonBlankString("kind")
            ?: return null
        return parseExternalBridgeKind(raw)
    }

    private fun parseExternalBridgeKind(raw: String): ExternalBridgeKind? =
        ExternalBridgeKind.entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }

    private fun JSONObject.requireNonBlankString(key: String): String {
        if (!has(key) || isNull(key)) {
            throw IllegalArgumentException("Missing required string field")
        }
        val value = get(key) as? String
            ?: throw IllegalArgumentException("Expected string field")
        val trimmed = value.trim()
        if (trimmed.isEmpty()) {
            throw IllegalArgumentException("Required string field must not be blank")
        }
        return trimmed
    }

    private fun JSONObject.requireNonEmptySecretChars(key: String): CharArray {
        if (!has(key) || isNull(key)) {
            throw IllegalArgumentException("Missing required secret field")
        }
        val value = get(key) as? String
            ?: throw IllegalArgumentException("Expected string secret field")
        if (value.isEmpty()) {
            throw IllegalArgumentException("Secret value must not be empty")
        }
        return value.toCharArray()
    }

    private fun JSONObject.optionalNonBlankString(key: String): String? {
        if (!has(key) || isNull(key)) return null
        val value = get(key) as? String
            ?: throw IllegalArgumentException("Expected optional string field")
        val trimmed = value.trim()
        return trimmed.ifEmpty { null }
    }

    private fun JSONObject.optionalStringList(key: String): List<String> {
        if (!has(key) || isNull(key)) return emptyList()
        val array = get(key) as? JSONArray
            ?: throw IllegalArgumentException("Expected string array field")
        return buildList(array.length()) {
            for (i in 0 until array.length()) {
                val item = array.get(i) as? String
                    ?: throw IllegalArgumentException("Expected string array element")
                add(item)
            }
        }
    }

    private fun JSONObject.requirePositiveLong(key: String): Long {
        if (!has(key) || isNull(key)) {
            throw IllegalArgumentException("Missing required long field")
        }
        val value = when (val raw = get(key)) {
            is Number -> raw.toLong()
            else -> throw IllegalArgumentException("Expected numeric field")
        }
        if (value <= 0L) {
            throw IllegalArgumentException("Numeric field must be positive")
        }
        return value
    }

    private fun JSONObject.requirePositiveInt(key: String): Int {
        if (!has(key) || isNull(key)) {
            throw IllegalArgumentException("Missing required int field")
        }
        val value = when (val raw = get(key)) {
            is Number -> raw.toInt()
            else -> throw IllegalArgumentException("Expected numeric field")
        }
        if (value <= 0) {
            throw IllegalArgumentException("Numeric field must be positive")
        }
        return value
    }

    private fun errorJson(code: String, message: String): String =
        errorJsonObject(code, message).toString()

    private fun errorJsonObject(code: String, message: String): JSONObject =
        JSONObject()
            .put("ok", false)
            .put("code", code)
            .put("message", message)
}
