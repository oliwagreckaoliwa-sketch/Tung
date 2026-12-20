package com.example.spinoverlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Full-screen picker shown on top of the game: it displays one captured frame and lets the
 * user drag a box around their own character. The box is returned as fractions (0..1) of the
 * frame, so the caller does not depend on the capture resolution.
 */
class TargetSelectionOverlay(
    private val context: Context,
    private val windowManager: WindowManager,
    private val frame: Bitmap,
    private val screenW: Int,
    private val screenH: Int,
    private val onConfirm: (left: Float, top: Float, right: Float, bottom: Float) -> Unit,
    private val onCancel: () -> Unit
) {

    private var root: FrameLayout? = null

    fun show(): Boolean {
        val density = context.resources.displayMetrics.density
        val picker = PickerView(context, frame, context.getString(R.string.selection_hint), density)

        val confirm = makeButton(context.getString(R.string.selection_confirm), 0xE02E7D32.toInt(), density)
        val cancel = makeButton(context.getString(R.string.selection_cancel), 0xE0616161.toInt(), density)
        confirm.setOnClickListener {
            val box = picker.normalizedSelection()
            if (box == null) {
                Toast.makeText(context, R.string.toast_selection_empty, Toast.LENGTH_SHORT).show()
            } else {
                onConfirm(box[0], box[1], box[2], box[3])
            }
        }
        cancel.setOnClickListener { onCancel() }

        val buttonParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            val m = (8 * density).toInt()
            setMargins(m, 0, m, 0)
        }
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(cancel, buttonParams)
            addView(confirm, buttonParams)
        }

        val container = FrameLayout(context).apply {
            addView(picker, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(
                bar,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                ).apply { bottomMargin = (56 * density).toInt() }
            )
        }

        val lp = WindowManager.LayoutParams(
            screenW,
            screenH,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            title = "SpinOverlay selection"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        return try {
            windowManager.addView(container, lp)
            root = container
            true
        } catch (e: RuntimeException) {
            false
        }
    }

    /** Removes the window and recycles the frame bitmap. Safe to call more than once. */
    fun dismiss() {
        root?.let {
            try {
                windowManager.removeViewImmediate(it)
            } catch (e: IllegalArgumentException) {
                // Already removed.
            }
        }
        root = null
        if (!frame.isRecycled) frame.recycle()
    }

    private fun makeButton(text: String, color: Int, density: Float): Button {
        return Button(context).apply {
            this.text = text
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                cornerRadius = 24 * density
                setColor(color)
            }
            val h = (20 * density).toInt()
            val v = (10 * density).toInt()
            setPadding(h, v, h, v)
        }
    }

    /** Draws the frame stretched over the whole screen plus the selection rectangle. */
    private class PickerView(
        context: Context,
        private val frame: Bitmap,
        private val hint: String,
        private val density: Float
    ) : View(context) {

        private val dst = RectF()
        private val box = RectF()
        private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val dimPaint = Paint().apply { color = 0x66000000 }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = 0xFFFFEB3B.toInt()
            strokeWidth = 2.5f * density
        }
        private val hintBgPaint = Paint().apply { color = 0xB0000000.toInt() }
        private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 16f * density
            textAlign = Paint.Align.CENTER
        }

        private var startX = 0f
        private var startY = 0f
        private var hasBox = false

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            dst.set(0f, 0f, w.toFloat(), h.toFloat())
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val x = event.x.coerceIn(0f, width.toFloat())
            val y = event.y.coerceIn(0f, height.toFloat())
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = x
                    startY = y
                    box.set(x, y, x, y)
                    hasBox = true
                }
                MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                    box.set(min(startX, x), min(startY, y), max(startX, x), max(startY, y))
                }
            }
            invalidate()
            return true
        }

        /** Box as fractions of the view, or null when it is too small to be useful. */
        fun normalizedSelection(): FloatArray? {
            if (!hasBox || width <= 0 || height <= 0) return null
            val minSide = 24f * density
            if (abs(box.width()) < minSide || abs(box.height()) < minSide) return null
            return floatArrayOf(
                box.left / width,
                box.top / height,
                box.right / width,
                box.bottom / height
            )
        }

        override fun onDraw(canvas: Canvas) {
            canvas.drawBitmap(frame, null, dst, bitmapPaint)
            canvas.drawRect(dst, dimPaint)
            if (hasBox) {
                // Show the selected area undimmed so the user sees exactly what is chosen.
                canvas.save()
                canvas.clipRect(box)
                canvas.drawBitmap(frame, null, dst, bitmapPaint)
                canvas.restore()
                canvas.drawRect(box, strokePaint)
            }
            val barH = 48f * density
            canvas.drawRect(0f, 0f, width.toFloat(), barH, hintBgPaint)
            canvas.drawText(hint, width / 2f, barH / 2f + hintPaint.textSize / 3f, hintPaint)
        }
    }
}
