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

    // Эндпоинты команд
    private var cmdEp1: UsbEndpoint? = null // EP 0x02
    private var cmdEp2: UsbEndpoint? = null // EP 0x04
    private var cmdEp3: UsbEndpoint? = null // EP 0x03

    // Эндпоинты ответов
    private var respEp1: UsbEndpoint? = null // EP 0x82
    private var respEp2: UsbEndpoint? = null // EP 0x86

    val width = 640
    val height = 512
    private val yuvFrameSize = width * height * 2 // 655360 байт

    fun start() {
        if (isRunning) return
        isRunning = true
        videoThread = Thread({ runVideoLoop() }, "FT046-VideoStream").apply { start() }
    }

    fun stop() {
        isRunning = false
        videoThread?.interrupt()
        cdcReadThread?.interrupt()
        videoThread = null
        cdcReadThread = null
    }

    fun sendCommandToAll(packet: ByteArray, desc: String) {
        val conn = connection ?: return

        var s1 = -1
        var s2 = -1
        var s3 = -1

        cmdEp1?.let { s1 = conn.bulkTransfer(it, packet, packet.size, 300) }
        cmdEp2?.let { s2 = conn.bulkTransfer(it, packet, packet.size, 300) }
        cmdEp3?.let { s3 = conn.bulkTransfer(it, packet, packet.size, 300) }

        onLog("-> $desc (EP2: $s1 B, EP4: $s2 B, EP3: $s3 B)")
    }

    // Калибровка затвора
    fun triggerShutter() {
        // Заводской пакет FT046: FF 5A 00 03 00 00 00 00 00 00 F4 57
        val ff5a = byteArrayOf(
            0xFF.toByte(), 0x5A.toByte(), 0x00, 0x03, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0xF4.toByte(), 0x57
        )
        sendCommandToAll(ff5a, "NUC [FF 5A]")

        // 7E протокол: 7E 02 01 01 02 00 7E
        val p7e = byteArrayOf(0x7E.toByte(), 0x02, 0x01, 0x01, 0x02, 0x00, 0x7E.toByte())
        sendCommandToAll(p7e, "NUC [7E]")
    }

    // Включение видеовыхода сенсора (Stream Start)
    fun startSensorStream() {
        // Команда активации видеовыхода FT046 (CMD 0x01 SUB 0x02 / CMD 0x05)
        val cmdStart1 = byteArrayOf(0x7E.toByte(), 0x02, 0x05, 0x01, 0x06, 0x00, 0x7E.toByte())
        sendCommandToAll(cmdStart1, "Start Stream [7E]")

        val cmdStart2 = buildPacket(0x0001, 0x02, byteArrayOf(0x01))
        sendCommandToAll(cmdStart2, "Start Video [FF 5A]")
    }

    fun setZoom(level: Int) {
        val packet = buildPacket(0x0004, 0x00, byteArrayOf(level.toByte()))
        sendCommandToAll(packet, "Зум ${1 shl level}x")
    }

    fun setPalette(id: Int) {
        val packet = buildPacket(0x0002, 0x00, byteArrayOf(id.toByte()))
        sendCommandToAll(packet, "Палитра ID $id")
    }

    fun requestVersion() {
        val packet = byteArrayOf(
            0xFF.toByte(), 0x5A.toByte(), 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0xC7.toByte(), 0x57
        )
        sendCommandToAll(packet, "Запрос версии")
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
                    val addr = ep.address and 0xFF
                    if (ep.direction == UsbConstants.USB_DIR_OUT) {
                        if (addr == 0x02) cmdEp1 = ep
                        if (addr == 0x04) cmdEp2 = ep
                    } else if (ep.direction == UsbConstants.USB_DIR_IN) {
                        if (addr == 0x82) respEp1 = ep
                        if (addr == 0x86) respEp2 = ep
                    }
                }
            }
            if (uif.id == 4 || uif.interfaceClass == 3) {
                conn.claimInterface(uif, true)
                for (e in 0 until uif.endpointCount) {
                    val ep = uif.getEndpoint(e)
                    val addr = ep.address and 0xFF
                    if (ep.direction == UsbConstants.USB_DIR_OUT && addr == 0x03) {
                        cmdEp3 = ep
                    }
                }
            }
        }

        cdcReadThread = Thread({
            val inBuf = ByteArray(512)
            var lastTempLog = 0L

            while (isRunning) {
                var hadData = false

                respEp1?.let { ep ->
                    val r = conn.bulkTransfer(ep, inBuf, inBuf.size, 20)
                    if (r > 0) {
                        hadData = true
                        onLog("<- Ответ [Порт 1]: ${formatBytes(inBuf, r)}")
                    }
                }

                respEp2?.let { ep ->
                    val r = conn.bulkTransfer(ep, inBuf, inBuf.size, 20)
                    if (r >= 8) {
                        hadData = true
                        for (i in 0 until r - 7) {
                            if (inBuf[i] == 0x7E.toByte() && inBuf[i + 1] == 0x04.toByte() && inBuf[i + 2] == 0x05.toByte()) {
                                val tLow = inBuf[i + 3].toInt() and 0xFF
                                val tHigh = inBuf[i + 4].toInt() and 0xFF
                                val rawTemp = (tHigh shl 8) or tLow
                                val tempC = rawTemp / 100.0

                                val now = System.currentTimeMillis()
                                if (now - lastTempLog > 2500) {
                                    lastTempLog = now
                                    onLog("🔥 Сенсор видит цель: %.2f °C".format(tempC))
                                }
                                break
                            }
                        }
                    }
                }

                if (!hadData) {
                    try { Thread.sleep(15) } catch (_: Exception) {}
                }
            }
        }, "FT046-Telemetry").apply { start() }
    }

    private fun runVideoLoop() {
        val conn = usbManager.openDevice(device)
        if (conn == null) {
            onLog("ОШИБКА: openDevice вернул null!")
            return
        }
        connection = conn
        onLog("Связь с ядром FT046 установлена.")

        // 1. Активация портов телеметрии и команд
        setupCdcPorts(conn)

        // 2. Инициализация UVC интерфейсов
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

        // 3. Согласование параметров UVC Probe/Commit
        val probe = ByteArray(34)
        val r1 = conn.controlTransfer(0xA1, 0x81, 0x0100, streamInterface.id, probe, 34, 1000)
        if (r1 > 0) {
            conn.controlTransfer(0x21, 0x01, 0x0100, streamInterface.id, probe, 34, 1000)
            conn.controlTransfer(0xA1, 0x81, 0x0100, streamInterface.id, probe, 34, 1000)
            val r4 = conn.controlTransfer(0x21, 0x01, 0x0200, streamInterface.id, probe, 34, 1000)
            onLog("UVC Commit зафиксирован (код: $r4)")
        }

        // 4. Отправка команды старта видеотрансляции
        try { Thread.sleep(150) } catch (_: Exception) {}
        startSensorStream()
        triggerShutter()

        // Пробуем первичное чтение базовым размером пакета 512 байт (USB High-Speed)
        var currentBufferSize = 512
        var packet = ByteArray(currentBufferSize)

        val rawFrameBuffer = ByteArray(yuvFrameSize)
        val jpegStream = ByteArrayOutputStream(128 * 1024)
        var frameBufferIndex = 0

        val pixelArray = IntArray(width * height)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)

        var totalBytesRead = 0L
        var framesCount = 0L
        var isJpegStream = false
        var attemptCount = 0

        onLog("Старт опроса EP 0x84...")

        while (isRunning) {
            // Вычитываем пакет
            val read = conn.bulkTransfer(videoEndpoint, packet, packet.size, 100)

            if (read > 0) {
                totalBytesRead += read
                if (totalBytesRead == read.toLong()) {
                    onLog("🎉 ПОТОК ПОШЕЛ! Принято: $read B")
                    // Если первый пакет получен, увеличиваем буфер до 16 КБ для высокой скорости
                    currentBufferSize = 16384
                    packet = ByteArray(currentBufferSize)

                    if (read >= 2 && packet[0] == 0xFF.toByte() && packet[1] == 0xD8.toByte()) {
                        isJpegStream = true
                        onLog("Формат: MJPEG")
                    } else if (read >= 14 && packet[12] == 0xFF.toByte() && packet[13] == 0xD8.toByte()) {
                        isJpegStream = true
                        onLog("Формат: MJPEG (UVC Header)")
                    } else {
                        onLog("Формат: YUV422")
                    }
                }

                if (isJpegStream) {
                    var offset = 0
                    if (read >= 12 && packet[0] == 0x0C.toByte()) offset = 12

                    for (i in offset until read - 1) {
                        val b1 = packet[i].toInt() and 0xFF
                        val b2 = packet[i + 1].toInt() and 0xFF

                        if (b1 == 0xFF && b2 == 0xD8) {
                            jpegStream.reset()
                            jpegStream.write(0xFF)
                            jpegStream.write(0xD8)
                            continue
                        }

                        if (b1 == 0xFF && b2 == 0xD9) {
                            jpegStream.write(0xFF)
                            jpegStream.write(0xD9)

                            val jpegData = jpegStream.toByteArray()
                            if (jpegData.size > 512) {
                                val bmp = BitmapFactory.decodeByteArray(jpegData, 0, jpegData.size)
                                if (bmp != null) {
                                    framesCount++
                                    if (framesCount % 30L == 0L) {
                                        onLog("Кадров MJPEG: $framesCount")
                                    }
                                    onFrameReady(bmp)
                                }
                            }
                            jpegStream.reset()
                            continue
                        }

                        jpegStream.write(b1)
                    }
                } else {
                    var offset = 0
                    var payloadLen = read

                    if (read >= 12 && packet[0] == 0x0C.toByte()) {
                        offset = 12
                        payloadLen -= 12
                    }

                    val spaceLeft = yuvFrameSize - frameBufferIndex
                    val toCopy = minOf(payloadLen, spaceLeft)

                    System.arraycopy(packet, offset, rawFrameBuffer, frameBufferIndex, toCopy)
                    frameBufferIndex += toCopy

                    if (frameBufferIndex >= yuvFrameSize) {
                        framesCount++
                        if (framesCount % 30L == 0L) {
                            onLog("Кадров YUV422: $framesCount (50 FPS)")
                        }

                        var p = 0
                        for (px in 0 until width * height) {
                            val y = rawFrameBuffer[p].toInt() and 0xFF
                            pixelArray[px] = (0xFF shl 24) or (y shl 16) or (y shl 8) or y
                            p += 2
                        }

                        bitmap.setPixels(pixelArray, 0, width, 0, 0, width, height)
                        onFrameReady(bitmap)

                        frameBufferIndex = 0
                    }
                }
            } else {
                attemptCount++
                if (attemptCount == 1 || attemptCount % 25 == 0) {
                    onLog("Опрос EP 0x84 (#$attemptCount): код=$read (размер пакета: ${packet.size} B)")
                    // Если поток еще не отдается, периодически подталкиваем его командой старта
                    if (attemptCount % 50 == 0) {
                        startSensorStream()
                    }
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
