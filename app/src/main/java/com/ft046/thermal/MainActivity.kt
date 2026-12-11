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
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.ft046.thermal.databinding.ActivityMainBinding
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private val ACTION_USB_PERMISSION = "com.ft046.thermal.USB_PERMISSION"
    private val REQ_CAMERA_PERMISSION = 1001

    private lateinit var binding: ActivityMainBinding
    private lateinit var usbManager: UsbManager

    private var videoReceiver: UsbBulkVideoReceiver? = null
    private var videoRecorder: VideoRecorder? = null

    private var isRecording = false
    private var currentZoom = 0
    private var currentPalette = 0

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    log("USB подключено. Проверка...")
                    checkPermissionsAndInit()
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    log("USB отключено.")
                    videoReceiver?.stop()
                    videoReceiver = null
                }
                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    log("Ответ на запрос USB-прав: granted=$granted")
                    if (granted) {
                        checkPermissionsAndInit()
                    } else {
                        log("ОШИБКА: Пользователь отклонил доступ к USB-устройству")
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager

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
        checkPermissionsAndInit()
    }

    private fun log(msg: String) {
        runOnUiThread {
            binding.tvStatus.append("$msg\n")
            binding.logScrollView.post {
                binding.logScrollView.fullScroll(View.FOCUS_DOWN)
            }
        }
    }

    // 1. Проверяем системное разрешение на камеру (требование Android 10+)
    private fun checkPermissionsAndInit() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            log("Запрос системного разрешения КАМЕРЫ...")
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), REQ_CAMERA_PERMISSION)
            return
        }
        // Если системное разрешение есть — запускаем USB-хост
        initUsbDevice()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA_PERMISSION) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                log("Разрешение КАМЕРЫ получено! Проверка USB...")
                initUsbDevice()
            } else {
                log("ОШИБКА: Без разрешения КАМЕРЫ Android блокирует USB-видеопоток!")
                Toast.makeText(this, "Необходимо разрешение на камеру!", Toast.LENGTH_LONG).show()
            }
        }
    }

    // 2. Инициализация USB-устройства после снятия системной блокировки
    private fun initUsbDevice() {
        val list = usbManager.deviceList
        val dev = list.values.firstOrNull { it.vendorId == 13001 || it.productId == 8196 } ?: list.values.firstOrNull()

        if (dev == null) {
            log("Камера FT046 не найдена. Подключите кабель.")
            return
        }

        log("Найдена камера: VID:0x${Integer.toHexString(dev.vendorId)} (${dev.deviceName})")

        if (usbManager.hasPermission(dev)) {
            log("USB-доступ подтвержден! Старт драйвера...")
            startDriver(dev)
        } else {
            log("Запрос доступа к USB-устройству...")
            val intent = Intent(ACTION_USB_PERMISSION).apply { setPackage(packageName) }
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pi = PendingIntent.getBroadcast(this, 0, intent, flags)
            usbManager.requestPermission(dev, pi)
        }
    }

    private fun startDriver(device: UsbDevice) {
        videoReceiver?.stop()
        videoReceiver = UsbBulkVideoReceiver(usbManager, device, ::log) { bitmap ->
            runOnUiThread {
                binding.cameraView.setImageBitmap(bitmap)
                if (isRecording) {
                    videoRecorder?.encodeFrame(bitmap)
                }
            }
        }
        videoReceiver?.start()
    }

    private fun setupButtons() {
        // NUC (Затвор) -> CMD=0x0003, SUB=0x00
        binding.btnNuc.setOnClickListener {
            videoReceiver?.sendCommand(0x0003, 0x00, ByteArray(0))
        }

        // Циклический зум 1x -> 2x -> 4x -> 8x
        binding.btnZoom.setOnClickListener {
            currentZoom = (currentZoom + 1) % 4
            videoReceiver?.sendCommand(0x0004, 0x00, byteArrayOf(currentZoom.toByte()))
            binding.btnZoom.text = "Zoom: ${1 shl currentZoom}x"
        }

        // Палитра (0..5) -> CMD=0x0002, SUB=0x00
        binding.btnPalette.setOnClickListener {
            currentPalette = (currentPalette + 1) % 6
            videoReceiver?.sendCommand(0x0002, 0x00, byteArrayOf(currentPalette.toByte()))
            log("Палитра: $currentPalette")
        }

        // Свернуть / Развернуть лог
        binding.btnToggleLog.setOnClickListener {
            if (binding.logScrollView.visibility == View.VISIBLE) {
                binding.logScrollView.visibility = View.GONE
                binding.btnToggleLog.text = "Лог ▼"
            } else {
                binding.logScrollView.visibility = View.VISIBLE
                binding.btnToggleLog.text = "Лог ▲"
            }
        }

        // Копировать лог
        binding.btnCopyLog.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("FT046 Log", binding.tvStatus.text.toString())
            clipboard.setPrimaryClip(clip)
            Toast.makeText(this, "Лог скопирован!", Toast.LENGTH_SHORT).show()
        }

        // Кнопка записи видео справа по центру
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
    }
}
