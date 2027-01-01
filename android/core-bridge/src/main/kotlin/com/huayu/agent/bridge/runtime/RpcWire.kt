package com.huayu.agent.bridge.runtime

import com.huayu.agent.bridge.contracts.*
import org.json.JSONObject

private fun EventCursor.wire() = JSONObject()
    .put("scope_id", scopeId).put("stream_incarnation", streamIncarnation)
    .put("batch_seq", commitSeq).put("batch_pos", batchPos?.let { JSONObject().put("InBatch", it) } ?: "BatchEnd")

private fun JSONObject.cursor(): EventCursor {
    val pos = get("batch_pos")
    return EventCursor(getString("scope_id"), getLong("stream_incarnation"), getLong("batch_seq"),
        if (pos == "BatchEnd") null else (pos as JSONObject).getLong("InBatch"))
}

internal fun CoreRpcRequest.encode(): String {
    val params = JSONObject(paramsJson)
    // DebugProvider transports the envelope key alongside the parameters.
    if (idempotencyKey != null && params.opt("idempotencyKey") == idempotencyKey) params.remove("idempotencyKey")
    return JSONObject().put("protocol", protocol).put("requestId", requestId).put("plane", plane.name)
        .put("method", method).put("params", params).put("idempotencyKey", idempotencyKey)
        .put("cursor", cursor?.wire()).toString()
}

private fun JSONObject.optionalString(key: String) = if (isNull(key)) null else getString(key)

internal fun CoreRpcRequest.decode(raw: String): CoreRpcResponse {
    val reply = JSONObject(raw)
    val ok = reply.getBoolean("ok")
    // Rust cannot echo an id when request deserialization itself failed.
    check(reply.optionalString("requestId") == requestId || (!ok && reply.isNull("requestId")))
    val problem = if (ok) null else reply.getJSONObject("problem").run {
        RpcProblemDetails(getString("type"), getString("title"), getInt("status"), getString("code"),
            getString("detail"), getBoolean("retryable"), optionalString("user_action"), optionalString("instance"))
    }
    val result = if (ok) when (val value = reply.get("result")) {
        is String -> JSONObject.quote(value)
        else -> value.toString()
    } else null
    return CoreRpcResponse(requestId, ok, result, problem, reply.optJSONObject("nextCursor")?.cursor(), reply.getString("protocol"))
}
