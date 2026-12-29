package h.Hchat.ui.miuix

import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import top.yukonga.miuix.kmp.blur.Backdrop
import kotlin.math.round
import kotlin.math.roundToInt

private const val VIEW_BACKDROP_SCALE = 0.35f
private const val VIEW_BACKDROP_PAD_DP = 48f
private const val VIEW_BACKDROP_MIN_INTERVAL_MS = 48L
private const val VIEW_BACKDROP_SETTLE_DELAY_MS = 120L

@Composable
fun rememberViewBackdrop(sourceView: View): ViewBackdrop {
    val graphicsLayer = rememberGraphicsLayer()
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val hostView = LocalView.current
    val backdrop = remember(graphicsLayer) { ViewBackdrop(graphicsLayer) }
    backdrop.sourceView = sourceView
    backdrop.density = density
    backdrop.layoutDirection = layoutDirection

    DisposableEffect(sourceView, hostView) {
        val observer = sourceView.viewTreeObserver
        var lastBumpMs = 0L
        var settleTask: Runnable? = null
        val listener = ViewTreeObserver.OnPreDrawListener {
            if (!hostView.isAttachedToWindow ||
                hostView.windowVisibility != View.VISIBLE ||
                !hostView.isShown ||
                !sourceView.isShown
            ) {
                return@OnPreDrawListener true
            }
            if (sourceView.isDirty) {
                val now = SystemClock.uptimeMillis()
                if (now - lastBumpMs >= VIEW_BACKDROP_MIN_INTERVAL_MS) {
                    lastBumpMs = now
                    backdrop.markDirtyAndBump()
                }
                settleTask?.let(hostView::removeCallbacks)
                val task = Runnable {
                    settleTask = null
                    if (hostView.isAttachedToWindow &&
                        hostView.windowVisibility == View.VISIBLE &&
                        hostView.isShown &&
                        sourceView.isShown
                    ) {
                        lastBumpMs = SystemClock.uptimeMillis()
                        backdrop.markDirtyAndBump()
                    }
                }
                settleTask = task
                hostView.postDelayed(task, VIEW_BACKDROP_SETTLE_DELAY_MS)
            }
            true
        }
        if (observer.isAlive) {
            observer.addOnPreDrawListener(listener)
        }
        onDispose {
            settleTask?.let(hostView::removeCallbacks)
            settleTask = null
            runCatching {
                val current = if (observer.isAlive) observer else sourceView.viewTreeObserver
                if (current.isAlive) current.removeOnPreDrawListener(listener)
            }
            if (backdrop.sourceView === sourceView) {
                backdrop.sourceView = null
            }
        }
    }
    return backdrop
}

