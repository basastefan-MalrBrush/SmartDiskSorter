package com.example.smartdisksorter.core

import com.example.smartdisksorter.storage.VolumeHandle
import java.security.MessageDigest

object Hashing {
    const val CHUNK_SIZE = 4 * 1024 * 1024
    const val DEFAULT_ALGO = "sha256"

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
        val entries = mutableListOf<Pair<String, Boolean>>() // (relPath, isSymlink)
        val stack = ArrayDeque<String>()
        stack.addLast(bundleRel)
        while (stack.isNotEmpty()) {
            cancel?.check()
            val dir = stack.removeLast()
            val children = try {
                volume.listChildren(dir)
            } catch (_: Throwable) {
                emptyList()
            }
            for (child in children) {
                if (child.isSymlink) {
                    entries.add(child.relPath to true)
                } else if (child.isDirectory) {
                    stack.addLast(child.relPath)
                } else {
                    entries.add(child.relPath to false)
                }
            }
        }
        val prefix = bundleRel.trimEnd('/') + "/"
        for ((path, isLink) in entries.sortedBy { it.first }) {
            cancel?.check()
            val innerRel = if (path.startsWith(prefix)) path.removePrefix(prefix) else path
            digest.update(innerRel.toByteArray(Charsets.UTF_8))
            digest.update(0)
            if (isLink) {
                digest.update("L".toByteArray(Charsets.UTF_8))
            } else {
                val fh = hashFile(volume, path, cancel)
                digest.update(fh.toByteArray(Charsets.UTF_8))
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
