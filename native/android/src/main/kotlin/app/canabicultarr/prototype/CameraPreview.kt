package app.canabicultarr.prototype

import androidx.activity.compose.LocalActivity
import androidx.camera.core.ImageProxy
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.viewinterop.AndroidView
import androidx.fragment.app.FragmentActivity
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

@Composable
internal fun <T : Any> CameraPreview(
    analyze: (ImageProxy) -> T?, onResult: (T?) -> Unit,
) {
    val activity = LocalActivity.current as FragmentActivity
    val camera = remember { LifecycleCameraController(activity) }
    val result by rememberUpdatedState(onResult)
    AndroidView(
        factory = {
            PreviewView(it).apply {
                // TextureView keeps the preview clipped inside a scrolling Compose screen.
                implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                controller = camera
            }
        },
        modifier = Modifier.fillMaxWidth().aspectRatio(1.45f).clipToBounds(),
    )
    DisposableEffect(camera) {
        val active = AtomicBoolean(true)
        val worker = Executors.newSingleThreadExecutor()
        fun deliver(value: T?) = activity.runOnUiThread {
            if (active.compareAndSet(true, false)) result(value)
        }
        try {
            camera.setEnabledUseCases(CameraController.IMAGE_ANALYSIS)
            camera.setImageAnalysisAnalyzer(worker) { frame ->
                try {
                    if (active.get()) analyze(frame)?.let { deliver(it) }
                } catch (_: RuntimeException) {
                    deliver(null)
                } finally {
                    frame.close()
                }
            }
            camera.bindToLifecycle(activity)
            camera.initializationFuture.addListener({
                try { camera.initializationFuture.get() } catch (_: Exception) { deliver(null) }
            }, androidx.core.content.ContextCompat.getMainExecutor(activity))
        } catch (_: RuntimeException) {
            deliver(null)
        }
        onDispose {
            active.set(false)
            camera.clearImageAnalysisAnalyzer()
            camera.unbind()
            worker.shutdown()
        }
    }
}
