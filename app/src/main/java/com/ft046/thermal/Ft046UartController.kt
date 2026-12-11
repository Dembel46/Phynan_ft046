package com.ft046.thermal

import android.content.Context
import android.hardware.usb.UsbManager
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import java.io.IOException

class Ft046UartController(private val context: Context) {
    private var serialPort: UsbSerialPort? = null

    fun connect(): Boolean {
        val manager = context.getSystemService(Context.USB_SERVICE) as UsbManager
        val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(manager)
        if (drivers.isEmpty()) return false

        val driver = drivers[0]
        val connection = manager.openDevice(driver.device) ?: return false
        val port = driver.ports[0]

        return try {
            port.open(connection)
            port.setParameters(115200, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            serialPort = port
            true
        } catch (e: IOException) {
            e.printStackTrace()
            false
        }
    }

    fun disconnect() {
        try {
            serialPort?.close()
        } catch (_: Exception) {}
        serialPort = null
    }

    private fun sendPacket(cmd: Byte, subCmd: Byte, payload: ByteArray) {
        val header = byteArrayOf(0xFF.toByte(), 0x5A.toByte(), 0x00.toByte(), cmd, subCmd)
        val len = byteArrayOf(((payload.size shr 8) and 0xFF).toByte(), (payload.size and 0xFF).toByte())
        val body = header + len + payload
        val crc = calculateCrc16(body)
        val packet = body + byteArrayOf((crc and 0xFF).toByte(), ((crc shr 8) and 0xFF).toByte())

        try {
            serialPort?.write(packet, 1000)
        } catch (e: IOException) {
            e.printStackTrace()
        }
    }

    fun triggerShutter() {
        sendPacket(0x01, 0x01, byteArrayOf(0x01))
    }

    fun setZoom(level: Int) {
        sendPacket(0x02, 0x01, byteArrayOf(level.toByte()))
    }

    fun setPaletteMode(paletteId: Int) {
        sendPacket(0x03, 0x01, byteArrayOf(paletteId.toByte()))
    }

    private fun calculateCrc16(data: ByteArray): Int {
        var crc = 0xFFFF
        for (b in data) {
            crc = crc xor (b.toInt() and 0xFF)
            for (i in 0 until 8) {
                crc = if ((crc and 0x0001) != 0) {
                    (crc ushr 1) xor 0xA001
                } else {
                    crc ushr 1
                }
            }
        }
        return crc
    }
}
