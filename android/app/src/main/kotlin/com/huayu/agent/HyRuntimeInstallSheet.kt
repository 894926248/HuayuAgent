package com.huayu.agent

import android.content.Context
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.huayu.agent.design.DawnActionButton
import com.huayu.agent.design.DawnBadgeTone
import com.huayu.agent.design.DawnBottomSheet
import com.huayu.agent.design.DawnButtonState
import com.huayu.agent.design.DawnCorners
import com.huayu.agent.design.DawnGhostButton
import com.huayu.agent.design.DawnGroupDivider
import com.huayu.agent.design.DawnIconBadge
import com.huayu.agent.design.DawnInlineErrorBanner
import com.huayu.agent.design.DawnMotion
import com.huayu.agent.design.DawnPalette
import com.huayu.agent.design.DawnProcessToggleRow
import com.huayu.agent.design.DawnSectionGroup
import com.huayu.agent.design.DawnSegmentedControl
import com.huayu.agent.design.DawnStatusBadge
import com.huayu.agent.design.DawnTextField
import com.huayu.agent.design.DawnTextStyles
import com.huayu.agent.platform.exec.HyExecBackendKind
import com.huayu.agent.platform.exec.HyRuntimeCancelToken
import com.huayu.agent.platform.exec.HyRuntimeInstallResult
import com.huayu.agent.platform.exec.HyRuntimeInstalledMetadata
import com.huayu.agent.platform.exec.HyRuntimeInstaller
import com.huayu.agent.platform.exec.HyRuntimeManifest
import com.huayu.agent.platform.exec.HyRuntimeMirror
import com.huayu.agent.platform.exec.HyRuntimeMirrorKind
import com.huayu.agent.platform.exec.HyRuntimeMirrorResolver
import com.huayu.agent.platform.exec.HyVmCapability
import com.huayu.agent.platform.exec.HyVmCapabilityProbe
import com.huayu.agent.platform.exec.HyVmProbeError
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Default official `manifest.json` URL for on-demand `HyRuntime` downloads. */
const val DEFAULT_HYRUNTIME_MANIFEST_URL: String =
    "${HyRuntimeMirrorResolver.DEFAULT_OFFICIAL_BASE_URL}/manifest.json"

private const val MAX_MANIFEST_BYTES = 64 * 1024
private const val PROGRESS_UI_THROTTLE_MS = 64L
private const val MIN_HYVM_STORAGE_BYTES = HyVmCapabilityProbe.DEFAULT_REQUIRED_STORAGE_BYTES
private const val MIN_HYSANDBOX_STORAGE_BYTES = 256L * 1024L * 1024L

/** Shared mirror routing selector reused by HyUpdater, Onboarding, and HyRuntimeInstallSheet. */
enum class HyMirrorSourceChoice {
    Official,
    CnMirror,
    Custom,
}

/**
 * Lightweight non-secret SharedPreferences store for onboarding & HyRuntime flags only.
 * Never stores tokens, credentials, cookies, or pairing codes.
 */
object HyRuntimePreferences {
    private const val PREFS_NAME = "huayu_onboarding_prefs"
    private const val KEY_ONBOARDING_DISMISSED = "onboarding_dismissed"
    private const val KEY_HYRUNTIME_INSTALLED = "hyruntime_installed"
    private const val KEY_PREFERRED_MIRROR = "preferred_mirror"
    private const val KEY_CUSTOM_MIRROR_URL = "custom_mirror_url"
    private const val KEY_MANIFEST_URL = "hyruntime_manifest_url"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isOnboardingDismissed(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ONBOARDING_DISMISSED, false)

    fun setOnboardingDismissed(context: Context, dismissed: Boolean) {
        prefs(context).edit().putBoolean(KEY_ONBOARDING_DISMISSED, dismissed).apply()
    }

    fun isHyRuntimeInstalled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_HYRUNTIME_INSTALLED, false)

    fun setHyRuntimeInstalled(context: Context, installed: Boolean) {
        prefs(context).edit().putBoolean(KEY_HYRUNTIME_INSTALLED, installed).apply()
    }

    fun getPreferredMirror(context: Context): HyMirrorSourceChoice {
        val raw = prefs(context).getString(KEY_PREFERRED_MIRROR, HyMirrorSourceChoice.CnMirror.name)
        return HyMirrorSourceChoice.entries.firstOrNull { it.name == raw }
            ?: HyMirrorSourceChoice.CnMirror
    }

    fun setPreferredMirror(context: Context, mirror: HyMirrorSourceChoice) {
        prefs(context).edit().putString(KEY_PREFERRED_MIRROR, mirror.name).apply()
    }

    fun getCustomMirrorUrl(context: Context): String =
        prefs(context).getString(KEY_CUSTOM_MIRROR_URL, "").orEmpty()

    fun setCustomMirrorUrl(context: Context, url: String) {
        prefs(context).edit().putString(KEY_CUSTOM_MIRROR_URL, url.trim()).apply()
    }

    fun getManifestUrl(context: Context): String {
        val raw = prefs(context).getString(KEY_MANIFEST_URL, DEFAULT_HYRUNTIME_MANIFEST_URL)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return DEFAULT_HYRUNTIME_MANIFEST_URL
        return if (raw.contains("github.com/huayu-agent/hyruntime/")) {
            prefs(context).edit().putString(KEY_MANIFEST_URL, DEFAULT_HYRUNTIME_MANIFEST_URL).apply()
            DEFAULT_HYRUNTIME_MANIFEST_URL
        } else {
            raw
        }
    }

    fun setManifestUrl(context: Context, url: String) {
        val cleaned = url.trim().ifEmpty { DEFAULT_HYRUNTIME_MANIFEST_URL }
        prefs(context).edit().putString(KEY_MANIFEST_URL, cleaned).apply()
    }
}

@Immutable
data class HyRuntimeProbeSnapshot(
    val capability: HyVmCapability,
    val avfSupported: Boolean,
    val hasVirtualizationFeature: Boolean,
    val systemPropertyValue: String,
    val freeStorageBytes: Long,
    val recommendedBackend: HyExecBackendKind,
    val probeErrors: List<HyVmProbeError> = emptyList(),
) {
    val freeStorageGb: Double
        get() = (freeStorageBytes.toDouble() / (1024.0 * 1024.0 * 1024.0)).coerceAtLeast(0.0)
}

/**
 * Probes device virtualization & storage via [HyVmCapabilityProbe.probeFromContext].
 * Must be invoked off the main thread (`Dispatchers.IO`).
 */
