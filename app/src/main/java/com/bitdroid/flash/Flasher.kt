package com.bitdroid.flash

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.FileInputStream
import java.io.IOException

class PickedFile(val uri: Uri, val name: String, val size: Long)

class PartRow(val name: String) {
    var file by mutableStateOf<PickedFile?>(null)
}

object Flasher {
    private const val ACTION_PERM = "com.bitdroid.flash.USB_PERMISSION"

    private lateinit var ctx: Context
    private lateinit var um: UsbManager
    private lateinit var key: AdbKey
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var started = false
    private var askedFor: String? = null

    // ---- UI state ----
    var found by mutableStateOf<Found?>(null); private set
    var waitingPermission by mutableStateOf(false); private set
    val info = mutableStateMapOf<String, String>()
    var busy by mutableStateOf(false); private set
    var busyLabel by mutableStateOf(""); private set
    var progress by mutableStateOf<Float?>(null); private set
    val logLines = mutableStateListOf<String>()
    val parts = Safety.ALLOWED.map { PartRow(it) }

    /** Profile of the phone currently in fastboot, if supported. */
    val device: Safety.DeviceProfile? get() = Safety.profile(info["product"])
    var error by mutableStateOf<String?>(null)
    var progressDetail by mutableStateOf(""); private set
    var rom by mutableStateOf<PickedFile?>(null)
    var gapps by mutableStateOf<PickedFile?>(null)

    fun init(context: Context) {
        if (started) return
        started = true
        ctx = context.applicationContext
        um = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
        key = AdbKey(ctx.filesDir)
        log("bitFlash ready. Plug the Pixel 10 into this phone.")
        scope.launch {
            while (true) { poll(); delay(1000) }
        }
    }

    fun log(s: String) {
        main.post {
            logLines.add(s)
            if (logLines.size > 400) logLines.removeRange(0, logLines.size - 400)
        }
    }

