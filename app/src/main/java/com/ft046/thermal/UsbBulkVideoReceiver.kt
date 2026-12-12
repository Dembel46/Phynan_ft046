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

    // --- ОТПРАВКА ОФИЦИАЛЬНЫХ КОМАНД FT046 (FF 5A) В ОБА ПОРТА ---
    fun sendFt046Command(rawPacket: ByteArray, desc: String) {
        val conn = connection
        if (conn == null) {
            onLog("Ошибка: USB соединение не активно")
            return
        }

        var sent1 = -1
        var sent2 = -1

        // Отправка в Порт 1 (EP 0x02)
        cmdEp1?.let { ep ->
            sent1 = conn.bulkTransfer(ep, rawPacket, rawPacket.size, 500)
        }

        // Отправка в Порт 2 (EP 0x04)
        cmdEp2?.let { ep ->
            sent2 = conn.bulkTransfer(ep, rawPacket, rawPacket.size, 500)
        }

        onLog("-> $desc (EP 0x02: $sent1 B, EP 0x04: $sent2 B)")
    }

    // 1. Калибровка затвора (Shutter Calibration) по заводскому руководству FT046:
    // FF 5A 00 03 00 00 00 00 00 00 F4 57
    fun triggerShutter() {
        val packet = byteArrayOf(
            0xFF.toByte(), 0x5A.toByte(), 0x00, 0x03, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0xF4.toByte(), 0x57
        )
        sendFt046Command(packet, "Калибровка затвора (NUC)")
    }

    // 2. Запрос версии ПО камеры:
    // FF 5A 00 00 00 00 00 00 00 00 C7 57
    fun requestVersion() {
        val packet = byteArrayOf(
            0xFF.toByte(), 0x5A.toByte(), 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0xC7.toByte(), 0x57
        )
        sendFt046Command(packet, "Запрос версии ПО камеры")
    }

    // 3. Смена палитры
    fun setPalette(paletteId: Int) {
        val packet = buildPacket(0x0002, 0x00, byteArrayOf(paletteId.toByte()))
        sendFt046Command(packet, "Палитра ID $paletteId")
    }

    // 4. Цифровой зум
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
        for (i in 0 until minOf(len, 12)) {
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
            // Инициализация портов управления CDC (0 и 5)
            if (uif.interfaceClass == 2) {
                conn.claimInterface(uif, true)
                conn.controlTransfer(0x21, 0x20, 0, uif.id, lineCoding, lineCoding.size, 1000)
                conn.controlTransfer(0x21, 0x22, 0x0003, uif.id, null, 0, 1000)
            }
            // Захват портов данных CDC (1 и 6)
            if (uif.interfaceClass == 10) {
                conn.claimInterface(uif, true)
                for (e in 0 until uif.endpointCount) {
                    val ep = uif.getEndpoint(e)
                    if (ep.direction == UsbConstants.USB_DIR_OUT) {
                        if (ep.address == 0x02) cmdEp1 = ep
                        if (ep.address == 0x04) cmdEp2 = ep
                    } else if (ep.direction == UsbConstants.USB_DIR_IN) {
                        if (ep.address == 0x82.toByte().toInt()) respEp1 = ep
                        if (ep.address == 0x86.toByte().toInt()) respEp2 = ep
                    }
                }
            }
        }

        onLog("Порт 1: OUT=0x${Integer.toHexString(cmdEp1?.address ?: 0)}, IN=0x${Integer.toHexString(respEp1?.address ?: 0)}")
        onLog("Порт 2: OUT=0x${Integer.toHexString(cmdEp2?.address ?: 0)}, IN=0x${Integer.toHexString(respEp2?.address ?: 0)}")

        // Чтение ответов камеры со всех портов
        cdcReadThread = Thread({
            val inBuf = ByteArray(512)
            var lastTempLog = 0L

            while (isRunning) {
                var hadData = false

                // Проверяем ответы с Порта 1 (EP 0x82)
                respEp1?.let { ep ->
                    val r = conn.bulkTransfer(ep, inBuf, inBuf.size, 50)
                    if (r > 0) {
                        hadData = true
                        onLog("<- Ответ [Порт 1]: ${formatBytes(inBuf, r)}")
                    }
                }

                // Проверяем ответы с Порта 2 (EP 0x86)
                respEp2?.let { ep ->
                    val r = conn.bulkTransfer(ep, inBuf, inBuf.size, 50)
                    if (r >= 8) {
                        hadData = true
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

        // 1. Настройка виртуальных COM-портов
        setupCdcPorts(conn)

        // 2. Настройка UVC видеоинтерфейсов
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

        // 3. Полный 4-этапный цикл UVC (34 байта)
        val probe = ByteArray(34)
        val r1 = conn.controlTransfer(0xA1, 0x81, 0x0100, streamInterface.id, probe, 34, 1000) // 1. GET_CUR
        onLog("1. UVC GET_CUR: $r1 B")

        if (r1 > 0) {
            val r2 = conn.controlTransfer(0x21, 0x01, 0x0100, streamInterface.id, probe, 34, 1000) // 2. SET_CUR PROBE
            val r3 = conn.controlTransfer(0xA1, 0x81, 0x0100, streamInterface.id, probe, 34, 1000) // 3. GET_CUR PROBE (подтверждение)
            val r4 = conn.controlTransfer(0x21, 0x01, 0x0200, streamInterface.id, probe, 34, 1000) // 4. SET_CUR COMMIT
            onLog("UVC Handshake: Probe=$r2, Readback=$r3, Commit=$r4")
        }

        // Аппаратный старт: сразу отправляем NUC
        try { Thread.sleep(150) } catch (_: Exception) {}
        triggerShutter()

        // Буфер 16384 байт (кратно 512, стандарт для Android USB Host)
        val packet = ByteArray(16384)
        val frameStream = ByteArrayOutputStream(128 * 1024)
        var totalBytesRead = 0L
        var framesCount = 0L
        var inJpeg = false

        onLog("Слушаем поток на EP 0x84 (буфер 16 КБ)...")

        while (isRunning) {
            val read = conn.bulkTransfer(videoEndpoint, packet, packet.size, 500)

            if (read > 0) {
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
