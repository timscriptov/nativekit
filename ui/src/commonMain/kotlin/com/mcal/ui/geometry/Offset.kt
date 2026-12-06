package com.mcal.ui.geometry

public data class Offset(public val x: Float, public val y: Float) {
    public companion object {
        public val Zero: Offset = Offset(0f, 0f)
    }
}
