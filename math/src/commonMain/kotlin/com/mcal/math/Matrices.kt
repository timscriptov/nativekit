package com.mcal.math

import kotlin.math.*

/** Values are column-major: element(row, column) is stored at column * dimension + row. */
public class Mat3 private constructor(private val data: DoubleArray) {
    public operator fun get(row: Int, column: Int): Double { require(row in 0..2 && column in 0..2); return data[column * 3 + row] }
    public fun toColumnMajorArray(): DoubleArray = data.copyOf()
    /** A * B applies B first to a column vector. */
    public operator fun times(other: Mat3): Mat3 = fromColumnMajor(multiply(data, other.data, 3))
    public operator fun times(v: Vec3): Vec3 = Vec3(
        this[0,0]*v.x+this[0,1]*v.y+this[0,2]*v.z,
        this[1,0]*v.x+this[1,1]*v.y+this[1,2]*v.z,
        this[2,0]*v.x+this[2,1]*v.y+this[2,2]*v.z,
    )
    /** Returns null for a point at infinity or a result outside finite Double range. */
    public fun transformPoint(point: Vec2): Vec2? {
        val x=this[0,0]*point.x+this[0,1]*point.y+this[0,2]
        val y=this[1,0]*point.x+this[1,1]*point.y+this[1,2]
        val w=this[2,0]*point.x+this[2,1]*point.y+this[2,2]
        if (!x.isFinite() || !y.isFinite() || !w.isFinite() || w == 0.0) return null
        val a=x/w; val b=y/w
        return if (a.isFinite() && b.isFinite()) Vec2(a,b) else null
    }
    /** Exact zero pivots are singular; unrepresentable intermediate/results also return null. */
    public fun inverse(): Mat3? = invert(data, 3)?.let(::fromColumnMajor)
    public fun transpose(): Mat3 = fromColumnMajor(transposed(data, 3))
    override fun equals(other: Any?): Boolean = other is Mat3 && data.contentEquals(other.data)
    override fun hashCode(): Int = data.contentHashCode()
    public companion object {
        public fun fromColumnMajor(values: DoubleArray): Mat3 { require(values.size == 9 && values.all { it.isFinite() }); return Mat3(values.copyOf()) }
        public fun identity(): Mat3 = fromColumnMajor(doubleArrayOf(1.0,0.0,0.0, 0.0,1.0,0.0, 0.0,0.0,1.0))
        public fun translation(x: Double, y: Double): Mat3 = fromColumnMajor(doubleArrayOf(1.0,0.0,0.0, 0.0,1.0,0.0, x,y,1.0))
        public fun scale(x: Double, y: Double): Mat3 = fromColumnMajor(doubleArrayOf(x,0.0,0.0, 0.0,y,0.0, 0.0,0.0,1.0))
        public fun rotation(radians: Double): Mat3 { require(radians.isFinite()); val c=cos(radians); val s=sin(radians); return fromColumnMajor(doubleArrayOf(c,s,0.0, -s,c,0.0, 0.0,0.0,1.0)) }
    }
}
public class Mat4 private constructor(private val data: DoubleArray) {
    public operator fun get(row: Int, column: Int): Double { require(row in 0..3 && column in 0..3); return data[column * 4 + row] }
    public fun toColumnMajorArray(): DoubleArray = data.copyOf()
    public operator fun times(other: Mat4): Mat4 = fromColumnMajor(multiply(data, other.data, 4))
    public operator fun times(v: Vec4): Vec4 = Vec4(
        this[0,0]*v.x+this[0,1]*v.y+this[0,2]*v.z+this[0,3]*v.w,
        this[1,0]*v.x+this[1,1]*v.y+this[1,2]*v.z+this[1,3]*v.w,
        this[2,0]*v.x+this[2,1]*v.y+this[2,2]*v.z+this[2,3]*v.w,
        this[3,0]*v.x+this[3,1]*v.y+this[3,2]*v.z+this[3,3]*v.w,
    )
    public fun transformPoint(point: Vec3): Vec3? {
        val x=this[0,0]*point.x+this[0,1]*point.y+this[0,2]*point.z+this[0,3]
        val y=this[1,0]*point.x+this[1,1]*point.y+this[1,2]*point.z+this[1,3]
        val z=this[2,0]*point.x+this[2,1]*point.y+this[2,2]*point.z+this[2,3]
        val w=this[3,0]*point.x+this[3,1]*point.y+this[3,2]*point.z+this[3,3]
        if (!x.isFinite() || !y.isFinite() || !z.isFinite() || !w.isFinite() || w == 0.0) return null
        val a=x/w; val b=y/w; val c=z/w
        return if (a.isFinite() && b.isFinite() && c.isFinite()) Vec3(a,b,c) else null
    }
    public fun inverse(): Mat4? = invert(data, 4)?.let(::fromColumnMajor)
    public fun transpose(): Mat4 = fromColumnMajor(transposed(data, 4))
    override fun equals(other: Any?): Boolean = other is Mat4 && data.contentEquals(other.data)
    override fun hashCode(): Int = data.contentHashCode()
    public companion object {
        public fun fromColumnMajor(values: DoubleArray): Mat4 { require(values.size == 16 && values.all { it.isFinite() }); return Mat4(values.copyOf()) }
        public fun identity(): Mat4 = fromColumnMajor(doubleArrayOf(1.0,0.0,0.0,0.0, 0.0,1.0,0.0,0.0, 0.0,0.0,1.0,0.0, 0.0,0.0,0.0,1.0))
        public fun translation(x: Double, y: Double, z: Double): Mat4 = fromColumnMajor(doubleArrayOf(1.0,0.0,0.0,0.0, 0.0,1.0,0.0,0.0, 0.0,0.0,1.0,0.0, x,y,z,1.0))
        public fun scale(x: Double, y: Double, z: Double): Mat4 = fromColumnMajor(doubleArrayOf(x,0.0,0.0,0.0, 0.0,y,0.0,0.0, 0.0,0.0,z,0.0, 0.0,0.0,0.0,1.0))
        public fun rotationX(radians: Double): Mat4 { require(radians.isFinite()); val c=cos(radians); val s=sin(radians); return fromColumnMajor(doubleArrayOf(1.0,0.0,0.0,0.0, 0.0,c,s,0.0, 0.0,-s,c,0.0, 0.0,0.0,0.0,1.0)) }
        public fun rotationY(radians: Double): Mat4 { require(radians.isFinite()); val c=cos(radians); val s=sin(radians); return fromColumnMajor(doubleArrayOf(c,0.0,-s,0.0, 0.0,1.0,0.0,0.0, s,0.0,c,0.0, 0.0,0.0,0.0,1.0)) }
        public fun rotationZ(radians: Double): Mat4 { require(radians.isFinite()); val c=cos(radians); val s=sin(radians); return fromColumnMajor(doubleArrayOf(c,s,0.0,0.0, -s,c,0.0,0.0, 0.0,0.0,1.0,0.0, 0.0,0.0,0.0,1.0)) }
    }
}
private fun multiply(a: DoubleArray, b: DoubleArray, n: Int): DoubleArray = DoubleArray(n*n) { index ->
    val row=index%n; val col=index/n; var sum=0.0
    for (k in 0 until n) sum += a[k*n+row]*b[col*n+k]
    sum
}
private fun transposed(a: DoubleArray, n: Int): DoubleArray = DoubleArray(n*n) { i -> a[(i%n)*n+i/n] }
private fun invert(a: DoubleArray, n: Int): DoubleArray? {
    val rows = Array(n) { row -> DoubleArray(n*2) { col -> if (col<n) a[col*n+row] else if (col-n==row) 1.0 else 0.0 } }
    for (column in 0 until n) {
        var best = -1; var score = -1.0
        for (row in column until n) {
            val scale = (column until n).maxOf { abs(rows[row][it]) }
            val ratio = if (scale == 0.0) 0.0 else abs(rows[row][column]) / scale
            if (ratio > score) { score = ratio; best = row }
        }
        if (best < 0 || rows[best][column] == 0.0) return null
        val swap=rows[column]; rows[column]=rows[best]; rows[best]=swap
        val pivot=rows[column][column]
        for (j in 0 until n*2) { rows[column][j] /= pivot; if (!rows[column][j].isFinite()) return null }
        for (row in 0 until n) if (row != column) {
            val factor=rows[row][column]
            for (j in 0 until n*2) { rows[row][j] -= factor*rows[column][j]; if (!rows[row][j].isFinite()) return null }
        }
    }
    return DoubleArray(n*n) { i -> rows[i%n][n+i/n] }
}
