package com.mcal.math

import kotlin.math.PI
import kotlin.test.*

class MatrixTest {
    private fun near(expected: Double, actual: Double) = assertEquals(expected, actual, 1e-10)
    @Test fun columnMajorOwnershipAndCompositionOrder() {
        val source = doubleArrayOf(1.0,0.0,0.0, 0.0,1.0,0.0, 3.0,4.0,1.0)
        val translation = Mat3.fromColumnMajor(source)
        source[6] = 900.0
        val exported = translation.toColumnMajorArray(); exported[7] = 900.0
        assertEquals(3.0, translation[0,2]); assertEquals(4.0, translation[1,2])
        val combined = translation * Mat3.scale(2.0,3.0)
        assertEquals(Vec2(5.0,7.0), combined.transformPoint(Vec2(1.0,1.0)))
        assertEquals(Vec2(8.0,15.0), (Mat3.scale(2.0,3.0) * translation).transformPoint(Vec2(1.0,1.0)))
    }
    @Test fun rotationsAndInversesUseColumnVectors() {
        val m = Mat4.translation(2.0,3.0,4.0) * Mat4.rotationZ(PI/2) * Mat4.scale(2.0,3.0,4.0)
        val point = assertNotNull(m.transformPoint(Vec3(1.0,0.0,1.0)))
        near(2.0,point.x); near(5.0,point.y); near(8.0,point.z)
        val restored = assertNotNull(assertNotNull(m.inverse()).transformPoint(point))
        near(1.0,restored.x); near(0.0,restored.y); near(1.0,restored.z)
        val rotation = Mat3.rotation(PI/2)
        val p = assertNotNull(rotation.transformPoint(Vec2(1.0,0.0)))
        near(0.0,p.x); near(1.0,p.y)
        val original = assertNotNull(assertNotNull(rotation.inverse()).transformPoint(p))
        near(1.0,original.x); near(0.0,original.y)
    }
    @Test fun singularUnrepresentableAndInvalidInputsAreExplicit() {
        assertNull(Mat3.scale(0.0,1.0).inverse())
        assertNull(Mat4.scale(1.0,0.0,1.0).inverse())
        assertNull(Mat3.scale(Double.MIN_VALUE,1.0).inverse())
        assertFailsWith<IllegalArgumentException> { Mat4.fromColumnMajor(DoubleArray(16) { Double.NaN }) }
        assertFailsWith<IllegalArgumentException> { Mat3.fromColumnMajor(DoubleArray(8)) }
        val source = Mat4.identity().toColumnMajorArray()
        val identity = Mat4.fromColumnMajor(source)
        source[0] = 2.0
        val returned = identity.toColumnMajorArray(); returned[5] = 3.0
        assertEquals(1.0,identity[0,0]); assertEquals(1.0,identity[1,1])
        val atInfinity = Mat3.fromColumnMajor(doubleArrayOf(1.0,0.0,0.0, 0.0,1.0,0.0, 0.0,0.0,0.0))
        assertNull(atInfinity.transformPoint(Vec2(1.0,1.0)))
    }
}
