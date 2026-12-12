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

    val width = 640
    val height = 512

    fun start() {
        if (isRunning) return
        isRunning = true
        workerThread = Thread({ runLoop() }, "FT046-Streamer").apply { start() }
    }

    fun stop() {
        isRunning = false
        workerThread?.interrupt()
        workerThread = null
    }

    private fun runLoop() {
        val conn = usbManager.openDevice(device)
        if (conn == null) {
            onLog("ОШИБКА: openDevice вернул null!")
            return
        }
        onLog("Соединение открыто.")

        // 1. Поиск интерфейсов UVC Control (#2) и Streaming (#3)
        var controlInterface: UsbInterface? = null
        var streamingInterface: UsbInterface? = null
        var streamingEndpoint: UsbEndpoint? = null

        for (i in 0 until device.interfaceCount) {
            val uif = device.getInterface(i)
            if (uif.interfaceClass == 14) { // UVC
                if (uif.interfaceSubclass == 1 || uif.id == 2) {
                    controlInterface = uif
                } else if (uif.interfaceSubclass == 2 || uif.id == 3) {
                    streamingInterface = uif
                    for (e in 0 until uif.endpointCount) {
                        val ep = uif.getEndpoint(e)
                        if (ep.direction == UsbConstants.USB_DIR_IN) {
                            streamingEndpoint = ep
                            break
                        }
                    }
                }
            }
        }

        // Если по подклассам не разделились, берем по ID из лога
        if (streamingInterface == null || streamingEndpoint == null) {
            for (i in 0 until device.interfaceCount) {
                val uif = device.getInterface(i)
                if (uif.id == 3) {
                    streamingInterface = uif
                    for (e in 0 until uif.endpointCount) {
                        val ep = uif.getEndpoint(e)
                        if (ep.direction == UsbConstants.USB_DIR_IN) {
                            streamingEndpoint = ep
                            break
                        }
                    }
                }
                if (uif.id == 2) controlInterface = uif
            }
        }

        if (streamingInterface == null || streamingEndpoint == null) {
            onLog("ОШИБКА: Видеоинтерфейс не обнаружен!")
            conn.close()
            return
        }

        // Захватываем Control интерфейс, если он есть
        controlInterface?.let {
            if (conn.claimInterface(it, true)) {
                onLog("Control Intf #${it.id} захвачен")
            }
        }

        if (!conn.claimInterface(streamingInterface, true)) {
            onLog("ОШИБКА: Не удалось захватить Streaming Intf #${streamingInterface.id}")
            conn.close()
            return
        }
        onLog("Streaming Intf #${streamingInterface.id} захвачен (EP 0x${Integer.toHexString(streamingEndpoint.address)})")

        // 2. Стандартный запуск потока UVC
        val probe = ByteArray(34)
        // GET_CUR PROBE (0xA1, 0x81, 0x0100)
        var res = conn.controlTransfer(0xA1, 0x81, 0x0100, streamingInterface.id, probe, probe.size, 1000)
        if (res <= 0) {
            // Если 34 байта не приняты, пробуем стандартный блок UVC 1.0 (26 байт)
            res = conn.controlTransfer(0xA1, 0x81, 0x0100, streamingInterface.id, probe, 26, 1000)
        }

        if (res > 0) {
            onLog("UVC Probe принят ($res B). Отправляем Commit...")
            conn.controlTransfer(0x21, 0x01, 0x0100, streamingInterface.id, probe, res, 1000) // SET_CUR PROBE
            val commit = conn.controlTransfer(0x21, 0x01, 0x0200, streamingInterface.id, probe, res, 1000) // SET_CUR COMMIT
            onLog("Commit код: $commit")
        } else {
            onLog("Внимание: Probe вернул $res. Пробуем старт без Probe...")
        }

        // Включаем интерфейс в рабочий режим
        try {
            conn.setInterface(streamingInterface)
        } catch (_: Exception) {}

        val packet = ByteArray(32768)
        val frameStream = ByteArrayOutputStream(128 * 1024)
        var totalBytesRead = 0L
        var framesCount = 0L
        var inJpeg = false
        var logThrottle = 0

        onLog("Опрос шины на EP 0x${Integer.toHexString(streamingEndpoint.address)}...")

        while (isRunning) {
            val read = conn.bulkTransfer(streamingEndpoint, packet, packet.size, 500)

            if (read > 0) {
                totalBytesRead += read
                if (totalBytesRead == read.toLong()) {
                    onLog("УСПЕХ! Первые данные из камеры: $read B")
                }

                var offset = 0
                // Пропускаем 12 или 2 байта заголовка пакета UVC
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
            } else {
                logThrottle++
                // Выводим статус каждые 20 попыток (раз в 10 секунд), чтобы не спамить в лог
                if (logThrottle % 20 == 0) {
                    onLog("Ожидание данных (bulkTransfer статус: $read)...")
                }
                try { Thread.sleep(10) } catch (_: Exception) {}
            }
        }

        try {
            controlInterface?.let { conn.releaseInterface(it) }
            conn.releaseInterface(streamingInterface)
            conn.close()
        } catch (_: Exception) {}
        onLog("Поток закрыт.")
    }
}
