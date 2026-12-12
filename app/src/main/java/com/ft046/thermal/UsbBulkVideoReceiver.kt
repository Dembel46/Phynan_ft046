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
    // Активный канал команд (по логу это EP 0x04 на Intf #6)
    private var activeCommandEndpoint: UsbEndpoint? = null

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

    // --- ОТПРАВКА КОМАНД (ШТОРКА / ЗУМ / ПАЛИТРА) ---
    fun sendCommand(cmd: Int, subCmd: Int, payload: ByteArray) {
        val conn = connection
        val ep = activeCommandEndpoint
        if (conn == null || ep == null) {
            onLog("Ошибка: порт управления еще не открыт")
            return
        }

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

        val res = conn.bulkTransfer(ep, packet, packet.size, 1000)
        if (res > 0) {
            onLog("-> Команда 0x${Integer.toHexString(cmd)} отправлена ($res B)")
        } else {
            onLog("-> Ошибка отправки команды: $res")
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

    private fun initCdcAcmPort(conn: UsbDeviceConnection, ctrlIntfId: Int): Int {
        val lineCoding = byteArrayOf(
            0x00.toByte(), 0xC2.toByte(), 0x01.toByte(), 0x00.toByte(), // 115200
            0x00.toByte(), 0x00.toByte(), 0x08.toByte()
        )
        conn.controlTransfer(0x21, 0x20, 0, ctrlIntfId, lineCoding, lineCoding.size, 1000)
        return conn.controlTransfer(0x21, 0x22, 0x0003, ctrlIntfId, null, 0, 1000)
    }

    private fun runLoop() {
        val conn = usbManager.openDevice(device)
        if (conn == null) {
            onLog("ОШИБКА: openDevice вернул null!")
            return
        }
        connection = conn
        onLog("Соединение с ядром FT046 открыто.")

        // 1. ИНИЦИАЛИЗАЦИЯ КАНАЛОВ КОМАНД CDC-ACM
        for (i in 0 until device.interfaceCount) {
            val uif = device.getInterface(i)
            if (uif.interfaceClass == 2) { // CDC Control
                conn.claimInterface(uif, true)
                val code = initCdcAcmPort(conn, uif.id)
                onLog("CDC-ACM Intf #${uif.id}: DTR/RTS код: $code")
            }
            if (uif.interfaceClass == 10) { // CDC Data
                conn.claimInterface(uif, true)
                for (e in 0 until uif.endpointCount) {
                    val ep = uif.getEndpoint(e)
                    if (ep.direction == UsbConstants.USB_DIR_OUT) {
                        // Канал 2 (EP 0x04) ответил 0, делаем его приоритетным
                        if (ep.address == 0x04 || activeCommandEndpoint == null) {
                            activeCommandEndpoint = ep
                            onLog("Активный порт команд: EP 0x${Integer.toHexString(ep.address)}")
                        }
                    }
                }
            }
        }

        // 2. ИНИЦИАЛИЗАЦИЯ UVC ВИДЕОПОТОКА (Интерфейс #3, EP 0x84)
        var videoInterface: UsbInterface? = null
        var videoEndpoint: UsbEndpoint? = null

        for (i in 0 until device.interfaceCount) {
            val uif = device.getInterface(i)
            if (uif.id == 3 || uif.interfaceClass == 14) {
                for (e in 0 until uif.endpointCount) {
                    val ep = uif.getEndpoint(e)
                    if (ep.direction == UsbConstants.USB_DIR_IN && ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                        videoInterface = uif
                        videoEndpoint = ep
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
            onLog("ОШИБКА: Не удалось захватить видео-интерфейс #3")
            conn.close()
            return
        }

        // КРИТИЧЕСКИ ВАЖНО: Активация интерфейса в USB-стеке
        try {
            val setIntfOk = conn.setInterface(videoInterface)
            onLog("SET_INTERFACE(#3, Alt:0): $setIntfOk")
        } catch (e: Exception) {
            onLog("setInterface: ${e.message}")
        }

        // Снятие аппаратного HALT с эндпоинта 0x84
        try {
            // Standard USB Request: CLEAR_FEATURE (ENDPOINT_HALT = 0)
            val clearHaltRes = conn.controlTransfer(0x02, 0x01, 0, videoEndpoint.address, null, 0, 1000)
            onLog("Сброс HALT на EP 0x84: $clearHaltRes")
        } catch (_: Exception) {}

        // Выполняем согласование UVC Probe/Commit (34 байта, как определил лог)
        val probe = ByteArray(34)
        var res = conn.controlTransfer(0xA1, 0x81, 0x0100, videoInterface.id, probe, probe.size, 1000)
        if (res > 0) {
            conn.controlTransfer(0x21, 0x01, 0x0100, videoInterface.id, probe, res, 1000) // PROBE
            val commit = conn.controlTransfer(0x21, 0x01, 0x0200, videoInterface.id, probe, res, 1000) // COMMIT
            onLog("UVC Commit подтвержден: $commit")
        }

        val packet = ByteArray(32768)
        val frameStream = ByteArrayOutputStream(128 * 1024)
        var totalBytesRead = 0L
        var framesCount = 0L
        var inJpeg = false
        var consecutiveErrors = 0

        onLog("Чтение потока из EP 0x${Integer.toHexString(videoEndpoint.address)}...")

        while (isRunning) {
            // Читаем пакет из конечной точки 0x84
            val read = conn.bulkTransfer(videoEndpoint, packet, packet.size, 500)

            if (read > 0) {
                consecutiveErrors = 0
                totalBytesRead += read
                if (totalBytesRead == read.toLong()) {
                    onLog("УСПЕХ! Первые данные: $read B")
                }

                var offset = 0
                // Отсекаем UVC Header пакета
                if (read >= 12 && packet[0] == 0x0C.toByte()) {
                    offset = 12
                } else if (read >= 2 && packet[0] == 0x02.toByte()) {
                    offset = 2
                }

                for (i in offset until read - 1) {
                    val b1 = packet[i].toInt() and 0xFF
                    val b2 = packet[i + 1].toInt() and 0xFF

                    // JPEG Start of Image (FF D8)
                    if (b1 == 0xFF && b2 == 0xD8) {
                        frameStream.reset()
                        frameStream.write(0xFF)
                        frameStream.write(0xD8)
                        inJpeg = true
                        continue
                    }

                    // JPEG End of Image (FF D9)
                    if (inJpeg && b1 == 0xFF && b2 == 0xD9) {
                        frameStream.write(0xFF)
                        frameStream.write(0xD9)
                        inJpeg = false

                        val jpeg = frameStream.toByteArray()
                        if (jpeg.size > 512) {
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
            } else {
                consecutiveErrors++
                if (consecutiveErrors == 5) {
                    onLog("Ожидание видеоданных (код возврата: $read)...")
                }
                // Если эндпоинт уснул, пробуем пнуть его через CLEAR_FEATURE
                if (consecutiveErrors % 20 == 0) {
                    conn.controlTransfer(0x02, 0x01, 0, videoEndpoint.address, null, 0, 500)
                }
                try { Thread.sleep(10) } catch (_: Exception) {}
            }
        }

        try {
            conn.releaseInterface(videoInterface)
            conn.close()
        } catch (_: Exception) {}
        onLog("Поток закрыт.")
    }
}
