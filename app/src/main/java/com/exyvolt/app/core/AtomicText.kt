package com.exyvolt.app.core

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Commit a complete UTF-8 payload on the same filesystem, preserving the old file on failure. */
internal fun File.writeAtomicText(text: String) {
    val temp = File.createTempFile(name, ".tmp", parentFile)
    try {
        temp.outputStream().use {
            it.write(text.toByteArray())
            it.fd.sync()
        }
        Files.move(temp.toPath(), toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        temp.delete()
    }
}
