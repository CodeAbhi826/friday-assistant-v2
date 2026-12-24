package com.friday.assistant.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.SweepGradient
import android.os.Build
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.annotation.RequiresApi
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Animated neural aperture orb for Project F.R.I.D.A.Y.
 * Uses Android 13+ AGSL RuntimeShader with a smooth Canvas radial-gradient fallback on API < 33.
 */
class FridayOrbView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    companion object {
        const val MODE_LISTEN = 0 // Cyan
        const val MODE_THINK = 1  // Indigo
        const val MODE_SPEAK = 2  // Teal
        const val MODE_WARN = 3   // Amber

        private const val AGSL_ORB_SHADER = """
            uniform float2 uResolution;
            uniform float uTime;
            uniform float uAmp;
            uniform float3 uColor;

            half4 main(float2 fragCoord) {
                float minDim = max(min(uResolution.x, uResolution.y), 1.0);
                float2 uv = (fragCoord - 0.5 * uResolution) / minDim;
                float r = length(uv);
                float angle = atan(uv.y, uv.x);

                // Breathing + audio-reactive radius
                float pulse = 0.03 * sin(uTime * 2.6) + 0.08 * uAmp;
                float ringRadius = 0.28 + pulse;

                // Dual harmonic wave distortion around aperture ring
                float wave = sin(angle * 4.0 + uTime * 3.1) * 0.018 * (0.4 + uAmp * 1.4)
                           + cos(angle * 7.0 - uTime * 2.2) * 0.010 * (0.3 + uAmp);
                float dRing = abs(r - (ringRadius + wave));

                // Core glow + crisp aperture ring + soft outer halo
                float core = exp(-r * r * (16.0 - 5.0 * uAmp)) * (0.55 + 0.35 * uAmp);
                float ring = exp(-dRing * dRing * 680.0) * (0.85 + 0.45 * uAmp);
                float halo = exp(-r * 5.2) * (0.28 + 0.30 * uAmp);

                // Subtle rotating neural sweep
                float sweep = 0.78 + 0.22 * sin(angle * 2.0 - uTime * 3.6);
                float intensity = (core + ring * sweep + halo) * smoothstep(0.50, 0.34, r);

                float3 whiteHighlight = float3(0.88, 0.97, 1.0);
                float3 col = mix(uColor, whiteHighlight, clamp(core * 0.6 + ring * 0.45, 0.0, 1.0));
                float alpha = clamp(intensity, 0.0, 1.0);
                return half4(col * alpha, alpha);
            }
        """
    }

    private var currentMode = MODE_LISTEN
    private var targetAmplitude = 0f
    private var smoothedAmplitude = 0f

    private var curR = 0.22f
    private var curG = 0.74f
    private var curB = 0.97f
    private var targetR = 0.22f
    private var targetG = 0.74f
    private var targetB = 0.97f

    private var startTimeMs = SystemClock.uptimeMillis()
    private var animator: ValueAnimator? = null

    private var runtimeShader: RuntimeShader? = null
    private val shaderPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    // Fallback Canvas paints (API < 33)
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG)

    init {
        setMode(MODE_LISTEN)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            initAgslShader()
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun initAgslShader() {
        try {
            runtimeShader = RuntimeShader(AGSL_ORB_SHADER)
            shaderPaint.shader = runtimeShader
            setLayerType(LAYER_TYPE_HARDWARE, null)
        } catch (_: Throwable) {
            runtimeShader = null
        }
    }

    /**
     * Sets the visual state mode:
     * 0 = Listen (Cyan), 1 = Think (Indigo), 2 = Speak (Teal), 3 = Warn (Amber).
     */
    fun setMode(mode: Int) {
        currentMode = mode
        when (mode) {
            MODE_THINK -> { // #6366F1 Indigo
                targetR = 0.388f; targetG = 0.400f; targetB = 0.945f
            }
            MODE_SPEAK -> { // #14B8A6 Teal
                targetR = 0.078f; targetG = 0.722f; targetB = 0.651f
            }
            MODE_WARN -> { // #F59E0B Amber
                targetR = 0.961f; targetG = 0.620f; targetB = 0.043f
            }
            else -> { // #38BDF8 Listen Cyan
                targetR = 0.220f; targetG = 0.741f; targetB = 0.973f
            }
        }
        if (!isAttachedToWindow) {
            curR = targetR; curG = targetG; curB = targetB
        }
    }

    /**
     * Updates target audio amplitude in [0f, 1f].
     */
    fun setAmplitude(amp: Float) {
        targetAmplitude = amp.coerceIn(0f, 1f)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startAnimationLoop()
    }

    override fun onDetachedFromWindow() {
        stopAnimationLoop()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE && isAttachedToWindow) {
            startAnimationLoop()
        } else {
            stopAnimationLoop()
        }
    }

    private fun startAnimationLoop() {
        if (animator?.isRunning == true || visibility != VISIBLE) return
        startTimeMs = SystemClock.uptimeMillis()
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1000L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                smoothedAmplitude += (targetAmplitude - smoothedAmplitude) * 0.22f
                curR += (targetR - curR) * 0.14f
                curG += (targetG - curG) * 0.14f
                curB += (targetB - curB) * 0.14f
                invalidate()
            }
            start()
        }
    }

    private fun stopAnimationLoop() {
        animator?.cancel()
        animator = null
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val elapsedSec = (SystemClock.uptimeMillis() - startTimeMs) / 1000f

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && runtimeShader != null) {
            val shader = runtimeShader!!
            shader.setFloatUniform("uResolution", w, h)
            shader.setFloatUniform("uTime", elapsedSec)
            shader.setFloatUniform("uAmp", smoothedAmplitude)
            shader.setFloatUniform("uColor", curR, curG, curB)
            canvas.drawRect(0f, 0f, w, h, shaderPaint)
            return
        }

        drawCanvasFallback(canvas, w, h, elapsedSec)
    }

    private fun drawCanvasFallback(canvas: Canvas, w: Float, h: Float, t: Float) {
        val cx = w * 0.5f
        val cy = h * 0.5f
        val maxR = min(w, h) * 0.48f

        val baseColor = Color.rgb(
            (curR * 255f).toInt().coerceIn(0, 255),
            (curG * 255f).toInt().coerceIn(0, 255),
            (curB * 255f).toInt().coerceIn(0, 255)
        )
        val midColor = Color.argb(140, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
        val edgeColor = Color.argb(0, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))

        val pulse = 1f + 0.06f * sin(t * 2.6f) + 0.18f * smoothedAmplitude
        val outerR = (maxR * pulse).coerceAtLeast(4f)

        // Outer radial halo
        glowPaint.shader = RadialGradient(
            cx, cy, outerR,
            intArrayOf(midColor, edgeColor),
            floatArrayOf(0.25f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, outerR, glowPaint)

        // Neural aperture ring with sweep highlight
        val ringR = maxR * (0.56f + 0.04f * sin(t * 2.6f) + 0.12f * smoothedAmplitude)
        ringPaint.strokeWidth = maxR * (0.08f + 0.04f * smoothedAmplitude)
        val rotDeg = (t * 95f) % 360f
        canvas.save()
        canvas.rotate(rotDeg, cx, cy)
        ringPaint.shader = SweepGradient(
            cx, cy,
            intArrayOf(baseColor, Color.WHITE, baseColor, midColor, baseColor),
            floatArrayOf(0f, 0.25f, 0.5f, 0.75f, 1f)
        )
        canvas.drawCircle(cx, cy, ringR, ringPaint)
        canvas.restore()

        // Inner bright core
        val coreR = maxR * (0.28f + 0.10f * smoothedAmplitude)
        val coreCenterColor = Color.argb(
            230,
            min(255, Color.red(baseColor) + 90),
            min(255, Color.green(baseColor) + 90),
            min(255, Color.blue(baseColor) + 90)
        )
        corePaint.shader = RadialGradient(
            cx, cy, coreR.coerceAtLeast(2f),
            intArrayOf(Color.WHITE, coreCenterColor, edgeColor),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, coreR, corePaint)

        // Subtle orbiting acoustic node
        val angle = t * (2.2f + smoothedAmplitude * 2f)
        val nodeX = cx + cos(angle.toDouble()).toFloat() * ringR
        val nodeY = cy + sin(angle.toDouble()).toFloat() * ringR
        corePaint.shader = null
        corePaint.color = Color.argb(210, 235, 250, 255)
        canvas.drawCircle(nodeX, nodeY, maxR * 0.045f, corePaint)
        @Suppress("UNUSED_VARIABLE")
        val _pi = PI
    }
}
