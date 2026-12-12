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
        workerThread = Thread({ runLoop() }, "FT046-VideoStream").apply { start() }
    }

    fun stop() {
        isRunning = false
        workerThread?.interrupt()
        workerThread = null
    }

    private fun runLoop() {
        val conn = usbManager.openDevice(device)
        if (conn == null) {
            onLog("ОШИБКА: openDevice вернул null")
            return
        }
        onLog("Камера FT046 открыта")

        // Ищем строго UVC интерфейс #3 и эндпоинт 0x84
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
            onLog("ОШИБКА: Видеоэндпоинт 0x84 не найден")
            conn.close()
            return
        }

        if (!conn.claimInterface(videoInterface, true)) {
            onLog("ОШИБКА: Не удалось захватить интерфейс #3")
            conn.close()
            return
        }

        onLog("Интерфейс #3 захвачен. Согласование UVC...")

        // Читаем текущий Probe (34 байта)
        val probe = ByteArray(34)
        val res = conn.controlTransfer(0xA1, 0x81, 0x0100, videoInterface.id, probe, probe.size, 1000)
        if (res > 0) {
            // Подтверждаем Probe и запускаем Commit (БЕЗ setInterface и БЕЗ сброса HALT!)
            conn.controlTransfer(0x21, 0x01, 0x0100, videoInterface.id, probe, res, 1000)
            val commit = conn.controlTransfer(0x21, 0x01, 0x0200, videoInterface.id, probe, res, 1000)
            onLog("UVC Commit отправлен (код: $commit). Запуск чтения...")
        } else {
            onLog("Внимание: Probe вернул $res, слушаем напрямую...")
        }

        val packet = ByteArray(32768)
        val frameStream = ByteArrayOutputStream(128 * 1024)
        var totalBytesRead = 0L
        var framesCount = 0L
        var inJpeg = false

        while (isRunning) {
            // Читаем пакеты с таймаутом 1000 мс
            val read = conn.bulkTransfer(videoEndpoint, packet, packet.size, 1000)

            if (read > 0) {
                totalBytesRead += read
                if (totalBytesRead == read.toLong()) {
                    onLog("УСПЕХ! Поток пошел: $read B")
                }

                var offset = 0
                // Отсекаем UVC Payload Header (12 или 2 байта)
                if (read >= 12 && packet[0] == 0x0C.toByte()) {
                    offset = 12
                } else if (read >= 2 && packet[0] == 0x02.toByte()) {
                    offset = 2
                }

                for (i in offset until read - 1) {
                    val b1 = packet[i].toInt() and 0xFF
                    val b2 = packet[i + 1].toInt() and 0xFF

                    // Заголовок JPEG (FF D8)
                    if (b1 == 0xFF && b2 == 0xD8) {
                        frameStream.reset()
                        frameStream.write(0xFF)
                        frameStream.write(0xD8)
                        inJpeg = true
                        continue
                    }

                    // Конец кадра JPEG (FF D9)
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
            conn.releaseInterface(videoInterface)
            conn.close()
        } catch (_: Exception) {}
        onLog("Видеопоток остановлен.")
    }
}
