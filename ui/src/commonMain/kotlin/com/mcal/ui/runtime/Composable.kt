package com.mcal.ui.runtime

/**
 * Declares a function or lambda that participates in a NativeKit composition.
 * The NativeKit compiler plugin supplies stable call groups and checks composable call contexts.
 */
@MustBeDocumented
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.TYPE, AnnotationTarget.TYPE_PARAMETER,
    AnnotationTarget.PROPERTY_GETTER)
public annotation class Composable
