package com.mcal.ui.theme

/** Semantic ARGB roles; every container is paired with its own foreground. */
public data class UiColors(
    public val primary: Int,
    public val onPrimary: Int,
    public val primaryContainer: Int,
    public val onPrimaryContainer: Int,
    public val surface: Int,
    public val surfaceContainer: Int,
    public val onSurface: Int,
    public val onSurfaceVariant: Int,
    public val outline: Int,
    public val error: Int,
) {
    public companion object {
        public val Dark: UiColors =
            UiColors(
                0xffa8d5bb.toInt(),
                0xff103828.toInt(),
                0xff28503e.toInt(),
                0xffc3f2d7.toInt(),
                0xff111517.toInt(),
                0xff1d2325.toInt(),
                0xffe0e6df.toInt(),
                0xffbdc9bf.toInt(),
                0xff88958b.toInt(),
                0xffffb4ab.toInt(),
            )
        public val Light: UiColors =
            UiColors(
                0xff36694f.toInt(),
                0xffffffff.toInt(),
                0xffb8efd0.toInt(),
                0xff002114.toInt(),
                0xfffaf9f6.toInt(),
                0xfff0f0eb.toInt(),
                0xff171d19.toInt(),
                0xff414942.toInt(),
                0xff717971.toInt(),
                0xffba1a1a.toInt(),
            )

        public fun blend(from: Int, to: Int, fraction: Float): Int {
            val f = fraction.coerceIn(0f, 1f)
            var result = 0
            for (shift in 0..24 step 8) {
                val a = from ushr shift and 255
                val b = to ushr shift and 255
                result = result or ((a + (b - a) * f + .5f).toInt() shl shift)
            }
            return result
        }
    }
}
