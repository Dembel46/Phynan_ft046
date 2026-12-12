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
                    log("Устройство подключено. Проверка...")
                    scanAndConnectAll()
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    log("Устройство отключено.")
                }
                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    log("Права получены: $granted")
                    if (granted) scanAndConnectAll()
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
        checkPermissionsAndStart()
    }

    private fun log(msg: String) {
        runOnUiThread {
            binding.tvStatus.append("$msg\n")
            binding.logScrollView.post {
                binding.logScrollView.fullScroll(android.view.View.FOCUS_DOWN)
            }
        }
    }

    private fun checkPermissionsAndStart() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            log("Запрос разрешения КАМЕРЫ...")
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), REQ_CAMERA_PERMISSION)
            return
        }
        scanAndConnectAll()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA_PERMISSION && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            scanAndConnectAll()
        }
    }

    private fun scanAndConnectAll() {
        val list = usbManager.deviceList
        log("Найдено USB устройств: ${list.size}")

        for (dev in list.values) {
            if (!usbManager.hasPermission(dev)) {
                log("Запрос доступа к VID:0x${Integer.toHexString(dev.vendorId)}...")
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

            // Камера FT046 (VID: 0x32c9)
            if (dev.vendorId == 0x32c9 || dev.productId == 0x2004) {
                if (videoReceiver == null) {
                    log("Старт видеопотока FT046...")
                    videoReceiver = UsbBulkVideoReceiver(usbManager, dev, ::log) { bitmap ->
                        runOnUiThread {
                            binding.cameraView.setImageBitmap(bitmap)
                            if (isRecording) videoRecorder?.encodeFrame(bitmap)
                        }
                    }
                    videoReceiver?.start()
                }
            } else {
                // Внешний USB-UART адаптер (CH340 / CP2102 / FTDI)
                val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
                if (drivers.any { it.device.deviceId == dev.deviceId }) {
                    if (!uartController.isConnected()) {
                        val ok = uartController.connect(dev)
                        log(if (ok) "USB-UART адаптер подключен (115200)!" else "Ошибка подключения UART")
                    }
                }
            }
        }
    }

    private fun setupButtons() {
        // NUC (Калибровка затвора)
        binding.btnNuc.setOnClickListener {
            if (uartController.isConnected()) {
                val ok = uartController.sendCommand(0x0003, 0x00, ByteArray(0))
                log(if (ok) "-> NUC отправлен на UART" else "Ошибка отправки NUC")
            } else {
                Toast.makeText(this, "Подключите USB-UART адаптер!", Toast.LENGTH_SHORT).show()
            }
        }

        // Зум
        binding.btnZoom.setOnClickListener {
            if (uartController.isConnected()) {
                currentZoom = (currentZoom + 1) % 4
                uartController.sendCommand(0x0004, 0x00, byteArrayOf(currentZoom.toByte()))
                binding.btnZoom.text = "Zoom: ${1 shl currentZoom}x"
                log("Zoom: ${1 shl currentZoom}x")
            }
        }

        // Палитра
        binding.btnPalette.setOnClickListener {
            if (uartController.isConnected()) {
                currentPalette = (currentPalette + 1) % 6
                uartController.sendCommand(0x0002, 0x00, byteArrayOf(currentPalette.toByte()))
                log("Палитра: $currentPalette")
            }
        }

        // Копировать лог
        binding.btnCopyLog.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("FT046 Log", binding.tvStatus.text.toString())
            clipboard.setPrimaryClip(clip)
            Toast.makeText(this, "Лог скопирован!", Toast.LENGTH_SHORT).show()
        }

        // Запись видео справа по центру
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
