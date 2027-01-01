package com.huayu.agent.platform.exec

import java.io.File
import java.util.zip.GZIPOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

internal fun installFixture(
    dir: File,
    name: String = "bin/tool",
    type: Char = '0',
    link: String = "",
    budget: Long = 4,
): HyRuntimeInstalledMetadata {
    val archive = File(dir, "runtime.tar.gz")
    GZIPOutputStream(archive.outputStream()).use { out ->
        fun entry(path: String, kind: Char, target: String, data: String) {
            val block = ByteArray(512)
            fun put(offset: Int, value: String) { value.toByteArray().copyInto(block, offset) }
            put(0, path)
            put(100, "0000755")
            put(124, data.length.toString(8).padStart(11, '0'))
            put(148, "        ")
            put(156, kind.toString())
            put(157, target)
            put(257, "ustar\u000000")
            put(148, block.sumOf { it.toInt() and 255 }.toString(8).padStart(6, '0') + "\u0000 ")
            out.write(block)
            if (data.isNotEmpty()) out.write(data.toByteArray().copyOf(512))
        }
        entry("etc/", '5', "", "")
        if (type != '0') entry("bin/tool", '0', "", "test")
        entry(name, type, link, if (type == '0') "test" else "")
        out.write(ByteArray(1024))
    }
    val metadata = HyRuntimeInstalledMetadata(
        "0.1.0", "arm64-v8a", archive.name, archive.length(), budget,
        HyRuntimeInstaller.computeSha256Hex(archive), 1L, "test",
    )
    File(dir, HyRuntimeInstaller.METADATA_FILE_NAME).writeText(HyRuntimeInstaller.encodeMetadataJson(metadata))
    return metadata
}

class HyRuntimeArchiveExtractorTest {
    @get:Rule val folder = TemporaryFolder()
    private val dir get() = folder.root

    @Test fun bundledAlpineRebasesGuestLinksInsideRoot() {
        val filename = "hyruntime-0.1.0-arm64-v8a.tar.gz"
        val assetDir = File("../app/src/main/assets/hyruntime")
        val asset = File(assetDir, "$filename.bin").takeIf { it.isFile } ?: File(assetDir, filename)
        asset.copyTo(File(dir, filename))
        val metadata = HyRuntimeInstalledMetadata(
            "0.1.0", "arm64-v8a", filename, 3839842, 8172941,
            "18c0887ef3f8fd418924584d2a38b2ce88b76f2463ba8aab3ef16f89406b217c", 1L, "bundled-apk",
        )
        File(dir, HyRuntimeInstaller.METADATA_FILE_NAME).writeText(HyRuntimeInstaller.encodeMetadataJson(metadata))
        assertTrue(HyRuntimeArchiveExtractor(dir).extract(HyRuntimeInstaller(dir), metadata))
        val root = File(dir, "rootfs").toPath()
        assertTrue(java.nio.file.Files.isSameFile(root.resolve("bin/sh"), root.resolve("bin/busybox")))
        assertTrue(java.nio.file.Files.isSameFile(root.resolve("etc/os-release"), root.resolve("usr/lib/os-release")))
    }

    @Test fun publishesAndSkipsMatchingDigest() {
        val metadata = installFixture(dir)
        val installer = HyRuntimeInstaller(dir)
        val extractor = HyRuntimeArchiveExtractor(dir)
        assertTrue(extractor.extract(installer, metadata))
        assertEquals("test", File(dir, "rootfs/bin/tool").readText())
        assertTrue(File(dir, "rootfs/etc").isDirectory)
        assertEquals(metadata.sha256Hex, File(dir, ".extracted-sha256").readText())
        assertFalse(extractor.extract(installer, metadata))
        File(dir, ".extracted-sha256").writeText("stale")
        assertTrue(extractor.extract(installer, metadata))
    }

    private fun rejects(metadata: HyRuntimeInstalledMetadata) {
        assertThrows(IllegalArgumentException::class.java) {
            HyRuntimeArchiveExtractor(dir).extract(HyRuntimeInstaller(dir), metadata)
        }
        assertFalse(File(dir, ".extracted-sha256").exists())
        assertFalse(File(dir, "rootfs").exists())
    }

    @Test fun traversal() = rejects(installFixture(dir, "../outside"))
    @Test fun absolute() = rejects(installFixture(dir, "/outside"))
    @Test fun embeddedNul() = rejects(installFixture(dir, "x\u0000hidden"))
    @Test fun symlinkEscape() = rejects(installFixture(dir, "bin/link", '2', "../../outside"))
    @Test fun absoluteSymlink() = rejects(installFixture(dir, "bin/link", '2', "/etc/passwd"))
    @Test fun hardlinkEscape() = rejects(installFixture(dir, "link", '1', "../outside"))
    @Test fun budgetExceeded() = rejects(installFixture(dir, budget = 3))
    @Test fun tamperedArchive() {
        val metadata = installFixture(dir)
        File(dir, metadata.relativePath).appendText("changed")
        rejects(metadata)
    }
}
