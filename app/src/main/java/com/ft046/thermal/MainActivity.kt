package com.ft046.thermal
import android.view.View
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
                    log("USB подключено. Запуск...")
                    initCamera()
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    log("USB отключено.")
                    videoReceiver?.stop()
                    videoReceiver = null
                }
                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    log("Права USB: granted=$granted")
                    if (granted) initCamera()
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
            log("Запрос разрешения КАМЕРЫ...")
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), REQ_CAMERA_PERMISSION)
            return
        }
        initCamera()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA_PERMISSION && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            initCamera()
        }
    }

    private fun initCamera() {
        val list = usbManager.deviceList
        val dev = list.values.firstOrNull { it.vendorId == 13001 || it.productId == 8196 } ?: list.values.firstOrNull()

        if (dev == null) {
            log("Камера FT046 не найдена на шине.")
            return
        }

        log("Найдена камера: VID:0x${Integer.toHexString(dev.vendorId)}")

        if (usbManager.hasPermission(dev)) {
            if (videoReceiver == null) {
                log("Старт драйвера FT046 (видео + встроенный COM-порт)...")
                videoReceiver = UsbBulkVideoReceiver(usbManager, dev, ::log) { bitmap ->
                    runOnUiThread {
                        binding.cameraView.setImageBitmap(bitmap)
                        if (isRecording) videoRecorder?.encodeFrame(bitmap)
                    }
                }
                videoReceiver?.start()
            }
        } else {
            log("Запрос прав доступа...")
            val intent = Intent(ACTION_USB_PERMISSION).apply { setPackage(packageName) }
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pi = PendingIntent.getBroadcast(this, dev.deviceId, intent, flags)
            usbManager.requestPermission(dev, pi)
        }
    }

    private fun setupButtons() {
        // NUC (Калибровка шторки) -> CMD=0x0003, SUB=0x00
        binding.btnNuc.setOnClickListener {
            videoReceiver?.sendCommand(0x0003, 0x00, ByteArray(0))
        }

        // Зум -> CMD=0x0004
        binding.btnZoom.setOnClickListener {
            currentZoom = (currentZoom + 1) % 4
            videoReceiver?.sendCommand(0x0004, 0x00, byteArrayOf(currentZoom.toByte()))
            binding.btnZoom.text = "Zoom: ${1 shl currentZoom}x"
        }

        // Палитра -> CMD=0x0002
        binding.btnPalette.setOnClickListener {
            currentPalette = (currentPalette + 1) % 6
            videoReceiver?.sendCommand(0x0002, 0x00, byteArrayOf(currentPalette.toByte()))
        }

        // Тест связи (Запрос версии ПО камеры) -> CMD=0x0000, SUB=0x00
        binding.btnPing.setOnClickListener {
            log("-> Запрос версии ПО камеры...")
            videoReceiver?.sendCommand(0x0000, 0x00, ByteArray(0))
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
    }
}
