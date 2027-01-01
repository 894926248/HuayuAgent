package com.huayu.agent.debugapi

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.PackageManager
import android.os.Build
import android.net.Uri
import java.security.MessageDigest
import org.json.JSONArray
import android.os.Binder
import android.os.Bundle
import android.util.Base64
import com.huayu.agent.bridge.contracts.*
import kotlinx.coroutines.*
import org.json.JSONException
import org.json.JSONObject
import java.util.UUID

/** Implement on Application. Resolve planes from the same registry as UI, never from caller input. */
interface DebugApiHost {
    val coreRpcClient: CoreRpcClient
    fun planeFor(method: String): AuthzPlane?
    fun hostCapabilities(): JSONObject
    val activeWakeLocks: Int
}

class DebugProvider : ContentProvider() {
    private val frames = FrameProbe()
    private val system = SystemProbe()
    private lateinit var app: Application

    override fun onCreate(): Boolean {
        app = requireNotNull(context).applicationContext as Application
        app.registerActivityLifecycleCallbacks(frames)
        return true
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        // DUMP permission alone would also admit privileged apps. Only adb shell may call.
        if (Binder.getCallingUid() != 2000) return failure(403, "SHELL_REQUIRED")
        if (!BuildConfig.DEBUG && !DebugSession.accepts(extras?.getString(DebugSession.HEADER))) {
            return failure(403, "SESSION_REQUIRED")
        }
        val params = try {
            val packed = extras?.getString("params64")
            if (packed != null) JSONObject(String(Base64.decode(packed, Base64.URL_SAFE), Charsets.UTF_8))
            else JSONObject(arg ?: "{}")
        } catch (_: JSONException) {
            return failure(400, "INVALID_JSON")
        } catch (_: IllegalArgumentException) {
            return failure(400, "INVALID_ENCODING")
        }
        val host = app as? DebugApiHost ?: return failure(503, "HOST_NOT_INSTALLED")
        val key = params.opt("idempotencyKey")
        if (method.isBlank() || (key != null && (key !is String || key.isBlank() || key.length > 128)) ||
            (method == "chat.send" && key == null)) return failure(400, "INVALID_REQUEST")
        val identity = Binder.clearCallingIdentity()
        return try {
            runBlocking(Dispatchers.IO) {
                withTimeout(5000L) {
                    when (method) {
                        "frame_metrics", "system_metrics" -> {
                            val reset = params.opt("reset") ?: false
                            if (reset !is Boolean) return@withTimeout failure(400, "INVALID_RESET")
                            val sample = if (method == "frame_metrics") frames.snapshot(reset)
                                else system.snapshot(app, host.activeWakeLocks, reset)
                            reply(200, sample.toString())
                        }
                        else -> dispatch(host, method, params, key as String?)
                    }
                }
            }
        } catch (_: TimeoutCancellationException) {
            failure(504, "RPC_TIMEOUT")
        } catch (_: Exception) {
            failure(500, "HOST_DISPATCH_FAILED")
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private suspend fun dispatch(host: DebugApiHost, name: String, params: JSONObject, key: String?): Bundle {
        val method = when (name) {
            "state", "capabilities" -> "system.$name"
            "backup", "restore" -> "admin.$name"
            else -> name
        }
        val plane = host.planeFor(method) ?: return failure(404, "UNKNOWN_METHOD")
        val request = CoreRpcRequest(UUID.randomUUID().toString(), plane, method, params.toString(), key)
        val response = host.coreRpcClient.call(request)
        check(response.requestId == request.requestId)
        if (!response.ok) {
            val p = requireNotNull(response.problem)
            return failure(p.status, p.code, p.retryable)
        }
        val json = response.resultJson ?: "null"
        if (method != "system.capabilities") return reply(200, json)
        val pm = app.packageManager
        @Suppress("DEPRECATION")
        val info = pm.getPackageInfo(app.packageName, if (Build.VERSION.SDK_INT >= 28)
            PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES)
        @Suppress("DEPRECATION")
        val signatures = if (Build.VERSION.SDK_INT >= 28) info.signingInfo!!.apkContentsSigners else info.signatures!!
        val signers = signatures.map { signature ->
            MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()).joinToString("") { "%02x".format(it) }
        }
        return reply(200, JSONObject(json).put("protocol", response.protocol).put("host", host.hostCapabilities())
            .put("signers", JSONArray(signers)).put("packageName", app.packageName).put("versionName", info.versionName)
            .put("pid", android.os.Process.myPid()).put("deviceTimeMs", System.currentTimeMillis())
            .put("debugApiMode", if (BuildConfig.DEBUG) "debug" else "session").toString())
    }

    private fun failure(status: Int, code: String, retryable: Boolean = false) = reply(status, "null",
        JSONObject().put("type", "about:blank").put("title", "Debug API request failed")
            .put("status", status).put("code", code).put("retryable", retryable).toString())

    private fun reply(status: Int, json: String, problem: String? = null) = Bundle().apply {
        putBoolean("ok", problem == null)
        putInt("statusCode", status)
        putString("json", json)
        putString("errorProblemJson", problem)
        // Shell's Bundle.toString is not JSON. Frame a single unambiguous machine-readable field.
        val payload = JSONObject().put("statusCode", status).put("body", problem ?: json)
        putString("wire64", Base64.encodeToString(payload.toString().toByteArray(), Base64.NO_WRAP or Base64.URL_SAFE))
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?) = throw UnsupportedOperationException()
    override fun insert(uri: Uri, values: ContentValues?) = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = throw UnsupportedOperationException()
    override fun getType(uri: Uri): String? = null
}
