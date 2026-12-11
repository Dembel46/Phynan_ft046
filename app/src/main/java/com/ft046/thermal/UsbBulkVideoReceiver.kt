package com.ft046.thermal

import android.graphics.Bitmap
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager

class UsbBulkVideoReceiver(
    private val usbManager: UsbManager,
    private val device: UsbDevice,
    private val onFrameReady: (Bitmap) -> Unit
) {
    @Volatile
    private var isRunning = false
    private var thread: Thread? = null

    val width = 640
    val height = 512
    private val frameSize = width * height * 2 // YUV422

    fun start() {
        if (isRunning) return
        isRunning = true
        thread = Thread { runReader() }.apply { start() }
    }

    fun stop() {
        isRunning = false
        thread?.interrupt()
        thread = null
    }

    private fun runReader() {
        var endpoint: UsbEndpoint? = null
        var usbInterface: UsbInterface? = null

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

        if (endpoint == null || usbInterface == null) return

        val connection = usbManager.openDevice(device) ?: return
        connection.claimInterface(usbInterface, true)

        val rawBuffer = ByteArray(frameSize)
        val pixelArray = IntArray(width * height)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)

        while (isRunning) {
            var bytesReadTotal = 0
            while (bytesReadTotal < frameSize && isRunning) {
                val read = connection.bulkTransfer(
                    endpoint,
                    rawBuffer,
                    bytesReadTotal,
                    frameSize - bytesReadTotal,
                    500
                )
                if (read > 0) {
                    bytesReadTotal += read
                } else if (read < 0) {
                    break
                }
            }

            if (bytesReadTotal == frameSize) {
                // Преобразование YUV (Y) в градации серого ARGB
                for (i in 0 until width * height) {
                    val y = rawBuffer[i * 2].toInt() and 0xFF
                    pixelArray[i] = (0xFF shl 24) or (y shl 16) or (y shl 8) or y
                }
                bitmap.setPixels(pixelArray, 0, width, 0, 0, width, height)
                onFrameReady(bitmap)
            }
        }

        connection.releaseInterface(usbInterface)
        connection.close()
    }
}
