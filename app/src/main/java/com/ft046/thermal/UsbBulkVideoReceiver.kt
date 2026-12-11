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
        workerThread = Thread({ runLoop() }, "FT046-Receiver").apply { start() }
    }

    fun stop() {
        isRunning = false
        workerThread?.interrupt()
        workerThread = null
    }

    private fun runLoop() {
        val connection = usbManager.openDevice(device)
        if (connection == null) {
            onLog("ОШИБКА: openDevice вернул null!")
            return
        }

        onLog("USB-соединение открыто успешно!")

        // По логу: Видеопоток находится на Interface #3, эндпоинт 0x84 (Bulk IN)
        var videoInterface: UsbInterface? = null
        var bulkEndpoint: UsbEndpoint? = null

        for (i in 0 until device.interfaceCount) {
            val uif = device.getInterface(i)
            if (uif.id == 3 || uif.interfaceClass == 14) {
                for (e in 0 until uif.endpointCount) {
                    val ep = uif.getEndpoint(e)
                    if (ep.direction == UsbConstants.USB_DIR_IN && ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                        videoInterface = uif
                        bulkEndpoint = ep
                        break
                    }
                }
            }
            if (bulkEndpoint != null) break
        }

        // Если по ID #3 не нашли, берем любой доступный Bulk IN
        if (bulkEndpoint == null) {
            for (i in 0 until device.interfaceCount) {
                val uif = device.getInterface(i)
                for (e in 0 until uif.endpointCount) {
                    val ep = uif.getEndpoint(e)
                    if (ep.direction == UsbConstants.USB_DIR_IN && ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                        videoInterface = uif
                        bulkEndpoint = ep
                        break
                    }
                }
                if (bulkEndpoint != null) break
            }
        }

        if (videoInterface == null || bulkEndpoint == null) {
            onLog("ОШИБКА: Видео-интерфейс #3 не найден")
            connection.close()
            return
        }

        onLog("Захват интерфейса #${videoInterface.id} (EP 0x${Integer.toHexString(bulkEndpoint.address)})...")
        if (!connection.claimInterface(videoInterface, true)) {
            onLog("ОШИБКА: Не удалось захватить интерфейс #${videoInterface.id}")
            connection.close()
            return
        }

        onLog("Интерфейс захвачен! Инициализация потока...")

        // Активация UVC Probe/Commit
        initUvcStream(connection, videoInterface.id)

        val packet = ByteArray(32768)
        val frameStream = ByteArrayOutputStream(128 * 1024)
        var totalBytesRead = 0L
        var framesCount = 0L
        var inJpeg = false

        onLog("Ожидание пакетов MJPEG...")

        while (isRunning) {
            val read = connection.bulkTransfer(bulkEndpoint, packet, packet.size, 1000)

            if (read > 0) {
                totalBytesRead += read
                if (totalBytesRead == read.toLong()) {
                    onLog("Первые видеоданные получены: $read B")
                }

                var offset = 0
                // Отсекаем UVC Header (если пакет начинается с 0x0C или 0x02)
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
                        if (jpeg.size > 1024) {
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
                try { Thread.sleep(5) } catch (_: Exception) {}
            }
        }

        try {
            connection.releaseInterface(videoInterface)
            connection.close()
        } catch (_: Exception) {}
        onLog("Поток закрыт.")
    }

    private fun initUvcStream(connection: UsbDeviceConnection, interfaceId: Int) {
        val probe = ByteArray(26)
        val readCur = connection.controlTransfer(0xA1, 0x81, 0x0100, interfaceId, probe, probe.size, 1000)
        if (readCur > 0) {
            onLog("UVC Probe успешен ($readCur B). Отправка Commit...")
            connection.controlTransfer(0x21, 0x01, 0x0100, interfaceId, probe, probe.size, 1000)
            connection.controlTransfer(0x21, 0x01, 0x0200, interfaceId, probe, probe.size, 1000)
        } else {
            onLog("Прямой запуск потока (без Probe/Commit).")
        }
    }
}
