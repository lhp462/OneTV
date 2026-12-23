package com.onetv.core.update

import java.io.File
import java.security.MessageDigest

internal object UpdateTransfer {
    fun canAppend(code: Int, range: String?, offset: Long, total: Long): Boolean =
        offset in 1 until total && code == 206 && range == "bytes $offset-${total - 1}/$total"

    fun matchesDigest(file: File, expected: String): Boolean {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) } == expected
    }
}