fun probeHyRuntimeCapability(context: Context): HyRuntimeProbeSnapshot {
    val cap = HyVmCapabilityProbe.probeFromContext(
        context = context.applicationContext,
        requiredStorageBytes = MIN_HYVM_STORAGE_BYTES,
    )
    val freeBytes = cap.availableStorageBytes
    val recommended = when {
        cap.supported -> HyExecBackendKind.HyVm
        cap is HyVmCapability.ProbeUnknown -> HyExecBackendKind.HySandbox
        freeBytes >= MIN_HYSANDBOX_STORAGE_BYTES -> HyExecBackendKind.HySandbox
        else -> HyExecBackendKind.HyExtBridge
    }
    val errors = if (cap is HyVmCapability.ProbeUnknown) cap.probeErrors else emptyList()
    return HyRuntimeProbeSnapshot(
        capability = cap,
        avfSupported = cap.supported,
        hasVirtualizationFeature = cap.hasVirtualizationFeature,
        systemPropertyValue = cap.systemPropertyValue,
        freeStorageBytes = freeBytes,
        recommendedBackend = recommended,
        probeErrors = errors,
    )
}

/**
 * Reads persisted `HyRuntimeInstaller` metadata and checks that the committed image file exists
 * with matching byte length. Must be called off the main thread (`Dispatchers.IO`).
 */
fun readPersistedHyRuntimeMetadata(installer: HyRuntimeInstaller): HyRuntimeInstalledMetadata? {
    val metadata = installer.loadInstalledMetadata() ?: return null
    val manifest = runCatching { metadata.toManifest() }.getOrNull() ?: return null
    val targetFile = runCatching { installer.resolveTargetFile(manifest) }.getOrNull() ?: return null
    return if (targetFile.isFile && targetFile.length() == metadata.compressedSizeBytes) {
        metadata
    } else {
        null
    }
}

private fun HyRuntimeInstalledMetadata.toManifest(): HyRuntimeManifest = HyRuntimeManifest(
    version = version,
    arch = arch,
    compressedSizeBytes = compressedSizeBytes,
    extractedSizeBytes = extractedSizeBytes,
    sha256Hex = sha256Hex,
    relativePath = relativePath,
)

private fun shortSha256(hex: String): String {
    val clean = hex.trim().lowercase(Locale.ROOT)
    return if (clean.length > 14) "${clean.take(8)}…${clean.takeLast(4)}" else clean
}

private fun formatByteCount(bytes: Long): String {
    if (bytes < 0L) return "0 B"
    val kb = 1024.0
    val mb = kb * 1024.0
    val gb = mb * 1024.0
    return when {
        bytes >= gb -> String.format(Locale.US, "%.2f GB", bytes / gb)
        bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
        bytes >= kb -> String.format(Locale.US, "%.1f KB", bytes / kb)
        else -> "$bytes B"
    }
}

private fun isLoopbackUrl(rawUrl: String): Boolean = runCatching {
    val host = URI(rawUrl.trim()).host.orEmpty()
    HyRuntimeMirrorResolver.isLoopbackHost(host)
}.getOrDefault(false)

@Immutable
sealed interface HyRuntimeInstallState {
    data object Idle : HyRuntimeInstallState
    data class FetchingManifest(val url: String) : HyRuntimeInstallState
    data class Downloading(
        val downloadedBytes: Long,
        val totalBytes: Long,
        val mirrorId: String,
        val resumed: Boolean,
    ) : HyRuntimeInstallState {
        val progress: Float
            get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
    }
    data class Cancelling(
        val downloadedBytes: Long,
        val totalBytes: Long,
    ) : HyRuntimeInstallState {
        val progress: Float
            get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
    }
    data class Paused(
        val downloadedBytes: Long,
        val totalBytes: Long,
    ) : HyRuntimeInstallState {
        val progress: Float
            get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
    }
    data class Verifying(val shaPreview: String) : HyRuntimeInstallState
    data class Verified(
        val shaPreview: String,
        val metadata: HyRuntimeInstalledMetadata? = null,
        val resumed: Boolean = false,
    ) : HyRuntimeInstallState
    data class Error(
        val downloadedBytes: Long,
        val totalBytes: Long,
        val message: String,
    ) : HyRuntimeInstallState {
        val progress: Float
            get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
    }
}

private sealed interface ManifestFetchResult {
    data class Success(val url: String, val manifest: HyRuntimeManifest) : ManifestFetchResult
    data object Cancelled : ManifestFetchResult
    data class InsecureUrl(val detail: String) : ManifestFetchResult
    data class InvalidManifest(val detail: String) : ManifestFetchResult
    data class NetworkError(val detail: String) : ManifestFetchResult
}

private fun candidateManifestUrls(
    mirrorSource: HyMirrorSourceChoice,
    manifestUrlInput: String,
    customMirrorUrl: String,
): List<String> {
    val normalizedManifest = manifestUrlInput.trim()
        .takeIf { it.isNotEmpty() && !it.contains("github.com/huayu-agent/hyruntime/") }
        ?: DEFAULT_HYRUNTIME_MANIFEST_URL
    val trimmedCustom = customMirrorUrl.trim()
    return when {
        mirrorSource == HyMirrorSourceChoice.Custom && trimmedCustom.isNotEmpty() -> {
            listOf("${trimmedCustom.trimEnd('/')}/manifest.json")
        }
        normalizedManifest != DEFAULT_HYRUNTIME_MANIFEST_URL -> listOf(normalizedManifest)
        mirrorSource == HyMirrorSourceChoice.CnMirror -> {
            HyRuntimeMirrorResolver.DEFAULT_CHINA_MIRRORS.map {
                "${it.baseUrl.trimEnd('/')}/manifest.json"
            } + DEFAULT_HYRUNTIME_MANIFEST_URL
        }
        else -> listOf(DEFAULT_HYRUNTIME_MANIFEST_URL) +
            HyRuntimeMirrorResolver.DEFAULT_CHINA_MIRRORS.map {
                "${it.baseUrl.trimEnd('/')}/manifest.json"
            }
    }
}

