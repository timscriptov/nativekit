package com.mcal.ui.text.input

import com.mcal.ui.text.AnnotatedString
import com.mcal.ui.text.TextRange

/**
 * Controlled editor value. A changed selection is explicit; an unchanged acknowledgement is inert.
 */
public class TextFieldValue(
    public val annotatedString: AnnotatedString,
    selection: TextRange = TextRange.Zero,
    composition: TextRange? = null,
) {
    public constructor(
        text: String = "",
        selection: TextRange = TextRange.Zero,
        composition: TextRange? = null,
    ) : this(AnnotatedString(text), selection, composition)

    public val text: String
        get() = annotatedString.text

    public val selection: TextRange = selection.coerceIn(0, text.length)
    public val composition: TextRange? = composition?.coerceIn(0, text.length)

    public fun copy(
        annotatedString: AnnotatedString = this.annotatedString,
        selection: TextRange = this.selection,
        composition: TextRange? = this.composition,
    ): TextFieldValue = TextFieldValue(annotatedString, selection, composition)

    public fun copy(
        text: String,
        selection: TextRange = this.selection,
        composition: TextRange? = this.composition,
    ): TextFieldValue = TextFieldValue(text, selection, composition)

    override fun equals(other: Any?): Boolean =
        other is TextFieldValue &&
            selection == other.selection &&
            composition == other.composition &&
            annotatedString == other.annotatedString

    override fun hashCode(): Int =
        (31 * annotatedString.hashCode() + selection.hashCode()) * 31 +
            (composition?.hashCode() ?: 0)
}
