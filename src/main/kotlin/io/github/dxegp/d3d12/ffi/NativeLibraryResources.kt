package io.github.dxegp.d3d12.ffi

import io.github.dxegp.diagnostics.IllusionLogger
import java.io.IOException
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.Arrays
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask

internal object NativeLibraryResources {
    private const val LIB_NAME = "MCDR.dll"
    private const val EXTRACT_DIR = "dxrmc"
    private const val VENDOR_MANIFEST = "/vendor/manifest.txt"
    private const val COMPARE_BUFFER_SIZE = 64 * 1024
    private val dxcLibraries = setOf("vendor/dxcompiler.dll", "vendor/dxil.dll")

    private enum class Extraction { MISSING, CURRENT, EXTRACTED }

    private val mcdrExtraction by lazy {
        FutureTask(::extractMcdr).also { task ->
            Thread.ofPlatform().daemon().name("dxrmc-native-resources").start(task)
        }
    }

    @JvmStatic
    fun prefetchMcdr() {
        mcdrExtraction
    }

    fun awaitMcdrPath(): Path = try {
        mcdrExtraction.get()
    } catch (failure: ExecutionException) {
        throw checkNotNull(failure.cause)
    } catch (failure: InterruptedException) {
        Thread.currentThread().interrupt()
        throw failure
    }

    fun extractRequiredLibrary(name: String): Path {
        val directory = Files.createDirectories(Path.of(System.getProperty("user.dir"), EXTRACT_DIR))
        val target = directory.resolve(name).toAbsolutePath()
        check(extractResource("/$name", target) != Extraction.MISSING) {
            "Required compiler library is not packaged: $name"
        }
        return target
    }

    private fun extractMcdr(): Path {
        val directory = Files.createDirectories(Path.of(System.getProperty("user.dir"), EXTRACT_DIR))
        extractVendorResources(directory)
        val target = directory.resolve(LIB_NAME).toAbsolutePath()
        check(extractResource("/$LIB_NAME", target) != Extraction.MISSING || Files.isRegularFile(target)) {
            "$LIB_NAME is neither packaged in the JAR nor present at $target"
        }
        return target
    }

    private fun extractVendorResources(directory: Path) {
        val entries = try {
            javaClass.getResourceAsStream(VENDOR_MANIFEST)?.bufferedReader()?.useLines { lines ->
                lines.map(String::trim).filter { it.isNotEmpty() && !it.startsWith("#") }.toList()
            } ?: return
        } catch (failure: IOException) {
            IllusionLogger.warnMessage("SDK runtime manifest: ${failure.javaClass.simpleName}")
            return
        }

        if (entries.any { it in dxcLibraries }) {
            check(entries.containsAll(dxcLibraries)) { "Packaged DXC requires both dxcompiler.dll and dxil.dll" }
        }
        var written = 0
        for (entry in entries) {
            val name = entry.substringAfterLast('/')
            if (entry in dxcLibraries) {
                when (extractResource("/$entry", directory.resolve(name))) {
                    Extraction.EXTRACTED -> written++
                    Extraction.CURRENT -> Unit
                    Extraction.MISSING -> error("Required DXC library is not packaged: $name")
                }
                continue
            }
            try {
                when (extractResource("/$entry", directory.resolve(name))) {
                    Extraction.EXTRACTED -> written++
                    Extraction.CURRENT -> Unit
                    Extraction.MISSING -> IllusionLogger.warnMessage("SDK runtime missing: $name")
                }
            } catch (failure: IOException) {
                IllusionLogger.warnMessage("SDK runtime $name: ${failure.javaClass.simpleName}")
            }
        }
        if (written > 0) IllusionLogger.infoMessage("SDK runtime files extracted: $written")
    }

    private fun extractResource(resource: String, target: Path): Extraction {
        val source = javaClass.getResourceAsStream(resource) ?: return Extraction.MISSING
        source.use { packaged ->
            if (!Files.isRegularFile(target)) {
                replaceFile(target, packaged)
                return Extraction.EXTRACTED
            }
            val current = Files.newInputStream(target).use { installed -> contentMatches(packaged, installed) }
            if (current) return Extraction.CURRENT
        }

        val updated = javaClass.getResourceAsStream(resource) ?: throw IOException("Resource disappeared: $resource")
        updated.use { replaceFile(target, it) }
        return Extraction.EXTRACTED
    }

    private fun replaceFile(target: Path, source: InputStream) {
        val staged = Files.createTempFile(target.parent, target.fileName.toString(), ".part")
        try {
            Files.copy(source, staged, REPLACE_EXISTING)
            try {
                Files.move(staged, target, ATOMIC_MOVE, REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(staged, target, REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(staged)
        }
    }

    private fun contentMatches(packaged: InputStream, installed: InputStream): Boolean {
        val packagedBytes = ByteArray(COMPARE_BUFFER_SIZE)
        val installedBytes = ByteArray(COMPARE_BUFFER_SIZE)
        while (true) {
            val count = packaged.readNBytes(packagedBytes, 0, packagedBytes.size)
            if (installed.readNBytes(installedBytes, 0, installedBytes.size) != count) return false
            if (count == 0) return true
            if (!Arrays.equals(packagedBytes, 0, count, installedBytes, 0, count)) return false
        }
    }
}