private fun fetchManifestFromUrl(
    initialUrl: String,
    cancelToken: HyRuntimeCancelToken,
): ManifestFetchResult {
    var currentUrl = try {
        HyRuntimeMirrorResolver.validateHttpsOrLoopbackUrl(initialUrl).toString()
    } catch (exc: IllegalArgumentException) {
        return ManifestFetchResult.InsecureUrl(exc.message ?: "Invalid manifest URL")
    }

    var redirects = 0
    while (true) {
        if (cancelToken.isCancelled()) return ManifestFetchResult.Cancelled

        val connection = try {
            (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = 5_000
                readTimeout = 8_000
                useCaches = false
                setRequestProperty("Accept", "application/json")
            }
        } catch (exc: Exception) {
            return ManifestFetchResult.NetworkError(exc.message ?: "Failed to open manifest connection")
        }

        try {
            val statusCode = connection.responseCode
            if (statusCode in setOf(301, 302, 303, 307, 308)) {
                val location = connection.getHeaderField("Location")
                    ?: return ManifestFetchResult.NetworkError("HTTP $statusCode redirect without Location")
                if (++redirects > HyRuntimeInstaller.MAX_REDIRECTS) {
                    return ManifestFetchResult.NetworkError("Too many redirects")
                }
                currentUrl = try {
                    val resolved = URI(currentUrl).resolve(location).toString()
                    HyRuntimeMirrorResolver.validateHttpsOrLoopbackUrl(resolved).toString()
                } catch (exc: IllegalArgumentException) {
                    return ManifestFetchResult.InsecureUrl(exc.message ?: "Redirect blocked by HTTPS policy")
                }
                continue
            }

            if (statusCode != HttpURLConnection.HTTP_OK) {
                return ManifestFetchResult.NetworkError("HTTP $statusCode")
            }

            val rawJson = connection.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(4096)
                var total = 0
                while (true) {
                    if (cancelToken.isCancelled()) return ManifestFetchResult.Cancelled
                    val read = input.read(buf)
                    if (read < 0) break
                    total += read
                    if (total > MAX_MANIFEST_BYTES) {
                        return ManifestFetchResult.InvalidManifest("Manifest exceeds ${MAX_MANIFEST_BYTES / 1024} KB limit")
                    }
                    out.write(buf, 0, read)
                }
                out.toString(Charsets.UTF_8.name())
            }

            return parseManifestJson(rawJson, currentUrl)
        } catch (exc: IOException) {
            return ManifestFetchResult.NetworkError(exc.message ?: "Network error")
        } catch (exc: Exception) {
            return ManifestFetchResult.NetworkError(exc.message ?: exc.javaClass.simpleName)
        } finally {
            runCatching { connection.disconnect() }
        }
    }
}

private fun parseManifestJson(rawJson: String, sourceUrl: String): ManifestFetchResult = try {
    val obj = JSONObject(rawJson)
    val version = obj.getString("version").trim()
    val arch = if (obj.has("arch") && !obj.isNull("arch")) {
        obj.getString("arch").trim()
    } else {
        HyRuntimeManifest.DEFAULT_ARCH
    }
    val compressedSizeBytes = obj.getLong("compressedSizeBytes")
    val extractedSizeBytes = obj.getLong("extractedSizeBytes")
    val sha256Hex = obj.getString("sha256Hex").trim()
    val relativePath = obj.getString("relativePath").trim()
    val manifest = HyRuntimeManifest(
        version = version,
        arch = arch,
        compressedSizeBytes = compressedSizeBytes,
        extractedSizeBytes = extractedSizeBytes,
        sha256Hex = sha256Hex,
        relativePath = relativePath,
    )
    ManifestFetchResult.Success(url = sourceUrl, manifest = manifest)
} catch (exc: Exception) {
    ManifestFetchResult.InvalidManifest(exc.message ?: "Malformed manifest.json")
}

private fun buildMirrorArgs(
    mirrorSource: HyMirrorSourceChoice,
    resolvedManifestUrl: String,
    customMirrorUrl: String,
): Pair<List<HyRuntimeMirror>, String?> {
    val trimmedCustom = customMirrorUrl.trim()
    if (mirrorSource == HyMirrorSourceChoice.Custom && trimmedCustom.isNotEmpty()) {
        val mirrors = if (isLoopbackUrl(trimmedCustom)) {
            emptyList()
        } else {
            HyRuntimeMirrorResolver.defaultMirrors()
        }
        return mirrors to trimmedCustom
    }
    if (resolvedManifestUrl != DEFAULT_HYRUNTIME_MANIFEST_URL &&
        HyRuntimeMirrorResolver.DEFAULT_CHINA_MIRRORS.none {
            resolvedManifestUrl.startsWith(it.baseUrl.trimEnd('/') + "/")
        }
    ) {
        val originBase = resolvedManifestUrl.substringBeforeLast('/')
        val originMirror = HyRuntimeMirror(
            id = "manifest-origin",
            kind = HyRuntimeMirrorKind.Official,
            baseUrl = originBase,
        )
        val mirrors = if (isLoopbackUrl(originBase)) {
            listOf(originMirror)
        } else {
            listOf(originMirror) + HyRuntimeMirrorResolver.defaultMirrors()
        }
        return mirrors to null
    }
    return HyRuntimeMirrorResolver.defaultMirrors() to null
}

/**
 * Reusable DawnUI capability summary card displaying live [HyVmCapabilityProbe] output.
 * Technical details remain collapsed by default behind "View environment details".
 */
