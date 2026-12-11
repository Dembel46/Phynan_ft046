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
        workerThread = Thread({ readLoop() }, "FT046-Receiver").apply { start() }
    }

    fun stop() {
        isRunning = false
        workerThread?.interrupt()
        workerThread = null
    }

    private fun readLoop() {
        var videoInterface: UsbInterface? = null
        var bulkEndpoint: UsbEndpoint? = null

        onLog("Интерфейсов у камеры: ${device.interfaceCount}")
        for (i in 0 until device.interfaceCount) {
            val uif = device.getInterface(i)
            onLog("Intf #$i: Class=${uif.interfaceClass}, Subclass=${uif.interfaceSubclass}, EPs=${uif.endpointCount}")
            for (j in 0 until uif.endpointCount) {
                val ep = uif.getEndpoint(j)
                val typeStr = when (ep.type) {
                    UsbConstants.USB_ENDPOINT_XFER_BULK -> "BULK"
                    UsbConstants.USB_ENDPOINT_XFER_ISOC -> "ISOC"
                    UsbConstants.USB_ENDPOINT_XFER_INT -> "INT"
                    else -> "CONTROL"
                }
                val dirStr = if (ep.direction == UsbConstants.USB_DIR_IN) "IN" else "OUT"
                onLog("  EP #$j: $typeStr $dirStr (addr: ${ep.address}, max: ${ep.maxPacketSize})")

                if (ep.direction == UsbConstants.USB_DIR_IN &&
                    (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK || ep.type == UsbConstants.USB_ENDPOINT_XFER_ISOC)
                ) {
                    bulkEndpoint = ep
                    videoInterface = uif
                }
            }
        }

        if (bulkEndpoint == null || videoInterface == null) {
            onLog("ОШИБКА: Видео эндпоинт IN не найден!")
            return
        }

        val connection = usbManager.openDevice(device)
        if (connection == null) {
            onLog("ОШИБКА: openDevice вернул null!")
            return
        }

        if (!connection.claimInterface(videoInterface, true)) {
            onLog("ОШИБКА: claimInterface не удался!")
            connection.close()
            return
        }

        onLog("Интерфейс ${videoInterface.id} захвачен.")

        // Корректная UVC инициализация через GET_CUR -> SET_CUR
        initUvcStream(connection, videoInterface.id)

        val packet = ByteArray(32768)
        val frameStream = ByteArrayOutputStream(128 * 1024)
        var totalBytesRead = 0L
        var framesCount = 0L
        var inJpegFrame = false

        onLog("Слушаем поток данных...")

        while (isRunning) {
            val read = connection.bulkTransfer(bulkEndpoint, packet, packet.size, 1000)

            if (read > 0) {
                totalBytesRead += read
                if (totalBytesRead == read.toLong()) {
                    onLog("Первые данные получены: $read байт")
                }

                // Отсекаем UVC Header (обычно 12 байт, где packet[0] == 0x0C)
                var offset = 0
                if (read >= 12 && packet[0] == 0x0C.toByte()) {
                    offset = 12
                }

                // Поиск маркеров JPEG: SOI (FF D8) и EOI (FF D9)
                for (i in offset until read - 1) {
                    val b1 = packet[i].toInt() and 0xFF
                    val b2 = packet[i + 1].toInt() and 0xFF

                    // Start of Image
                    if (b1 == 0xFF && b2 == 0xD8) {
                        frameStream.reset()
                        frameStream.write(0xFF)
                        frameStream.write(0xD8)
                        inJpegFrame = true
                        continue
                    }

                    // End of Image
                    if (inJpegFrame && b1 == 0xFF && b2 == 0xD9) {
                        frameStream.write(0xFF)
                        frameStream.write(0xD9)
                        inJpegFrame = false

                        val jpegBytes = frameStream.toByteArray()
                        if (jpegBytes.size > 1024) {
                            val bmp = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
                            if (bmp != null) {
                                framesCount++
                                if (framesCount % 30L == 0L) {
                                    onLog("Кадров MJPEG: $framesCount (${jpegBytes.size / 1024} KB)")
                                }
                                onFrameReady(bmp)
                            }
                        }
                        frameStream.reset()
                        continue
                    }

                    if (inJpegFrame) {
                        frameStream.write(b1)
                    }
                }
            } else if (read < 0) {
                // Если поток пуст, ждем немного
                try { Thread.sleep(10) } catch (_: Exception) {}
            }
        }

        try {
            connection.releaseInterface(videoInterface)
            connection.close()
        } catch (_: Exception) {}
        onLog("Поток остановлен.")
    }

    private fun initUvcStream(connection: UsbDeviceConnection, interfaceId: Int) {
        val probe = ByteArray(26)
        // 1. Читаем текущие/дефолтные параметры камеры (GET_CUR VS_PROBE_CONTROL)
        val readCur = connection.controlTransfer(0xA1, 0x81, 0x0100, interfaceId, probe, probe.size, 1000)
        if (readCur > 0) {
            onLog("UVC GET_CUR успешен ($readCur байт). Применяем Commit...")
            // 2. Отправляем их же обратно в Probe
            connection.controlTransfer(0x21, 0x01, 0x0100, interfaceId, probe, probe.size, 1000)
            // 3. Фиксируем запуск потока (SET_CUR VS_COMMIT_CONTROL)
            val commitRes = connection.controlTransfer(0x21, 0x01, 0x0200, interfaceId, probe, probe.size, 1000)
            onLog("UVC Commit статус: $commitRes")
        } else {
            onLog("UVC GET_CUR пропущен. Поток слушается напрямую.")
        }
    }
}
