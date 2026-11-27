package com.bitdroid.flash

import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.tukaani.xz.XZInputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.security.MessageDigest

/**
 * Reads Google's OTA payload.bin (update_engine format) and pulls single partition
 * images out of it, checking every SHA-256 hash Google put in the OTA.
 * Only full-OTA operations are supported (REPLACE, REPLACE_BZ, REPLACE_XZ, ZERO, DISCARD).
 */
object Payload {
    private const val REPLACE = 0
    private const val REPLACE_BZ = 1
    private const val ZERO = 6
    private const val DISCARD = 7
    private const val REPLACE_XZ = 8

    class Op(val type: Int, val dataOffset: Long, val dataLength: Long, val dst: List<LongArray>, val sha: ByteArray?)
    class Part(val name: String, val size: Long, val hash: ByteArray?, val ops: List<Op>)
    class Manifest(val blockSize: Int, val parts: Map<String, Part>, val dataStart: Long)

    fun read(ch: FileChannel, payloadPos: Long): Manifest {
        val h = readAt(ch, payloadPos, 24)
        val magic = ByteArray(4).also { h.get(it) }
        if (String(magic, Charsets.US_ASCII) != "CrAU") throw IOException("Not an OTA payload")
        val version = h.getLong(4)
        if (version != 2L) throw IOException("Unsupported payload version $version")
        val manifestSize = h.getLong(12)
        val sigSize = h.getInt(20).toLong() and 0xffffffffL
        if (manifestSize <= 0 || manifestSize > 64L * 1024 * 1024) throw IOException("Bad payload manifest")
        val mb = ByteArray(manifestSize.toInt())
        readAt(ch, payloadPos + 24, manifestSize.toInt()).get(mb)

        var blockSize = 4096
        val parts = HashMap<String, Part>()
        val r = Pb(mb, 0, mb.size)
        while (r.more()) {
            val t = r.tag(); val f = t ushr 3; val wt = t and 7
            when {
                f == 3 && wt == 0 -> blockSize = r.varint().toInt()
                f == 13 && wt == 2 -> parsePart(r.sub()).let { parts[it.name] = it }
                else -> r.skip(wt)
            }
        }
        return Manifest(blockSize, parts, payloadPos + 24 + manifestSize + sigSize)
    }

    private fun parsePart(r: Pb): Part {
        var name = ""
        var size = 0L
        var hash: ByteArray? = null
        val ops = ArrayList<Op>()
        while (r.more()) {
            val t = r.tag(); val f = t ushr 3; val wt = t and 7
            when {
                f == 1 && wt == 2 -> name = String(r.sub().rest(), Charsets.UTF_8)
                f == 7 && wt == 2 -> {
                    val pi = r.sub()
                    while (pi.more()) {
                        val t2 = pi.tag(); val g = t2 ushr 3; val w = t2 and 7
                        when {
                            g == 1 && w == 0 -> size = pi.varint()
                            g == 2 && w == 2 -> hash = pi.sub().rest()
                            else -> pi.skip(w)
                        }
                    }
                }
                f == 8 && wt == 2 -> ops.add(parseOp(r.sub()))
                else -> r.skip(wt)
            }
        }
        return Part(name, size, hash, ops)
    }

    private fun parseOp(r: Pb): Op {
        var type = -1
        var off = 0L
        var len = 0L
        var sha: ByteArray? = null
        val dst = ArrayList<LongArray>()
        while (r.more()) {
            val t = r.tag(); val f = t ushr 3; val wt = t and 7
            when {
                f == 1 && wt == 0 -> type = r.varint().toInt()
                f == 2 && wt == 0 -> off = r.varint()
                f == 3 && wt == 0 -> len = r.varint()
                f == 6 && wt == 2 -> {
                    val e = r.sub()
                    var start = 0L
                    var num = 0L
                    while (e.more()) {
                        val t2 = e.tag(); val g = t2 ushr 3; val w = t2 and 7
                        when {
                            g == 1 && w == 0 -> start = e.varint()
                            g == 2 && w == 0 -> num = e.varint()
                            else -> e.skip(w)
                        }
                    }
                    dst.add(longArrayOf(start, num))
                }
                f == 8 && wt == 2 -> sha = r.sub().rest()
                else -> r.skip(wt)
            }
        }
        return Op(type, off, len, dst, sha)
    }

