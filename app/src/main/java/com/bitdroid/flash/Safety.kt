package com.bitdroid.flash

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.zip.Inflater

/**
 * Every brick guard lives here. None of these can be turned off from the UI.
 */
object Safety {

    /**
     * One profile per supported phone. A phone not in this map can't be written to at all.
     * minSdk 37 = Android 17: older ROMs are blocked (anti-rollback brick risk).
     */
    class DeviceProfile(val codename: String, val name: String, val partitions: List<String>, val minSdk: Int)

    private val PIXEL10_PARTS = listOf("boot", "init_boot", "dtbo", "vendor_boot", "vendor_kernel_boot", "vbmeta")

    val DEVICES: Map<String, DeviceProfile> = listOf(
        DeviceProfile("frankel", "Pixel 10", PIXEL10_PARTS, 37),
        DeviceProfile("blazer", "Pixel 10 Pro", PIXEL10_PARTS, 37),
        DeviceProfile("mustang", "Pixel 10 Pro XL", PIXEL10_PARTS, 37),
        DeviceProfile("bluejay", "Pixel 6a", listOf("boot", "dtbo", "vendor_boot", "vbmeta"), 37),
    ).associateBy { it.codename }

    fun profile(codename: String?): DeviceProfile? = codename?.let { DEVICES[it.trim()] }

    /** Union of every device's partitions. Never bootloader / radio / firmware. */
    val ALLOWED: List<String> = DEVICES.values.flatMap { it.partitions }.distinct()

    fun isAllowedTarget(target: String): Boolean {
        val base = target.removeSuffix("_a").removeSuffix("_b")
        return base in ALLOWED
    }

    fun isLockCommand(lc: String): Boolean =
        lc.startsWith("flashing lock") || lc.startsWith("oem lock")

    /** Checks the image's header matches the partition it's going to. */
    fun checkImage(partition: String, head: ByteArray): String? {
        fun starts(magic: ByteArray) = head.size >= magic.size && magic.indices.all { head[it] == magic[it] }
        val ok = when (partition) {
            "boot", "init_boot" -> starts("ANDROID!".toByteArray())
            "vendor_boot", "vendor_kernel_boot" -> starts("VNDRBOOT".toByteArray())
            "vbmeta" -> starts("AVB0".toByteArray())
            "dtbo" -> starts(byteArrayOf(0xd7.toByte(), 0xb7.toByte(), 0xab.toByte(), 0x1e))
            else -> false
        }
        return if (ok) null else "This file isn't a $partition image. Pick the right one."
    }

    /**
     * Reads META-INF/com/android/metadata out of a ROM zip without unpacking it,
     * and refuses ROMs for another device or older than Android 17.
     * Returns null if safe, or the reason it's blocked.
     */
    fun checkRomZip(ch: FileChannel, size: Long, dev: DeviceProfile): String? {
        val props = try { readMetadata(ch, size) }
                    catch (e: Exception) { return "Couldn't read this zip (${e.message}). Is it a ROM zip?" }
            ?: return "This zip has no ROM metadata, so bitFlash can't prove it's safe. Is it a ROM zip?"
        val device = props["pre-device"] ?: ""
        if (device.split(',').none { it.trim() == dev.codename }) {
            return "This ROM is for '${device.ifBlank { "unknown" }}', not your ${dev.name} (${dev.codename}). Blocked."
        }
        val sdk = props["post-sdk-level"]?.toIntOrNull()
            ?: return "This ROM doesn't say its Android version, so bitFlash won't risk it."
        if (sdk < dev.minSdk) {
            return "This ROM is Android SDK $sdk — older than Android 17 (SDK ${dev.minSdk}). That's the anti-rollback brick. Blocked."
        }
        return null
    }

