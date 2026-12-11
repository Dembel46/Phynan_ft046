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
    private var commandEndpoint1: UsbEndpoint? = null
    private var commandEndpoint2: UsbEndpoint? = null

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
        if (conn == null) {
            onLog("Ошибка: устройство не подключено")
            return
        }

        // Пакет протокола FT046 (10 байт заголовок + payload + 2 байта CRC16-Modbus)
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

        val crc = crc16Modbus(packet, 10 + len)
        val crcOffset = 10 + len
        packet[crcOffset] = (crc and 0xFF).toByte()
        packet[crcOffset + 1] = ((crc shr 8) and 0xFF).toByte()

        // Дублируем отправку в оба найденных CDC-порта (Интерфейс #1 и #6)
        var sent = false
        commandEndpoint1?.let { ep ->
            val res = conn.bulkTransfer(ep, packet, packet.size, 1000)
            if (res > 0) sent = true
        }
        commandEndpoint2?.let { ep ->
            val res = conn.bulkTransfer(ep, packet, packet.size, 1000)
            if (res > 0) sent = true
        }

        if (sent) {
            onLog("-> Команда 0x${Integer.toHexString(cmd)} отправлена успешно!")
        } else {
            onLog("-> Ошибка отправки команды 0x${Integer.toHexString(cmd)}")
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

    // Инициализация виртуального COM-порта (CDC-ACM): DTR, RTS и скорость 115200
    private fun initCdcAcmPort(conn: UsbDeviceConnection, ctrlIntfId: Int) {
        // SET_LINE_CODING: 115200 бод, 1 стоп-бит, без четности, 8 бит данных
        val lineCoding = byteArrayOf(
            0x00.toByte(), 0xC2.toByte(), 0x01.toByte(), 0x00.toByte(), // 115200
            0x00.toByte(), // 1 Stop bit
            0x00.toByte(), // Parity: None
            0x08.toByte()  // Data bits: 8
        )
        conn.controlTransfer(0x21, 0x20, 0, ctrlIntfId, lineCoding, lineCoding.size, 1000)

        // SET_CONTROL_LINE_STATE: Активируем DTR (bit 0) и RTS (bit 1) -> 0x0003
        val dtrRtsResult = conn.controlTransfer(0x21, 0x22, 0x0003, ctrlIntfId, null, 0, 1000)
        onLog("CDC-ACM Intf #$ctrlIntfId: DTR/RTS активирован (код: $dtrRtsResult)")
    }

    // Активация UVC видеопотока (согласование параметров)
    private fun startUvcStreaming(conn: UsbDeviceConnection, streamingIntfId: Int) {
        onLog("Запуск UVC согласования на Intf #$streamingIntfId...")

        // Пробуем считать текущую или дефолтную структуру Probe (UVC 1.1/1.5 размер 34 или 26 байт)
        var probe = ByteArray(34)
        var res = conn.controlTransfer(0xA1, 0x81, 0x0100, streamingIntfId, probe, probe.size, 1000) // GET_CUR
        if (res <= 0) {
            probe = ByteArray(26)
            res = conn.controlTransfer(0xA1, 0x81, 0x0100, streamingIntfId, probe, probe.size, 1000)
        }
        if (res <= 0) {
            // Если GET_CUR не ответил, пробуем GET_DEF (0x87)
            res = conn.controlTransfer(0xA1, 0x87, 0x0100, streamingIntfId, probe, probe.size, 1000)
        }

        if (res > 0) {
            onLog("UVC Probe успешно прочитан ($res байт). Отправляем Commit...")
            conn.controlTransfer(0x21, 0x01, 0x0100, streamingIntfId, probe, res, 1000) // SET_CUR PROBE
            val commit = conn.controlTransfer(0x21, 0x01, 0x0200, streamingIntfId, probe, res, 1000) // SET_CUR COMMIT
            onLog("UVC Commit статус: $commit")
        } else {
            onLog("UVC Probe вернул $res (поток активируется напрямую)")
        }
    }

    private fun runLoop() {
        val conn = usbManager.openDevice(device)
        if (conn == null) {
            onLog("ОШИБКА: openDevice вернул null!")
            return
        }
        connection = conn
        onLog("Соединение с ядром FT046 открыто.")

        // 1. НАСТРОЙКА CDC-ACM ПОРТОВ (КОМАНДЫ)
        for (i in 0 until device.interfaceCount) {
            val uif = device.getInterface(i)
            // Инициализация портов управления (Intf #0 и Intf #5)
            if (uif.interfaceClass == 2) { // CDC-ACM Control
                conn.claimInterface(uif, true)
                initCdcAcmPort(conn, uif.id)
            }
            // Поиск точек записи (Intf #1 и Intf #6)
            if (uif.interfaceClass == 10) { // CDC Data
                conn.claimInterface(uif, true)
                for (e in 0 until uif.endpointCount) {
                    val ep = uif.getEndpoint(e)
                    if (ep.direction == UsbConstants.USB_DIR_OUT) {
                        if (commandEndpoint1 == null) {
                            commandEndpoint1 = ep
                            onLog("Канал команд 1 готов: EP 0x${Integer.toHexString(ep.address)}")
                        } else if (commandEndpoint2 == null) {
                            commandEndpoint2 = ep
                            onLog("Канал команд 2 готов: EP 0x${Integer.toHexString(ep.address)}")
                        }
                    }
                }
            }
        }

        // 2. НАСТРОЙКА UVC ВИДЕОПОТОКА (Интерфейс #3, EP 0x84)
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

        onLog("Интерфейс видео захвачен. Активация UVC...")
        startUvcStreaming(conn, videoInterface.id)

        val packet = ByteArray(32768)
        val frameStream = ByteArrayOutputStream(128 * 1024)
        var totalBytesRead = 0L
        var framesCount = 0L
        var inJpeg = false
        var timeoutLogCount = 0

        onLog("Слушаем Bulk EP 0x${Integer.toHexString(videoEndpoint.address)}...")

        while (isRunning) {
            val read = conn.bulkTransfer(videoEndpoint, packet, packet.size, 1000)

            if (read > 0) {
                totalBytesRead += read
                if (totalBytesRead == read.toLong()) {
                    onLog("УСПЕХ: Первые видеоданные: $read B")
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
                                    onLog("Кадров MJPEG: $framesCount (${jpeg.size / 1024} KB)")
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
                timeoutLogCount++
                if (timeoutLogCount == 3) {
                    onLog("Ожидание данных (bulkTransfer вернул $read)...")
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