    /** Writes one partition image to [out], verifying every hash. */
    fun extract(ch: FileChannel, m: Manifest, name: String, out: File, progress: (Float) -> Unit) {
        val part = m.parts[name] ?: throw IOException("The OTA has no '$name' partition.")
        if (part.size <= 0) throw IOException("'$name' has no size in the OTA.")
        out.delete()
        val bs = m.blockSize.toLong()
        val zero = ByteArray(m.blockSize)
        RandomAccessFile(out, "rw").use { raf ->
            raf.setLength(part.size)
            part.ops.forEachIndexed { i, op ->
                when (op.type) {
                    ZERO, DISCARD -> for (e in op.dst) {
                        raf.seek(e[0] * bs)
                        repeat(e[1].toInt()) { raf.write(zero) }
                    }
                    REPLACE, REPLACE_BZ, REPLACE_XZ -> {
                        if (op.dataLength <= 0 || op.dataLength > 256L * 1024 * 1024) throw IOException("Bad OTA data block")
                        val raw = ByteArray(op.dataLength.toInt())
                        readAt(ch, m.dataStart + op.dataOffset, raw.size).get(raw)
                        op.sha?.let { expected ->
                            if (!MessageDigest.getInstance("SHA-256").digest(raw).contentEquals(expected))
                                throw IOException("OTA data for '$name' is corrupted (hash mismatch). Re-download the OTA.")
                        }
                        val data = when (op.type) {
                            REPLACE -> raw
                            REPLACE_BZ -> BZip2CompressorInputStream(ByteArrayInputStream(raw), true).use { it.readBytes() }
                            else -> XZInputStream(ByteArrayInputStream(raw)).use { it.readBytes() }
                        }
                        var o = 0
                        for (e in op.dst) {
                            val len = minOf(e[1] * bs, (data.size - o).toLong()).toInt()
                            if (len <= 0) break
                            raf.seek(e[0] * bs)
                            raf.write(data, o, len)
                            o += len
                        }
                    }
                    else -> throw IOException("'$name' uses a delta update (op ${op.type}). Use the FULL OTA, not an incremental one.")
                }
                progress((i + 1f) / part.ops.size)
            }
        }
        part.hash?.let { expected ->
            val md = MessageDigest.getInstance("SHA-256")
            FileInputStream(out).use { s ->
                val buf = ByteArray(1 shl 20)
                while (true) { val n = s.read(buf); if (n < 0) break; md.update(buf, 0, n) }
            }
            if (!md.digest().contentEquals(expected)) {
                out.delete()
                throw IOException("Unpacked '$name' doesn't match Google's hash. Not flashing it.")
            }
        }
    }

    private fun readAt(ch: FileChannel, pos: Long, len: Int): ByteBuffer {
        val b = ByteBuffer.allocate(len).order(ByteOrder.BIG_ENDIAN)
        var p = pos
        while (b.hasRemaining()) {
            val r = ch.read(b, p)
            if (r < 0) throw IOException("OTA file ended early")
            p += r
        }
        b.flip()
        return b
    }

    /** Tiny protobuf reader (just what the payload manifest needs). */
    private class Pb(val b: ByteArray, var pos: Int, val end: Int) {
        fun more() = pos < end
        fun varint(): Long {
            var r = 0L
            var shift = 0
            while (true) {
                if (pos >= end) throw IOException("Bad OTA manifest")
                val x = b[pos++].toInt() and 0xff
                r = r or ((x and 0x7f).toLong() shl shift)
                if (x and 0x80 == 0) return r
                shift += 7
                if (shift > 63) throw IOException("Bad OTA manifest")
            }
        }
        fun tag(): Int = varint().toInt()
        fun sub(): Pb {
            val len = varint().toInt()
            if (len < 0 || pos + len > end) throw IOException("Bad OTA manifest")
            val s = Pb(b, pos, pos + len)
            pos += len
            return s
        }
        fun rest(): ByteArray = b.copyOfRange(pos, end)
        fun skip(wt: Int) {
            when (wt) {
                0 -> varint()
                1 -> pos += 8
                2 -> { val l = varint().toInt(); pos += l }
                5 -> pos += 4
                else -> throw IOException("Bad OTA manifest (wire type $wt)")
            }
        }
    }
}
