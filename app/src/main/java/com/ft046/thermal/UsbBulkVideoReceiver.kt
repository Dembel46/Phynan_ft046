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

    // Выходные эндпоинты для отправки команд (EP 0x02 и EP 0x04)
    private var cmdEp1: UsbEndpoint? = null
    private var cmdEp2: UsbEndpoint? = null

    // Входные эндпоинты для чтения ответов камеры (EP 0x82 и EP 0x86)
    private var respEp1: UsbEndpoint? = null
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

    // --- ОТПРАВКА КОМАНДЫ ВО ВСЕ ВСТРОЕННЫЕ COM-ПОРТЫ КАМЕРЫ ---
    fun sendCommand(cmd: Int, subCmd: Int, payload: ByteArray) {
        val conn = connection
        if (conn == null) {
            onLog("Ошибка: устройство не открыто")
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

        var sentAny = false
        cmdEp1?.let { ep ->
            val res = conn.bulkTransfer(ep, packet, packet.size, 500)
            if (res > 0) sentAny = true
        }
        cmdEp2?.let { ep ->
            val res = conn.bulkTransfer(ep, packet, packet.size, 500)
            if (res > 0) sentAny = true
        }

        if (sentAny) {
            onLog("-> CMD 0x${Integer.toHexString(cmd)} отправлена во встроенный COM-порт!")
        } else {
            onLog("-> Ошибка отправки CMD 0x${Integer.toHexString(cmd)}")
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

    private fun setupCdcPorts(conn: UsbDeviceConnection) {
        // Настройка линии 115200 8N1 и DTR/RTS
        val lineCoding = byteArrayOf(
            0x00.toByte(), 0xC2.toByte(), 0x01.toByte(), 0x00.toByte(),
            0x00.toByte(), 0x00.toByte(), 0x08.toByte()
        )

        for (i in 0 until device.interfaceCount) {
            val uif = device.getInterface(i)
            // Инициализация управляющих интерфейсов CDC
            if (uif.interfaceClass == 2) {
                conn.claimInterface(uif, true)
                conn.controlTransfer(0x21, 0x20, 0, uif.id, lineCoding, lineCoding.size, 1000)
                val dtrRes = conn.controlTransfer(0x21, 0x22, 0x0003, uif.id, null, 0, 1000)
                onLog("Встроенный COM-порт #${uif.id}: DTR/RTS = $dtrRes")
            }

            // Поиск точек передачи и приема данных CDC
            if (uif.interfaceClass == 10) {
                conn.claimInterface(uif, true)
                for (e in 0 until uif.endpointCount) {
                    val ep = uif.getEndpoint(e)
                    if (ep.direction == UsbConstants.USB_DIR_OUT) {
                        if (cmdEp1 == null) cmdEp1 = ep else if (cmdEp2 == null) cmdEp2 = ep
                    } else if (ep.direction == UsbConstants.USB_DIR_IN) {
                        if (respEp1 == null) respEp1 = ep else if (respEp2 == null) respEp2 = ep
                    }
                }
            }
        }

        onLog("Каналы команд готовы: EP 0x${Integer.toHexString(cmdEp1?.address ?: 0)}, EP 0x${Integer.toHexString(cmdEp2?.address ?: 0)}")

        // Запуск фонового потока чтения ответов камеры
        cdcReadThread = Thread({
            val inBuf = ByteArray(512)
            while (isRunning) {
                var received = false
                respEp1?.let { ep ->
                    val r = conn.bulkTransfer(ep, inBuf, inBuf.size, 100)
                    if (r > 0) {
                        received = true
                        onLog("<- Ответ камеры [порт 1]: ${formatBytes(inBuf, r)}")
                    }
                }
                respEp2?.let { ep ->
                    val r = conn.bulkTransfer(ep, inBuf, inBuf.size, 100)
                    if (r > 0) {
                        received = true
                        onLog("<- Ответ камеры [порт 2]: ${formatBytes(inBuf, r)}")
                    }
                }
                if (!received) {
                    try { Thread.sleep(50) } catch (_: Exception) {}
                }
            }
        }, "FT046-CdcReader").apply { start() }
    }

    private fun formatBytes(buf: ByteArray, len: Int): String {
        val sb = StringBuilder()
        for (i in 0 until minOf(len, 16)) {
            sb.append(String.format("%02X ", buf[i]))
        }
        return sb.toString().trim()
    }

    private fun runVideoLoop() {
        val conn = usbManager.openDevice(device)
        if (conn == null) {
            onLog("ОШИБКА: openDevice вернул null!")
            return
        }
        connection = conn
        onLog("Связь с USB ядром установлена.")

        // 1. Активируем встроенные COM-порты
        setupCdcPorts(conn)

        // 2. Настраиваем видеопоток UVC (Интерфейс #2 и #3)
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
        onLog("Интерфейсы UVC #2 и #3 захвачены.")

        // Согласование параметров UVC
        val probe = ByteArray(34)
        var pLen = conn.controlTransfer(0xA1, 0x81, 0x0100, streamInterface.id, probe, probe.size, 1000)
        if (pLen <= 0) {
            pLen = conn.controlTransfer(0xA1, 0x81, 0x0100, streamInterface.id, probe, 26, 1000)
        }

        if (pLen > 0) {
            onLog("UVC Probe принят ($pLen B). Формат: ${probe[2]}, Кадр: ${probe[3]}")
            conn.controlTransfer(0x21, 0x01, 0x0100, streamInterface.id, probe, pLen, 1000)
            val commit = conn.controlTransfer(0x21, 0x01, 0x0200, streamInterface.id, probe, pLen, 1000)
            onLog("UVC Commit зафиксирован (код: $commit)")
        } else {
            onLog("UVC Probe пропущен ($pLen). Прямое чтение...")
        }

        // ВНИМАНИЕ: вызов setInterface() здесь НЕ вызывается, чтобы не заглушить поток!

        val packet = ByteArray(32768)
        val frameStream = ByteArrayOutputStream(128 * 1024)
        var totalBytesRead = 0L
        var framesCount = 0L
        var inJpeg = false

        onLog("Чтение потока из EP 0x${Integer.toHexString(videoEndpoint.address)}...")

        while (isRunning) {
            val read = conn.bulkTransfer(videoEndpoint, packet, packet.size, 1000)

            if (read > 0) {
                totalBytesRead += read
                if (totalBytesRead == read.toLong()) {
                    onLog("УСПЕХ! Первые видеоданные: $read B")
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
        onLog("Поток закрыт.")
    }
}
