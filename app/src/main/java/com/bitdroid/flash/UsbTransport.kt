package com.bitdroid.flash

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import java.io.Closeable
import java.io.IOException
import kotlin.math.min

enum class Mode { FASTBOOT, ADB }

data class Found(val device: UsbDevice, val iface: UsbInterface, val mode: Mode)

/** Finds a Google device in fastboot (ff/42/03) or adb/sideload (ff/42/01). */
fun scanUsb(um: UsbManager): Found? {
    for (d in um.deviceList.values) {
        for (i in 0 until d.interfaceCount) {
            val f = d.getInterface(i)
            if (f.interfaceClass == 0xff && f.interfaceSubclass == 0x42) {
                if (f.interfaceProtocol == 0x03) return Found(d, f, Mode.FASTBOOT)
                if (f.interfaceProtocol == 0x01) return Found(d, f, Mode.ADB)
            }
        }
    }
    return null
}

class UsbTransport(private val conn: UsbDeviceConnection, private val iface: UsbInterface) : Closeable {
    private val epIn: UsbEndpoint
    private val epOut: UsbEndpoint
    private val maxChunk = 16 * 1024 // safest size for every phone's USB host

    init {
        var i: UsbEndpoint? = null
        var o: UsbEndpoint? = null
        for (k in 0 until iface.endpointCount) {
            val e = iface.getEndpoint(k)
            if (e.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (e.direction == UsbConstants.USB_DIR_IN) i = e else o = e
            }
        }
        epIn = i ?: throw IOException("USB: no IN endpoint")
        epOut = o ?: throw IOException("USB: no OUT endpoint")
        if (!conn.claimInterface(iface, true)) throw IOException("USB: couldn't claim the Pixel's interface")
    }

    fun write(data: ByteArray, off: Int = 0, len: Int = data.size, timeout: Int = 5000) {
        var pos = off
        val end = off + len
        while (pos < end) {
            val n = min(end - pos, maxChunk)
            val w = conn.bulkTransfer(epOut, data, pos, n, timeout)
            if (w < 0) throw IOException("USB write failed (cable unplugged?)")
            pos += w
        }
    }

    /**
     * Zero-length packet: tells the other side a transfer ended exactly on a
     * USB packet boundary. adb needs this or the Pixel can wait forever.
     */
    fun zlpIfNeeded(len: Int) {
        if (len > 0 && len % epOut.maxPacketSize == 0) {
            conn.bulkTransfer(epOut, ByteArray(0), 0, 2000)
        }
    }

    /** One bulk read. Returns bytes read. */
    fun read(buf: ByteArray, len: Int, timeout: Int): Int {
        val r = conn.bulkTransfer(epIn, buf, 0, len, timeout)
        if (r < 0) throw IOException("USB read timed out or failed")
        return r
    }

    fun readFully(buf: ByteArray, len: Int, timeout: Int) {
        var off = 0
        while (off < len) {
            val r = conn.bulkTransfer(epIn, buf, off, len - off, timeout)
            if (r < 0) throw IOException("USB read timed out or failed")
            off += r
        }
    }

    override fun close() {
        try { conn.releaseInterface(iface) } catch (_: Exception) {}
        try { conn.close() } catch (_: Exception) {}
    }
}
