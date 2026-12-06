package com.mcal.ui.platform

import com.mcal.ui.Modifier

/** Optional automation/semantics identity; ordinary application widgets need no explicit key. */
public fun Modifier.testTag(tag: String): Modifier {
    require(tag.isNotBlank())
    return copy(testTag = tag)
}
