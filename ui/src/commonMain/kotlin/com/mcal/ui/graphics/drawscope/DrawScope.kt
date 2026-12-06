package com.mcal.ui.graphics.drawscope

import com.mcal.ui.geometry.Offset
import com.mcal.ui.geometry.Size
import com.mcal.ui.geometry.UiRect
import com.mcal.ui.render.UiCanvas

/** Local drawing coordinates, independent of the game's renderer and platform. */
public interface DrawScope {
    public val size: Size
    public val center: Offset
        get() = Offset(size.width / 2f, size.height / 2f)

    public fun drawRect(
        color: Int,
        topLeft: Offset = Offset.Zero,
        size: Size = this.size,
        alpha: Float = 1f,
    )

    public fun drawVerticalGradient(topColor:Int,bottomColor:Int,radius:Float=0f)

    public fun drawLine(
        color: Int,
        start: Offset,
        end: Offset,
        strokeWidth: Float = 0f,
        alpha: Float = 1f,
    )
}

internal class CanvasDrawScope(private val canvas: UiCanvas, private val bounds: UiRect) :
    DrawScope {
    override val size: Size = Size(bounds.width, bounds.height)

    private fun color(value: Int, alpha: Float): Int {
        require(alpha.isFinite())
        return (value and 0xffffff) or (((value ushr 24) * alpha.coerceIn(0f, 1f)).toInt() shl 24)
    }

    override fun drawRect(color: Int, topLeft: Offset, size: Size, alpha: Float) {
        require(
            topLeft.x.isFinite() &&
                topLeft.y.isFinite() &&
                size.width.isFinite() &&
                size.height.isFinite(),
        )
        if (size.width <= 0f || size.height <= 0f) return
        canvas.roundRect(
            UiRect(bounds.x + topLeft.x, bounds.y + topLeft.y, size.width, size.height),
            0f,
            color(color, alpha),
        )
    }

    override fun drawVerticalGradient(topColor:Int,bottomColor:Int,radius:Float){
        require(radius.isFinite() && radius>=0f)
        if(bounds.width<=0f || bounds.height<=0f)return
        val strips=32
        for(i in 0 until strips){
            val y=bounds.y+bounds.height*i/strips;val bottom=bounds.y+bounds.height*(i+1)/strips
            canvas.pushClip(UiRect(bounds.x,y,bounds.width,bottom-y))
            try{canvas.roundRect(bounds,radius,com.mcal.ui.theme.UiColors.blend(topColor,bottomColor,(i+.5f)/strips))}finally{canvas.popClip()}
        }
    }

    override fun drawLine(
        color: Int,
        start: Offset,
        end: Offset,
        strokeWidth: Float,
        alpha: Float,
    ) {
        require(
            start.x.isFinite() &&
                start.y.isFinite() &&
                end.x.isFinite() &&
                end.y.isFinite() &&
                strokeWidth.isFinite() &&
                strokeWidth >= 0f,
        )
        canvas.line(
            bounds.x + start.x,
            bounds.y + start.y,
            bounds.x + end.x,
            bounds.y + end.y,
            if (strokeWidth == 0f) 1f else strokeWidth,
            color(color, alpha),
        )
    }
}
