# Math

Pure Kotlin common math for all NativeKit targets. `Vec2`, `Vec3` and `Vec4` have finite immutable
components; vector operations that would construct a non-finite result throw. Scalar dot products,
cross products and lengths follow IEEE Double arithmetic and can overflow. Normalizing a zero vector
returns null; normalization scales components to avoid overflow for very large finite vectors.

`Mat3` and `Mat4` copy column-major arrays at input and output. `matrix[row, column]` indexes a
column-vector transform, and `A * B` applies B first. Matrix construction/multiplication rejects
non-finite components. `inverse()` returns null for an exact zero pivot or an unrepresentable
intermediate/result; it uses scaled pivot selection but does not estimate conditioning, so callers
should not treat the presence of an inverse as a numerical accuracy guarantee. Projective point
transforms return null when the homogeneous divisor is zero or the result is non-finite.

`Rect2` has ordered finite edges and uses closed bounds, so touching edges intersect and a point
rectangle is valid. `Circle2` permits radius zero. Segment intersections distinguish no intersection,
one point, and collinear overlap; overlaps follow the receiver's direction. The finite nonnegative
relative tolerance applies to near-parallel and collinear decisions, while bounding-box overlap is
exact. Floating-point near-degenerate cases remain approximate.

`lerp` is unclamped, while `smoothstep` and cubic Bézier input clamp to their intervals. Bézier x
control points are in [0,1], y controls can overshoot, and a bounded bisection solves the x parameter.
`wrapRadians` returns [0,2π), and `shortestRotation` returns (-π,π], choosing positive π for the tie.
Exponential damping accepts nonnegative rate and elapsed seconds and uses a stable small-step formula.
All scalar inputs must be finite; extrapolation and scalar arithmetic can overflow.

Root integration must register `:math` and its standard multiplatform targets. Source tests are
included, but compilation and host/device execution have not been run in this worktree.
