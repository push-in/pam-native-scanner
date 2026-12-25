package dev.pam.scanner

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.view.OrientationEventListener
import android.view.Surface
import android.view.View
import android.widget.FrameLayout
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.google.android.gms.common.moduleinstall.ModuleInstall
import com.google.android.gms.common.moduleinstall.ModuleInstallRequest
import com.google.mlkit.common.MlKitException
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import dev.pam.nativeapp.protocol.WireMap
import dev.pam.nativeapp.protocol.WireValue
import dev.pam.nativeapp.views.NativeViewFactory
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

@ExperimentalGetImage
class ScannerViewFactory(@Suppress("UNUSED_PARAMETER") context: Context) : NativeViewFactory {
    override fun create(context: Context, emit: (ByteArray) -> Unit): View = ScannerHost(context).apply { emitter = emit }
    override fun update(view: View, properties: Map<String, WireValue>) { (view as ScannerHost).update(properties) }
    override fun release(view: View) { (view as ScannerHost).release() }
}

@ExperimentalGetImage
private class ScannerHost(context: Context) : FrameLayout(context) {
    var emitter: ((ByteArray) -> Unit)? = null
    private val previewView=PreviewView(context);private val executor=Executors.newSingleThreadExecutor();private val processing=AtomicBoolean(false)
    private var provider:ProcessCameraProvider?=null;private var camera:Camera?=null;private var scanner:BarcodeScanner=BarcodeScanning.getClient(options("1"));private var facing=1L;private var torch=false;private var duplicateMillis=1500L;private var formatSpec="1";private val seen=RecentScans()
    @Volatile private var released = false
    @Volatile private var enabled = true
    @Volatile private var bindingGeneration = 0
    private var boundPreview: Preview? = null
    private var boundAnalysis: ImageAnalysis? = null

    // The Activity handles rotation in place, so the analysis use case outlives
    // it and follows the rotation itself while this view is in a window: a turn
    // of the display, and the device's for a locked orientation
    // (AnalysisRotationSource). ML Kit then gets frames with the rotation of
    // now, not of bind time.
    private var rotationSource = AnalysisRotationSource(Surface.ROTATION_0)
    private val targetRotation get() = rotationSource.target
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit

        override fun onDisplayRemoved(displayId: Int) = Unit

