package com.huayu.agent.platform.hyzuku

import android.content.Context
import android.content.SharedPreferences
import com.huayu.agent.bridge.contracts.AuthzPlane
import com.huayu.agent.bridge.contracts.CoreRpcClient
import com.huayu.agent.bridge.contracts.CoreRpcRequest
import com.huayu.agent.bridge.contracts.CredentialRef
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Persistent privilege authorization record following `global default -> optional project override`.
 *
 * Security invariant: stores only opaque [CredentialRef] keys (Android Keystore references)
 * and non-secret grant flags — never plaintext keys, tokens, or pairing codes.
 */
data class HyzukuGrantRecord(
    val projectId: String? = null,
    val preferredMode: PrivilegeMode = PrivilegeMode.WirelessAdb,
    val granted: Boolean,
    val keyRef: CredentialRef? = null,
    val updatedAtMs: Long,
    val fullAccessGranted: Boolean = false,
) {
    init {
        require(projectId == null || projectId.isNotBlank()) { "projectId must not be blank when set" }
        require(updatedAtMs >= 0L) { "updatedAtMs must be non-negative" }
    }
}

/**
 * Validates that stored key references point to opaque Keystore aliases/vault paths and never
 * carry inline plaintext secrets.
 */
object HyzukuKeyAliasPolicy {
    private val SECRET_VALUE_REGEX = Regex(
        pattern = """(?i)(-----BEGIN |PRIVATE KEY|Bearer\s+|eyJ[A-Za-z0-9_-]{10,}\.|sk-[A-Za-z0-9]{10,})""",
    )
    private val SAFE_ALIAS_REGEX = Regex("""^[A-Za-z0-9._:/-]+$""")

    fun isSafeKeyRef(ref: CredentialRef): Boolean {
        val raw = ref.key
        if (SECRET_VALUE_REGEX.containsMatchIn(raw)) return false
        return SAFE_ALIAS_REGEX.matches(raw)
    }

    fun requireSafeKeyRef(ref: CredentialRef) {
        require(isSafeKeyRef(ref)) { "CredentialRef contains disallowed secret-like material" }
    }
}

/**
 * Outcome of evaluating a filesystem path against `Hyzuku`'s immutable protected-path denylist.
 */
sealed interface ProtectedPathVerdict {
    data object Allowed : ProtectedPathVerdict
    data class Denied(val reasonCode: String) : ProtectedPathVerdict
}

/**
 * Hard-blocks access to protected internal paths (`redb` main DB, Keystore, app private secrets)
 * even when the caller holds a full-access grant (`granted = true, fullAccessGranted = true`).
 */
object HyzukuProtectedPaths {
    const val REASON_REDB_PROTECTED: String = "PROTECTED_PATH_REDB"
    const val REASON_KEYSTORE_PROTECTED: String = "PROTECTED_PATH_KEYSTORE"
    const val REASON_APP_SECRET_PROTECTED: String = "PROTECTED_PATH_APP_SECRET"

    private val REDB_EXTENSIONS = listOf(".redb", ".redb-lock", ".redb.tmp", ".redb.bak", ".redb.wal")
    private val KEYSTORE_EXTENSIONS = listOf(".keystore", ".jks", ".bks", ".p12", ".pfx")
    private val PRIVATE_KEY_EXTENSIONS = listOf(".pem", ".key", ".pk8")
    private val SECRET_FILE_NAMES = listOf(
        "id_rsa",
        "id_ed25519",
        "id_ecdsa",
        "master_key",
        "credential_vault",
        "hyzuku_grants.xml",
    )

