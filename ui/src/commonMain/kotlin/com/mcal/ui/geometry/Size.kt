package com.mcal.ui.geometry

public data class Size(public val width: Float, public val height: Float) {
    public companion object {
        public val Zero: Size = Size(0f, 0f)
    }
}
