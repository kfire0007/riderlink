package com.riderlink.intercom.record

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Where ride logs live: one folder per ride under [root], named by its start time, newest kept. */
class RideFolders(private val root: File, private val keep: Int = KEEP_RIDES) {

    /** Creates the folder for a ride starting at [startMs], first removing all but the newest [keep] - 1. */
    fun create(startMs: Long): File {
        root.mkdirs()
        rides().dropLast((keep - 1).coerceAtLeast(0)).forEach { it.deleteRecursively() }
        var dir = File(root, name(startMs))
        var n = 2
        while (dir.exists()) dir = File(root, name(startMs) + "-" + n++)
        dir.mkdirs()
        return dir
    }

    /** Ride folders, oldest first. */
    fun rides(): List<File> =
        root.listFiles { f -> f.isDirectory && f.name.startsWith(PREFIX) }?.sortedBy { it.name }.orEmpty()

    /** Zips [ride] into [outDir] (replacing an earlier zip of it) and returns the zip. */
    fun zip(ride: File, outDir: File): File {
        outDir.mkdirs()
        val out = File(outDir, ride.name + ".zip")
        ZipOutputStream(out.outputStream().buffered()).use { zip ->
            ride.listFiles()?.sortedBy { it.name }?.forEach { f ->
                if (!f.isFile) return@forEach
                zip.putNextEntry(ZipEntry(ride.name + "/" + f.name))
                f.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
        return out
    }

    companion object {
        const val PREFIX = "ride-"
        const val KEEP_RIDES = 3

        fun name(startMs: Long): String =
            PREFIX + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(startMs))
    }
}
