package dev.zerotermux.environment.data

import java.io.File
import java.io.IOException
import java.nio.file.Files

/**
 * The JVM stand-in for the device's `Os.stat`, which the unit tests cannot call: it throws
 * "not mocked" on the JVM. Reads the same four fields and follows symbolic links, as stat(2)
 * does. A file that cannot be read returns null, like an [android.system.ErrnoException].
 */
internal fun jvmFileStat(file: File): FileStat? =
    try {
        val attrs = Files.readAttributes(file.toPath(), "unix:dev,ino,nlink,size")
        FileStat(
            dev = attrs.getValue("dev") as Long,
            ino = attrs.getValue("ino") as Long,
            links = (attrs.getValue("nlink") as Number).toLong(),
            size = attrs.getValue("size") as Long,
        )
    } catch (_: IOException) {
        null
    }