    /**
     * Unzips every file in memory (nothing written) so a damaged or cut-off download
     * is caught before recovery tries it. Returns null if OK, or what's wrong.
     */
    fun testZip(ch: FileChannel, size: Long, progress: (Float) -> Unit): String? {
        ch.position(0)
        val names = HashSet<String>()
        try {
            java.util.zip.ZipInputStream(java.nio.channels.Channels.newInputStream(ch).buffered(1 shl 16)).use { z ->
                val buf = ByteArray(1 shl 16)
                while (true) {
                    val e = z.nextEntry ?: break
                    names.add(e.name)
                    while (z.read(buf) >= 0) { /* CRC is checked at the end of each file */ }
                    progress((ch.position().toFloat() / size).coerceIn(0f, 1f))
                }
            }
        } catch (e: Exception) {
            return "This zip is damaged or didn't finish downloading (${e.message}). Re-download it, then send again."
        }
        if (names.isEmpty()) return "This zip is empty or not a zip. Re-download it."
        if ("META-INF/com/google/android/update-binary" !in names)
            return "This zip has no installer inside (update-binary), so recovery can't install it. Wrong file?"
        return null
    }

    /** What bitFlash learned about a stock OTA zip. */
    class StockInfo(val build: String, val patch: String, val sdk: Int, val timestamp: Long)

    /**
     * Back to Stock only accepts Google's own FULL OTA for this exact phone, Android 17+.
     * Returns the info, or throws SecurityException with the reason it's blocked.
     */
    fun checkStockOta(ch: FileChannel, size: Long, dev: DeviceProfile): StockInfo {
        val props = try { readMetadata(ch, size) } catch (e: Exception) { null }
            ?: throw SecurityException("This isn't an OTA zip. Download the FULL OTA from Google's page.")
        val device = props["pre-device"] ?: ""
        if (device.split(',').none { it.trim() == dev.codename })
            throw SecurityException("This OTA is for '${device.ifBlank { "unknown" }}', not your ${dev.name} (${dev.codename}). Blocked.")
        val build = props["post-build"] ?: ""
        if (!build.startsWith("google/")) throw SecurityException("This isn't an official Google build ($build). Back to Stock only takes Google's OTA.")
        if (props.containsKey("pre-build")) throw SecurityException("This is an incremental update. Pick the FULL OTA image from Google's page.")
        val sdk = props["post-sdk-level"]?.toIntOrNull() ?: throw SecurityException("This OTA doesn't say its Android version. Blocked.")
        if (sdk < dev.minSdk) throw SecurityException("This stock build is Android SDK $sdk, older than Android 17. That's the anti-rollback brick. Blocked.")
        if (locateZipEntry(ch, size, "payload.bin")?.method != 0) throw SecurityException("This zip has no payload.bin. Pick the FULL OTA.")
        return StockInfo(
            build = build.substringAfter(":").substringBefore("/").let { v -> "Android $v · " + build.split("/").getOrElse(3) { "" } },
            patch = props["post-security-patch-level"] ?: "?",
            sdk = sdk,
            timestamp = props["post-timestamp"]?.toLongOrNull() ?: 0L,
        )
    }

    fun readAt(ch: FileChannel, pos: Long, len: Int): ByteBuffer {
        val b = ByteBuffer.allocate(len).order(ByteOrder.LITTLE_ENDIAN)
        var p = pos
        while (b.hasRemaining()) {
            val r = ch.read(b, p)
            if (r < 0) throw IOException("unexpected end of file")
            p += r
        }
        b.flip()
        return b
    }

    /** Where a file sits inside a zip. method 0 = stored, 8 = deflated. */
    class ZipLoc(val method: Int, val compSize: Long, val uncompSize: Long, val dataPos: Long)

    fun readZipEntry(ch: FileChannel, size: Long, name: String): ByteArray? {
        val loc = locateZipEntry(ch, size, name) ?: return null
        if (loc.uncompSize > 1_000_000 || loc.compSize > 1_000_000) throw IOException("metadata too large")
        val raw = ByteArray(loc.compSize.toInt())
        readAt(ch, loc.dataPos, loc.compSize.toInt()).get(raw)
        return when (loc.method) {
            0 -> raw
            8 -> {
                val inf = Inflater(true)
                inf.setInput(raw)
                val out = ByteArray(loc.uncompSize.toInt())
                var got = 0
                while (got < out.size && !inf.finished()) {
                    val n = inf.inflate(out, got, out.size - got)
                    if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break
                    got += n
                }
                inf.end()
                out.copyOf(got)
            }
            else -> throw IOException("unsupported compression")
        }
    }