    private fun poll() {
        val f = scanUsb(um)
        if (f == null) {
            if (found != null) { found = null; info.clear(); log("Pixel disconnected.") }
            waitingPermission = false
            askedFor = null
            return
        }
        if (!um.hasPermission(f.device)) {
            waitingPermission = true
            if (askedFor != f.device.deviceName) {
                askedFor = f.device.deviceName
                val pi = PendingIntent.getBroadcast(
                    ctx, 0, Intent(ACTION_PERM).setPackage(ctx.packageName),
                    if (android.os.Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                )
                um.requestPermission(f.device, pi)
            }
            return
        }
        waitingPermission = false
        val cur = found
        if (cur == null || cur.device.deviceName != f.device.deviceName || cur.mode != f.mode) {
            found = f
            info.clear()
            log(if (f.mode == Mode.FASTBOOT) "Pixel found in fastboot." else "Pixel found in recovery / ADB.")
            if (f.mode == Mode.FASTBOOT) readInfo()
        }
    }

    // ---- helpers ----

    private fun op(label: String, block: () -> Unit) {
        if (busy) { log("Still busy: $busyLabel — wait for it to finish."); error = "bitFlash is still busy ($busyLabel). Wait a moment and try again."; return }
        busy = true; busyLabel = label; progress = null
        scope.launch(Dispatchers.IO) {
            try { block() }
            catch (e: SecurityException) { log("⛔ ${e.message}"); main.post { error = e.message } }
            catch (e: Exception) {
                val m = e.message ?: e.javaClass.simpleName
                log("✖ $m"); main.post { error = m }
            }
            finally { main.post { busy = false; progress = null; busyLabel = ""; progressDetail = "" } }
        }
    }

    private fun setProgress(p: Float) { main.post { progress = p } }

    private fun open(mode: Mode): UsbTransport {
        // Rescan: the Pixel re-enumerates every time it switches mode.
        val f = scanUsb(um) ?: throw IOException("No Pixel connected.")
        if (!um.hasPermission(f.device)) throw IOException("USB access not allowed yet — tap OK on the prompt.")
        if (f.mode != mode) throw IOException(
            if (mode == Mode.FASTBOOT) "The Pixel isn't in fastboot (hold Power + Vol Down)."
            else "The Pixel isn't in recovery sideload yet (Apply update → Apply from ADB)."
        )
        val conn = um.openDevice(f.device) ?: throw IOException("Couldn't open the Pixel over USB.")
        return UsbTransport(conn, f.iface)
    }

    fun describe(uri: Uri): PickedFile {
        var name = uri.lastPathSegment ?: "file"
        var size = -1L
        ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val si = c.getColumnIndex(OpenableColumns.SIZE)
                if (ni >= 0) name = c.getString(ni) ?: name
                if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
            }
        }
        if (size < 0) ctx.contentResolver.openFileDescriptor(uri, "r")?.use { size = it.statSize }
        return PickedFile(uri, name, size)
    }

    /** Last device seen in fastboot, used to double-check sideloads. */
    @Volatile private var lastProduct: String? = null

    /** Device must be one of the supported Pixels. No override. */
    private fun requireSupported(fb: Fastboot): Safety.DeviceProfile {
        val product = fb.getvar("product")
        val p = Safety.profile(product) ?: throw SecurityException(
            "This phone reports '${product.ifBlank { "unknown" }}'. bitFlash only supports " +
                Safety.DEVICES.values.joinToString { "${it.name} (${it.codename})" } + "."
        )
        lastProduct = p.codename
        return p
    }

    // ---- fastboot actions ----

    fun readInfo() = op("Reading Pixel") {
        open(Mode.FASTBOOT).use { t ->
            val fb = Fastboot(t, ::log)
            fb.ping()
            val m = linkedMapOf<String, String>()
            for (v in listOf("product", "current-slot", "unlocked", "version-bootloader", "version-baseband", "serialno")) {
                m[v] = fb.getvar(v)
            }
            main.post { info.clear(); info.putAll(m) }
            val dev = Safety.profile(m["product"])
            if (dev != null) lastProduct = dev.codename
            log(if (dev != null) "${dev.name} (${dev.codename}) · slot ${m["current-slot"]} · unlocked=${m["unlocked"]}"
                else "⚠ Unsupported phone (product=${m["product"]}). Flashing is disabled for it.")
        }
    }

    fun flashSelected() = op("Flashing") {
        val chosen = parts.filter { it.file != null }
        if (chosen.isEmpty()) throw IOException("Pick at least one image first.")
        open(Mode.FASTBOOT).use { t ->
            val fb = Fastboot(t, ::log)
            fb.ping()
            val dev = requireSupported(fb)
            if (fb.getvar("unlocked") != "yes") throw SecurityException("Bootloader is locked. Unlock it first; bitFlash won't flash a locked phone.")
            val slot = fb.getvar("current-slot")
            val maxDl = fb.maxDownloadSize()

            // Check EVERY file before writing ANYTHING.
            for (row in chosen) {
                val f = row.file!!
                if (row.name !in dev.partitions) throw SecurityException("${dev.name} has no '${row.name}' partition for bitFlash to flash. Clear it.")
                if (f.size <= 0) throw IOException("${f.name}: can't read size.")
                if (f.size > maxDl) throw IOException("${f.name} is too big for one fastboot download.")
                val head = ByteArray(16)
                ctx.contentResolver.openInputStream(f.uri)!!.use { s -> var o = 0; while (o < 16) { val n = s.read(head, o, 16 - o); if (n < 0) break; o += n } }
                Safety.checkImage(row.name, head)?.let { throw SecurityException("${f.name}: $it") }
            }
            log("All ${chosen.size} images checked ✓")

            chosen.forEachIndexed { i, row ->
                val f = row.file!!
                val target = if (fb.getvar("has-slot:${row.name}") == "yes" && slot.isNotEmpty()) "${row.name}_$slot" else row.name
                if (!Safety.isAllowedTarget(target)) throw SecurityException("Refusing $target")
                log("→ ${f.name} → $target (${f.size / 1024} KB)")
                log("   sending…")
                var lastLog = 0L
                ctx.contentResolver.openInputStream(f.uri)!!.use { s ->
                    fb.download(f.size, s) { sent ->
                        setProgress((i + sent.toFloat() / f.size) / chosen.size)
                        if (sent - lastLog >= 16L * 1024 * 1024) { lastLog = sent; log("   ${sent / (1024 * 1024)} MB sent") }
                    }
                }
                log("   sent, writing $target…")
                fb.flash(target)
                log("   flashed $target ✓")
            }
            log("Done flashing. Next: reboot to recovery.")
        }
    }

    fun rebootFastboot(kind: String) = op("Rebooting") {
        open(Mode.FASTBOOT).use { t -> Fastboot(t, ::log).reboot(kind) }
        log("Rebooting to ${if (kind == "system") "Android" else kind}…")
    }

    fun lockBootloader() = op("Locking") {
        open(Mode.FASTBOOT).use { t ->
            val fb = Fastboot(t, ::log)
            fb.ping()
            requireSupported(fb)
            fb.allowLockOnce = true
            fb.command("flashing lock")
            log("Lock requested. Confirm on the Pixel with the volume + power keys.")
        }
    }

    // ---- recovery actions ----

    fun sideload(file: PickedFile?, isRom: Boolean) = op(if (isRom) "Installing ROM" else "Installing GApps") {
        if (file == null) throw IOException("Pick the ${if (isRom) "ROM" else "GApps"} zip first.")
        ctx.contentResolver.openFileDescriptor(file.uri, "r")!!.use { pfd ->
            // pfd owns the fd; the stream doesn't, so only pfd closes it.
            FileInputStream(pfd.fileDescriptor).channel.let { ch ->
                val size = if (pfd.statSize > 0) pfd.statSize else file.size
                open(Mode.ADB).use { t ->
                    val adb = Adb(t, key, ::log)
                    adb.connect { log("Tap Allow on the Pixel's USB debugging prompt.") }
                    if (!adb.banner.startsWith("sideload")) throw IOException(
                        "Pixel isn't in sideload. In recovery: Apply update → Apply from ADB."
                    )
                    // Which phone is this? Recovery says so in its banner.
                    val fromBanner = Regex("ro\\.product\\.device=([^;]+)").find(adb.banner)?.groupValues?.get(1)
                    val dev = Safety.profile(fromBanner ?: lastProduct) ?: throw SecurityException(
                        if (fromBanner != null) "This phone is '$fromBanner', which bitFlash doesn't support."
                        else "bitFlash can't tell which Pixel this is. Plug it in while in fastboot once first, then come back to sideload."
                    )
                    if (isRom) {
                        Safety.checkRomZip(ch, size, dev)?.let { throw SecurityException(it) }
                        log("ROM zip checked: built for ${dev.codename}, Android 17+ ✓")
                    }
                    log("Sending ${file.name}…")
                    val label = if (isRom) "ROM" else "GApps"
                    val ok = adb.sideload(ch, size) { p ->
                        main.post {
                            busyLabel = "$label · ${p.phase}"
                            progress = p.fraction
                            progressDetail = "${mb(p.bytesSent)} sent · ${mb(p.bytesPerSec)}/s · zip is ${mb(size)}"
                        }
                    }
                    log(if (ok) "Sent ✓ Watch the Pixel screen for 'Install completed'."
                        else "✖ Recovery reported a failure. Read the Pixel screen — don't reboot yet, ask first.")
                }
            }
        }
    }

    private fun mb(b: Long) = if (b >= 1L shl 30) "%.2f GB".format(b / (1L shl 30).toDouble()) else "${b / (1L shl 20)} MB"

    fun rebootFromRecovery() = op("Rebooting") {
        open(Mode.ADB).use { t ->
            val adb = Adb(t, key, ::log)
            adb.connect { }
            adb.reboot()
        }
        log("Reboot sent. If nothing happens, tap 'Reboot system now' on the Pixel.")
    }
}