@Composable
fun HyVmCapabilityProbeCard(
    probe: HyRuntimeProbeSnapshot?,
    isProbing: Boolean,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var detailsExpanded by remember { mutableStateOf(false) }

    DawnSectionGroup(
        header = stringResource(R.string.app_onb_probe_title),
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (isProbing || probe == null) {
                ProbeMetricRow(
                    icon = Icons.Outlined.Memory,
                    label = stringResource(R.string.app_onb_probe_virt_label),
                    badgeText = stringResource(R.string.app_onb_probe_loading),
                    tone = DawnBadgeTone.Info,
                )
            } else {
                val (virtText, virtTone) = when (val cap = probe.capability) {
                    is HyVmCapability.SupportedPkvm ->
                        stringResource(R.string.app_onb_probe_supported_pkvm) to DawnBadgeTone.Success
                    is HyVmCapability.SupportedGunyah ->
                        stringResource(R.string.app_onb_probe_supported_gunyah) to DawnBadgeTone.Success
                    is HyVmCapability.SupportedAvfUnknown ->
                        stringResource(R.string.app_onb_probe_supported_avf) to DawnBadgeTone.Success
                    is HyVmCapability.InsufficientStorage ->
                        stringResource(R.string.app_onb_probe_low_storage) to DawnBadgeTone.Warning
                    is HyVmCapability.Unsupported -> if (cap.reasonCode == HyVmCapabilityProbe.REASON_SDK_TOO_OLD) {
                        stringResource(R.string.app_onb_probe_sdk_too_old) to DawnBadgeTone.Warning
                    } else {
                        stringResource(R.string.app_onb_probe_unsupported) to DawnBadgeTone.Neutral
                    }
                    is HyVmCapability.ProbeUnknown ->
                        stringResource(R.string.app_onb_probe_unknown) to DawnBadgeTone.Danger
                }

                ProbeMetricRow(
                    icon = Icons.Outlined.Memory,
                    label = stringResource(R.string.app_onb_probe_virt_label),
                    badgeText = virtText,
                    tone = virtTone,
                )

                DawnGroupDivider(startIndent = 28.dp)

                val storageText = if (probe.freeStorageBytes >= 0L) {
                    String.format(
                        Locale.getDefault(),
                        stringResource(R.string.app_onb_probe_storage_value),
                        probe.freeStorageGb,
                    )
                } else {
                    stringResource(R.string.app_onb_probe_storage_unknown)
                }
                val storageTone = when {
                    probe.freeStorageBytes < 0L -> DawnBadgeTone.Danger
                    probe.freeStorageBytes >= MIN_HYVM_STORAGE_BYTES -> DawnBadgeTone.Success
                    else -> DawnBadgeTone.Warning
                }
                ProbeMetricRow(
                    icon = Icons.Outlined.Storage,
                    label = stringResource(R.string.app_onb_probe_storage_label),
                    badgeText = storageText,
                    tone = storageTone,
                )

                DawnGroupDivider(startIndent = 28.dp)

                val backendLabel = when (probe.recommendedBackend) {
                    HyExecBackendKind.HyVm -> stringResource(R.string.app_onb_backend_hyvm)
                    HyExecBackendKind.HySandbox -> stringResource(R.string.app_onb_backend_hysandbox)
                    HyExecBackendKind.HyExtBridge -> stringResource(R.string.app_onb_backend_hyext)
                    HyExecBackendKind.HyShell -> stringResource(R.string.app_onb_backend_hysandbox)
                }
                ProbeMetricRow(
                    icon = Icons.Outlined.Terminal,
                    label = stringResource(R.string.app_onb_probe_backend_label),
                    badgeText = backendLabel,
                    tone = DawnBadgeTone.Info,
                )

                if (probe.capability is HyVmCapability.ProbeUnknown) {
                    val errorDetail = probe.probeErrors
                        .joinToString(separator = "; ") { "${it.source}: ${it.detail}" }
                        .ifBlank { probe.capability.reasonCode }
                    DawnInlineErrorBanner(
                        message = stringResource(R.string.app_onb_probe_unknown_detail, errorDetail),
                        actionLabel = stringResource(R.string.app_onb_probe_retry),
                        onAction = onRetry,
                    )
                } else if (probe.recommendedBackend != HyExecBackendKind.HyVm) {
                    Text(
                        text = stringResource(R.string.app_onb_backend_fallback_note),
                        style = DawnTextStyles.captionText,
                        color = DawnPalette.textSecondary(),
                    )
                }

                DawnProcessToggleRow(
                    label = stringResource(R.string.app_onb_details_toggle),
                    expanded = detailsExpanded,
                    onToggle = { detailsExpanded = !detailsExpanded },
                ) {
                    val techLine = when (probe.capability) {
                        is HyVmCapability.SupportedPkvm -> stringResource(R.string.app_onb_details_tech_pkvm)
                        is HyVmCapability.SupportedGunyah -> stringResource(R.string.app_onb_details_tech_gunyah)
                        is HyVmCapability.SupportedAvfUnknown -> stringResource(R.string.app_onb_details_tech_avf)
                        else -> null
                    }
                    if (techLine != null) {
                        Text(
                            text = techLine,
                            style = DawnTextStyles.mono,
                            color = DawnPalette.textSecondary(),
                        )
                    }
                    Text(
                        text = stringResource(
                            R.string.app_onb_details_tech_feature,
                            probe.hasVirtualizationFeature.toString(),
                        ),
                        style = DawnTextStyles.mono,
                        color = DawnPalette.textSecondary(),
                    )
                    if (probe.systemPropertyValue.isNotBlank()) {
                        Text(
                            text = stringResource(
                                R.string.app_onb_details_tech_prop,
                                probe.systemPropertyValue,
                            ),
                            style = DawnTextStyles.mono,
                            color = DawnPalette.textSecondary(),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ProbeMetricRow(
    icon: ImageVector,
    label: String,
    badgeText: String,
    tone: DawnBadgeTone,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = DawnPalette.textSecondary(),
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = label,
            style = DawnTextStyles.rowTitle.copy(fontSize = 14.5.sp),
            color = DawnPalette.textPrimary(),
            modifier = Modifier.weight(1f),
        )
        DawnStatusBadge(
            text = badgeText,
            tone = tone,
        )
    }
}

/**
 * Reusable DawnUI one-tap `HyRuntime` install card backed by real [HyRuntimeInstaller]
 * and [HyVmCapabilityProbe]. Shared by [OnboardingScreen] and [HyRuntimeInstallSheet].
 */
@Composable
fun HyRuntimeInstallCard(
    installer: HyRuntimeInstaller,
    mirrorSource: HyMirrorSourceChoice,
    onMirrorSourceChange: (HyMirrorSourceChoice) -> Unit,
    customMirrorUrl: String,
    onCustomMirrorUrlChange: (String) -> Unit,
    initiallyInstalled: Boolean,
    onInstalledChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    showProbeReadout: Boolean = true,
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val scope = rememberCoroutineScope()

    var manifestUrl by remember { mutableStateOf(HyRuntimePreferences.getManifestUrl(appContext)) }
    var installState by remember {
        mutableStateOf<HyRuntimeInstallState>(
            if (initiallyInstalled) {
                HyRuntimeInstallState.Verified(shaPreview = "")
            } else {
                HyRuntimeInstallState.Idle
            },
        )
    }
    var activeJob by remember { mutableStateOf<Job?>(null) }
    var activeCancelToken by remember { mutableStateOf<HyRuntimeCancelToken?>(null) }
    var probe by remember { mutableStateOf<HyRuntimeProbeSnapshot?>(null) }
    var isProbing by remember { mutableStateOf(showProbeReadout) }
    var probeRetryNonce by remember { mutableIntStateOf(0) }
    var advancedExpanded by remember { mutableStateOf(false) }

    // Reconcile UI installed state with real persisted HyRuntimeInstaller metadata off main thread.
    LaunchedEffect(installer) {
        val persisted = withContext(Dispatchers.IO) {
            readPersistedHyRuntimeMetadata(installer)
        }
        val active = activeJob?.isActive == true
        if (!active) {
            if (persisted != null) {
                installState = HyRuntimeInstallState.Verified(
                    shaPreview = shortSha256(persisted.sha256Hex),
                    metadata = persisted,
                    resumed = false,
                )
                HyRuntimePreferences.setHyRuntimeInstalled(appContext, true)
                onInstalledChanged(true)
            } else {
                if (installState is HyRuntimeInstallState.Verified) {
                    installState = HyRuntimeInstallState.Idle
                }
                HyRuntimePreferences.setHyRuntimeInstalled(appContext, false)
                onInstalledChanged(false)
            }
        }
    }

    // Run real HyVmCapabilityProbe off the main thread when shown inside the card/sheet.
    LaunchedEffect(appContext, showProbeReadout, probeRetryNonce) {
        if (!showProbeReadout) return@LaunchedEffect
        isProbing = true
        probe = withContext(Dispatchers.IO) { probeHyRuntimeCapability(appContext) }
        isProbing = false
    }

    DisposableEffect(Unit) {
        onDispose {
            activeCancelToken?.cancel()
            activeJob?.cancel()
        }
    }

    val srcOfficial = stringResource(R.string.app_updater_source_official)
    val srcMirror = stringResource(R.string.app_updater_source_mirror)
    val srcCustom = stringResource(R.string.app_updater_source_custom)

    val errCustomUrl = stringResource(R.string.app_hyruntime_error_custom_url)
    val errManifestUrl = stringResource(R.string.app_hyruntime_error_manifest_url)
    val errInsecureUrlTemplate = stringResource(R.string.app_hyruntime_error_insecure_url)
    val errManifestFetchTemplate = stringResource(R.string.app_hyruntime_error_manifest_fetch)
    val errManifestInvalidTemplate = stringResource(R.string.app_hyruntime_error_manifest_invalid)
    val errHashMismatchTemplate = stringResource(R.string.app_hyruntime_error_hash_mismatch)
    val errFailedTemplate = stringResource(R.string.app_hyruntime_error_failed)
    val errVerifyFailed = stringResource(R.string.app_hyruntime_error_verify_failed)

    fun startInstall() {
        val trimmedCustom = customMirrorUrl.trim()
        val trimmedManifest = manifestUrl.trim().ifEmpty { DEFAULT_HYRUNTIME_MANIFEST_URL }

        if (mirrorSource == HyMirrorSourceChoice.Custom) {
            if (trimmedCustom.isEmpty()) {
                installState = HyRuntimeInstallState.Error(0L, 0L, errCustomUrl)
                return
            }
            try {
                HyRuntimeMirrorResolver.validateHttpsOrLoopbackUrl(trimmedCustom)
            } catch (exc: IllegalArgumentException) {
                installState = HyRuntimeInstallState.Error(
                    0L,
                    0L,
                    String.format(Locale.getDefault(), errInsecureUrlTemplate, exc.message.orEmpty()),
                )
                return
            }
        }

        try {
            HyRuntimeMirrorResolver.validateHttpsOrLoopbackUrl(trimmedManifest)
        } catch (exc: IllegalArgumentException) {
            val msg = if (exc.message.isNullOrBlank()) {
                errManifestUrl
            } else {
                String.format(Locale.getDefault(), errInsecureUrlTemplate, exc.message.orEmpty())
            }
            installState = HyRuntimeInstallState.Error(0L, 0L, msg)
            return
        }

        HyRuntimePreferences.setPreferredMirror(appContext, mirrorSource)
        HyRuntimePreferences.setManifestUrl(appContext, trimmedManifest)
        if (mirrorSource == HyMirrorSourceChoice.Custom) {
            HyRuntimePreferences.setCustomMirrorUrl(appContext, trimmedCustom)
        }

        activeCancelToken?.cancel()
        activeJob?.cancel()

        val cancelToken = HyRuntimeCancelToken()
        activeCancelToken = cancelToken
        val urlsToTry = candidateManifestUrls(mirrorSource, trimmedManifest, trimmedCustom)
        val lastProgressMs = AtomicLong(0L)
        val verifyingStarted = AtomicBoolean(false)
        var lastTotalBytes = 0L

        activeJob = scope.launch {
            installState = HyRuntimeInstallState.FetchingManifest(urlsToTry.first())

            val fetchResult = withContext(Dispatchers.IO) {
                var lastFailure: ManifestFetchResult = ManifestFetchResult.NetworkError("No manifest URL")
                for (candidateUrl in urlsToTry) {
                    if (cancelToken.isCancelled()) {
                        return@withContext ManifestFetchResult.Cancelled
                    }
                    when (val res = fetchManifestFromUrl(candidateUrl, cancelToken)) {
                        is ManifestFetchResult.Success -> return@withContext res
                        is ManifestFetchResult.Cancelled -> return@withContext res
                        is ManifestFetchResult.InsecureUrl -> return@withContext res
                        is ManifestFetchResult.InvalidManifest -> return@withContext res
                        is ManifestFetchResult.NetworkError -> lastFailure = res
                    }
                }
                lastFailure
            }

            val manifestSuccess = when (fetchResult) {
                is ManifestFetchResult.Success -> fetchResult
                is ManifestFetchResult.Cancelled -> {
                    installState = HyRuntimeInstallState.Idle
                    activeCancelToken = null
                    return@launch
                }
                is ManifestFetchResult.InsecureUrl -> {
                    installState = HyRuntimeInstallState.Error(
                        0L,
                        0L,
                        String.format(Locale.getDefault(), errInsecureUrlTemplate, fetchResult.detail),
                    )
                    activeCancelToken = null
                    return@launch
                }
                is ManifestFetchResult.InvalidManifest -> {
                    installState = HyRuntimeInstallState.Error(
                        0L,
                        0L,
                        String.format(Locale.getDefault(), errManifestInvalidTemplate, fetchResult.detail),
                    )
                    activeCancelToken = null
                    return@launch
                }
                is ManifestFetchResult.NetworkError -> {
                    installState = HyRuntimeInstallState.Error(
                        0L,
                        0L,
                        String.format(Locale.getDefault(), errManifestFetchTemplate, fetchResult.detail),
                    )
                    activeCancelToken = null
                    return@launch
                }
            }

            val manifest = manifestSuccess.manifest
            lastTotalBytes = manifest.compressedSizeBytes
            val shaPreview = shortSha256(manifest.normalizedSha256)
            val (mirrors, customMirrorArg) = buildMirrorArgs(
                mirrorSource = mirrorSource,
                resolvedManifestUrl = manifestSuccess.url,
                customMirrorUrl = trimmedCustom,
            )

            installState = HyRuntimeInstallState.Downloading(
                downloadedBytes = 0L,
                totalBytes = manifest.compressedSizeBytes,
                mirrorId = mirrors.firstOrNull()?.id ?: if (customMirrorArg != null) "custom" else "official",
                resumed = false,
            )

            val result = withContext(Dispatchers.IO) {
                installer.install(
                    manifest = manifest,
                    mirrors = mirrors,
                    customMirrorUrl = customMirrorArg,
                    preferChina = mirrorSource == HyMirrorSourceChoice.CnMirror,
                    cancelToken = cancelToken,
                    progressListener = { progress ->
                        val now = System.currentTimeMillis()
                        val completed = progress.downloadedBytes >= progress.totalBytes
                        val shouldEmit = completed || (now - lastProgressMs.get() >= PROGRESS_UI_THROTTLE_MS)
                        if (shouldEmit && !cancelToken.isCancelled()) {
                            lastProgressMs.set(now)
                            scope.launch {
                                if (cancelToken.isCancelled()) return@launch
                                if (completed && verifyingStarted.compareAndSet(false, true)) {
                                    installState = HyRuntimeInstallState.Verifying(shaPreview)
                                } else if (!verifyingStarted.get()) {
                                    installState = HyRuntimeInstallState.Downloading(
                                        downloadedBytes = progress.downloadedBytes,
                                        totalBytes = progress.totalBytes,
                                        mirrorId = progress.mirrorId,
                                        resumed = progress.resumedFromBytes > 0L,
                                    )
                                }
                            }
                        }
                    },
                )
            }

            activeCancelToken = null
            when (result) {
                is HyRuntimeInstallResult.Success -> {
                    installState = HyRuntimeInstallState.Verified(
                        shaPreview = shortSha256(result.metadata.sha256Hex),
                        metadata = result.metadata,
                        resumed = result.resumed,
                    )
                    HyRuntimePreferences.setHyRuntimeInstalled(appContext, true)
                    onInstalledChanged(true)
                }
                is HyRuntimeInstallResult.Cancelled -> {
                    installState = if (result.partialBytes > 0L) {
                        HyRuntimeInstallState.Paused(
                            downloadedBytes = result.partialBytes,
                            totalBytes = lastTotalBytes,
                        )
                    } else {
                        HyRuntimeInstallState.Idle
                    }
                }
                is HyRuntimeInstallResult.HashMismatch -> {
                    HyRuntimePreferences.setHyRuntimeInstalled(appContext, false)
                    onInstalledChanged(false)
                    installState = HyRuntimeInstallState.Error(
                        downloadedBytes = 0L,
                        totalBytes = lastTotalBytes,
                        message = String.format(
                            Locale.getDefault(),
                            errHashMismatchTemplate,
                            shortSha256(result.expectedSha256),
                            shortSha256(result.actualSha256),
                            result.mirrorId,
                        ),
                    )
                }
                is HyRuntimeInstallResult.Failed -> {
                    val msg = if (result.reasonCode == "HYRUNTIME_INSECURE_MIRROR") {
                        String.format(Locale.getDefault(), errInsecureUrlTemplate, result.detail)
                    } else {
                        String.format(Locale.getDefault(), errFailedTemplate, result.reasonCode, result.detail)
                    }
                    installState = HyRuntimeInstallState.Error(
                        downloadedBytes = 0L,
                        totalBytes = lastTotalBytes,
                        message = msg,
                    )
                }
            }
        }
    }

    fun cancelInstall() {
        val current = installState
        activeCancelToken?.cancel()
        if (current is HyRuntimeInstallState.Downloading) {
            installState = HyRuntimeInstallState.Cancelling(current.downloadedBytes, current.totalBytes)
        } else if (current is HyRuntimeInstallState.FetchingManifest) {
            installState = HyRuntimeInstallState.Cancelling(0L, 0L)
        }
    }

    fun reverifyInstalled() {
        val current = installState as? HyRuntimeInstallState.Verified ?: return
        val meta = current.metadata ?: return
        val manifest = runCatching { meta.toManifest() }.getOrNull() ?: return
        val preview = shortSha256(meta.sha256Hex)
        activeJob?.cancel()
        activeJob = scope.launch {
            installState = HyRuntimeInstallState.Verifying(preview)
            val ok = withContext(Dispatchers.IO) {
                installer.verifyInstalledFile(manifest)
            }
            if (ok) {
                installState = HyRuntimeInstallState.Verified(
                    shaPreview = preview,
                    metadata = meta,
                    resumed = false,
                )
                HyRuntimePreferences.setHyRuntimeInstalled(appContext, true)
                onInstalledChanged(true)
            } else {
                HyRuntimePreferences.setHyRuntimeInstalled(appContext, false)
                onInstalledChanged(false)
                installState = HyRuntimeInstallState.Error(
                    downloadedBytes = 0L,
                    totalBytes = meta.compressedSizeBytes,
                    message = errVerifyFailed,
                )
            }
        }
    }

    val isBusy = installState is HyRuntimeInstallState.FetchingManifest ||
        installState is HyRuntimeInstallState.Downloading ||
        installState is HyRuntimeInstallState.Cancelling ||
        installState is HyRuntimeInstallState.Verifying

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (showProbeReadout) {
            HyVmCapabilityProbeCard(
                probe = probe,
                isProbing = isProbing,
                onRetry = { probeRetryNonce++ },
            )
        }

        Surface(
            color = DawnPalette.bgSurface(),
            shape = RoundedCornerShape(DawnCorners.groupCard),
            tonalElevation = 0.dp,
            shadowElevation = 0.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    DawnIconBadge(
                        icon = Icons.Outlined.CloudDownload,
                        tint = if (installState is HyRuntimeInstallState.Verified) {
                            DawnPalette.success()
                        } else {
                            DawnPalette.accent()
                        },
                        containerColor = if (installState is HyRuntimeInstallState.Verified) {
                            DawnPalette.successSoft()
                        } else {
                            DawnPalette.accentSoft()
                        },
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.app_hyruntime_card_title),
                            style = DawnTextStyles.rowTitle.copy(fontSize = 16.sp),
                            color = DawnPalette.textPrimary(),
                        )
                        Text(
                            text = stringResource(R.string.app_hyruntime_card_subtitle),
                            style = DawnTextStyles.captionText,
                            color = DawnPalette.textSecondary(),
                        )
                    }
                }

                DawnSegmentedControl(
                    options = HyMirrorSourceChoice.entries,
                    selected = mirrorSource,
                    labelOf = { src ->
                        when (src) {
                            HyMirrorSourceChoice.Official -> srcOfficial
                            HyMirrorSourceChoice.CnMirror -> srcMirror
                            HyMirrorSourceChoice.Custom -> srcCustom
                        }
                    },
                    enabled = !isBusy,
                    onSelect = { selected ->
                        onMirrorSourceChange(selected)
                        HyRuntimePreferences.setPreferredMirror(appContext, selected)
                        if (installState is HyRuntimeInstallState.Error) {
                            installState = HyRuntimeInstallState.Idle
                        }
                    },
                )

                if (mirrorSource == HyMirrorSourceChoice.Custom) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        DawnTextField(
                            value = customMirrorUrl,
                            onValueChange = {
                                onCustomMirrorUrlChange(it)
                                if (installState is HyRuntimeInstallState.Error) {
                                    installState = HyRuntimeInstallState.Idle
                                }
                            },
                            label = stringResource(R.string.app_updater_custom_label),
                            placeholder = stringResource(R.string.app_updater_custom_placeholder),
                            enabled = !isBusy,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(
                            text = stringResource(R.string.app_hyruntime_custom_https_note),
                            style = DawnTextStyles.captionText,
                            color = DawnPalette.textSecondary(),
                        )
                    }
                }

                // Progress bar & live byte readout
                val rawProgress = when (val s = installState) {
                    is HyRuntimeInstallState.Downloading -> s.progress
                    is HyRuntimeInstallState.Cancelling -> s.progress
                    is HyRuntimeInstallState.Paused -> s.progress
                    is HyRuntimeInstallState.Verifying -> 1f
                    is HyRuntimeInstallState.Verified -> 1f
                    is HyRuntimeInstallState.Error -> s.progress
                    HyRuntimeInstallState.Idle,
                    is HyRuntimeInstallState.FetchingManifest,
                    -> 0f
                }
                val animatedProgress by animateFloatAsState(
                    targetValue = rawProgress,
                    animationSpec = tween(DawnMotion.STATE_MORPH_MS),
                    label = "hyruntime_progress",
                )
                if (installState !is HyRuntimeInstallState.Idle) {
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(7.dp)
                                .clip(RoundedCornerShape(4.dp))
                                .background(DawnPalette.trackBg()),
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxHeight()
                                    .fillMaxWidth(animatedProgress)
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(
                                        if (installState is HyRuntimeInstallState.Verified) {
                                            DawnPalette.success()
                                        } else {
                                            DawnPalette.accent()
                                        },
                                    ),
                            )
                        }
                        val statusText = when (val s = installState) {
                            is HyRuntimeInstallState.FetchingManifest ->
                                stringResource(R.string.app_hyruntime_status_fetching_manifest)
                            is HyRuntimeInstallState.Downloading -> stringResource(
                                R.string.app_hyruntime_status_downloading_bytes,
                                (s.progress * 100).toInt(),
                                formatByteCount(s.downloadedBytes),
                                formatByteCount(s.totalBytes),
                                s.mirrorId,
                            )
                            is HyRuntimeInstallState.Cancelling ->
                                stringResource(R.string.app_hyruntime_status_cancelling)
                            is HyRuntimeInstallState.Paused -> stringResource(
                                R.string.app_hyruntime_status_paused_bytes,
                                (s.progress * 100).toInt(),
                                formatByteCount(s.downloadedBytes),
                                formatByteCount(s.totalBytes),
                            )
                            is HyRuntimeInstallState.Verifying ->
                                stringResource(R.string.app_hyruntime_status_verifying)
                            is HyRuntimeInstallState.Verified -> {
                                val meta = s.metadata
                                if (meta != null) {
                                    stringResource(
                                        R.string.app_hyruntime_status_verified_meta,
                                        meta.version,
                                        formatByteCount(meta.compressedSizeBytes),
                                        meta.mirrorId,
                                    )
                                } else {
                                    stringResource(R.string.app_hyruntime_status_verified)
                                }
                            }
                            is HyRuntimeInstallState.Error -> if (s.totalBytes > 0L && s.downloadedBytes > 0L) {
                                stringResource(
                                    R.string.app_hyruntime_status_paused_bytes,
                                    (s.progress * 100).toInt(),
                                    formatByteCount(s.downloadedBytes),
                                    formatByteCount(s.totalBytes),
                                )
                            } else {
                                ""
                            }
                            HyRuntimeInstallState.Idle -> ""
                        }
                        if (statusText.isNotEmpty()) {
                            Text(
                                text = statusText,
                                style = DawnTextStyles.caption,
                                color = if (installState is HyRuntimeInstallState.Verified) {
                                    DawnPalette.success()
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                    }
                }

                // Verification badge (shown only during verifying / verified — hidden in idle)
                if (installState is HyRuntimeInstallState.Verifying || installState is HyRuntimeInstallState.Verified) {
                    val shaPassed = installState is HyRuntimeInstallState.Verified
                    val shaText = when (val s = installState) {
                        is HyRuntimeInstallState.Verified -> if (s.shaPreview.isNotBlank()) {
                            stringResource(R.string.app_hyruntime_sha_passed, s.shaPreview)
                        } else {
                            stringResource(R.string.app_hyruntime_status_verified)
                        }
                        is HyRuntimeInstallState.Verifying -> stringResource(R.string.app_hyruntime_sha_checking, s.shaPreview)
                        else -> ""
                    }
                    val shaBg = if (shaPassed) DawnPalette.successSoft() else DawnPalette.accentSoft()
                    val shaFg = if (shaPassed) DawnPalette.success() else DawnPalette.accent()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(DawnCorners.chip))
                            .background(shaBg)
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.VerifiedUser,
                            contentDescription = null,
                            tint = shaFg,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = shaText,
                            style = DawnTextStyles.mono,
                            color = shaFg,
                        )
                    }
                }

                // Inline error banner with retry action
                val errorState = installState as? HyRuntimeInstallState.Error
                DawnInlineErrorBanner(
                    message = errorState?.message,
                    actionLabel = stringResource(R.string.app_hyruntime_action_retry),
                    onAction = { startInstall() },
                    onDismiss = {
                        installState = HyRuntimeInstallState.Idle
                    },
                )

                // Primary / Cancel / Verify controls
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val (buttonText, buttonState, buttonIcon) = when (val s = installState) {
                        HyRuntimeInstallState.Idle -> Triple(
                            stringResource(R.string.app_hyruntime_action_install),
                            DawnButtonState.Idle,
                            Icons.Outlined.CloudDownload,
                        )
                        is HyRuntimeInstallState.FetchingManifest -> {
                            val label = stringResource(R.string.app_hyruntime_status_fetching_manifest)
                            Triple(label, DawnButtonState.Loading(label), null)
                        }
                        is HyRuntimeInstallState.Downloading -> {
                            val label = "${(s.progress * 100).toInt()}% · ${formatByteCount(s.downloadedBytes)}"
                            Triple(
                                stringResource(R.string.app_hyruntime_action_install),
                                DawnButtonState.Loading(label),
                                null,
                            )
                        }
                        is HyRuntimeInstallState.Cancelling -> {
                            val label = stringResource(R.string.app_hyruntime_status_cancelling)
                            Triple(label, DawnButtonState.Loading(label), null)
                        }
                        is HyRuntimeInstallState.Paused -> Triple(
                            stringResource(R.string.app_hyruntime_action_resume),
                            DawnButtonState.Idle,
                            Icons.Outlined.PlayArrow,
                        )
                        is HyRuntimeInstallState.Verifying -> {
                            val label = stringResource(R.string.app_hyruntime_status_verifying)
                            Triple(label, DawnButtonState.Loading(label), null)
                        }
                        is HyRuntimeInstallState.Verified -> {
                            val label = stringResource(R.string.app_hyruntime_action_installed)
                            Triple(label, DawnButtonState.Success(label), null)
                        }
                        is HyRuntimeInstallState.Error -> {
                            val label = stringResource(R.string.app_hyruntime_action_retry)
                            Triple(label, DawnButtonState.Error(label), Icons.Outlined.Refresh)
                        }
                    }

                    DawnActionButton(
                        text = buttonText,
                        state = buttonState,
                        icon = buttonIcon,
                        enabled = !isBusy && installState !is HyRuntimeInstallState.Verified,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            when (installState) {
                                HyRuntimeInstallState.Idle,
                                is HyRuntimeInstallState.Paused,
                                is HyRuntimeInstallState.Error,
                                -> startInstall()
                                else -> Unit
                            }
                        },
                    )

                    if (installState is HyRuntimeInstallState.Downloading ||
                        installState is HyRuntimeInstallState.FetchingManifest ||
                        installState is HyRuntimeInstallState.Cancelling
                    ) {
                        DawnGhostButton(
                            text = stringResource(R.string.app_hyruntime_action_cancel),
                            icon = Icons.Outlined.Close,
                            enabled = installState !is HyRuntimeInstallState.Cancelling,
                            onClick = ::cancelInstall,
                        )
                    } else if (installState is HyRuntimeInstallState.Verified &&
                        (installState as HyRuntimeInstallState.Verified).metadata != null
                    ) {
                        DawnGhostButton(
                            text = stringResource(R.string.app_hyruntime_action_verify),
                            icon = Icons.Outlined.VerifiedUser,
                            onClick = ::reverifyInstalled,
                        )
                    }
                }

                DawnProcessToggleRow(
                    label = stringResource(R.string.app_hyruntime_advanced_toggle),
                    expanded = advancedExpanded,
                    onToggle = { advancedExpanded = !advancedExpanded },
                ) {
                    DawnTextField(
                        value = manifestUrl,
                        onValueChange = {
                            manifestUrl = it
                            HyRuntimePreferences.setManifestUrl(appContext, it)
                            if (installState is HyRuntimeInstallState.Error) {
                                installState = HyRuntimeInstallState.Idle
                            }
                        },
                        label = stringResource(R.string.app_hyruntime_manifest_label),
                        placeholder = stringResource(R.string.app_hyruntime_manifest_placeholder),
                        enabled = !isBusy,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        text = stringResource(R.string.app_hyruntime_runtime_note),
                        style = DawnTextStyles.captionText,
                        color = DawnPalette.textSecondary(),
                    )
                }
            }
        }
    }
}

