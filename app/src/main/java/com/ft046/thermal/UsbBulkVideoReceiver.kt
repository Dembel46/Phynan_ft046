package com.ft046.thermal

import android.graphics.Bitmap
import android.hardware.usb.*
import android.util.Log

class UsbBulkVideoReceiver(
    private val usbManager: UsbManager,
    private val device: UsbDevice,
    private val onLog: (String) -> Unit,
    private val onFrameReady: (Bitmap) -> Unit
) {
    private val TAG = "BulkVideo"

    @Volatile
    private var isRunning = false
    private var workerThread: Thread? = null

    val width = 640
    val height = 512
    private val frameSize = width * height * 2 // YUV422

    fun start() {
        if (isRunning) return
        isRunning = true
        workerThread = Thread({ runLoop() }, "FT046-StreamReader").apply { start() }
    }

    fun stop() {
        isRunning = false
        workerThread?.interrupt()
        workerThread = null
    }

    private fun runLoop() {
        var videoInterface: UsbInterface? = null
        var bulkEndpoint: UsbEndpoint? = null

        // Поиск интерфейса с Bulk IN эндпоинтом
        for (i in 0 until device.interfaceCount) {
            val uif = device.getInterface(i)
            for (j in 0 until uif.endpointCount) {
                val ep = uif.getEndpoint(j)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK && ep.direction == UsbConstants.USB_DIR_IN) {
                    bulkEndpoint = ep
                    videoInterface = uif
                    break
                }
            }
            if (bulkEndpoint != null) break
        }

        if (bulkEndpoint == null || videoInterface == null) {
            onLog("ОШИБКА: Bulk IN эндпоинт не найден")
            return
        }

        val connection = usbManager.openDevice(device)
        if (connection == null) {
            onLog("ОШИБКА: openDevice вернул null (нет прав?)")
            return
        }

        if (!connection.claimInterface(videoInterface, true)) {
            onLog("ОШИБКА: Не удалось захватить интерфейс камеры")
            connection.close()
            return
        }

        onLog("Интерфейс камеры захвачен. Инициализация UVC...")

        // Активация передачи UVC (SET_CUR Probe/Commit)
        sendUvcProbeCommit(connection, videoInterface.id)

        val packetBuffer = ByteArray(16384)
        val frameBuffer = ByteArray(frameSize)
        var frameBufferIndex = 0

        val pixelArray = IntArray(width * height)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)

        onLog("Чтение потока начато...")

        var frameCounter = 0L

        while (isRunning) {
            val bytesRead = connection.bulkTransfer(bulkEndpoint, packetBuffer, packetBuffer.size, 1000)

            if (bytesRead > 0) {
                var offset = 0
                var payloadLength = bytesRead

                // Удаление 12-байтного заголовка пакета UVC, если присутствует
                if (bytesRead >= 12 && packetBuffer[0] == 0x0C.toByte()) {
                    offset = 12
                    payloadLength -= 12
                }

                val spaceLeft = frameSize - frameBufferIndex
                val toCopy = minOf(payloadLength, spaceLeft)

                System.arraycopy(packetBuffer, offset, frameBuffer, frameBufferIndex, toCopy)
                frameBufferIndex += toCopy

                if (frameBufferIndex >= frameSize) {
                    frameCounter++
                    if (frameCounter % 30L == 0L) {
                        onLog("Кадров получено: $frameCounter")
                    }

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
            } else if (bytesRead < 0) {
                Thread.sleep(10)
            }
        }

        try {
            connection.releaseInterface(videoInterface)
            connection.close()
        } catch (_: Exception) {}
        onLog("Поток остановлен")
    }

    private fun sendUvcProbeCommit(connection: UsbDeviceConnection, interfaceId: Int) {
        // Стандартный блок UVC Probe/Commit (26 байт)
        val uvcProbeData = ByteArray(26)
        uvcProbeData[0] = 0x01 // bmHint
        uvcProbeData[2] = 0x01 // bFormatIndex
        uvcProbeData[3] = 0x01 // bFrameIndex
        // Frame Interval: 50 fps = 200000 (0x00030D40)
        uvcProbeData[4] = 0x40.toByte()
        uvcProbeData[5] = 0x0D.toByte()
        uvcProbeData[6] = 0x03.toByte()
        uvcProbeData[7] = 0x00.toByte()

        // SET_CUR VS_PROBE_CONTROL
        connection.controlTransfer(0x21, 0x01, 0x0100, interfaceId, uvcProbeData, uvcProbeData.size, 1000)
        // SET_CUR VS_COMMIT_CONTROL
        connection.controlTransfer(0x21, 0x01, 0x0200, interfaceId, uvcProbeData, uvcProbeData.size, 1000)
    }
}