    fun evaluate(rawPath: String, appDataDir: String? = null): ProtectedPathVerdict {
        if (rawPath.isBlank()) return ProtectedPathVerdict.Allowed
        val normalized = normalizePath(rawPath)
        val lower = normalized.lowercase()

        // 1. Protect redb main DB files and directories.
        if (
            REDB_EXTENSIONS.any { lower.endsWith(it) } ||
            hasSegment(lower, "redb") ||
            lower.contains("huayu_main.redb") ||
            lower.contains("core.redb") ||
            lower.contains("huayu.redb")
        ) {
            return ProtectedPathVerdict.Denied(REASON_REDB_PROTECTED)
        }

        // 2. Protect Android Keystore & key material containers.
        if (
            KEYSTORE_EXTENSIONS.any { lower.endsWith(it) } ||
            hasSegment(lower, "keystore") ||
            lower.contains("/misc/keystore") ||
            lower.contains("/misc/keychain") ||
            lower.contains("android_keystore") ||
            lower.contains("androidkeystore")
        ) {
            return ProtectedPathVerdict.Denied(REASON_KEYSTORE_PROTECTED)
        }

        // 3. Protect app private secrets and credential stores.
        val fileName = lower.substringAfterLast('/')
        if (
            hasSegment(lower, "shared_prefs") ||
            hasSegment(lower, "vault") ||
            hasSegment(lower, "secrets") ||
            hasSegment(lower, ".secrets") ||
            PRIVATE_KEY_EXTENSIONS.any { lower.endsWith(it) } ||
            SECRET_FILE_NAMES.any { fileName == it || fileName.startsWith("$it.") } ||
            fileName.endsWith("_secrets.xml") ||
            fileName.endsWith("_credentials.xml") ||
            fileName.endsWith("_auth.xml")
        ) {
            return ProtectedPathVerdict.Denied(REASON_APP_SECRET_PROTECTED)
        }

        // 4. Protect explicit app private data subdirectories when supplied.
        if (!appDataDir.isNullOrBlank()) {
            val base = normalizePath(appDataDir).lowercase().trimEnd('/')
            val protectedSubdirs = listOf(
                "$base/shared_prefs",
                "$base/files/redb",
                "$base/files/vault",
                "$base/files/secrets",
                "$base/no_backup/keystore",
                "$base/databases",
            )
            for (prefix in protectedSubdirs) {
                if (lower == prefix || lower.startsWith("$prefix/")) {
                    val reason = when {
                        prefix.endsWith("/redb") -> REASON_REDB_PROTECTED
                        prefix.endsWith("/keystore") -> REASON_KEYSTORE_PROTECTED
                        else -> REASON_APP_SECRET_PROTECTED
                    }
                    return ProtectedPathVerdict.Denied(reason)
                }
            }
        }

        return ProtectedPathVerdict.Allowed
    }

    fun isProtected(rawPath: String, appDataDir: String? = null): Boolean =
        evaluate(rawPath, appDataDir) is ProtectedPathVerdict.Denied

    /**
     * Scans command arguments (including `--flag=/path`, quoted segments, and `file://` URIs)
     * and returns the first protected-path denial verdict, or null if all arguments are safe.
     */
    fun findDeniedInArgs(
        args: List<String>,
        appDataDir: String? = null,
    ): ProtectedPathVerdict.Denied? {
        for (rawArg in args) {
            val candidates = extractPathCandidates(rawArg)
            for (candidate in candidates) {
                val verdict = evaluate(candidate, appDataDir)
                if (verdict is ProtectedPathVerdict.Denied) {
                    return verdict
                }
            }
        }
        return null
    }

    internal fun normalizePath(rawPath: String): String {
        var value = rawPath.trim().trim('"', '\'')
        if (value.startsWith("file://", ignoreCase = true)) {
            value = value.substring("file://".length)
        }
        repeat(2) {
            value = value
                .replace("%2e", ".", ignoreCase = true)
                .replace("%2f", "/", ignoreCase = true)
                .replace("%5c", "\\", ignoreCase = true)
        }
        value = value.replace('\\', '/')
        val isAbsolute = value.startsWith('/')
        val resolved = ArrayDeque<String>()
        for (segment in value.split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> if (resolved.isNotEmpty() && resolved.last() != "..") {
                    resolved.removeLast()
                } else if (!isAbsolute) {
                    resolved.addLast("..")
                }
                else -> resolved.addLast(segment)
            }
        }
        val joined = resolved.joinToString("/")
        return if (isAbsolute) "/$joined" else joined
    }

    private fun hasSegment(lowerNormalizedPath: String, segment: String): Boolean =
        lowerNormalizedPath == segment ||
            lowerNormalizedPath.startsWith("$segment/") ||
            lowerNormalizedPath.endsWith("/$segment") ||
            lowerNormalizedPath.contains("/$segment/")

    private fun extractPathCandidates(arg: String): List<String> {
        val trimmed = arg.trim().trim('"', '\'')
        if (trimmed.isEmpty()) return emptyList()
        val out = ArrayList<String>(4)
        out.add(trimmed)
        val eqIdx = trimmed.indexOf('=')
        if (eqIdx in 1 until trimmed.lastIndex) {
            out.add(trimmed.substring(eqIdx + 1))
        }
        if (trimmed.contains(' ') || trimmed.contains('\t')) {
            trimmed.split(Regex("""\s+"""))
                .filter { it.isNotBlank() }
                .forEach { token ->
                    out.add(token)
                    val tokenEq = token.indexOf('=')
                    if (tokenEq in 1 until token.lastIndex) {
                        out.add(token.substring(tokenEq + 1))
                    }
                }
        }
        return out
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

    /**
     * Checks whether [path] is permitted under the effective grant while ALWAYS hard-blocking
     * protected internal paths (`redb`, Keystore, app private secrets) even under full access.
     */
    suspend fun evaluatePathAccess(
        path: String,
        projectId: String? = null,
        appDataDir: String? = null,
    ): ProtectedPathVerdict {
        val protectedCheck = HyzukuProtectedPaths.evaluate(path, appDataDir)
        if (protectedCheck is ProtectedPathVerdict.Denied) return protectedCheck
        val effective = resolveEffective(projectId)
        return if (effective != null && effective.granted) {
            ProtectedPathVerdict.Allowed
        } else {
            ProtectedPathVerdict.Denied("HYZUKU_GRANT_REQUIRED")
        }
    }
}

