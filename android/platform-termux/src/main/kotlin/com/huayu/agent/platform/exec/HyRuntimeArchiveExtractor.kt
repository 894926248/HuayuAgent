package com.huayu.agent.platform.exec

import java.io.DataInputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.util.zip.GZIPInputStream

internal fun HyRuntimeInstalledMetadata.manifest() = HyRuntimeManifest(
    version, arch, compressedSizeBytes, extractedSizeBytes, sha256Hex, relativePath,
)

/** Publish only complete trees. The install directory is private to the app. */
class HyRuntimeArchiveExtractor(installDir: File) {
    private val dir = installDir.toPath().toAbsolutePath().normalize()
    private val root = dir.resolve("rootfs")
    private val marker = dir.resolve(".extracted-sha256")

    internal fun readyRoot(sha: String): File? = if (
        Files.isDirectory(root, NOFOLLOW_LINKS) && Files.isRegularFile(marker, NOFOLLOW_LINKS) &&
        marker.toFile().readText() == sha
    ) root.toFile() else null

    @Synchronized
    fun extract(installer: HyRuntimeInstaller, metadata: HyRuntimeInstalledMetadata): Boolean {
        val manifest = metadata.manifest()
        if (readyRoot(manifest.normalizedSha256) != null) return false
        val archive = installer.resolveTargetFile(manifest)
        require(installer.isImageReady(manifest)) { "HyRuntime archive verification failed" }
        val stage = Files.createTempDirectory(dir, ".rootfs-")
        try {
            DataInputStream(GZIPInputStream(archive.inputStream()).buffered()).use {
                unpack(it, stage, manifest)
            }
            Files.deleteIfExists(marker)
            deleteTree(root)
            Files.move(stage, root, ATOMIC_MOVE)
            val tmp = Files.createTempFile(dir, ".sha-", null)
            try {
                tmp.toFile().writeText(manifest.normalizedSha256)
                Files.move(tmp, marker, ATOMIC_MOVE)
            } finally {
                Files.deleteIfExists(tmp)
            }
            return true
        } finally {
            deleteTree(stage)
        }
    }

    private fun deleteTree(path: Path) {
        if (Files.isDirectory(path, NOFOLLOW_LINKS)) {
            Files.newDirectoryStream(path).use { children -> children.forEach(::deleteTree) }
        }
        Files.deleteIfExists(path)
    }

    private fun unpack(input: DataInputStream, stage: Path, manifest: HyRuntimeManifest) {
        val budget = manifest.extractedSizeBytes
        val header = ByteArray(512)
        val buffer = ByteArray(16384)
        val links = mutableListOf<Pair<Path, Path>>()
        var remaining = budget
        fun field(offset: Int, length: Int): String {
            val value = header.decodeToString(offset, offset + length, throwOnInvalidSequence = true)
            val text = value.substringBefore('\u0000')
            require(value.drop(text.length).all { it == '\u0000' }) { "Embedded NUL in tar field" }
            return text
        }
        repeat(65536) {
            input.readFully(header)
            if (header.all { it == 0.toByte() }) {
                input.readFully(header)
                require(header.all { it == 0.toByte() } && remaining < budget) { "Invalid tar end" }
                // Drain bounded tar record padding and check the gzip trailer.
                var padding = 0
                while (true) {
                    val byte = input.read()
                    if (byte == -1) break
                    require(byte == 0 && ++padding <= 65536) { "Invalid tar padding" }
                }
                links.forEach { (path, target) -> Files.createSymbolicLink(path, target) }
                return
            }
            val checksum = header.decodeToString(148, 156).trim(' ', '\u0000').toInt(8)
            header.fill(32, 148, 156)
            require(header.sumOf { it.toInt() and 255 } == checksum) { "Invalid tar checksum" }
            val prefix = field(345, 155)
            val name = field(0, 100)
            require(name.isNotEmpty() && !name.startsWith('/'))
            val raw = if (prefix.isEmpty()) name else "$prefix/$name"
            require(!raw.startsWith('/') && ".." !in raw.split('/') && '\\' !in raw && ':' !in raw)
            val path = stage.resolve(raw).normalize()
            val size = field(124, 12).trim().toLong(8)
            require(size in 0..remaining) { "HyRuntime extraction budget exceeded" }
            val type = header[156].toInt().toChar()
            require(type == '0' || type == '\u0000' || size == 0L)
            if (type == '5') {
                Files.createDirectories(path)
                return@repeat
            }
            require(path != stage)
            Files.createDirectories(path.parent)
            when (type) {
                '0', '\u0000' -> {
                    remaining -= size
                    Files.newOutputStream(path, CREATE_NEW).use { out ->
                        var left = size
                        while (left > 0) {
                            val count = minOf(left, buffer.size.toLong()).toInt()
                            input.readFully(buffer, 0, count)
                            out.write(buffer, 0, count)
                            left -= count
                        }
                    }
                    if (field(100, 8).trim().toInt(8) and 0x49 != 0) check(path.toFile().setExecutable(true))
                    input.readFully(buffer, 0, ((512 - size % 512) % 512).toInt())
                }
                '2', '1' -> {
                    val link = field(157, 100)
                    require(link.isNotEmpty() && '\\' !in link && ':' !in link)
                    // Alpine uses these guest-absolute aliases. Never create host-absolute links.
                    val target = when {
                        link.startsWith('/') -> {
                            require(type == '2' && manifest.normalizedSha256 == BUNDLED_ALPINE_SHA256)
                            require(link in setOf("/bin/busybox", "/etc/ssl/certs", "/etc/ssl/cert.pem"))
                            stage.resolve(link.drop(1))
                        }
                        type == '1' -> stage.resolve(link)
                        else -> path.parent.resolve(link)
                    }.normalize()
                    require(target.startsWith(stage) && target != stage) { "Link escapes rootfs" }
                    if (type == '1') {
                        require(Files.isRegularFile(target, NOFOLLOW_LINKS))
                        Files.createLink(path, target)
                    } else {
                        // No archive writes through symlinks: materialize them only after all parents exist.
                        links += path to path.parent.relativize(target)
                    }
                }
                else -> error("Unsupported tar entry")
            }
        }
        error("Too many tar entries")
    }

    private companion object {
        const val BUNDLED_ALPINE_SHA256 = "18c0887ef3f8fd418924584d2a38b2ce88b76f2463ba8aab3ef16f89406b217c"
    }
}
