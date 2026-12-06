package com.mcal.ui.widget

import com.mcal.ui.layout.UiModifier
import com.mcal.ui.theme.UiTextStyle

/** A keyed declaration. Only UiScene owns mutable interaction/layout state. */
internal sealed class UiNode(val key: String, val modifier: UiModifier) {
    internal var localTheme: com.mcal.ui.theme.UiTheme? = null
    class Skeleton(
        key: String,
        modifier: UiModifier,
        val radius: Float,
        val color: Int?,
        val highlightColor: Int?,
    ) : UiNode(key, modifier)

    class Drawing(
        key: String,
        modifier: UiModifier,
        val onDraw: com.mcal.ui.graphics.drawscope.DrawScope.() -> Unit,
    ) : UiNode(key, modifier)

    public open class Group(
        key: String,
        modifier: UiModifier,
        public val axis: Axis,
        public val gap: Float,
        public val children: List<UiNode>,
        public val card: Boolean = false,
        public val scrollable: Boolean = false,
        public val surfaceColor: Int? = null,
        public val radius: Float? = null,
        public val verticalAlignment: com.mcal.ui.layout.UiVerticalAlignment =
            com.mcal.ui.layout.UiVerticalAlignment.Top,
        public val tooltip: String? = null,
        public val horizontalArrangement: com.mcal.ui.layout.UiHorizontalArrangement =
            com.mcal.ui.layout.UiHorizontalArrangement.Start,
        public val horizontalAlignment: com.mcal.ui.layout.UiHorizontalAlignment =
            com.mcal.ui.layout.UiHorizontalAlignment.Start,
    ) : UiNode(key, modifier)

    internal class Refresh(
        key: String,
        modifier: UiModifier,
        children: List<UiNode>,
        val state: com.mcal.ui.PullToRefreshState,
    ) : Group(key, modifier, Axis.Overlay, 0f, children)

    internal class TabStrip(
        key: String,
        modifier: UiModifier,
        children: List<UiNode>,
        scrollable: Boolean = false,
        gap: Float = 4f,
    ) :
        Group(
            key,
            modifier,
            Axis.Horizontal,
            gap,
            children,
            scrollable = scrollable,
            verticalAlignment = com.mcal.ui.layout.UiVerticalAlignment.CenterVertically,
        )

    internal class Dialog(
        key: String,
        modifier: UiModifier,
        children: List<UiNode>,
        val label: String,
        val dismiss: () -> Unit,
        val maximumHeight: Float,
        val scrim:Int=0x66000000,
        card:Boolean=true,
        gap:Float=12f,
    ) : Group(key, modifier, Axis.Vertical, gap, children, card = card)

    internal class LazyList(
        key: String,
        modifier: UiModifier,
        gap: Float,
        val runtime: com.mcal.ui.lazy.UiLazyRuntime,
        axis: Axis,
    ) : Group(key, modifier, axis, gap, emptyList(), scrollable = true)

    public class Text(
        key: String,
        modifier: UiModifier,
        public val text: String,
        public val style: UiTextStyle,
        public val color: Int?,
        val maxLines: Int = Int.MAX_VALUE,
        val annotated:com.mcal.ui.text.AnnotatedString?=null,
        val spanClick:((String?)->Unit)?=null,
    ) : UiNode(key, modifier)

    public class Button(
        key: String,
        modifier: UiModifier,
        public val label: String,
        public val enabled: Boolean,
        public val kind: UiButtonStyle,
        public val onClick: () -> Unit,
        public val content: Group? = null,
        public val selected: Boolean? = null,
        val keepPointerFocus: Boolean = false,
        val contentPadding: Float = 12f,
        val radius: Float? = null,
        val iconPadding: Boolean = false,
        val tabIndicator: Boolean = true,
        val contentInsets: com.mcal.ui.layout.PaddingValues? = null,
    ) : UiNode(key, modifier)

    public class Toggle(
        key: String,
        modifier: UiModifier,
        public val label: String,
        public val checked: Boolean,
        public val enabled: Boolean,
        public val onChange: (Boolean) -> Unit,
        public val compact: Boolean = false,
    ) : UiNode(key, modifier)

    public class Slider(
        key: String,
        modifier: UiModifier,
        public val label: String,
        public val value: Float,
        public val range: ClosedFloatingPointRange<Float>,
        public val steps: Int,
        public val enabled: Boolean,
        public val onChange: (Float) -> Unit,
        public val onStep: ((Boolean) -> Unit)? = null,
        public val showLabel: Boolean = true,
        public val circular: Boolean = false,
        public val showThumb: Boolean = true,
        public val style: UiSliderStyle? = null,
    ) : UiNode(key, modifier)

    public class TextField(
        key: String,
        modifier: UiModifier,
        public val label: String,
        public val value: String,
        public val enabled: Boolean,
        public val onChange: (String) -> Unit,
        public val onSubmit: () -> Unit,
        public val isError: Boolean = false,
        val hint: String = label,
        val outlined: Boolean = true,
        val floatingLabel: Boolean = true,
        public val visualTransformation: com.mcal.ui.text.VisualTransformation =
            com.mcal.ui.text.VisualTransformation.None,
        val singleLine: Boolean = true,
        val minLines: Int = 1,
        val maxLines: Int = Int.MAX_VALUE,
        val editingValue: com.mcal.ui.text.input.TextFieldValue? = null,
        val onEditingChange: ((com.mcal.ui.text.input.TextFieldValue) -> Unit)? = null,
        public val readOnly: Boolean = false,
    ) : UiNode(key, modifier)

    public class Progress

    constructor(
        key: String,
        modifier: UiModifier,
        public val value: Float,
        public val color: Int? = null,
        public val trackColor: Int? = null,
    ) : UiNode(key, modifier)

    class Space(key: String, modifier: UiModifier) : UiNode(key, modifier)

    class Divider(
        key: String,
        modifier: UiModifier,
        val vertical: Boolean,
        val thickness: Float,
        val color: Int?,
    ) : UiNode(key, modifier)

    class Icon(
        key: String,
        modifier: UiModifier,
        val image: UiIcon,
        val description: String?,
        val tint: Int?,
    ) : UiNode(key, modifier)

    class Choice(
        key: String,
        modifier: UiModifier,
        val label: String,
        val checked: Boolean,
        val radio: Boolean,
        val enabled: Boolean,
        val onClick: () -> Unit,
    ) : UiNode(key, modifier)

    class Image

    constructor(
        key: String,
        modifier: UiModifier,
        val image: UiImage,
        val description: String?,
        val tint: Int,
        val contentScale: UiContentScale = UiContentScale.Fit,
        val radius: Float = 0f,
        val alignment: com.mcal.ui.layout.UiAlignment = com.mcal.ui.layout.Alignment.Center,
    ) : UiNode(key, modifier)

    class CircularProgress(key: String, modifier: UiModifier, val value: Float?) :
        UiNode(key, modifier)

    public enum class Axis {
        Horizontal,
        Vertical,
        Overlay,
    }
}
