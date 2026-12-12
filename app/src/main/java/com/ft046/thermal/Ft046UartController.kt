package com.ft046.thermal

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import java.io.IOException

class Ft046UartController(private val context: Context) {
    private var serialPort: UsbSerialPort? = null

    fun isConnected(): Boolean = serialPort != null && serialPort!!.isOpen

    fun connect(targetDevice: UsbDevice? = null): Boolean {
        val manager = context.getSystemService(Context.USB_SERVICE) as UsbManager
        val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(manager)
        if (drivers.isEmpty()) return false

        // Ищем драйвер для внешнего UART (CP2102, CH340, FTDI)
        val driver = if (targetDevice != null) {
            drivers.firstOrNull { it.device.deviceId == targetDevice.deviceId } ?: drivers[0]
        } else {
            drivers[0]
        }

        val connection = manager.openDevice(driver.device) ?: return false
        val port = driver.ports[0]

        return try {
            port.open(connection)
            port.setParameters(115200, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            port.dtr = true
            port.rts = true
            serialPort = port
            true
        } catch (e: IOException) {
            false
        }
    }

    fun disconnect() {
        try { serialPort?.close() } catch (_: Exception) {}
        serialPort = null
    }

    fun sendCommand(cmd: Int, subCmd: Int, payload: ByteArray): Boolean {
        val port = serialPort ?: return false

        val packet = ByteArray(10 + payload.size + 2)
        packet[0] = 0xFF.toByte()
        packet[1] = 0x5A.toByte()
        packet[2] = 0x00.toByte()

        packet[3] = (cmd and 0xFF).toByte()
        packet[4] = ((cmd shr 8) and 0xFF).toByte()
        packet[5] = (subCmd and 0xFF).toByte()

        val len = payload.size
        packet[6] = (len and 0xFF).toByte()
        packet[7] = ((len shr 8) and 0xFF).toByte()
        packet[8] = ((len shr 16) and 0xFF).toByte()
        packet[9] = ((len shr 24) and 0xFF).toByte()

        if (len > 0) {
            System.arraycopy(payload, 0, packet, 10, len)
        }

        val crc = crc16Modbus(packet, 10 + len)
        val crcOffset = 10 + len
        packet[crcOffset] = (crc and 0xFF).toByte()
        packet[crcOffset + 1] = ((crc shr 8) and 0xFF).toByte()

        return try {
            port.write(packet, 1000)
            true
        } catch (e: IOException) {
            false
        }
    }

    private fun crc16Modbus(data: ByteArray, length: Int): Int {
        var crc = 0xFFFF
        for (i in 0 until length) {
            crc = crc xor (data[i].toInt() and 0xFF)
            for (j in 0 until 8) {
                crc = if ((crc and 0x0001) != 0) (crc ushr 1) xor 0xA001 else crc ushr 1
            }
        }
        return crc
    }
}
