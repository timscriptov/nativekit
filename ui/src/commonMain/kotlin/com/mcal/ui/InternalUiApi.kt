package com.mcal.ui

/** SDK implementation boundary. Applications use composables, state and Modifier instead. */
@RequiresOptIn(
    message = "This API belongs to the NativeKit UI engine and can change independently of the application UI API.",
    level = RequiresOptIn.Level.ERROR,
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY,
    AnnotationTarget.CONSTRUCTOR, AnnotationTarget.TYPEALIAS)
public annotation class InternalUiApi
