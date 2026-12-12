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
    private var videoThread: Thread? = null
    private var cdcReadThread: Thread? = null

    private var connection: UsbDeviceConnection? = null

    // Порт 1 (Intf 1): EP 0x02 OUT, EP 0x82 IN
    private var cmdEp1: UsbEndpoint? = null
    private var respEp1: UsbEndpoint? = null

    // Порт 2 (Intf 6): EP 0x04 OUT, EP 0x86 IN
    private var cmdEp2: UsbEndpoint? = null
    private var respEp2: UsbEndpoint? = null

    val width = 640
    val height = 512

    fun start() {
        if (isRunning) return
        isRunning = true
        videoThread = Thread({ runVideoLoop() }, "FT046-Video").apply { start() }
    }

    fun stop() {
        isRunning = false
        videoThread?.interrupt()
        cdcReadThread?.interrupt()
        videoThread = null
        cdcReadThread = null
    }

    // --- ОТПРАВКА КОМАНД FT046 (FF 5A) ---
    fun sendFt046Command(rawPacket: ByteArray, desc: String) {
        val conn = connection
        if (conn == null) {
            onLog("Ошибка: USB соединение не активно")
            return
        }

        var sent1 = -1
        var sent2 = -1

        cmdEp1?.let { ep ->
            sent1 = conn.bulkTransfer(ep, rawPacket, rawPacket.size, 500)
        }
        cmdEp2?.let { ep ->
            sent2 = conn.bulkTransfer(ep, rawPacket, rawPacket.size, 500)
        }

        onLog("-> $desc (EP 0x02: $sent1 B, EP 0x04: $sent2 B)")
    }

    // Калибровка затвора (NUC): FF 5A 00 03 00 00 00 00 00 00 F4 57
    fun triggerShutter() {
        val packet = byteArrayOf(
            0xFF.toByte(), 0x5A.toByte(), 0x00, 0x03, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0xF4.toByte(), 0x57
        )
        sendFt046Command(packet, "Калибровка затвора (NUC)")
    }

    // Запрос версии ПО: FF 5A 00 00 00 00 00 00 00 00 C7 57
    fun requestVersion() {
        val packet = byteArrayOf(
            0xFF.toByte(), 0x5A.toByte(), 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0xC7.toByte(), 0x57
        )
        sendFt046Command(packet, "Запрос версии ПО камеры")
    }

    fun setPalette(paletteId: Int) {
        val packet = buildPacket(0x0002, 0x00, byteArrayOf(paletteId.toByte()))
        sendFt046Command(packet, "Палитра ID $paletteId")
    }

    fun setZoom(level: Int) {
        val packet = buildPacket(0x0004, 0x00, byteArrayOf(level.toByte()))
        sendFt046Command(packet, "Зум ${1 shl level}x")
    }

    private fun buildPacket(cmd: Int, subCmd: Int, payload: ByteArray): ByteArray {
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

        if (len > 0) System.arraycopy(payload, 0, packet, 10, len)

        var crc = 0xFFFF
        for (i in 0 until 10 + len) {
            crc = crc xor (packet[i].toInt() and 0xFF)
            for (j in 0 until 8) {
                crc = if ((crc and 0x0001) != 0) (crc ushr 1) xor 0xA001 else crc ushr 1
            }
        }
        packet[10 + len] = (crc and 0xFF).toByte()
        packet[10 + len + 1] = ((crc shr 8) and 0xFF).toByte()
        return packet
    }

    private fun formatBytes(buf: ByteArray, len: Int): String {
        val sb = StringBuilder()
        for (i in 0 until minOf(len, buf.size)) {
            sb.append(String.format("%02X ", buf[i]))
        }
        return sb.toString().trim()
    }

    private fun setupCdcPorts(conn: UsbDeviceConnection) {
        val lineCoding = byteArrayOf(
            0x00.toByte(), 0xC2.toByte(), 0x01.toByte(), 0x00.toByte(), // 115200
            0x00.toByte(), 0x00.toByte(), 0x08.toByte()
        )

        for (i in 0 until device.interfaceCount) {
            val uif = device.getInterface(i)
            if (uif.interfaceClass == 2) {
                conn.claimInterface(uif, true)
                conn.controlTransfer(0x21, 0x20, 0, uif.id, lineCoding, lineCoding.size, 1000)
                conn.controlTransfer(0x21, 0x22, 0x0003, uif.id, null, 0, 1000)
            }
            if (uif.interfaceClass == 10) {
                conn.claimInterface(uif, true)
                for (e in 0 until uif.endpointCount) {
                    val ep = uif.getEndpoint(e)
                    val addr = ep.address and 0xFF // Корректное беззнаковое преобразование!
                    if (ep.direction == UsbConstants.USB_DIR_OUT) {
                        if (addr == 0x02) cmdEp1 = ep
                        if (addr == 0x04) cmdEp2 = ep
                    } else if (ep.direction == UsbConstants.USB_DIR_IN) {
                        if (addr == 0x82) respEp1 = ep
                        if (addr == 0x86) respEp2 = ep
                    }
                }
            }
        }

        val epIn1 = respEp1?.let { "0x" + Integer.toHexString(it.address and 0xFF) } ?: "none"
        val epIn2 = respEp2?.let { "0x" + Integer.toHexString(it.address and 0xFF) } ?: "none"
        onLog("Порт 1: OUT=0x2, IN=$epIn1")
        onLog("Порт 2: OUT=0x4, IN=$epIn2")

        // Слушатель входящих данных от камеры
        cdcReadThread = Thread({
            val inBuf = ByteArray(512)
            var lastTempLog = 0L

            while (isRunning) {
                var hadData = false

                // Читаем с Порта 1 (EP 0x82)
                respEp1?.let { ep ->
                    val r = conn.bulkTransfer(ep, inBuf, inBuf.size, 30)
                    if (r > 0) {
                        hadData = true
                        onLog("<- Ответ [Порт 1]: ${formatBytes(inBuf, r)}")
                    }
                }

                // Читаем с Порта 2 (EP 0x86)
                respEp2?.let { ep ->
                    val r = conn.bulkTransfer(ep, inBuf, inBuf.size, 30)
                    if (r > 0) {
                        hadData = true
                        // Проверяем телеметрию температуры
                        if (r >= 8) {
                            for (i in 0 until r - 7) {
                                if (inBuf[i] == 0x7E.toByte() && inBuf[i + 1] == 0x04.toByte() && inBuf[i + 2] == 0x05.toByte()) {
                                    val tLow = inBuf[i + 3].toInt() and 0xFF
                                    val tHigh = inBuf[i + 4].toInt() and 0xFF
                                    val rawTemp = (tHigh shl 8) or tLow
                                    val tempC = rawTemp / 100.0

                                    val now = System.currentTimeMillis()
                                    if (now - lastTempLog > 3000) {
                                        lastTempLog = now
                                        onLog("🔥 Температура сенсора FT046: %.2f °C".format(tempC))
                                    }
                                    break
                                }
                            }
                        } else {
                            onLog("<- Ответ [Порт 2]: ${formatBytes(inBuf, r)}")
                        }
                    }
                }

                if (!hadData) {
                    try { Thread.sleep(20) } catch (_: Exception) {}
                }
            }
        }, "FT046-CdcReader").apply { start() }
    }

    private fun runVideoLoop() {
        val conn = usbManager.openDevice(device)
        if (conn == null) {
            onLog("ОШИБКА: openDevice вернул null!")
            return
        }
        connection = conn
        onLog("Связь с ядром FT046 установлена.")

        // 1. Активируем каналы команд
        setupCdcPorts(conn)

        // 2. Ищем видеоинтерфейс #3 и эндпоинт 0x84
        var ctrlInterface: UsbInterface? = null
        var streamInterface: UsbInterface? = null
        var videoEndpoint: UsbEndpoint? = null

        for (i in 0 until device.interfaceCount) {
            val uif = device.getInterface(i)
            if (uif.id == 2) ctrlInterface = uif
            if (uif.id == 3 || (uif.interfaceClass == 14 && uif.interfaceSubclass == 2)) {
                streamInterface = uif
                for (e in 0 until uif.endpointCount) {
                    val ep = uif.getEndpoint(e)
                    if (ep.direction == UsbConstants.USB_DIR_IN && ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                        videoEndpoint = ep
                        break
                    }
                }
            }
        }

        if (streamInterface == null || videoEndpoint == null) {
            onLog("ОШИБКА: Видеоэндпоинт 0x84 не найден!")
            return
        }

        ctrlInterface?.let { conn.claimInterface(it, true) }
        conn.claimInterface(streamInterface, true)

        // 3. Вычитываем структуру Probe и выводим детальный дамп
        val probe = ByteArray(34)
        val r1 = conn.controlTransfer(0xA1, 0x81, 0x0100, streamInterface.id, probe, 34, 1000)

        if (r1 > 0) {
            val formatIdx = probe[2].toInt() and 0xFF
            val frameIdx = probe[3].toInt() and 0xFF
            val maxPayload = (probe[22].toInt() and 0xFF) or
                    ((probe[23].toInt() and 0xFF) shl 8) or
                    ((probe[24].toInt() and 0xFF) shl 16) or
                    ((probe[25].toInt() and 0xFF) shl 24)

            onLog("UVC Probe: Format=$formatIdx, Frame=$frameIdx, MaxPayload=$maxPayload B")
            onLog("Probe Raw: ${formatBytes(probe, 16)}")

            // Если размер полезной нагрузки нулевой, задаем 512 (размер USB High-Speed пакета)
            if (maxPayload == 0) {
                probe[22] = 0x00.toByte()
                probe[23] = 0x02.toByte() // 512
                probe[24] = 0x00.toByte()
                probe[25] = 0x00.toByte()
            }

            val r2 = conn.controlTransfer(0x21, 0x01, 0x0100, streamInterface.id, probe, 34, 1000) // SET PROBE
            val r3 = conn.controlTransfer(0xA1, 0x81, 0x0100, streamInterface.id, probe, 34, 1000) // READBACK
            val r4 = conn.controlTransfer(0x21, 0x01, 0x0200, streamInterface.id, probe, 34, 1000) // COMMIT
            onLog("UVC Handshake: Set=$r2, Readback=$r3, Commit=$r4")
        }

        // Задержка и отправка команды калибровки для включения сенсора
        try { Thread.sleep(200) } catch (_: Exception) {}
        triggerShutter()

        // Проверяем чтение с размером буфера maxPacketSize (512) или кратным блоком
        val maxPacket = videoEndpoint.maxPacketSize.coerceAtLeast(512)
        val bufferSize = maxPacket * 32 // 16 КБ
        val packet = ByteArray(bufferSize)
        val frameStream = ByteArrayOutputStream(128 * 1024)
        var totalBytesRead = 0L
        var framesCount = 0L
        var inJpeg = false
        var consecutiveTimeouts = 0

        onLog("Слушаем Bulk EP 0x84 (пакет: $maxPacket B, буфер: $bufferSize B)...")

        while (isRunning) {
            val read = conn.bulkTransfer(videoEndpoint, packet, packet.size, 500)

            if (read > 0) {
                consecutiveTimeouts = 0
                totalBytesRead += read
                if (totalBytesRead == read.toLong()) {
                    onLog("🎉 ПОТОК ПОШЕЛ! Первые данные: $read B")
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
                        if (jpeg.size > 512) {
                            val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
                            if (bmp != null) {
                                framesCount++
                                if (framesCount % 30L == 0L) {
                                    onLog("MJPEG: $framesCount кадров (${jpeg.size / 1024} KB)")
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
                consecutiveTimeouts++
                // Каждые 10 секунд повторяем команду NUC, если поток спит
                if (consecutiveTimeouts % 20 == 0) {
                    triggerShutter()
                }
                try { Thread.sleep(5) } catch (_: Exception) {}
            }
        }

        try {
            ctrlInterface?.let { conn.releaseInterface(it) }
            conn.releaseInterface(streamInterface)
            conn.close()
        } catch (_: Exception) {}
        connection = null
        onLog("Поток закрыт.")
    }
}
