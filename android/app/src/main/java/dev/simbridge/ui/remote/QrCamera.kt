package dev.simbridge.ui.remote

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.display.DisplayManager
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Display
import android.view.Surface
import android.view.TextureView
import dev.simbridge.remote.pairing.QrReader

/** The back camera in a [TextureView], and every QR code it sees. Android's own camera2: nothing else is needed for one code. */
class QrCamera(private val context: Context, private val onCode: (String) -> Unit) : TextureView.SurfaceTextureListener {
    private var view: TextureView? = null
    private var size: Size? = null

    fun show(view: TextureView) {
        this.view = view
        view.surfaceTextureListener = this
    }

    private fun fit() {
        val view = view ?: return
        size?.let { fit(view, it, context) }
    }

    private val thread = HandlerThread("simbridge-camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val manager = context.getSystemService(CameraManager::class.java)
    private val reader = QrReader()

    // On the camera's thread.
    private var device: CameraDevice? = null
    private var images: ImageReader? = null
    private var surface: Surface? = null
    private var closed = false

    @SuppressLint("MissingPermission") // shown only with the permission
    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        handler.post {
            if (closed || device != null) return@post
            try {
                val ids = manager.cameraIdList
                val id = ids.firstOrNull { manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK } ?: ids.firstOrNull() ?: return@post
                val sizes = manager.getCameraCharacteristics(id).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(ImageFormat.YUV_420_888)?.toList() ?: return@post
                val size = best(sizes) ?: return@post
                texture.setDefaultBufferSize(size.width, size.height)
                view?.post {
                    this.size = size
                    fit()
                }
                surface = Surface(texture)
                images = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2).apply { setOnImageAvailableListener(::look, handler) }
                manager.openCamera(id, opened, handler)
            } catch (_: CameraAccessException) {
                close()
            } catch (_: RuntimeException) {
                close() // no camera, or the permission was taken away
            }
        }
    }

    private val opened = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            if (closed) return camera.close()
            device = camera
            val outputs = listOfNotNull(surface, images?.surface)
            try {
                val ready = object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) = try {
                        val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                        outputs.forEach(request::addTarget)
                        request.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                        session.setRepeatingRequest(request.build(), null, handler)
                        Unit
                    } catch (_: CameraAccessException) {
                    } catch (_: IllegalStateException) {
                        // It was closed meanwhile.
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) = Unit
                }
                if (Build.VERSION.SDK_INT >= 28) {
                    camera.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs.map(::OutputConfiguration), { handler.post(it) }, ready))
                } else {
                    @Suppress("DEPRECATION") // the only way on Android 8
                    camera.createCaptureSession(outputs, ready, handler)
                }
            } catch (_: CameraAccessException) {
                camera.close()
            }
        }

        override fun onDisconnected(camera: CameraDevice) = camera.close()
        override fun onError(camera: CameraDevice, error: Int) = camera.close()
    }

    private fun look(source: ImageReader) {
        val image: Image = source.acquireLatestImage() ?: return
        val code = image.use {
            val plane = it.planes[0]
            val bytes = ByteArray(plane.buffer.remaining()).also(plane.buffer::get)
            reader.read(bytes, plane.rowStride, it.width, it.height)
        }
        if (code != null) onCode(code)
    }

    fun close() {
        handler.post {
            closed = true
            device?.close()
            device = null
            images?.close()
            images = null
            surface?.release()
            surface = null
            thread.quitSafely()
        }
    }

    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = fit()

    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        close()
        return true
    }

    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit

    companion object {
        /** Enough for the densest code, and little enough to look at each picture. */
        fun best(sizes: List<Size>): Size? = sizes.filter { it.width <= 1920 && it.height <= 1440 }.minByOrNull { Math.abs(it.width * it.height - 1280 * 960) } ?: sizes.minByOrNull { it.width * it.height }

        /** Fills a view with a picture that the system stretched into it, cut instead of stretched. */
        fun fit(view: TextureView, size: Size, context: Context) {
            val rotation = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).rotation
            val turned = rotation == Surface.ROTATION_0 || rotation == Surface.ROTATION_180
            val w = view.width.toFloat()
            val h = view.height.toFloat()
            if (w == 0f || h == 0f) return
            // Before it is turned: the picture always stands as the sensor gives it to an upright phone.
            val pictureW = size.height
            val pictureH = size.width
            val scale = if (turned) maxOf(w / pictureW, h / pictureH) else maxOf(w / pictureH, h / pictureW)
            val matrix = Matrix()
            matrix.setRectToRect(RectF(0f, 0f, w, h), RectF((w - pictureW * scale) / 2, (h - pictureH * scale) / 2, (w + pictureW * scale) / 2, (h + pictureH * scale) / 2), Matrix.ScaleToFit.FILL)
            when (rotation) {
                Surface.ROTATION_90 -> matrix.postRotate(-90f, w / 2, h / 2)
                Surface.ROTATION_270 -> matrix.postRotate(90f, w / 2, h / 2)
                Surface.ROTATION_180 -> matrix.postRotate(180f, w / 2, h / 2)
                else -> Unit
            }
            view.setTransform(matrix)
        }
    }
}
