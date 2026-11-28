package com.bitdroid.flash

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import kotlin.math.min

class FastbootException(msg: String) : IOException(msg)

/**
 * Minimal fastboot client.
 *
 * SAFETY: every command goes through [send], which refuses bootloader-lock
 * commands unless [allowLockOnce] was set by the typed confirmation in the UI,
 * and refuses anything that writes or erases a partition not on [Safety.ALLOWED].
 */
class Fastboot(private val t: UsbTransport, private val log: (String) -> Unit) {

    @Volatile var allowLockOnce = false
    @Volatile var allowUnlockOnce = false

    /** INFO/TEXT lines from the last command (e.g. get_unlock_ability). */
    val info = ArrayList<String>()

    private fun send(cmd: String) {
        val lc = cmd.trim().lowercase()
        if (Safety.isLockCommand(lc)) {
            if (!allowLockOnce) throw SecurityException("Blocked: bitFlash never locks the bootloader unless you type the confirmation.")
            allowLockOnce = false
        }
        if (lc == "flashing unlock") {
            if (!allowUnlockOnce) throw SecurityException("Blocked: unlocking needs your confirmation first.")
            allowUnlockOnce = false
        }
        if (!lc.startsWith("download:")) info.clear()
        val allowed = when {
            lc == "flashing unlock" -> true // gated above
            lc == "flashing get_unlock_ability" -> true // read-only
            lc.startsWith("getvar:") || lc.startsWith("download:") -> true
            lc == "reboot" || lc == "reboot-recovery" || lc == "reboot-bootloader" -> true
            lc.startsWith("flash:") -> Safety.isAllowedTarget(lc.substringAfter(':'))
            Safety.isLockCommand(lc) -> true // already gated above
            else -> false // erase, format, oem, set_active, unlock, update... all refused
        }
        if (!allowed) throw SecurityException("Blocked: bitFlash won't send '$cmd'.")
        t.write(cmd.toByteArray(Charsets.US_ASCII))
    }

    private fun response(timeout: Int): String {
        val buf = ByteArray(256)
        while (true) {
            val n = t.read(buf, buf.size, timeout)
            val s = String(buf, 0, n, Charsets.US_ASCII)
            when {
                s.startsWith("INFO") || s.startsWith("TEXT") -> {
                    val m = s.substring(4).trim()
                    if (m.isNotEmpty()) { log("   $m"); info.add(m) }
                }
                s.startsWith("OKAY") -> return s.substring(4)
                s.startsWith("DATA") -> return s
                s.startsWith("FAIL") -> throw FastbootException(s.substring(4).ifBlank { "FAIL" })
                else -> throw IOException("Unexpected fastboot reply: $s")
            }
        }
    }

    fun command(cmd: String, timeout: Int = 10_000): String {
        send(cmd)
        return response(timeout)
    }

    fun getvar(name: String): String = try { command("getvar:$name", 5_000).trim() } catch (e: FastbootException) { "" }

    /** Make sure the Pixel is answering before doing anything. */
    fun ping() {
        try { command("getvar:product", 5_000) }
        catch (e: FastbootException) { /* answered, fine */ }
        catch (e: IOException) {
            throw IOException("The Pixel isn't answering. Hold Power + Vol Down until the bootloader restarts, then try again.")
        }
    }

    fun maxDownloadSize(): Long {
        val v = getvar("max-download-size")
        return try {
            if (v.startsWith("0x", true)) v.substring(2).toLong(16) else v.toLong()
        } catch (_: Exception) { 256L * 1024 * 1024 }
    }

    fun download(size: Long, src: InputStream, progress: (Long) -> Unit) {
        if (size <= 0 || size > 0xffffffffL) throw IOException("Bad image size")
        send("download:%08x".format(size))
        val r = response(10_000)
        if (!r.startsWith("DATA")) throw IOException("Pixel didn't accept the download")
        val buf = ByteArray(1 shl 20)
        var sent = 0L
        while (sent < size) {
            val want = min(buf.size.toLong(), size - sent).toInt()
            val n = src.read(buf, 0, want)
            if (n < 0) throw EOFException("File ended early")
            t.write(buf, 0, n, 10_000)
            sent += n
            progress(sent)
        }
        response(30_000)
    }

    fun flash(target: String) { command("flash:$target", 90_000) }

    /** Reboot commands: the device may drop off USB before answering, that's fine. */
    fun reboot(kind: String) {
        val cmd = when (kind) {
            "recovery" -> "reboot-recovery"
            "bootloader" -> "reboot-bootloader"
            else -> "reboot"
        }
        try { command(cmd) } catch (e: IOException) { /* device left the bus */ }
    }
}
