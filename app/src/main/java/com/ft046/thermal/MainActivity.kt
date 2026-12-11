package com.ft046.thermal

import android.content.Context
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.ft046.thermal.databinding.ActivityMainBinding
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var uartController: Ft046UartController
    private var videoReceiver: UsbBulkVideoReceiver? = null
    private var videoRecorder: VideoRecorder? = null

    private var isRecording = false
    private var currentZoom = 0
    private var currentPalette = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        uartController = Ft046UartController(this)

        setupListeners()
        detectAndStartCamera()
    }

    private fun setupListeners() {
        binding.btnConnectUart.setOnClickListener {
            val connected = uartController.connect()
            val msg = if (connected) "UART подключен" else "UART не найден или ошибка"
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }

        binding.btnNuc.setOnClickListener {
            uartController.triggerShutter()
            Toast.makeText(this, "NUC выполнен", Toast.LENGTH_SHORT).show()
        }

        binding.btnZoom.setOnClickListener {
            currentZoom = (currentZoom + 1) % 3
            uartController.setZoom(currentZoom)
            binding.btnZoom.text = "Zoom: ${1 shl currentZoom}x"
        }

        binding.btnPalette.setOnClickListener {
            currentPalette = (currentPalette + 1) % 4
            uartController.setPaletteMode(currentPalette)
        }

        binding.btnRecord.setOnClickListener {
            if (isRecording) {
                stopRecording()
            } else {
                startRecording()
            }
        }
    }

    private fun detectAndStartCamera() {
        val usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        val deviceList = usbManager.deviceList

        for (device in deviceList.values) {
            videoReceiver = UsbBulkVideoReceiver(usbManager, device) { bitmap ->
                runOnUiThread {
                    binding.cameraView.setImageBitmap(bitmap)
                    if (isRecording) {
                        videoRecorder?.encodeFrame(bitmap)
                    }
                }
            }
            videoReceiver?.start()
            break
        }
    }

    private fun startRecording() {
        val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        val outputDir = getExternalFilesDir(null) ?: filesDir
        val videoFile = File(outputDir, "FT046_$timeStamp.mp4")

        videoRecorder = VideoRecorder(videoFile, 640, 512).apply {
            start()
        }
        isRecording = true
        binding.btnRecord.alpha = 0.5f
        Toast.makeText(this, "Запись: ${videoFile.name}", Toast.LENGTH_SHORT).show()
    }

    private fun stopRecording() {
        videoRecorder?.stop()
        videoRecorder = null
        isRecording = false
        binding.btnRecord.alpha = 1.0f
        Toast.makeText(this, "Запись завершена", Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isRecording) stopRecording()
        videoReceiver?.stop()
        uartController.disconnect()
    }
}
