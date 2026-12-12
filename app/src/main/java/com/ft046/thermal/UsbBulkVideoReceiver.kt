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

    private var cmdEp: UsbEndpoint? = null
    private var respEp: UsbEndpoint? = null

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

    // --- ОТПРАВКА КОМАНД В ПРОТОКОЛЕ 7E ---
    fun send7eCommand(cmdId: Byte, payload: ByteArray) {
        val conn = connection
        val ep = cmdEp
        if (conn == null || ep == null) {
            onLog("Ошибка: порт управления еще не готов")
            return
        }

        val len = (payload.size + 2).toByte()
        var xorSum = len.toInt() xor cmdId.toInt()
        for (b in payload) {
            xorSum = xorSum xor b.toInt()
        }

        val packet = ByteArray(1 + 1 + 1 + payload.size + 1 + 1 + 1)
        var idx = 0
        packet[idx++] = 0x7E.toByte() // Start
        packet[idx++] = len           // Len
        packet[idx++] = cmdId         // Cmd
        for (b in payload) {
            packet[idx++] = b
        }
        packet[idx++] = (xorSum and 0xFF).toByte() // Checksum
        packet[idx++] = 0x00.toByte()
        packet[idx++] = 0x7E.toByte() // End

        val sent = conn.bulkTransfer(ep, packet, packet.size, 500)
        onLog("-> Отправлена команда [7E] CMD=0x${Integer.toHexString(cmdId.toInt() and 0xFF)} ($sent B)")
    }

    fun sendFf5aCommand(cmd: Int, subCmd: Int, payload: ByteArray) {
        val conn = connection ?: return
        val ep = cmdEp ?: return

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

        conn.bulkTransfer(ep, packet, packet.size, 500)
    }

    fun triggerShutter() {
        send7eCommand(0x01.toByte(), byteArrayOf(0x01))
        send7eCommand(0x03.toByte(), byteArrayOf(0x00))
        sendFf5aCommand(0x0003, 0x00, ByteArray(0))
        sendFf5aCommand(0x0001, 0x01, byteArrayOf(0x01))
    }

    fun setZoom(level: Int) {
        send7eCommand(0x04.toByte(), byteArrayOf(level.toByte()))
        sendFf5aCommand(0x0004, 0x00, byteArrayOf(level.toByte()))
    }

    fun setPalette(id: Int) {
        send7eCommand(0x02.toByte(), byteArrayOf(id.toByte()))
        sendFf5aCommand(0x0002, 0x00, byteArrayOf(id.toByte()))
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
                    if (ep.direction == UsbConstants.USB_DIR_OUT && (ep.address == 0x04 || cmdEp == null)) {
                        cmdEp = ep
                    } else if (ep.direction == UsbConstants.USB_DIR_IN && (ep.address == 0x86.toByte().toInt() || respEp == null)) {
                        respEp = ep
                    }
                }
            }
        }

        onLog("Командный порт готов: EP 0x${Integer.toHexString(cmdEp?.address ?: 0)}")

        cdcReadThread = Thread({
            val inBuf = ByteArray(512)
            var lastTempLogTime = 0L

            while (isRunning) {
                respEp?.let { ep ->
                    val r = conn.bulkTransfer(ep, inBuf, inBuf.size, 100)
                    if (r >= 8) {
                        for (i in 0 until r - 7) {
                            if (inBuf[i] == 0x7E.toByte() && inBuf[i + 1] == 0x04.toByte() && inBuf[i + 2] == 0x05.toByte()) {
                                val tLow = inBuf[i + 3].toInt() and 0xFF
                                val tHigh = inBuf[i + 4].toInt() and 0xFF
                                val rawTemp = (tHigh shl 8) or tLow
                                val tempC = rawTemp / 100.0

                                val now = System.currentTimeMillis()
                                if (now - lastTempLogTime > 2500) {
                                    lastTempLogTime = now
                                    onLog("🔥 Температура сенсора FT046: %.2f °C".format(tempC))
                                }
                                break
                            }
                        }
                    }
                }
                try { Thread.sleep(20) } catch (_: Exception) {}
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

        // 1. Активация командных портов
        setupCdcPorts(conn)

        // 2. Поиск UVC интерфейсов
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

        // 3. Полный цикл UVC-согласования: GET_CUR -> SET_CUR PROBE -> GET_CUR -> SET_CUR COMMIT
        val probe = ByteArray(26)
        var pLen = conn.controlTransfer(0xA1, 0x81, 0x0100, streamInterface.id, probe, probe.size, 1000)
        if (pLen > 0) {
            // Убеждаемся, что формат и кадр не нулевые
            if (probe[2] == 0.toByte()) probe[2] = 1.toByte()
            if (probe[3] == 0.toByte()) probe[3] = 1.toByte()

            conn.controlTransfer(0x21, 0x01, 0x0100, streamInterface.id, probe, pLen, 1000) // SET_CUR PROBE
            conn.controlTransfer(0xA1, 0x81, 0x0100, streamInterface.id, probe, pLen, 1000) // Повторный GET_CUR PROBE
            val commit = conn.controlTransfer(0x21, 0x01, 0x0200, streamInterface.id, probe, pLen, 1000) // COMMIT
            onLog("UVC Commit зафиксирован (код: $commit)")
        } else {
            // Альтернативный размер для UVC 1.1 (34 байта)
            val probe34 = ByteArray(34)
            val pLen34 = conn.controlTransfer(0xA1, 0x81, 0x0100, streamInterface.id, probe34, probe34.size, 1000)
            if (pLen34 > 0) {
                conn.controlTransfer(0x21, 0x01, 0x0100, streamInterface.id, probe34, pLen34, 1000)
                conn.controlTransfer(0x21, 0x01, 0x0200, streamInterface.id, probe34, pLen34, 1000)
                onLog("UVC Commit (34 B) зафиксирован")
            }
        }

        // Запуск сенсора
        try { Thread.sleep(200) } catch (_: Exception) {}
        triggerShutter()

        val packet = ByteArray(32768)
        val frameStream = ByteArrayOutputStream(128 * 1024)
        var totalBytesRead = 0L
        var framesCount = 0L
        var inJpeg = false

        onLog("Ожидание видеотрансляции с EP 0x84...")

        while (isRunning) {
            val read = conn.bulkTransfer(videoEndpoint, packet, packet.size, 1000)

            if (read > 0) {
                totalBytesRead += read
                if (totalBytesRead == read.toLong()) {
                    onLog("🎉 УСПЕХ! Первые видеоданные: $read B")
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

                    // Start of Image (FF D8)
                    if (b1 == 0xFF && b2 == 0xD8) {
                        frameStream.reset()
                        frameStream.write(0xFF)
                        frameStream.write(0xD8)
                        inJpeg = true
                        continue
                    }

                    // End of Image (FF D9)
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