/**
 * Pure-JVM key/value abstraction backing [SharedPreferencesHyzukuGrantStore] for non-secret flags.
 */
interface GrantKeyValueStore {
    fun getBoolean(key: String, defaultValue: Boolean): Boolean
    fun getLong(key: String, defaultValue: Long): Long
    fun getString(key: String, defaultValue: String?): String?
    fun contains(key: String): Boolean
    fun putBoolean(key: String, value: Boolean)
    fun putLong(key: String, value: Long)
    fun putString(key: String, value: String?)
    fun remove(key: String)
    fun commit(): Boolean
}

/**
 * Android [SharedPreferences] implementation of [GrantKeyValueStore].
 * Stores strictly non-secret flags and opaque Keystore references (`CredentialRef`).
 */
class SharedPreferencesKeyValueStore(
    private val prefs: SharedPreferences,
) : GrantKeyValueStore {
    private var editor: SharedPreferences.Editor? = null

    private fun ensureEditor(): SharedPreferences.Editor =
        editor ?: prefs.edit().also { editor = it }

    override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        prefs.getBoolean(key, defaultValue)

    override fun getLong(key: String, defaultValue: Long): Long =
        prefs.getLong(key, defaultValue)

    override fun getString(key: String, defaultValue: String?): String? =
        prefs.getString(key, defaultValue)

    override fun contains(key: String): Boolean = prefs.contains(key)

    override fun putBoolean(key: String, value: Boolean) {
        ensureEditor().putBoolean(key, value)
    }

    override fun putLong(key: String, value: Long) {
        ensureEditor().putLong(key, value)
    }

    override fun putString(key: String, value: String?) {
        ensureEditor().putString(key, value)
    }

    override fun remove(key: String) {
        ensureEditor().remove(key)
    }

    override fun commit(): Boolean {
        val pending = editor ?: return true
        editor = null
        return pending.commit()
    }
}

/**
 * Persistent `global default -> optional project override` grant store backed by
 * [SharedPreferences] (non-secret flags ONLY; TLS key material remains in Android Keystore
 * referenced strictly by opaque [CredentialRef]).
 */
