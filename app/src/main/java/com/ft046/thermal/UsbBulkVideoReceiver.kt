package com.ft046.thermal

import android.graphics.Bitmap
import android.hardware.usb.*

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

    private var cmdEp1: UsbEndpoint? = null
    private var respEp1: UsbEndpoint? = null

    private var cmdEp2: UsbEndpoint? = null
    private var respEp2: UsbEndpoint? = null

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

    // --- ОТПРАВКА КОМАНД В ПРОТОКОЛЕ 0x7E (АКТИВНЫЙ КАНАЛ) ---
    fun send7eCommand(cmdId: Byte, subCmd: Byte) {
        val conn = connection ?: return

        // 7E [Len] [Cmd] [SubCmd] [XOR] 00 7E
        val len = 0x02.toByte()
        val xor = (len.toInt() xor cmdId.toInt() xor subCmd.toInt()) and 0xFF
        val packet = byteArrayOf(
            0x7E.toByte(), len, cmdId, subCmd, xor.toByte(), 0x00.toByte(), 0x7E.toByte()
        )

        var sent1 = -1
        var sent2 = -1
        cmdEp1?.let { sent1 = conn.bulkTransfer(it, packet, packet.size, 500) }
        cmdEp2?.let { sent2 = conn.bulkTransfer(it, packet, packet.size, 500) }

        onLog("-> [7E] CMD 0x${Integer.toHexString(cmdId.toInt() and 0xFF)} (EP2: $sent1 B, EP4: $sent2 B)")
    }

    // Калибровка затвора: отправляем в обоих форматах (7E и FF 5A)
    fun triggerShutter() {
        // Формат 7E: CMD 0x01, SUB 0x01
        send7eCommand(0x01.toByte(), 0x01.toByte())

        // Заводской формат FF 5A: Shutter Calibration
        val ff5a = byteArrayOf(
            0xFF.toByte(), 0x5A.toByte(), 0x00, 0x03, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0xF4.toByte(), 0x57
        )
        val conn = connection ?: return
        cmdEp1?.let { conn.bulkTransfer(it, ff5a, ff5a.size, 500) }
        cmdEp2?.let { conn.bulkTransfer(it, ff5a, ff5a.size, 500) }
    }

    fun setZoom(level: Int) {
        send7eCommand(0x04.toByte(), level.toByte())
    }

    fun setPalette(id: Int) {
        send7eCommand(0x02.toByte(), id.toByte())
    }

    fun requestVersion() {
        send7eCommand(0x00.toByte(), 0x00.toByte())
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
        }

        onLog("Порт 1: OUT=0x2, IN=0x82")
        onLog("Порт 2: OUT=0x4, IN=0x86")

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
                                    onLog("🔥 Температура сенсора FT046: %.2f °C".format(tempC))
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

        // 2. Инициализация интерфейсов UVC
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

        // 3. Согласование параметров UVC Probe/Commit (34 байта)
        val probe = ByteArray(34)
        val r1 = conn.controlTransfer(0xA1, 0x81, 0x0100, streamInterface.id, probe, 34, 1000)
        if (r1 > 0) {
            conn.controlTransfer(0x21, 0x01, 0x0100, streamInterface.id, probe, 34, 1000)
            conn.controlTransfer(0xA1, 0x81, 0x0100, streamInterface.id, probe, 34, 1000)
            val r4 = conn.controlTransfer(0x21, 0x01, 0x0200, streamInterface.id, probe, 34, 1000)
            onLog("UVC Commit зафиксирован (код: $r4)")
        }

        // Взвод сенсора
        try { Thread.sleep(150) } catch (_: Exception) {}
        triggerShutter()

        // Потоковый буфер вычитки (8 пакетов по 512 байт = 4096 байт)
        val packetSize = 4096
        val packet = ByteArray(packetSize)
        val rawFrameBuffer = ByteArray(yuvFrameSize)
        var frameBufferIndex = 0

        val pixelArray = IntArray(width * height)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)

        var totalBytesRead = 0L
        var framesCount = 0L

        onLog("Запущен потоковый прием YUV422 (блоки 4 КБ)...")

        while (isRunning) {
            // Быстрая вычитка без тяжелых буферов, вызывающих ошибку в ядре
            val read = conn.bulkTransfer(videoEndpoint, packet, packet.size, 100)

            if (read > 0) {
                totalBytesRead += read
                if (totalBytesRead == read.toLong()) {
                    onLog("🎉 ПОТОК ПОШЕЛ! Принято: $read B")
                }

                var offset = 0
                var payloadLen = read

                // Отсекаем UVC Header
                if (read >= 12 && packet[0] == 0x0C.toByte()) {
                    offset = 12
                    payloadLen -= 12
                } else if (read >= 2 && packet[0] == 0x02.toByte()) {
                    offset = 2
                    payloadLen -= 2
                }

                val spaceLeft = yuvFrameSize - frameBufferIndex
                val toCopy = minOf(payloadLen, spaceLeft)

                System.arraycopy(packet, offset, rawFrameBuffer, frameBufferIndex, toCopy)
                frameBufferIndex += toCopy

                // Когда собрался полный кадр 640x512 (655360 байт)
                if (frameBufferIndex >= yuvFrameSize) {
                    framesCount++
                    if (framesCount % 30L == 0L) {
                        onLog("YUV422: $framesCount кадров (50 FPS)")
                    }

                    // Конвертация YUYV (YUV422) в ARGB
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
            } else {
                try { Thread.sleep(2) } catch (_: Exception) {}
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
