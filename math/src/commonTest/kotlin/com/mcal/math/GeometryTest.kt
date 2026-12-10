package com.mcal.math

import kotlin.test.*

class GeometryTest {
    @Test fun finiteVectorsNormalizeWithoutOverflow() {
        val n = assertNotNull(Vec3(Double.MAX_VALUE,Double.MAX_VALUE,0.0).normalized())
        assertEquals(1.0,n.length(),1e-14)
        assertNull(Vec2(0.0,0.0).normalized())
        assertFailsWith<IllegalArgumentException> { Vec2(Double.POSITIVE_INFINITY,0.0) }
        assertFailsWith<IllegalArgumentException> { Vec2(1.0,2.0)/0.0 }
    }
    @Test fun closedBoundsAndDegenerateCirclesIntersect() {
        val a=Rect2(0.0,0.0,2.0,2.0); val b=Rect2(2.0,1.0,4.0,3.0)
        assertEquals(Rect2(2.0,1.0,2.0,2.0),a.intersection(b))
        assertTrue(a.contains(Vec2(2.0,2.0)))
        assertTrue(a.intersects(Segment2(Vec2(-1.0,1.0),Vec2(3.0,1.0))))
        assertFalse(a.intersects(Segment2(Vec2(-1.0,3.0),Vec2(3.0,3.0))))
        assertTrue(Circle2(Vec2(0.0,0.0),1.0).intersects(Circle2(Vec2(2.0,0.0),1.0)))
        assertTrue(Circle2(Vec2(1.0,1.0),0.0).intersects(a))
        assertTrue(Circle2(Vec2(0.0,0.0),1.0).intersects(Segment2(Vec2(-2.0,1.0),Vec2(2.0,1.0))))
        assertFalse(Circle2(Vec2(0.0,0.0),1.0).intersects(Segment2(Vec2(2.0,2.0),Vec2(3.0,2.0))))
    }
    @Test fun segmentCrossingOverlapAndPointSegments() {
        val horizontal=Segment2(Vec2(0.0,0.0),Vec2(4.0,0.0))
        assertEquals(SegmentIntersection.Point(Vec2(2.0,0.0)), horizontal.intersection(Segment2(Vec2(2.0,-1.0),Vec2(2.0,1.0))))
        assertEquals(SegmentIntersection.Overlap(Segment2(Vec2(1.0,0.0),Vec2(3.0,0.0))), horizontal.intersection(Segment2(Vec2(3.0,0.0),Vec2(1.0,0.0))))
        assertEquals(SegmentIntersection.Point(Vec2(2.0,0.0)), horizontal.intersection(Segment2(Vec2(2.0,0.0),Vec2(2.0,0.0))))
        assertEquals(SegmentIntersection.None, horizontal.intersection(Segment2(Vec2(5.0,0.0),Vec2(6.0,0.0))))
        val huge=Double.MAX_VALUE
        assertEquals(SegmentIntersection.Point(Vec2(0.0,0.0)),
            Segment2(Vec2(-huge,0.0),Vec2(huge,0.0)).intersection(Segment2(Vec2(0.0,-huge),Vec2(0.0,huge))))
    }
}