@Stable
class ViewBackdrop internal constructor(
    private val graphicsLayer: GraphicsLayer
) : Backdrop {
    internal var sourceView: View? = null
    internal var density: Density = Density(1f)
    internal var layoutDirection: LayoutDirection = LayoutDirection.Ltr
    private var version by mutableIntStateOf(0)
    private val tmpViewLocation = IntArray(2)

    private var dirty = true
    private var recording = false
    private var hasRecorded = false
    private var recordedSrcW = 0
    private var recordedSrcH = 0
    private var recordedBandTop = 0
    private var recordedBandBottom = 0
    private var recordedScaleX = VIEW_BACKDROP_SCALE
    private var recordedScaleY = VIEW_BACKDROP_SCALE

    override val isCoordinatesDependent: Boolean = true

    override var offsetResidualX: Float = 0f
        private set

    override var offsetResidualY: Float = 0f
        private set

    internal fun markDirtyAndBump() {
        dirty = true
        version++
    }

    private fun recordBandIfNeeded(
        view: View,
        localBarTop: Int,
        localBarBottom: Int
    ): Boolean {
        if (recording) return hasRecorded
        val width = view.width
        val height = view.height
        if (width <= 0 || height <= 0) return false

        val padPx = (VIEW_BACKDROP_PAD_DP * density.density).roundToInt()
        val minEdgePx = (16f * density.density).roundToInt()
        val desiredTop = (localBarTop - padPx).coerceIn(0, (height - 1).coerceAtLeast(0))
        val desiredBottom = (localBarBottom + padPx).coerceIn(desiredTop + 1, height)
        val topClipped = recordedBandTop > 0 && localBarTop - minEdgePx < recordedBandTop
        val bottomClipped = recordedBandBottom < height && localBarBottom + minEdgePx > recordedBandBottom
        val bandChanged = !hasRecorded ||
            recordedSrcW != width ||
            recordedSrcH != height ||
            topClipped ||
            bottomClipped

        if (!dirty && !bandChanged) return true

        val bandTop = desiredTop
        val bandHeight = (desiredBottom - bandTop).coerceAtLeast(1)
        val layerW = (width * VIEW_BACKDROP_SCALE).roundToInt().coerceAtLeast(1)
        val layerH = (bandHeight * VIEW_BACKDROP_SCALE).roundToInt().coerceAtLeast(1)
        val sx = layerW.toFloat() / width.toFloat()
        val sy = layerH.toFloat() / bandHeight.toFloat()

        recording = true
        try {
            graphicsLayer.record(density, layoutDirection, IntSize(layerW, layerH)) {
                drawIntoCanvas { canvas ->
                    val nativeCanvas = canvas.nativeCanvas
                    val saveCount = nativeCanvas.save()
                    nativeCanvas.scale(sx, sy)
                    nativeCanvas.translate(
                        -view.scrollX.toFloat(),
                        -(view.scrollY + bandTop).toFloat()
                    )
                    nativeCanvas.clipRect(
                        view.scrollX,
                        view.scrollY + bandTop,
                        view.scrollX + width,
                        view.scrollY + bandTop + bandHeight
                    )
                    view.draw(nativeCanvas)
                    nativeCanvas.restoreToCount(saveCount)
                }
            }
            hasRecorded = true
            dirty = false
            recordedSrcW = width
            recordedSrcH = height
            recordedBandTop = bandTop
            recordedBandBottom = bandTop + bandHeight
            recordedScaleX = sx
            recordedScaleY = sy
            return true
        } catch (_: Throwable) {
            return hasRecorded
        } finally {
            recording = false
        }
    }

    override fun DrawScope.drawBackdrop(
        density: Density,
        coordinates: LayoutCoordinates?,
        layerBlock: (GraphicsLayerScope.() -> Unit)?,
        downscaleFactor: Int
    ) {
        @Suppress("UNUSED_EXPRESSION") version
        val view = sourceView ?: return
        val barCoordinates = coordinates ?: return

        val barInWindow = barCoordinates.positionInWindow()
        view.getLocationInWindow(tmpViewLocation)
        val offsetX = barInWindow.x - tmpViewLocation[0]
        val localBarTop = (barInWindow.y - tmpViewLocation[1]).roundToInt()
        val localBarBottom = localBarTop + barCoordinates.size.height.coerceAtLeast(1)
        if (!recordBandIfNeeded(view, localBarTop, localBarBottom)) return

        val offsetY = barInWindow.y - tmpViewLocation[1] - recordedBandTop
        val drawScaleX = 1f / (downscaleFactor.coerceAtLeast(1) * recordedScaleX)
        val drawScaleY = 1f / (downscaleFactor.coerceAtLeast(1) * recordedScaleY)

        if (downscaleFactor > 1) {
            val inverse = 1f / downscaleFactor
            val scaledX = offsetX * inverse
            val scaledY = offsetY * inverse
            val roundedX = round(scaledX * 0.5f).toInt().toFloat() * 2f
            val roundedY = round(scaledY * 0.5f).toInt().toFloat() * 2f
            offsetResidualX = (scaledX - roundedX) * downscaleFactor
            offsetResidualY = (scaledY - roundedY) * downscaleFactor
            translate(-roundedX, -roundedY) {
                scale(drawScaleX, drawScaleY, Offset.Zero) {
                    drawLayer(graphicsLayer)
                }
            }
        } else {
            offsetResidualX = 0f
            offsetResidualY = 0f
            translate(-offsetX, -offsetY) {
                scale(drawScaleX, drawScaleY, Offset.Zero) {
                    drawLayer(graphicsLayer)
                }
            }
        }
    }
}
