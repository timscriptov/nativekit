package contract

import com.mcal.ui.Modifier
import com.mcal.ui.UiScope
import com.mcal.ui.layout.UiModifier
import com.mcal.ui.runtime.UiScene

// These implementation details must remain unavailable to ordinary applications.
private val legacyModifier: UiModifier? = null
private val rawModifierConstruction: Modifier = Modifier()
private val rawModifierWidth: Float? = Modifier.width
private val leakedUiScope: UiScope? = null
private val leakedUiScene: UiScene? = null