        override fun onDisplayChanged(displayId: Int) {
            if (display?.displayId == displayId) followDisplay()
        }
    }
    private val orientationListener = object : OrientationEventListener(context) {
        override fun onOrientationChanged(orientation: Int) {
            if (orientation != ORIENTATION_UNKNOWN && rotationSource.onDevice(orientation)) followRotation()
        }
    }

    init{addView(previewView,LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.MATCH_PARENT));requestModule();post{bind()}}

    /**
     * The unbundled model normally arrives with the Play install; a sideloaded
     * app or a cleared Play cache asks for it now. Frames analysed meanwhile
     * fail with UNAVAILABLE and are skipped quietly.
     */
    private fun requestModule() {
        runCatching {
            ModuleInstall.getClient(context).installModules(
                ModuleInstallRequest.newBuilder().addApi(scanner).build(),
            )
        }
    }
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        rotationSource = AnalysisRotationSource(display?.rotation ?: Surface.ROTATION_0)
        followRotation()
        context.getSystemService(DisplayManager::class.java)?.registerDisplayListener(displayListener, handler)
        if (orientationListener.canDetectOrientation()) orientationListener.enable()
    }

    // PAM's Activity handles a rotation in place: every view gets the new
    // configuration, and the view's display reports the new rotation then,
    // since it reads the Activity's configuration. The display listener runs
    // before that, with the old rotation, on Android 13 and later. A
    // 180-degree turn changes only the window configuration: the Activity gets
    // no onConfigurationChanged, but its views do (ViewRootImpl compares the
    // whole configuration), so it moves the target here too
    // (push-in/pam-team#410, the instrumentation's rotation contract).
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        followDisplay()
    }

    override fun onDetachedFromWindow() {
        orientationListener.disable()
        context.getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(displayListener)
        super.onDetachedFromWindow()
    }

    private fun followDisplay() {
        val rotation = display?.rotation ?: return
        if (rotationSource.onDisplay(rotation)) followRotation()
    }

    private fun followRotation() {
        boundAnalysis?.targetRotation = targetRotation
    }

    fun update(values: Map<String, WireValue>) {
        if (released) return
        val nextFacing = values.integer("facing", 1)
        val nextFormats = values.text("formats", "1")
        val nextEnabled = values.flag("enabled", true)
        val rebind = nextFacing != facing || nextFormats != formatSpec || nextEnabled != enabled
        facing = nextFacing
        torch = values.flag("torch", false)
        enabled = nextEnabled
        duplicateMillis = values.integer("duplicateIntervalMillis", 1500).coerceIn(0, 60_000)
        if (nextFormats != formatSpec) {
            formatSpec = nextFormats
            scanner.close()
            scanner = BarcodeScanning.getClient(options(formatSpec))
        }
        if (!enabled) {
            ++bindingGeneration
            unbindCamera()
        } else if (rebind) {
            bind()
        }
        camera?.cameraControl?.enableTorch(torch)
    }
    private fun bind() {
        if (released || !enabled) return
        val generation = ++bindingGeneration
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            send(mapOf("event" to WireValue.Integer(2), "message" to WireValue.Text("Camera permission is required")))
            return
        }
        val owner = context as? LifecycleOwner ?: run {
            send(mapOf("event" to WireValue.Integer(3), "message" to WireValue.Text("Scanner host has no lifecycle")))
            return
        }
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            if (!released && enabled && generation == bindingGeneration) {
                runCatching {
                    val cameraProvider = future.get()
                    provider = cameraProvider
                    unbindCamera()
                    val preview = Preview.Builder().build().also {
                        it.surfaceProvider = previewView.surfaceProvider
                    }
                    val analysis = ImageAnalysis.Builder()
                        .setTargetRotation(targetRotation)
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build().also { it.setAnalyzer(executor, ::analyze) }
                    val selector = if (facing == 2L) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
                    boundPreview = preview
                    boundAnalysis = analysis
                    camera = cameraProvider.bindToLifecycle(owner, selector, preview, analysis)
                    camera?.cameraControl?.enableTorch(torch)
                }.onFailure {
                    send(mapOf("event" to WireValue.Integer(3), "message" to WireValue.Text(it.message.orEmpty())))
                }
            }
        }, ContextCompat.getMainExecutor(context))
    }
    @ExperimentalGetImage
    private fun analyze(proxy: androidx.camera.core.ImageProxy) {
        if (released || !enabled || !processing.compareAndSet(false, true)) {
            proxy.close()
            return
        }
        val generation = bindingGeneration
        val image = proxy.image
        if (image == null) {
            processing.set(false)
            proxy.close()
            return
        }
        try {
            scanner.process(InputImage.fromMediaImage(image, proxy.imageInfo.rotationDegrees))
                .addOnSuccessListener { barcodes ->
                    if (released || !enabled || generation != bindingGeneration) return@addOnSuccessListener
                    val now = android.os.SystemClock.elapsedRealtime()
                    barcodes.forEach { barcode ->
                        val value = barcode.rawValue.orEmpty()
                        if (seen.accept(value, now, duplicateMillis)) {
                            send(mapOf(
                                "event" to WireValue.Integer(1),
                                "value" to WireValue.Text(value),
                                "format" to WireValue.Integer(format(barcode.format)),
                                "valueKind" to WireValue.Integer(valueKind(barcode.valueType)),
                            ), generation)
                        }
                    }
                }
                .addOnFailureListener {
                    // Model still installing: the next frames retry, PHP hears nothing.
                    if ((it as? MlKitException)?.errorCode == MlKitException.UNAVAILABLE) return@addOnFailureListener
                    send(mapOf("event" to WireValue.Integer(3), "message" to WireValue.Text(it.message.orEmpty())), generation)
                }
                .addOnCompleteListener {
                    processing.set(false)
                    proxy.close()
                }
        } catch (error: Exception) {
            processing.set(false)
            proxy.close()
            send(mapOf("event" to WireValue.Integer(3), "message" to WireValue.Text(error.message.orEmpty())), generation)
        }
    }
    private fun options(spec:String):BarcodeScannerOptions{val formats=spec.split(',').mapNotNull{it.toIntOrNull()?.let(::nativeFormat)}.distinct();val builder=BarcodeScannerOptions.Builder();if(formats.isNotEmpty())builder.setBarcodeFormats(formats.first(),*formats.drop(1).toIntArray());return builder.build()}
    private fun nativeFormat(value:Int)=when(value){1->Barcode.FORMAT_QR_CODE;2->Barcode.FORMAT_AZTEC;3->Barcode.FORMAT_DATA_MATRIX;4->Barcode.FORMAT_PDF417;5->Barcode.FORMAT_CODE_128;6->Barcode.FORMAT_CODE_39;7->Barcode.FORMAT_CODE_93;8->Barcode.FORMAT_CODABAR;9->Barcode.FORMAT_EAN_13;10->Barcode.FORMAT_EAN_8;11->Barcode.FORMAT_ITF;12->Barcode.FORMAT_UPC_A;13->Barcode.FORMAT_UPC_E;else->Barcode.FORMAT_QR_CODE}
    private fun format(value:Int)=when(value){Barcode.FORMAT_QR_CODE->1L;Barcode.FORMAT_AZTEC->2;Barcode.FORMAT_DATA_MATRIX->3;Barcode.FORMAT_PDF417->4;Barcode.FORMAT_CODE_128->5;Barcode.FORMAT_CODE_39->6;Barcode.FORMAT_CODE_93->7;Barcode.FORMAT_CODABAR->8;Barcode.FORMAT_EAN_13->9;Barcode.FORMAT_EAN_8->10;Barcode.FORMAT_ITF->11;Barcode.FORMAT_UPC_A->12;Barcode.FORMAT_UPC_E->13;else->14}
    private fun valueKind(value:Int)=when(value){Barcode.TYPE_TEXT->2L;Barcode.TYPE_URL->3;Barcode.TYPE_EMAIL->4;Barcode.TYPE_PHONE->5;Barcode.TYPE_SMS->6;Barcode.TYPE_WIFI->7;Barcode.TYPE_CONTACT_INFO->8;Barcode.TYPE_CALENDAR_EVENT->9;Barcode.TYPE_GEO->10;Barcode.TYPE_DRIVER_LICENSE->11;Barcode.TYPE_ISBN->12;Barcode.TYPE_PRODUCT->13;else->1}
    private fun send(values: Map<String, WireValue>, generation: Int = bindingGeneration) = post {
        if (!released && enabled && generation == bindingGeneration) emitter?.invoke(WireMap.encode(values))
    }
    private fun unbindCamera() {
        boundAnalysis?.clearAnalyzer()
        val owned = listOfNotNull(boundPreview, boundAnalysis)
        if (owned.isNotEmpty()) provider?.unbind(*owned.toTypedArray())
        boundPreview = null
        boundAnalysis = null
        camera = null
    }

    fun release() {
        if (released) return
        released = true
        ++bindingGeneration
        emitter = null
        unbindCamera()
        provider = null
        camera = null
        scanner.close()
        executor.shutdownNow()
        seen.clear()
    }
    private fun Map<String,WireValue>.text(key:String,fallback:String)=(get(key)as?WireValue.Text)?.value?:fallback
    private fun Map<String,WireValue>.integer(key:String,fallback:Long)=(get(key)as?WireValue.Integer)?.value?:fallback
    private fun Map<String,WireValue>.flag(key:String,fallback:Boolean)=(get(key)as?WireValue.Flag)?.value?:fallback
}
