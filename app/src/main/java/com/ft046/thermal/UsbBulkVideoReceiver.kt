package com.ft046.thermal

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.usb.*
import java.io.ByteArrayOutputStream

class UsbBulkVideoReceiver(
    private val usbManager: UsbManager,
    private val device: UsbDevice,
    private val onLog: (String) -> Unit,
    private val onFrameReady: (Bitmap) -> Unit
) {
    @Volatile
    private var isRunning = false
    private var workerThread: Thread? = null

    private var connection: UsbDeviceConnection? = null
    private var commandEndpoint: UsbEndpoint? = null

    val width = 640
    val height = 512

    fun start() {
        if (isRunning) return
        isRunning = true
        workerThread = Thread({ runLoop() }, "FT046-Driver").apply { start() }
    }

    fun stop() {
        isRunning = false
        workerThread?.interrupt()
        workerThread = null
    }

    // --- ОТПРАВКА КОМАНД ЧЕРЕЗ ВСТРОЕННЫЙ ИНТЕРФЕЙС #1 (EP 0x02) ---
    fun sendCommand(cmd: Int, subCmd: Int, payload: ByteArray) {
        val conn = connection
        val ep = commandEndpoint
        if (conn == null || ep == null) {
            onLog("Команда не отправлена: интерфейс управления не активен")
            return
        }

        // Формирование официального 10-байтового пакета FT046
        val packet = ByteArray(10 + payload.size + 2)
        packet[0] = 0xFF.toByte()
        packet[1] = 0x5A.toByte()
        packet[2] = 0x00.toByte() // version

        // CMD (UInt16 LE)
        packet[3] = (cmd and 0xFF).toByte()
        packet[4] = ((cmd shr 8) and 0xFF).toByte()

        // SUB_CMD
        packet[5] = (subCmd and 0xFF).toByte()

        // LEN (UInt32 LE)
        val len = payload.size
        packet[6] = (len and 0xFF).toByte()
        packet[7] = ((len shr 8) and 0xFF).toByte()
        packet[8] = ((len shr 16) and 0xFF).toByte()
        packet[9] = ((len shr 24) and 0xFF).toByte()

        if (len > 0) {
            System.arraycopy(payload, 0, packet, 10, len)
        }

        // CRC16-MODBUS
        val crc = crc16Modbus(packet, 10 + len)
        val crcOffset = 10 + len
        packet[crcOffset] = (crc and 0xFF).toByte()
        packet[crcOffset + 1] = ((crc shr 8) and 0xFF).toByte()

        val sent = conn.bulkTransfer(ep, packet, packet.size, 1000)
        onLog("Команда CMD=0x${Integer.toHexString(cmd)} отправлена ($sent B)")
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

    private fun runLoop() {
        val conn = usbManager.openDevice(device)
        if (conn == null) {
            onLog("ОШИБКА: openDevice вернул null!")
            return
        }
        connection = conn
        onLog("Устройство открыто успешно!")

        // 1. Настройка канала команд: Интерфейс #1, эндпоинт 0x02 (BULK OUT)
        var cmdInterface: UsbInterface? = null
        for (i in 0 until device.interfaceCount) {
            val uif = device.getInterface(i)
            if (uif.id == 1 || uif.interfaceClass == 10) {
                for (e in 0 until uif.endpointCount) {
                    val ep = uif.getEndpoint(e)
                    if (ep.direction == UsbConstants.USB_DIR_OUT && ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                        commandEndpoint = ep
                        cmdInterface = uif
                        break
                    }
                }
            }
            if (commandEndpoint != null) break
        }

        cmdInterface?.let {
            if (conn.claimInterface(it, true)) {
                onLog("Интерфейс команд #1 захвачен (EP 0x02) - готов к работе!")
            }
        }

        // 2. Настройка видеопотока: Интерфейс #3, эндпоинт 0x84 (BULK IN)
        var videoInterface: UsbInterface? = null
        var videoEndpoint: UsbEndpoint? = null

        for (i in 0 until device.interfaceCount) {
            val uif = device.getInterface(i)
            if (uif.id == 3 || uif.interfaceClass == 14) {
                for (e in 0 until uif.endpointCount) {
                    val ep = uif.getEndpoint(e)
                    if (ep.direction == UsbConstants.USB_DIR_IN && ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                        videoEndpoint = ep
                        videoInterface = uif
                        break
                    }
                }
            }
            if (videoEndpoint != null) break
        }

        if (videoInterface == null || videoEndpoint == null) {
            onLog("ОШИБКА: Видео-интерфейс #3 не найден")
            conn.close()
            return
        }

        if (!conn.claimInterface(videoInterface, true)) {
            onLog("ОШИБКА: Не удалось захватить видео-интерфейс")
            conn.close()
            return
        }

        onLog("Видео-интерфейс #3 захвачен (EP 0x84). Запуск потока...")

        // Активация UVC Commit
        val probe = ByteArray(26)
        conn.controlTransfer(0xA1, 0x81, 0x0100, videoInterface.id, probe, probe.size, 1000)
        conn.controlTransfer(0x21, 0x01, 0x0100, videoInterface.id, probe, probe.size, 1000)
        conn.controlTransfer(0x21, 0x01, 0x0200, videoInterface.id, probe, probe.size, 1000)

        val packet = ByteArray(32768)
        val frameStream = ByteArrayOutputStream(128 * 1024)
        var totalBytesRead = 0L
        var framesCount = 0L
        var inJpeg = false

        onLog("Ожидание кадров MJPEG...")

        while (isRunning) {
            val read = conn.bulkTransfer(videoEndpoint, packet, packet.size, 1000)

            if (read > 0) {
                totalBytesRead += read
                if (totalBytesRead == read.toLong()) {
                    onLog("Поток пошел: первые $read B")
                }

                var offset = 0
                if (read >= 12 && packet[0] == 0x0C.toByte()) {
                    offset = 12
                } else if (read >= 2 && packet[0] == 0x02.toByte()) {
                    offset = 2
                }

                for (i in offset until read - 1) {
                    val b1 = packet[i].toInt() and 0xFF
                    val b2 = packet[i + 1].toInt() and 0xFF

                    if (b1 == 0xFF && b2 == 0xD8) {
                        frameStream.reset()
                        frameStream.write(0xFF)
                        frameStream.write(0xD8)
                        inJpeg = true
                        continue
                    }

                    if (inJpeg && b1 == 0xFF && b2 == 0xD9) {
                        frameStream.write(0xFF)
                        frameStream.write(0xD9)
                        inJpeg = false

                        val jpeg = frameStream.toByteArray()
                        if (jpeg.size > 1024) {
                            val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
                            if (bmp != null) {
                                framesCount++
                                if (framesCount % 30L == 0L) {
                                    onLog("MJPEG кадров: $framesCount (${jpeg.size / 1024} KB)")
                                }
                                onFrameReady(bmp)
                            }
                        }
                        frameStream.reset()
                        continue
                    }

                    if (inJpeg) {
                        frameStream.write(b1)
                    }
                }
            } else if (read < 0) {
                try { Thread.sleep(5) } catch (_: Exception) {}
            }
        }

        try {
            cmdInterface?.let { conn.releaseInterface(it) }
            conn.releaseInterface(videoInterface)
            conn.close()
        } catch (_: Exception) {}
        onLog("Поток завершен.")
    }
}
