package com.mcal.math

import kotlin.math.*

/** Closed bounds: edges and zero-area rectangles participate in containment/intersection. */
public data class Rect2(public val minX: Double, public val minY: Double, public val maxX: Double, public val maxY: Double) {
    init { require(minX.isFinite() && minY.isFinite() && maxX.isFinite() && maxY.isFinite() && minX <= maxX && minY <= maxY) }
    public fun contains(point: Vec2): Boolean = point.x >= minX && point.x <= maxX && point.y >= minY && point.y <= maxY
    public fun intersection(other: Rect2): Rect2? {
        val left=max(minX,other.minX); val top=max(minY,other.minY); val right=min(maxX,other.maxX); val bottom=min(maxY,other.maxY)
        return if (left <= right && top <= bottom) Rect2(left,top,right,bottom) else null
    }
    public fun intersects(other: Rect2): Boolean = minX <= other.maxX && maxX >= other.minX && minY <= other.maxY && maxY >= other.minY
    public fun intersects(segment: Segment2): Boolean {
        val direct=doubleArrayOf(segment.end.x-segment.start.x,segment.end.y-segment.start.y,segment.start.x-minX,maxX-segment.start.x,segment.start.y-minY,maxY-segment.start.y)
        val factor=if(direct.any { !it.isFinite() }) .5 else 1.0
        val x=segment.start.x*factor; val y=segment.start.y*factor
        val dx=segment.end.x*factor-x; val dy=segment.end.y*factor-y
        var lo=0.0; var hi=1.0
        fun clip(p: Double, q: Double): Boolean {
            if(p==0.0)return q>=0.0
            val r=q/p
            if(p<0) { if(r>hi)return false; if(r>lo)lo=r }
            else { if(r<lo)return false; if(r<hi)hi=r }
            return true
        }
        return clip(-dx,x-minX*factor) && clip(dx,maxX*factor-x) && clip(-dy,y-minY*factor) && clip(dy,maxY*factor-y)
    }
    public companion object { public fun fromCorners(a: Vec2, b: Vec2): Rect2 = Rect2(min(a.x,b.x),min(a.y,b.y),max(a.x,b.x),max(a.y,b.y)) }
}
public data class Circle2(public val center: Vec2, public val radius: Double) {
    init { require(radius.isFinite() && radius >= 0.0) }
    public fun contains(point: Vec2): Boolean = hypot(point.x-center.x,point.y-center.y) <= radius
    public fun intersects(other: Circle2): Boolean {
        val dx=center.x-other.center.x; val dy=center.y-other.center.y; val sum=radius+other.radius
        return if (dx.isFinite() && dy.isFinite() && sum.isFinite()) hypot(dx,dy) <= sum
        else hypot(center.x/2-other.center.x/2,center.y/2-other.center.y/2) <= radius/2+other.radius/2
    }
    public fun intersects(rectangle: Rect2): Boolean {
        val x=center.x.coerceIn(rectangle.minX,rectangle.maxX); val y=center.y.coerceIn(rectangle.minY,rectangle.maxY)
        return hypot(center.x-x,center.y-y) <= radius
    }
    public fun intersects(segment: Segment2): Boolean {
        if(contains(segment.start) || contains(segment.end))return true
        val direct=doubleArrayOf(segment.end.x-segment.start.x,segment.end.y-segment.start.y,center.x-segment.start.x,center.y-segment.start.y)
        val factor=if(direct.any { !it.isFinite() }) .5 else 1.0
        var dx=segment.end.x*factor-segment.start.x*factor; var dy=segment.end.y*factor-segment.start.y*factor
        var x=center.x*factor-segment.start.x*factor; var y=center.y*factor-segment.start.y*factor
        val r=radius*factor; val scale=maxOf(abs(dx),abs(dy),abs(x),abs(y),r)
        if(scale==0.0)return true
        dx/=scale;dy/=scale;x/=scale;y/=scale
        val length=dx*dx+dy*dy
        if(length==0.0)return false
        val t=((x*dx+y*dy)/length).coerceIn(0.0,1.0)
        return hypot(x-dx*t,y-dy*t)<=r/scale
    }
}
public data class Segment2(public val start: Vec2, public val end: Vec2) {
    /** Parameter t is clamped to the segment, including a point segment. */
    public fun pointAt(t: Double): Vec2 { require(t.isFinite()); val v=t.coerceIn(0.0,1.0); return Vec2(lerp(start.x,end.x,v),lerp(start.y,end.y,v)) }
    public fun intersection(other: Segment2, relativeTolerance: Double = 1e-12): SegmentIntersection {
        require(relativeTolerance.isFinite() && relativeTolerance in 0.0..0.001)
        val a=Rect2.fromCorners(start,end); val b=Rect2.fromCorners(other.start,other.end)
        if (!a.intersects(b)) return SegmentIntersection.None
        // Halving only at extreme magnitudes keeps coordinate differences finite.
        val direct=doubleArrayOf(end.x-start.x,end.y-start.y,other.end.x-other.start.x,other.end.y-other.start.y,other.start.x-start.x,other.start.y-start.y)
        val factor=if(direct.any { !it.isFinite() }) .5 else 1.0
        var rx=end.x*factor-start.x*factor; var ry=end.y*factor-start.y*factor
        var sx=other.end.x*factor-other.start.x*factor; var sy=other.end.y*factor-other.start.y*factor
        var qx=other.start.x*factor-start.x*factor; var qy=other.start.y*factor-start.y*factor
        val scale=maxOf(abs(rx),abs(ry),abs(sx),abs(sy),abs(qx),abs(qy))
        if(scale==0.0)return SegmentIntersection.Point(start)
        rx/=scale; ry/=scale; sx/=scale; sy/=scale; qx/=scale; qy/=scale
        val rr=rx*rx+ry*ry; val ss=sx*sx+sy*sy
        if(rr==0.0 && ss==0.0)return if(start.x==other.start.x && start.y==other.start.y) SegmentIntersection.Point(start) else SegmentIntersection.None
        if(rr==0.0)return if(onSegment(-qx,-qy,sx,sy,ss,relativeTolerance)) SegmentIntersection.Point(start) else SegmentIntersection.None
        if(ss==0.0)return if(onSegment(qx,qy,rx,ry,rr,relativeTolerance)) SegmentIntersection.Point(other.start) else SegmentIntersection.None
        val cross=rx*sy-ry*sx
        val parallelTolerance=relativeTolerance*sqrt(rr*ss)
        if(abs(cross)>parallelTolerance) {
            val t=(qx*sy-qy*sx)/cross; val u=(qx*ry-qy*rx)/cross
            return if(t>=-relativeTolerance && t<=1+relativeTolerance && u>=-relativeTolerance && u<=1+relativeTolerance)
                SegmentIntersection.Point(pointAt(t)) else SegmentIntersection.None
        }
        if(abs(qx*ry-qy*rx)>relativeTolerance*sqrt(rr))return SegmentIntersection.None
        val t0=(qx*rx+qy*ry)/rr; val t1=t0+(sx*rx+sy*ry)/rr
        val lo=max(0.0,min(t0,t1)); val hi=min(1.0,max(t0,t1))
        if(lo>hi)return SegmentIntersection.None
        val first=pointAt(lo); val last=pointAt(hi)
        return if(first.x==last.x && first.y==last.y) SegmentIntersection.Point(first) else SegmentIntersection.Overlap(Segment2(first,last))
    }
}
private fun onSegment(x: Double, y: Double, dx: Double, dy: Double, length2: Double, tolerance: Double): Boolean {
    if(length2==0.0)return x==0.0 && y==0.0
    val projection=(x*dx+y*dy)/length2
    return projection>=-tolerance && projection<=1+tolerance && abs(x*dy-y*dx)<=tolerance*sqrt(length2)
}
public sealed interface SegmentIntersection {
    public data object None : SegmentIntersection
    public data class Point(public val point: Vec2) : SegmentIntersection
    /** Ordered along the receiver segment. */
    public data class Overlap(public val segment: Segment2) : SegmentIntersection
}
