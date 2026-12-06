package com.mcal.ui.text

/** One output code unit per input code unit keeps existing caret/IME offsets stable. */
public interface VisualTransformation {
    public fun filter(value: String): String

    public val sensitive: Boolean
        get() = false

    public object None : VisualTransformation {
        override fun filter(value: String): String = value
    }
}

public class PasswordVisualTransformation(private val mask: Char = '\u2022') :
    VisualTransformation {
    override val sensitive: Boolean
        get() = true

    override fun filter(value: String): String = mask.toString().repeat(value.length)
}
