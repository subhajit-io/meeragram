@file:Suppress("DEPRECATION")

package com.meeragram.app

import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.hardware.Camera
import android.os.Bundle
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Zero-bloat offline QR scanner using android.hardware.Camera + ZXing core.
 * Returns RESULT_OK with "qr_raw" when a meeragram://pair?... QR code is detected.
 */
class QrScannerActivity : AppCompatActivity(), SurfaceHolder.Callback, Camera.PreviewCallback {
    private var camera: Camera? = null
    private lateinit var surfaceView: SurfaceView
    private val found = AtomicBoolean(false)
    private val reader = MultiFormatReader().apply {
        setHints(mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE)))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        surfaceView = SurfaceView(this)
        surfaceView.holder.addCallback(this)
        root.addView(surfaceView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))

        val frameSize = (resources.displayMetrics.density * 240).toInt()
        val reticle = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                setStroke((resources.displayMetrics.density * 3).toInt(), Color.parseColor("#0A84FF"))
                cornerRadius = resources.displayMetrics.density * 16
            }
        }
        root.addView(reticle, FrameLayout.LayoutParams(frameSize, frameSize, Gravity.CENTER))

        val titleTv = TextView(this).apply {
            text = "Scan friend's meeragram QR code\n(100% offline)"
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(32, 80, 32, 24)
        }
        root.addView(titleTv, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP
        ))

        val cancelBtn = Button(this).apply {
            text = "Cancel"
            setOnClickListener {
                setResult(RESULT_CANCELED)
                finish()
            }
        }
        root.addView(cancelBtn, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        ).apply { bottomMargin = (resources.displayMetrics.density * 36).toInt() })

        setContentView(root)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        try {
            val cam = Camera.open()
            camera = cam
            cam.setDisplayOrientation(90)
            val params = cam.parameters
            val modes = params.supportedFocusModes
            if (modes != null && modes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)) {
                params.focusMode = Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE
                cam.parameters = params
            }
            cam.setPreviewDisplay(holder)
            cam.setPreviewCallback(this)
            cam.startPreview()
        } catch (_: Exception) {
            setResult(RESULT_CANCELED)
            finish()
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        releaseCamera()
    }

    override fun onPreviewFrame(data: ByteArray?, cam: Camera?) {
        if (data == null || cam == null || found.get()) return
        val size = try { cam.parameters.previewSize } catch (_: Exception) { return }
        val w = size.width
        val h = size.height
        val source = PlanarYUVLuminanceSource(data, w, h, 0, 0, w, h, false)
        val bitmap = BinaryBitmap(HybridBinarizer(source))
        try {
            val result = reader.decodeWithState(bitmap)
            val text = result?.text?.trim() ?: return
            if (text.startsWith("meeragram://pair") && found.compareAndSet(false, true)) {
                runOnUiThread {
                    setResult(RESULT_OK, Intent().putExtra("qr_raw", text))
                    finish()
                }
            }
        } catch (_: Exception) {
            // No QR code in this frame
        } finally {
            reader.reset()
        }
    }

    private fun releaseCamera() {
        camera?.let {
            try {
                it.setPreviewCallback(null)
                it.stopPreview()
                it.release()
            } catch (_: Exception) {}
        }
        camera = null
    }

    override fun onDestroy() {
        releaseCamera()
        super.onDestroy()
    }
}