/**
 * Reusable DawnUI modal sheet invoked when users enter `Projects` or Settings
 * after skipping onboarding.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HyRuntimeInstallSheet(
    installer: HyRuntimeInstaller,
    mirrorSource: HyMirrorSourceChoice,
    onMirrorSourceChange: (HyMirrorSourceChoice) -> Unit,
    customMirrorUrl: String,
    onCustomMirrorUrlChange: (String) -> Unit,
    initiallyInstalled: Boolean,
    onInstalledChanged: (Boolean) -> Unit,
    onDismissRequest: () -> Unit,
) {
    DawnBottomSheet(
        onDismissRequest = onDismissRequest,
        title = stringResource(R.string.app_hyruntime_sheet_title),
        subtitle = stringResource(R.string.app_hyruntime_sheet_subtitle),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            HyRuntimeInstallCard(
                installer = installer,
                mirrorSource = mirrorSource,
                onMirrorSourceChange = onMirrorSourceChange,
                customMirrorUrl = customMirrorUrl,
                onCustomMirrorUrlChange = onCustomMirrorUrlChange,
                initiallyInstalled = initiallyInstalled,
                onInstalledChanged = onInstalledChanged,
                showProbeReadout = true,
            )
            DawnGhostButton(
                text = stringResource(R.string.app_hyruntime_sheet_later),
                modifier = Modifier.fillMaxWidth(),
                onClick = onDismissRequest,
            )
        }
    }
}

/**
 * Compact DawnUI banner displayed inside `Projects` when `HyRuntime` has not been installed yet.
 */
@Composable
fun HyRuntimeInstallBanner(
    onOpenSheet: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = DawnPalette.accentSoft(),
        shape = RoundedCornerShape(DawnCorners.banner),
        border = BorderStroke(0.75.dp, DawnPalette.accent().copy(alpha = 0.25f)),
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            DawnIconBadge(
                icon = Icons.Outlined.CloudDownload,
                containerColor = DawnPalette.cardBg(),
                cornerRadius = DawnCorners.chip,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.app_hyruntime_banner_title),
                    style = DawnTextStyles.controlLabelMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = stringResource(R.string.app_hyruntime_banner_subtitle),
                    style = DawnTextStyles.caption,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            DawnActionButton(
                text = stringResource(R.string.app_hyruntime_banner_action),
                onClick = onOpenSheet,
            )
        }
    }
}
