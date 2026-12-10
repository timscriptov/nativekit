package com.mcal.math

import kotlin.math.*

/** Components are finite. Operations producing non-finite vector components throw. */
public data class Vec2(public val x: Double, public val y: Double) {
    init { require(x.isFinite() && y.isFinite()) }
    public operator fun plus(other: Vec2): Vec2 = Vec2(x + other.x, y + other.y)
    public operator fun minus(other: Vec2): Vec2 = Vec2(x - other.x, y - other.y)
    public operator fun unaryMinus(): Vec2 = Vec2(-x, -y)
    public operator fun times(scale: Double): Vec2 { require(scale.isFinite()); return Vec2(x * scale, y * scale) }
    public operator fun div(scale: Double): Vec2 { require(scale.isFinite() && scale != 0.0); return Vec2(x / scale, y / scale) }
    public fun dot(other: Vec2): Double = x * other.x + y * other.y
    public fun cross(other: Vec2): Double = x * other.y - y * other.x
    public fun length(): Double = hypot(x, y)
    public fun normalized(): Vec2? {
        val scale = max(abs(x), abs(y)); if (scale == 0.0) return null
        val a = x / scale; val b = y / scale; val length = hypot(a, b)
        return Vec2(a / length, b / length)
    }
}
public data class Vec3(public val x: Double, public val y: Double, public val z: Double) {
    init { require(x.isFinite() && y.isFinite() && z.isFinite()) }
    public operator fun plus(other: Vec3): Vec3 = Vec3(x + other.x, y + other.y, z + other.z)
    public operator fun minus(other: Vec3): Vec3 = Vec3(x - other.x, y - other.y, z - other.z)
    public operator fun unaryMinus(): Vec3 = Vec3(-x, -y, -z)
    public operator fun times(scale: Double): Vec3 { require(scale.isFinite()); return Vec3(x * scale, y * scale, z * scale) }
    public operator fun div(scale: Double): Vec3 { require(scale.isFinite() && scale != 0.0); return Vec3(x / scale, y / scale, z / scale) }
    public fun dot(other: Vec3): Double = x * other.x + y * other.y + z * other.z
    public fun cross(other: Vec3): Vec3 = Vec3(y * other.z - z * other.y, z * other.x - x * other.z, x * other.y - y * other.x)
    public fun length(): Double = hypot(hypot(x, y), z)
    public fun normalized(): Vec3? {
        val scale = maxOf(abs(x), abs(y), abs(z)); if (scale == 0.0) return null
        val a = x / scale; val b = y / scale; val c = z / scale; val length = hypot(hypot(a, b), c)
        return Vec3(a / length, b / length, c / length)
    }
}
public data class Vec4(public val x: Double, public val y: Double, public val z: Double, public val w: Double) {
    init { require(x.isFinite() && y.isFinite() && z.isFinite() && w.isFinite()) }
    public operator fun plus(other: Vec4): Vec4 = Vec4(x + other.x, y + other.y, z + other.z, w + other.w)
    public operator fun minus(other: Vec4): Vec4 = Vec4(x - other.x, y - other.y, z - other.z, w - other.w)
    public operator fun unaryMinus(): Vec4 = Vec4(-x, -y, -z, -w)
    public operator fun times(scale: Double): Vec4 { require(scale.isFinite()); return Vec4(x * scale, y * scale, z * scale, w * scale) }
    public operator fun div(scale: Double): Vec4 { require(scale.isFinite() && scale != 0.0); return Vec4(x / scale, y / scale, z / scale, w / scale) }
    public fun dot(other: Vec4): Double = x * other.x + y * other.y + z * other.z + w * other.w
    public fun length(): Double = hypot(hypot(x, y), hypot(z, w))
    public fun normalized(): Vec4? {
        val scale = maxOf(abs(x), abs(y), abs(z), abs(w)); if (scale == 0.0) return null
        val a=x/scale; val b=y/scale; val c=z/scale; val d=w/scale
        val length=hypot(hypot(a,b),hypot(c,d)); return Vec4(a/length,b/length,c/length,d/length)
    }
}
