package com.shaybi.glimp.ar

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup

class FocusRingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {
    private val density = resources.displayMetrics.density
    private val diameter = 80f * density
    private val stroke = 2.5f * density
    private var showGeneration = 0

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = stroke
        color = 0xFFFFFFFF.toInt()
        setShadowLayer(2f * density, 0f, 0f, 0x73000000)
    }

    init {
        visibility = GONE
        isClickable = false
        isFocusable = false
        setLayerType(LAYER_TYPE_SOFTWARE, ringPaint)
        layoutParams = ViewGroup.LayoutParams(diameter.toInt(), diameter.toInt())
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = diameter.toInt()
        setMeasuredDimension(size, size)
    }

    override fun onDraw(canvas: Canvas) {
        val inset = stroke
        canvas.drawOval(inset, inset, width - inset, height - inset, ringPaint)
    }

    fun showAt(x: Float, y: Float) {
        showGeneration += 1
        val generation = showGeneration
        animate().cancel()
        translationX = x - diameter / 2f
        translationY = y - diameter / 2f
        visibility = VISIBLE
        alpha = 1f
        scaleX = 1.28f
        scaleY = 1.28f
        animate()
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(180)
            .start()
        postDelayed({
            if (generation != showGeneration) return@postDelayed
            animate().alpha(0f).setDuration(400).start()
        }, 730)
        postDelayed({
            if (generation != showGeneration) return@postDelayed
            visibility = GONE
            alpha = 1f
        }, 1130)
    }
}
