package com.mcal.math

import kotlin.math.PI
import kotlin.test.*

class InterpolationTest {
    @Test fun stableEndpointsAndExtremeMidpoints() {
        assertEquals(0.0,lerp(-Double.MAX_VALUE,Double.MAX_VALUE,.5))
        assertEquals(.5,smoothstep(-Double.MAX_VALUE,Double.MAX_VALUE,0.0),1e-14)
        assertEquals(0.0,smoothstep(0.0,1.0,-1.0))
        assertEquals(1.0,smoothstep(0.0,1.0,2.0))
        assertEquals(10.0,exponentialDamp(0.0,10.0,Double.MAX_VALUE,2.0))
        assertFailsWith<IllegalArgumentException> { smoothstep(1.0,1.0,1.0) }
    }
    @Test fun shortestAngleAndBezierEndpoints() {
        assertEquals(PI,shortestRotation(0.0,-PI),1e-14)
        assertEquals(.2,shortestRotation(2*PI-.1,.1),1e-14)
        assertEquals(0.0,wrapRadians(-2*PI),1e-14)
        assertEquals(-Double.MIN_VALUE,shortestRotation(0.0,-Double.MIN_VALUE))
        assertEquals(0.0,wrapRadians(-Double.MIN_VALUE))
        val linear=CubicBezierEasing(0.0,0.0,1.0,1.0)
        assertEquals(.25,linear.transform(.25),1e-12)
        assertEquals(0.0,linear.transform(-2.0)); assertEquals(1.0,linear.transform(2.0))
        assertFailsWith<IllegalArgumentException> { CubicBezierEasing(-.1,0.0,1.0,1.0) }
    }
}
