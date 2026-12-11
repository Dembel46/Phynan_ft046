package com.ft046.thermal

import android.graphics.Bitmap
import android.hardware.usb.*
import android.util.Log

class UsbBulkVideoReceiver(
    private val usbManager: UsbManager,
    private val device: UsbDevice,
    private val onFrameReady: (Bitmap) -> Unit
) {
    private val TAG = "BulkVideo"

    @Volatile
    private var isRunning = false
    private var workerThread: Thread? = null

    val width = 640
    val height = 512
    // YUV422 (YUYV) размер: 640 * 512 * 2 = 655360 байт
    private val frameSize = width * height * 2

    fun start() {
        if (isRunning) return
        isRunning = true
        workerThread = Thread({ readLoop() }, "FT046-StreamReader").apply { start() }
    }

    fun stop() {
        isRunning = false
        workerThread?.interrupt()
        workerThread = null
    }

    private fun readLoop() {
        var endpoint: UsbEndpoint? = null
        var usbInterface: UsbInterface? = null

        // Поиск Bulk IN интерфейса
        for (i in 0 until device.interfaceCount) {
            val uif = device.getInterface(i)
            for (j in 0 until uif.endpointCount) {
                val ep = uif.getEndpoint(j)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK && ep.direction == UsbConstants.USB_DIR_IN) {
                    endpoint = ep
                    usbInterface = uif
                    break
                }
            }
            if (endpoint != null) break
        }

        if (endpoint == null || usbInterface == null) {
            Log.e(TAG, "Bulk IN конечная точка не найдена на устройстве: ${device.deviceName}")
            return
        }

        val connection = usbManager.openDevice(device)
        if (connection == null) {
            Log.e(TAG, "Не удалось открыть UsbDeviceConnection. Проверьте права доступа!")
            return
        }

        connection.claimInterface(usbInterface, true)

        val packetBuffer = ByteArray(16384)
        val frameBuffer = ByteArray(frameSize)
        var frameBufferIndex = 0

        val pixelArray = IntArray(width * height)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)

        Log.i(TAG, "Потоковое чтение видео запущено...")

        while (isRunning) {
            val readBytes = connection.bulkTransfer(endpoint, packetBuffer, packetBuffer.size, 1000)

            if (readBytes > 0) {
                var offset = 0
                var lengthToCopy = readBytes

                // Отсекаем 12-байтный UVC Bulk Header, если он присутствует (0x0C, 0x8C...)
                if (readBytes >= 12 && packetBuffer[0] == 0x0C.toByte()) {
                    offset = 12
                    lengthToCopy -= 12
                }

                val spaceLeft = frameSize - frameBufferIndex
                val bytesToAppend = minOf(lengthToCopy, spaceLeft)

                System.arraycopy(packetBuffer, offset, frameBuffer, frameBufferIndex, bytesToAppend)
                frameBufferIndex += bytesToAppend

                // Когда собрался полный кадр 640x512
                if (frameBufferIndex >= frameSize) {
                    // Конвертация YUYV (YUV422) в Grayscale ARGB
                    var p = 0
                    for (i in 0 until width * height) {
                        val y = frameBuffer[p].toInt() and 0xFF
                        pixelArray[i] = (0xFF shl 24) or (y shl 16) or (y shl 8) or y
                        p += 2
                    }

                    bitmap.setPixels(pixelArray, 0, width, 0, 0, width, height)
                    onFrameReady(bitmap)

                    frameBufferIndex = 0
                }
            } else if (readBytes < 0) {
                // Таймаут или ошибка чтения
                Thread.sleep(5)
            }
        }

        try {
            connection.releaseInterface(usbInterface)
            connection.close()
        } catch (_: Exception) {}
        Log.i(TAG, "Чтение видео остановлено")
    }
}
