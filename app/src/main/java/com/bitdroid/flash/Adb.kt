package com.bitdroid.flash

import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.util.BitSet
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import kotlin.math.min

/** RSA key this phone uses to talk adb to the Pixel (only needed if the Pixel asks). */
class AdbKey(dir: File) {
    private val pair: KeyPair

    init {
        val priv = File(dir, "adbkey")
        val pub = File(dir, "adbkey.pub")
        pair = if (priv.exists() && pub.exists()) {
            val kf = KeyFactory.getInstance("RSA")
            KeyPair(
                kf.generatePublic(X509EncodedKeySpec(pub.readBytes())),
                kf.generatePrivate(PKCS8EncodedKeySpec(priv.readBytes()))
            )
        } else {
            val g = KeyPairGenerator.getInstance("RSA")
            g.initialize(2048)
            g.generateKeyPair().also {
                priv.writeBytes(it.private.encoded)
                pub.writeBytes(it.public.encoded)
            }
        }
    }

    fun sign(token: ByteArray): ByteArray {
        val c = Cipher.getInstance("RSA/ECB/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, pair.private)
        c.update(PADDING)
        return c.doFinal(token)
    }

    fun publicKeyPayload(): ByteArray {
        val pub = pair.public as RSAPublicKey
        val n = pub.modulus
        val bb = ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(64)
        val r32 = BigInteger.ONE.shiftLeft(32)
        bb.putInt(r32.subtract(n.mod(r32).modInverse(r32)).toInt())
        for (i in 0 until 64) bb.putInt(n.shiftRight(32 * i).toInt())
        val rr = BigInteger.ONE.shiftLeft(4096).mod(n)
        for (i in 0 until 64) bb.putInt(rr.shiftRight(32 * i).toInt())
        bb.putInt(pub.publicExponent.toInt())
        val s = Base64.encodeToString(bb.array(), Base64.NO_WRAP) + " bitFlash@android\u0000"
        return s.toByteArray(Charsets.US_ASCII)
    }

    companion object {
        // PKCS#1 v1.5 type-1 padding + SHA-1 DigestInfo prefix for a 2048-bit key (236 bytes).
        private val PADDING: ByteArray = ByteArray(236).also { p ->
            p[0] = 0x00; p[1] = 0x01
            for (i in 2 until 220) p[i] = 0xff.toByte()
            p[220] = 0x00
            val prefix = intArrayOf(0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14)
            for (i in prefix.indices) p[221 + i] = prefix[i].toByte()
        }
    }
}

/** Minimal adb-over-USB client: connect, sideload, reboot. */
class Adb(private val t: UsbTransport, private val key: AdbKey, private val log: (String) -> Unit) {

    private class Msg(val cmd: Int, val a0: Int, val a1: Int, val data: ByteArray)

    var banner = ""; private set
    private var maxData = 4096
    private val inbox = ByteArrayOutputStream()
    private var inboxPos = 0

    private fun sendMsg(cmd: Int, a0: Int, a1: Int, data: ByteArray = ByteArray(0)) {
        val h = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        var sum = 0
        for (b in data) sum += (b.toInt() and 0xff)
        h.putInt(cmd).putInt(a0).putInt(a1).putInt(data.size).putInt(sum).putInt(cmd.inv())
        t.write(h.array())
        if (data.isNotEmpty()) { t.write(data); t.zlpIfNeeded(data.size) }
    }

    private fun readMsg(timeout: Int): Msg {
        val h = ByteArray(24)
        t.readFully(h, 24, timeout)
        val bb = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = bb.int; val a0 = bb.int; val a1 = bb.int; val len = bb.int
        bb.int // checksum
        val magic = bb.int
        if (magic != cmd.inv()) throw IOException("Bad adb packet from Pixel")
        val d = ByteArray(len)
        if (len > 0) t.readFully(d, len, timeout)
        return Msg(cmd, a0, a1, d)
    }

    fun connect(onAcceptNeeded: () -> Unit) {
        sendMsg(CNXN, 0x01000001, 256 * 1024, "host::bitFlash\u0000".toByteArray())
        var sentSig = false
        var sentKey = false
        while (true) {
            val m = readMsg(if (sentKey) 120_000 else 15_000)
            when (m.cmd) {
                CNXN -> {
                    maxData = m.a1.coerceIn(4096, 1024 * 1024)
                    banner = String(m.data, Charsets.US_ASCII).trimEnd('\u0000')
                    return
                }
                AUTH -> if (!sentSig) {
                    sendMsg(AUTH, 2, 0, key.sign(m.data)); sentSig = true
                } else if (!sentKey) {
                    sendMsg(AUTH, 3, 0, key.publicKeyPayload()); sentKey = true
                    onAcceptNeeded()
                }
            }
        }
    }

