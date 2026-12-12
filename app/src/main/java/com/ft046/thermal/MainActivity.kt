package com.ft046.thermal

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.ft046.thermal.databinding.ActivityMainBinding
import com.hoho.android.usbserial.driver.UsbSerialProber
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private val ACTION_USB_PERMISSION = "com.ft046.thermal.USB_PERMISSION"
    private val REQ_CAMERA_PERMISSION = 1001

    private lateinit var binding: ActivityMainBinding
    private lateinit var usbManager: UsbManager
    private lateinit var uartController: Ft046UartController

    private var videoReceiver: UsbBulkVideoReceiver? = null
    private var videoRecorder: VideoRecorder? = null

    private var isRecording = false
    private var currentZoom = 0
    private var currentPalette = 0

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    log("USB подключено. Повторное сканирование...")
                    scanAllDevices()
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    log("USB устройство отключено.")
                }
                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    log("Разрешение получено: $granted")
                    if (granted) scanAllDevices()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        uartController = Ft046UartController(this)

        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(usbReceiver, filter)
        }

        setupButtons()
        checkPermissions()
    }

    private fun log(msg: String) {
        runOnUiThread {
            binding.tvStatus.append("$msg\n")
            binding.logScrollView.post {
                binding.logScrollView.fullScroll(android.view.View.FOCUS_DOWN)
            }
        }
    }

    private fun checkPermissions() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            log("Запрос системного разрешения КАМЕРЫ...")
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), REQ_CAMERA_PERMISSION)
            return
        }
        scanAllDevices()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA_PERMISSION && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            scanAllDevices()
        }
    }

    private fun scanAllDevices() {
        val list = usbManager.deviceList
        log("Найдено USB устройств: ${list.size}")

        var cameraFound = false
        var uartFound = false

        for (dev in list.values) {
            val isCamera = dev.vendorId == 0x32c9 || dev.productId == 0x2004
            val hexVid = Integer.toHexString(dev.vendorId)

            if (!usbManager.hasPermission(dev)) {
                log("Запрос прав доступа для VID:0x$hexVid...")
                val intent = Intent(ACTION_USB_PERMISSION).apply { setPackage(packageName) }
                val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                } else {
                    PendingIntent.FLAG_UPDATE_CURRENT
                }
                val pi = PendingIntent.getBroadcast(this, dev.deviceId, intent, flags)
                usbManager.requestPermission(dev, pi)
                return
            }

            if (isCamera) {
                cameraFound = true
                if (videoReceiver == null) {
                    log("Старт видеопотока FT046 (VID:0x$hexVid)...")
                    videoReceiver = UsbBulkVideoReceiver(usbManager, dev, ::log) { bitmap ->
                        runOnUiThread {
                            binding.cameraView.setImageBitmap(bitmap)
                            if (isRecording) videoRecorder?.encodeFrame(bitmap)
                        }
                    }
                    videoReceiver?.start()
                }
            } else {
                // Проверяем, является ли устройство адаптером UART
                val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
                if (drivers.any { it.device.deviceId == dev.deviceId }) {
                    uartFound = true
                    if (!uartController.isConnected()) {
                        val ok = uartController.connect(dev)
                        log(if (ok) "Внешний USB-UART адаптер подключен!" else "Ошибка подключения UART")
                    }
                }
            }
        }

        if (list.size == 1 && cameraFound) {
            log("ВНИМАНИЕ: На шине обнаружена только камера. Внешний адаптер UART не виден!")
        }
    }

    private fun sendCommandToAll(cmd: Int, subCmd: Int, payload: ByteArray) {
        if (uartController.isConnected()) {
            val ok = uartController.sendCommand(cmd, subCmd, payload)
            log("UART: отправка CMD=0x${Integer.toHexString(cmd)} (статус: $ok)")
        } else {
            log("ОШИБКА: USB-UART адаптер не подключен!")
            Toast.makeText(this, "Подключите USB-UART адаптер!", Toast.LENGTH_SHORT).show()
        }
    }

    private fun setupButtons() {
        // NUC (Затвор) -> CMD=0x0003, SUB=0x00
        binding.btnNuc.setOnClickListener {
            sendCommandToAll(0x0003, 0x00, ByteArray(0))
        }

        // Зум
        binding.btnZoom.setOnClickListener {
            currentZoom = (currentZoom + 1) % 4
            sendCommandToAll(0x0004, 0x00, byteArrayOf(currentZoom.toByte()))
            binding.btnZoom.text = "Zoom: ${1 shl currentZoom}x"
        }

        // Палитра
        binding.btnPalette.setOnClickListener {
            currentPalette = (currentPalette + 1) % 6
            sendCommandToAll(0x0002, 0x00, byteArrayOf(currentPalette.toByte()))
        }

        // Копировать лог
        binding.btnCopyLog.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("FT046 Log", binding.tvStatus.text.toString())
            clipboard.setPrimaryClip(clip)
            Toast.makeText(this, "Лог скопирован!", Toast.LENGTH_SHORT).show()
        }

        // Запись видео
        binding.btnRecord.setOnClickListener {
            if (isRecording) stopRecording() else startRecording()
        }
    }

    private fun startRecording() {
        val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        val outputDir = getExternalFilesDir(null) ?: filesDir
        val videoFile = File(outputDir, "FT046_$timeStamp.mp4")

        videoRecorder = VideoRecorder(videoFile, 640, 512).apply { start() }
        isRecording = true
        binding.btnRecord.alpha = 0.5f
        log("Запись видео начата")
    }

    private fun stopRecording() {
        videoRecorder?.stop()
        videoRecorder = null
        isRecording = false
        binding.btnRecord.alpha = 1.0f
        log("Запись видео сохранена")
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterReceiver(usbReceiver)
        if (isRecording) stopRecording()
        videoReceiver?.stop()
        uartController.disconnect()
    }
}
