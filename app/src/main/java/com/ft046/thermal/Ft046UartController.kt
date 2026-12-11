package com.ft046.thermal

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.util.Log
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import java.io.IOException

class Ft046UartController(private val context: Context) {
    private val TAG = "Ft046Uart"
    private var serialPort: UsbSerialPort? = null

    fun isConnected(): Boolean = serialPort != null && serialPort!!.isOpen

    fun connect(targetDevice: UsbDevice? = null): Boolean {
        val manager = context.getSystemService(Context.USB_SERVICE) as UsbManager
        val availableDrivers = UsbSerialProber.getDefaultProber().findAllDrivers(manager)
        if (availableDrivers.isEmpty()) {
            Log.e(TAG, "Драйвер USB-Serial не найден")
            return false
        }

        // Если устройство указано явно — ищем его, иначе берем первое поддерживаемое
        val driver = if (targetDevice != null) {
            availableDrivers.firstOrNull { it.device.deviceId == targetDevice.deviceId } ?: availableDrivers[0]
        } else {
            availableDrivers[0]
        }

        val connection = manager.openDevice(driver.device)
        if (connection == null) {
            Log.e(TAG, "Не удалось открыть соединение (нет прав USB?)")
            return false
        }

        val port = driver.ports[0]
        return try {
            port.open(connection)
            // FT046 по умолчанию работает на 115200 8N1
            port.setParameters(115200, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            
            // Критически важно для CP2102 / CH340 / FTDI:
            port.dtr = true
            port.rts = true
            
            serialPort = port
            Log.i(TAG, "UART успешно инициализирован")
            true
        } catch (e: IOException) {
            Log.e(TAG, "Ошибка открытия порта: ${e.message}")
            false
        }
    }

    fun disconnect() {
        try {
            serialPort?.close()
        } catch (_: Exception) {}
        serialPort = null
    }

    /**
     * Формирование кадра протокола FT046:
     * Header (10 байт):
     * [0] 0xFF, [1] 0x5A, [2] version(0x00)
     * [3..4] cmd (UInt16 Little-Endian)
     * [5] sub_cmd (UInt8)
     * [6..9] payload_len (UInt32 Little-Endian)
     * Payload: N байт
     * CRC16: 2 байта (CRC16-Modbus Little-Endian)
     */
    private fun sendPacket(cmd: Int, subCmd: Int, payload: ByteArray) {
        val packet = ByteArray(10 + payload.size + 2)

        // Заголовок
        packet[0] = 0xFF.toByte()
        packet[1] = 0x5A.toByte()
        packet[2] = 0x00.toByte() // Version

        // CMD (2 байта, Little-Endian)
        packet[3] = (cmd and 0xFF).toByte()
        packet[4] = ((cmd shr 8) and 0xFF).toByte()

        // SUB_CMD (1 байт)
        packet[5] = (subCmd and 0xFF).toByte()

        // Длина полезной нагрузки (4 байта, Little-Endian)
        val len = payload.size
        packet[6] = (len and 0xFF).toByte()
        packet[7] = ((len shr 8) and 0xFF).toByte()
        packet[8] = ((len shr 16) and 0xFF).toByte()
        packet[9] = ((len shr 24) and 0xFF).toByte()

        // Копирование полезной нагрузки
        if (len > 0) {
            System.arraycopy(payload, 0, packet, 10, len)
        }

        // Расчет CRC16 Modbus по заголовку и payload
        val crc = crc16Modbus(packet, 10 + len)
        val crcOffset = 10 + len
        packet[crcOffset] = (crc and 0xFF).toByte()          // CRC Low Byte
        packet[crcOffset + 1] = ((crc shr 8) and 0xFF).toByte() // CRC High Byte

        try {
            serialPort?.write(packet, 1000)
        } catch (e: IOException) {
            Log.e(TAG, "Ошибка передачи пакета: ${e.message}")
        }
    }

    // Калибровка затвора (Shutter / NUC) -> CMD=0x0003, SUB=0x00, Len=0
    // Результат в HEX: FF 5A 00 03 00 00 00 00 00 00 F4 57
    fun triggerShutter() {
        sendPacket(0x0003, 0x00, ByteArray(0))
    }

    // Выбор палитры (Pseudo-color) -> CMD=0x0002, SUB=0x00, Len=1, Data=[color_id]
    // 0: White Hot, 1: Black Hot, 2: Rainbow, 3: Ironbow и т.д.
    fun setPaletteMode(paletteId: Int) {
        sendPacket(0x0002, 0x00, byteArrayOf(paletteId.toByte()))
    }

    // Настройка яркости (0 - 100) -> CMD=0x0001, SUB=0x00
    fun setBrightness(brightness: Int) {
        val b = brightness.coerceIn(0, 100)
        sendPacket(0x0001, 0x00, byteArrayOf(b.toByte()))
    }

    // Настройка контрастности (0 - 100) -> CMD=0x0001, SUB=0x01
    fun setContrast(contrast: Int) {
        val c = contrast.coerceIn(0, 100)
        sendPacket(0x0001, 0x01, byteArrayOf(c.toByte()))
    }

    // Цифровой зум (через OSD/Custom CMD камеры)
    fun setZoom(level: Int) {
        sendPacket(0x0004, 0x00, byteArrayOf(level.toByte()))
    }

    // Алгоритм CRC16-MODBUS (полином 0xA001)
    private fun crc16Modbus(data: ByteArray, length: Int): Int {
        var crc = 0xFFFF
        for (i in 0 until length) {
            crc = crc xor (data[i].toInt() and 0xFF)
            for (j in 0 until 8) {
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