class SharedPreferencesHyzukuGrantStore(
    private val store: GrantKeyValueStore,
) : HyzukuGrantStore {

    constructor(
        context: Context,
        prefsName: String = DEFAULT_PREFS_NAME,
    ) : this(
        store = SharedPreferencesKeyValueStore(
            context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE),
        ),
    )

    override suspend fun loadGlobal(): HyzukuGrantRecord? =
        readScope(prefix = GLOBAL_PREFIX, projectId = null)

    override suspend fun loadProjectOverride(projectId: String): HyzukuGrantRecord? {
        require(projectId.isNotBlank()) { "projectId must not be blank" }
        return readScope(prefix = projectPrefix(projectId), projectId = projectId)
    }

    override suspend fun save(record: HyzukuGrantRecord): Boolean {
        record.keyRef?.let { HyzukuKeyAliasPolicy.requireSafeKeyRef(it) }
        val prefix = if (record.projectId == null) {
            GLOBAL_PREFIX
        } else {
            projectPrefix(record.projectId)
        }
        synchronized(this) {
            store.putBoolean("$prefix$SUFFIX_PRESENT", true)
            store.putBoolean("$prefix$SUFFIX_GRANTED", record.granted)
            store.putString("$prefix$SUFFIX_MODE", record.preferredMode.name)
            store.putLong("$prefix$SUFFIX_UPDATED_AT", record.updatedAtMs)
            store.putBoolean("$prefix$SUFFIX_FULL_ACCESS", record.fullAccessGranted)
            if (record.keyRef != null) {
                store.putString("$prefix$SUFFIX_KEY_REF", record.keyRef.key)
            } else {
                store.remove("$prefix$SUFFIX_KEY_REF")
            }
            return store.commit()
        }
    }

    override suspend fun clear(projectId: String?): Boolean {
        val prefix = if (projectId.isNullOrBlank()) {
            GLOBAL_PREFIX
        } else {
            projectPrefix(projectId)
        }
        synchronized(this) {
            store.remove("$prefix$SUFFIX_PRESENT")
            store.remove("$prefix$SUFFIX_GRANTED")
            store.remove("$prefix$SUFFIX_MODE")
            store.remove("$prefix$SUFFIX_UPDATED_AT")
            store.remove("$prefix$SUFFIX_FULL_ACCESS")
            store.remove("$prefix$SUFFIX_KEY_REF")
            return store.commit()
        }
    }

    private fun readScope(prefix: String, projectId: String?): HyzukuGrantRecord? = synchronized(this) {
        if (!store.getBoolean("$prefix$SUFFIX_PRESENT", false)) return@synchronized null
        val granted = store.getBoolean("$prefix$SUFFIX_GRANTED", false)
        val rawMode = store.getString("$prefix$SUFFIX_MODE", PrivilegeMode.WirelessAdb.name)
        val mode = rawMode?.let { name -> runCatching { PrivilegeMode.valueOf(name) }.getOrNull() }
            ?: PrivilegeMode.WirelessAdb
        val updatedAtMs = store.getLong("$prefix$SUFFIX_UPDATED_AT", 0L).coerceAtLeast(0L)
        val fullAccess = store.getBoolean("$prefix$SUFFIX_FULL_ACCESS", false)
        val keyRef = store.getString("$prefix$SUFFIX_KEY_REF", null)
            ?.takeIf { it.isNotBlank() }
            ?.let { raw ->
                runCatching { CredentialRef(raw) }.getOrNull()?.takeIf { HyzukuKeyAliasPolicy.isSafeKeyRef(it) }
            }
        HyzukuGrantRecord(
            projectId = projectId,
            preferredMode = mode,
            granted = granted,
            keyRef = keyRef,
            updatedAtMs = updatedAtMs,
            fullAccessGranted = fullAccess,
        )
    }

    private fun projectPrefix(projectId: String): String =
        "project.${encodeProjectId(projectId)}."

    private fun encodeProjectId(projectId: String): String = buildString(projectId.length) {
        for (ch in projectId) {
            if (ch.isLetterOrDigit() || ch == '-' || ch == '_') {
                append(ch)
            } else {
                append('_')
                append(ch.code.toString(16))
                append('_')
            }
        }
    }

    companion object {
        const val DEFAULT_PREFS_NAME: String = "hyzuku_grant_flags"
        private const val GLOBAL_PREFIX = "global."
        private const val SUFFIX_PRESENT = "present"
        private const val SUFFIX_GRANTED = "granted"
        private const val SUFFIX_MODE = "preferred_mode"
        private const val SUFFIX_UPDATED_AT = "updated_at_ms"
        private const val SUFFIX_FULL_ACCESS = "full_access"
        private const val SUFFIX_KEY_REF = "key_ref"
    }
}

/**
 * In-memory cache + [CoreRpcClient] persistence adapter targeting `core-rpc` (`redb`).
 *
 * Uses `AuthzPlane.Admin` mutations and `AuthzPlane.Pair` status reads strictly through
 * `core-bridge/contracts`, storing only non-secret grant flags and [CredentialRef] keys.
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
        record.keyRef?.let { HyzukuKeyAliasPolicy.requireSafeKeyRef(it) }
        val projectField = record.projectId?.let { ""","projectId":"${escapeJson(it)}"""" }.orEmpty()
        val keyRefField = record.keyRef?.let { ""","keyRef":"${escapeJson(it.key)}"""" }.orEmpty()
        val payload = """{"granted":${record.granted},"preferredMode":"${record.preferredMode.name}","updatedAtMs":${record.updatedAtMs},"fullAccessGranted":${record.fullAccessGranted}$projectField$keyRefField}"""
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
        val fullAccess = FULL_ACCESS_REGEX.find(json)?.groupValues?.get(1)?.toBooleanStrictOrNull() ?: false
        val keyRef = KEY_REF_REGEX.find(json)?.groupValues?.get(1)
            ?.takeIf { it.isNotBlank() }
            ?.let { raw ->
                runCatching { CredentialRef(raw) }.getOrNull()?.takeIf { HyzukuKeyAliasPolicy.isSafeKeyRef(it) }
            }
        return HyzukuGrantRecord(
            projectId = projectId,
            preferredMode = mode,
            granted = granted,
            keyRef = keyRef,
            updatedAtMs = updatedAtMs,
            fullAccessGranted = fullAccess,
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
        private val FULL_ACCESS_REGEX = Regex(""""fullAccessGranted"\s*:\s*(true|false)""")
        private val KEY_REF_REGEX = Regex(""""keyRef"\s*:\s*"([^"]+)"""")
    }
}
