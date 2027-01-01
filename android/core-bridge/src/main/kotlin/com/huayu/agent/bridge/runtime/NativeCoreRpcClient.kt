package com.huayu.agent.bridge.runtime

import android.content.Context
import com.huayu.agent.bridge.contracts.*
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import uniffi.huayu_agent_core.EventStreamListener
import uniffi.huayu_agent_core.HostBridgeCallback
import uniffi.huayu_agent_core.HuayuAgentEngine
import uniffi.huayu_agent_core.Plane
import uniffi.huayu_agent_core.planeFor as nativePlaneFor

class NativeCoreRpcClient(context: Context, private val host: HostBridgePort) : CoreRpcClient {
    private val app = context.applicationContext
    private val streams = SupervisorJob()
    private val scope = CoroutineScope(streams + Dispatchers.IO)
    private val ids = AtomicLong()
    private var destroyed = false
    private val native = lazy {
        val root = File(app.noBackupFilesDir, "huayu-agent")
        val callback = object : HostBridgeCallback {
            override fun credentialExists(credentialRef: String): Boolean = try {
                runBlocking { host.secretStore.contains(CredentialRef(credentialRef)) }
            } catch (_: Exception) {
                // UniFFI serializes thrown callback messages. Never include OS paths or references.
                throw IllegalStateException("Vault lookup failed")
            }
        }
        if (Files.notExists(root.toPath())) HuayuAgentEngine.initialize(root.absolutePath, callback)
        else HuayuAgentEngine.open(root.absolutePath, callback)
    }

    // Serialize first-open against shutdown, not concurrent RPCs.
    private fun engine() = synchronized(native) {
        check(streams.isActive) { "Core closed" }
        native.value
    }

    fun planeFor(method: String): AuthzPlane? = when (nativePlaneFor(method)) {
        Plane.ADMIN -> AuthzPlane.Admin
        Plane.DATA -> AuthzPlane.Data
        Plane.PAIR -> AuthzPlane.Pair
        null -> null
    }

    override suspend fun call(request: CoreRpcRequest): CoreRpcResponse = withContext(Dispatchers.IO) {
        val trusted = when (request.plane) {
            AuthzPlane.Admin -> Plane.ADMIN
            AuthzPlane.Data -> Plane.DATA
            AuthzPlane.Pair -> Plane.PAIR
        }
        request.decode(engine().callRpc(trusted, request.encode()))
    }

    // Untyped callers cannot authenticate an Admin or Pair plane via the JSON body.
    override suspend fun callRawJson(requestJson: String): String = withContext(Dispatchers.IO) {
        engine().callRpc(Plane.DATA, requestJson)
    }

    override fun subscribeEvents(scopeId: String, cursorJson: String?, listener: CoreEventListener): EventStreamSubscription {
        check(streams.isActive) { "Core closed" }
        val job = scope.launch {
            var cursor = cursorJson
            while (isActive) {
                // Deliver after returning from UniFFI so a listener exception never crosses the ABI.
                var batch: String? = null
                var closed: String? = null
                val page = object : EventStreamListener {
                    override fun onEventsJson(batchJson: String) { batch = batchJson }
                    override fun onStreamClosed(reasonJson: String) { closed = reasonJson }
                }
                cursor = try {
                    engine().pollEvents(scopeId, cursor, page)
                } catch (e: Exception) {
                    ensureActive()
                    listener.onStreamClosed("""{"code":"INTERNAL_ERROR"}""")
                    return@launch
                }
                ensureActive()
                if (cursor == null) {
                    listener.onStreamClosed(checkNotNull(closed))
                    return@launch
                }
                val events = batch
                if (events == null) delay(500) else listener.onEventsJson(events)
            }
        }
        return object : EventStreamSubscription {
            override val subscriptionId = ids.incrementAndGet()
            override fun cancel() = job.cancel()
        }
    }

    override suspend fun shutdown() = withContext(Dispatchers.IO + NonCancellable) {
        streams.cancelAndJoin()
        synchronized(native) {
            if (!destroyed && native.isInitialized()) {
                destroyed = true
                native.value.use { it.shutdown() }
            }
        }
    }
}
