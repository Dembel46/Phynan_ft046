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
import android.view.SurfaceHolder
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.ft046.thermal.databinding.ActivityMainBinding
import com.serenegiant.usb.USBMonitor
import com.serenegiant.usb.UVCCamera
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private val REQ_CAMERA_PERMISSION = 1001

    private lateinit var binding: ActivityMainBinding
    private lateinit var usbManager: UsbManager

    // Нативный монитор UVC-камеры
    private var usbMonitor: USBMonitor? = null
    private var uvcCamera: UVCCamera? = null

    // Драйвер команд и телеметрии FT046
    private var cmdDriver: UsbBulkVideoReceiver? = null

    private var currentZoom = 0
    private var currentPalette = 0
    private var isRecording = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager

        setupButtons()
        setupUvcMonitor()
        checkPermissions()
    }

    private fun log(msg: String) {
        runOnUiThread {
            binding.tvStatus.append("$msg\n")
            binding.logScrollView.post {
                binding.logScrollView.fullScroll(View.FOCUS_DOWN)
            }
        }
    }

    private fun checkPermissions() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            log("Запрос системного разрешения КАМЕРЫ...")
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), REQ_CAMERA_PERMISSION)
            return
        }
        usbMonitor?.register()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA_PERMISSION && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            usbMonitor?.register()
        }
    }

    private fun setupUvcMonitor() {
        usbMonitor = USBMonitor(this, object : USBMonitor.OnDeviceConnectListener {
            override fun onAttach(device: UsbDevice?) {
                device?.let {
                    log("USB обнаружено: VID:0x${Integer.toHexString(it.vendorId)} PID:0x${Integer.toHexString(it.productId)}")
                    if (it.vendorId == 13001 || it.productId == 8196) {
                        log("Запрос доступа к UVC-видеотракту FT046...")
                        usbMonitor?.requestPermission(it)
                    }
                }
            }

            override fun onDettach(device: UsbDevice?) {
                log("USB отключено.")
                stopUvcCamera()
                cmdDriver?.stop()
                cmdDriver = null
            }

            override fun onConnect(device: UsbDevice?, ctrlBlock: USBMonitor.UsbControlBlock?, createNew: Boolean) {
                if (device == null || ctrlBlock == null) return
                log("UVC-соединение подтверждено! Запуск нативного потока 640x512...")

                // 1. Запуск командного контроллера FT046
                if (cmdDriver == null) {
                    cmdDriver = UsbBulkVideoReceiver(usbManager, device, ::log)
                    cmdDriver?.start()
                }

                // 2. Старт нативной камеры через аппаратный дескриптор V4L2
                startUvcCamera(ctrlBlock)
            }

            override fun onDisconnect(device: UsbDevice?, ctrlBlock: USBMonitor.UsbControlBlock?) {
                log("UVC видео отключено.")
                stopUvcCamera()
            }

            override fun onCancel(device: UsbDevice?) {
                log("Пользователь отклонил запрос UVC.")
            }
        })

        binding.cameraSurfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                uvcCamera?.setPreviewDisplay(holder)
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                uvcCamera?.stopPreview()
            }
        })
    }

    private fun startUvcCamera(ctrlBlock: USBMonitor.UsbControlBlock) {
        try {
            val camera = UVCCamera()
            camera.open(ctrlBlock)
            log("Нативное UVC ядро открыто. Согласование 640x512...")

            // Задаем параметры FT046: 640x512, 1-30 FPS, YUV/MJPEG
            try {
                camera.setPreviewSize(640, 512, UVCCamera.FRAME_FORMAT_YUYV)
                log("Режим: YUV422 (640x512)")
            } catch (_: Exception) {
                camera.setPreviewSize(640, 512, UVCCamera.FRAME_FORMAT_MJPEG)
                log("Режим: MJPEG (640x512)")
            }

            camera.setPreviewDisplay(binding.cameraSurfaceView.holder)
            camera.startPreview()
            uvcCamera = camera

            log("🎉 УСПЕХ! Видеопоток FT046 запущен на экране!")
        } catch (e: Exception) {
            log("Ошибка старта UVC: ${e.message}")
        }
    }

    private fun stopUvcCamera() {
        try {
            uvcCamera?.stopPreview()
            uvcCamera?.destroy()
            uvcCamera = null
        } catch (_: Exception) {}
    }

    private fun setupButtons() {
        binding.btnNuc.setOnClickListener {
            log("-> Клик: NUC (Калибровка)")
            Toast.makeText(this, "NUC калибровка", Toast.LENGTH_SHORT).show()
            cmdDriver?.triggerShutter()
        }

        binding.btnZoom.setOnClickListener {
            currentZoom = (currentZoom + 1) % 4
            binding.btnZoom.text = "Zoom: ${1 shl currentZoom}x"
            log("-> Клик: Зум ${1 shl currentZoom}x")
            cmdDriver?.setZoom(currentZoom)
        }

        binding.btnPalette.setOnClickListener {
            currentPalette = (currentPalette + 1) % 6
            log("-> Клик: Палитра $currentPalette")
            cmdDriver?.setPalette(currentPalette)
        }

        binding.btnPing.setOnClickListener {
            log("-> Клик: Запрос версии")
            cmdDriver?.requestVersion()
        }

        binding.btnToggleLog.setOnClickListener {
            if (binding.logScrollView.visibility == View.VISIBLE) {
                binding.logScrollView.visibility = View.GONE
                binding.btnToggleLog.text = "Лог ▼"
            } else {
                binding.logScrollView.visibility = View.VISIBLE
                binding.btnToggleLog.text = "Лог ▲"
            }
        }

        binding.btnCopyLog.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("FT046 Log", binding.tvStatus.text.toString())
            clipboard.setPrimaryClip(clip)
            Toast.makeText(this, "Лог скопирован!", Toast.LENGTH_SHORT).show()
        }

        binding.btnRecord.setOnClickListener {
            isRecording = !isRecording
            binding.btnRecord.alpha = if (isRecording) 0.5f else 1.0f
            Toast.makeText(this, if (isRecording) "Запись начата" else "Запись остановлена", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onStart() {
        super.onStart()
        usbMonitor?.register()
    }

    override fun onStop() {
        super.onStop()
        usbMonitor?.unregister()
    }

    override fun onDestroy() {
        super.onDestroy()
        stopUvcCamera()
        cmdDriver?.stop()
        usbMonitor?.destroy()
    }
}