    /** Reads META-INF/com/android/metadata into key=value pairs (null if missing). */
    fun readMetadata(ch: FileChannel, size: Long): Map<String, String>? {
        val meta = readZipEntry(ch, size, "META-INF/com/android/metadata") ?: return null
        return String(meta, Charsets.UTF_8).lines()
            .mapNotNull { l -> l.indexOf('=').takeIf { it > 0 }?.let { l.substring(0, it).trim() to l.substring(it + 1).trim() } }
            .toMap()
    }

    fun locateZipEntry(ch: FileChannel, size: Long, name: String): ZipLoc? {
        // End of central directory: in the last 64 KB + 22 bytes.
        val tailLen = minOf(size, 65_557L).toInt()
        val tailPos = size - tailLen
        val tail = readAt(ch, tailPos, tailLen)
        var eocd = -1
        for (i in tailLen - 22 downTo 0) {
            if (tail.getInt(i) == 0x06054b50) { eocd = i; break }
        }
        if (eocd < 0) throw IOException("not a zip")
        var cdSize = tail.getInt(eocd + 12).toLong() and 0xffffffffL
        var cdOff = tail.getInt(eocd + 16).toLong() and 0xffffffffL
        var entries = tail.getShort(eocd + 10).toInt() and 0xffff
        // Zip64 (ROM zips are often > 4 GB-safe zip64)
        if (cdOff == 0xffffffffL || cdSize == 0xffffffffL || entries == 0xffff) {
            val locPos = eocd - 20
            if (locPos >= 0 && tail.getInt(locPos) == 0x07064b50) {
                val z64EocdOff = tail.getLong(locPos + 8)
                val z = readAt(ch, z64EocdOff, 56)
                if (z.getInt(0) != 0x06064b50) throw IOException("bad zip64 header")
                entries = z.getLong(32).toInt()
                cdSize = z.getLong(40)
                cdOff = z.getLong(48)
            }
        }
        if (cdSize > 64L * 1024 * 1024) throw IOException("zip directory too large")
        val cd = readAt(ch, cdOff, cdSize.toInt())
        var p = 0
        repeat(entries) {
            if (cd.getInt(p) != 0x02014b50) throw IOException("bad zip directory")
            val method = cd.getShort(p + 10).toInt() and 0xffff
            var compSize = cd.getInt(p + 20).toLong() and 0xffffffffL
            var uncompSize = cd.getInt(p + 24).toLong() and 0xffffffffL
            val nameLen = cd.getShort(p + 28).toInt() and 0xffff
            val extraLen = cd.getShort(p + 30).toInt() and 0xffff
            val commentLen = cd.getShort(p + 32).toInt() and 0xffff
            var localOff = cd.getInt(p + 42).toLong() and 0xffffffffL
            val nameBytes = ByteArray(nameLen)
            cd.position(p + 46); cd.get(nameBytes)
            val entryName = String(nameBytes, Charsets.UTF_8)
            if (entryName == name) {
                // zip64 extra field
                var e = p + 46 + nameLen
                val eEnd = e + extraLen
                while (e + 4 <= eEnd) {
                    val id = cd.getShort(e).toInt() and 0xffff
                    val sz = cd.getShort(e + 2).toInt() and 0xffff
                    if (id == 0x0001) {
                        var q = e + 4
                        if (uncompSize == 0xffffffffL) { uncompSize = cd.getLong(q); q += 8 }
                        if (compSize == 0xffffffffL) { compSize = cd.getLong(q); q += 8 }
                        if (localOff == 0xffffffffL) { localOff = cd.getLong(q) }
                    }
                    e += 4 + sz
                }
                val lh = readAt(ch, localOff, 30)
                if (lh.getInt(0) != 0x04034b50) throw IOException("bad local header")
                val lNameLen = lh.getShort(26).toInt() and 0xffff
                val lExtraLen = lh.getShort(28).toInt() and 0xffff
                return ZipLoc(method, compSize, uncompSize, localOff + 30 + lNameLen + lExtraLen)
            }
            p += 46 + nameLen + extraLen + commentLen
        }
        return null
    }
}