    private fun handleIncoming(m: Msg, local: Int, remote: Int): Boolean {
        when (m.cmd) {
            WRTE -> { inbox.write(m.data); sendMsg(OKAY, local, remote); }
            CLSE -> throw IOException("Pixel closed the sideload connection")
            OKAY -> return true
        }
        return false
    }

    private fun awaitOkay(local: Int, remote: Int, timeout: Int) {
        while (true) {
            if (handleIncoming(readMsg(timeout), local, remote)) return
        }
    }

    private fun readStream(n: Int, local: Int, remote: Int, timeout: Int): ByteArray {
        while (inbox.size() - inboxPos < n) handleIncoming(readMsg(timeout), local, remote)
        val all = inbox.toByteArray()
        val out = all.copyOfRange(inboxPos, inboxPos + n)
        inboxPos += n
        if (inboxPos == all.size) { inbox.reset(); inboxPos = 0 }
        return out
    }

    /** adb sideload. Returns true if recovery said DONEDONE. */
    /**
     * Live sideload progress. Recovery reads the zip in passes:
     * pass 1 = verifying (whole file), pass 2 = installing (re-reads the payload).
     */
    class Progress(val phase: String, val fraction: Float, val bytesSent: Long, val bytesPerSec: Long)

    fun sideload(ch: FileChannel, size: Long, progress: (Progress) -> Unit): Boolean {
        val local = 1
        sendMsg(OPEN, local, 0, "sideload-host:$size:$BLOCK\u0000".toByteArray())
        var remote = 0
        while (true) {
            val m = readMsg(30_000)
            if (m.cmd == OKAY) { remote = m.a0; break }
            if (m.cmd == CLSE) throw IOException("Pixel refused sideload. On the Pixel: Apply update → Apply from ADB.")
        }
        val buf = ByteBuffer.allocate(BLOCK)
        val totalBlocks = ((size + BLOCK - 1) / BLOCK).toInt()
        val pass1 = BitSet(totalBlocks)
        val pass2 = BitSet(totalBlocks)
        var bytesSent = 0L
        val t0 = System.nanoTime()
        var lastReport = 0L
        while (true) {
            val req = String(readStream(8, local, remote, 600_000), Charsets.US_ASCII)
            if (req == "DONEDONE") { progress(Progress("Done", 1f, bytesSent, 0)); closeQuietly(local, remote); return true }
            if (req == "FAILFAIL") { closeQuietly(local, remote); return false }
            val block = req.trim().toLong()
            val off = block * BLOCK
            if (off >= size) throw IOException("Pixel asked for block $block, past the end of the file (size $size)")
            val len = min(BLOCK.toLong(), size - off).toInt()
            buf.clear(); buf.limit(len)
            var p = off
            while (buf.hasRemaining()) {
                val r = ch.read(buf, p)
                if (r < 0) throw IOException("File ended early at byte $p of $size (block $block). The file changed or its size is wrong.")
                p += r
            }
            val arr = buf.array().copyOf(len)
            var o = 0
            while (o < len) {
                val n = min(maxData, len - o)
                sendMsg(WRTE, local, remote, arr.copyOfRange(o, o + n))
                awaitOkay(local, remote, 60_000)
                o += n
            }
            bytesSent += len
            val b = block.toInt()
            // Early re-reads (zip header/footer) during verify don't count as installing.
            if (!pass1.get(b)) pass1.set(b)
            else if (pass1.cardinality() >= totalBlocks * 9 / 10) pass2.set(b)
            val now = System.nanoTime()
            if (now - lastReport > 250_000_000L) {
                lastReport = now
                val secs = (now - t0) / 1e9
                val speed = if (secs > 0) (bytesSent / secs).toLong() else 0L
                val p = if (pass2.isEmpty)
                    Progress("Verifying zip", pass1.cardinality().toFloat() / totalBlocks, bytesSent, speed)
                else
                    Progress("Installing", (pass2.cardinality().toFloat() / totalBlocks).coerceAtMost(0.99f), bytesSent, speed)
                progress(p)
            }
        }
    }

    fun reboot(target: String = "") {
        try {
            sendMsg(OPEN, 2, 0, "reboot:$target\u0000".toByteArray())
            readMsg(5_000)
        } catch (_: Exception) { /* device left the bus */ }
    }

    private fun closeQuietly(local: Int, remote: Int) {
        try { sendMsg(CLSE, local, remote) } catch (_: Exception) {}
    }

    companion object {
        const val CNXN = 0x4e584e43
        const val AUTH = 0x48545541
        const val OPEN = 0x4e45504f
        const val OKAY = 0x59414b4f
        const val CLSE = 0x45534c43
        const val WRTE = 0x45545257
        const val BLOCK = 65536
    }
}
