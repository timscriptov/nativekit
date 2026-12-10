package com.mcal.math

import kotlin.math.*

public fun degreesToRadians(degrees: Double): Double { require(degrees.isFinite()); return degrees*(PI/180.0) }
public fun radiansToDegrees(radians: Double): Double { require(radians.isFinite()); return radians*(180.0/PI) }

/** Unclamped linear interpolation; finite inputs are required. Extrapolation may overflow. */
public fun lerp(start: Double, end: Double, fraction: Double): Double {
    require(start.isFinite() && end.isFinite() && fraction.isFinite())
    if (fraction == 0.0) return start
    if (fraction == 1.0) return end
    return if (fraction in 0.0..1.0) start*(1.0-fraction)+end*fraction else start+(end-start)*fraction
}
/** Clamped cubic Hermite interpolation; edges must be finite and strictly increasing. */
public fun smoothstep(edge0: Double, edge1: Double, value: Double): Double {
    require(edge0.isFinite() && edge1.isFinite() && value.isFinite() && edge0 < edge1)
    if (value <= edge0) return 0.0
    if (value >= edge1) return 1.0
    val span=edge1-edge0
    val t=if(span.isFinite()) (value-edge0)/span else (value/2-edge0/2)/(edge1/2-edge0/2)
    return t*t*(3-2*t)
}
/** Exponential approach to target; rate is per second and elapsed time is nonnegative. */
public fun exponentialDamp(current: Double, target: Double, rate: Double, seconds: Double): Double {
    require(current.isFinite() && target.isFinite() && rate.isFinite() && seconds.isFinite() && rate >= 0.0 && seconds >= 0.0)
    if (rate == 0.0 || seconds == 0.0) return current
    val amount = -expm1(-rate*seconds)
    return lerp(current,target,amount.coerceIn(0.0,1.0))
}
/** Normalize radians to [0, 2π). */
public fun wrapRadians(radians: Double): Double {
    require(radians.isFinite())
    val turn=2*PI; val value=radians%turn
    val wrapped=if(value<0.0) value+turn else value
    return if(wrapped==0.0 || wrapped>=turn) 0.0 else wrapped
}
/** Signed shortest turn in (-π, π]; exactly opposite angles choose the positive direction. */
public fun shortestRotation(from: Double, to: Double): Double {
    require(from.isFinite() && to.isFinite())
    val turn=2*PI; var delta=(to%turn-from%turn)%turn
    if(delta<=-PI)delta+=2*PI else if(delta>PI)delta-=2*PI
    return if(delta==0.0) 0.0 else delta
}
/** Cubic Bézier easing from (0,0) to (1,1); x controls must lie in [0,1]. */
public class CubicBezierEasing(public val x1: Double, public val y1: Double, public val x2: Double, public val y2: Double) {
    init { require(x1.isFinite() && x2.isFinite() && y1.isFinite() && y2.isFinite() && x1 in 0.0..1.0 && x2 in 0.0..1.0) }
    /** Input is clamped; y controls may intentionally overshoot. */
    public fun transform(input: Double): Double {
        require(input.isFinite())
        val x=input.coerceIn(0.0,1.0); if(x==0.0 || x==1.0)return x
        var low=0.0; var high=1.0
        repeat(54) {
            val middle=(low+high)/2
            if(bezier(0.0,x1,x2,1.0,middle)<x)low=middle else high=middle
        }
        return bezier(0.0,y1,y2,1.0,(low+high)/2)
    }
}
private fun bezier(a: Double, b: Double, c: Double, d: Double, t: Double): Double {
    val ab=lerp(a,b,t); val bc=lerp(b,c,t); val cd=lerp(c,d,t)
    return lerp(lerp(ab,bc,t),lerp(bc,cd,t),t)
}
