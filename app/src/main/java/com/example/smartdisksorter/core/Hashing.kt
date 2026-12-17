package com.example.smartdisksorter.core

import com.example.smartdisksorter.storage.VolumeHandle
import java.security.MessageDigest

object Hashing {
    const val CHUNK_SIZE = 4 * 1024 * 1024
    const val DEFAULT_ALGO = "sha256"

    fun isSha256Digest(digest: String?): Boolean {
        if (digest.isNullOrBlank()) return false
        return digest.startsWith("sha256:") || digest.startsWith("bundle-sha256:")
    }

    fun computeSha256(volume: VolumeHandle, relPath: String, kind: ItemKind, cancel: CancelToken? = null): String {
        return if (kind == ItemKind.BUNDLE) {
            hashBundle(volume, relPath, cancel)
        } else {
            hashFile(volume, relPath, cancel)
        }
    }

    fun hashFile(volume: VolumeHandle, relPath: String, cancel: CancelToken? = null): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(CHUNK_SIZE)
        volume.openInputStream(relPath).use { ins ->
            while (true) {
                cancel?.check()
                val n = ins.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return "$DEFAULT_ALGO:${toHex(digest.digest())}"
    }

    fun hashBundle(volume: VolumeHandle, bundleRel: String, cancel: CancelToken? = null): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val entries = mutableListOf<Pair<String, Char>>() // (relPath, 'F'|'D'|'L')
        val stack = ArrayDeque<String>()
        stack.addLast(bundleRel)
        val prefix = bundleRel.trimEnd('/') + "/"
        while (stack.isNotEmpty()) {
            cancel?.check()
            val dir = stack.removeLast()
            val children = try {
                volume.listChildren(dir)
            } catch (_: Throwable) {
                emptyList()
            }
            for (child in children) {
                when {
                    child.isSymlink -> entries.add(child.relPath to 'L')
                    child.isDirectory -> {
                        entries.add(child.relPath to 'D')
                        stack.addLast(child.relPath)
                    }
                    else -> entries.add(child.relPath to 'F')
                }
            }
        }
        val sorted = entries.sortedWith(compareBy<Pair<String, Char>> { it.first }.thenBy { it.second })
        for ((path, kindCode) in sorted) {
            cancel?.check()
            val innerRel = if (path.startsWith(prefix)) path.removePrefix(prefix) else path
            val relBytes = innerRel.toByteArray(Charsets.UTF_8)
            when (kindCode) {
                'D' -> {
                    digest.update("D".toByteArray(Charsets.UTF_8))
                    digest.update(0)
                    digest.update(relBytes)
                    digest.update('\n'.code.toByte())
                }
                'L' -> {
                    digest.update("L".toByteArray(Charsets.UTF_8))
                    digest.update(0)
                    digest.update(relBytes)
                    digest.update('\n'.code.toByte())
                }
                else -> {
                    val fh = hashFile(volume, path, cancel)
                    digest.update("F".toByteArray(Charsets.UTF_8))
                    digest.update(0)
                    digest.update(relBytes)
                    digest.update(0)
                    digest.update(fh.toByteArray(Charsets.UTF_8))
                    digest.update('\n'.code.toByte())
                }
            }
        }
        return "bundle-$DEFAULT_ALGO:${toHex(digest.digest())}"
    }

    fun toHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append("0123456789abcdef"[v ushr 4])
            sb.append("0123456789abcdef"[v and 0x0F])
        }
        return sb.toString()
    }
}
