package com.mcal.ui.lazy

/** Sparse Fenwick corrections: O(log count), with no widget or array allocation per data item. */
internal class UiLazySizeIndex(
    val count: Int,
    private val estimate: Double,
    private val gap: Double,
) {
    private val corrections = HashMap<Long, Double>()
    private val measured = HashMap<Int, Double>()

    fun set(index: Int, height: Float) {
        val value = height.toDouble().coerceAtLeast(0.0)
        val delta = value - (measured.put(index, value) ?: estimate)
        if (delta == 0.0) return
        var i = index.toLong() + 1
        while (i <= count) {
            corrections[i] = (corrections[i] ?: 0.0) + delta
            i += i and -i
        }
    }

    fun offset(index: Int): Double {
        var sum = index.toDouble() * (estimate + gap)
        var i = index.toLong()
        while (i > 0) {
            sum += corrections[i] ?: 0.0
            i -= i and -i
        }
        return sum
    }

    fun total(): Double = (offset(count) - if (count > 0) gap else 0.0).coerceAtLeast(0.0)

    fun indexAt(offset: Double): Int {
        if (count == 0) return 0
        var low = 0
        var high = count - 1
        while (low < high) {
            val mid = (low + high + 1) ushr 1
            if (this.offset(mid) <= offset) low = mid else high = mid - 1
        }
        return low
    }
}
