package com.mcal.ui

import com.mcal.ui.geometry.UiRect
import com.mcal.ui.platform.testTag
import com.mcal.ui.render.UiTextMeasurer
import com.mcal.ui.runtime.UiScene
import com.mcal.ui.unit.dp
import kotlin.test.*

class ModifierContractTest {
    @Test fun canonicalDpChainsBranchWithoutMutatingTheirBaseOrTheEmptyRoot() {
        val base = Modifier.width(80.dp).height(32.dp).padding(4.dp)
        val branch = base.padding(10.dp).offset(3.dp, 5.dp)
        val scene = UiScene(UiTextMeasurer { text, _ -> text.length * 8f })
        try {
            scene.setContent {
                Column(Modifier.width(100.dp), gap = 0f) {
                    Box(base.testTag("base")) { Spacer(Modifier.size(8.dp).testTag("baseChild")) }
                    Box(branch.testTag("branch")) { Spacer(Modifier.size(8.dp).testTag("branchChild")) }
                    Box(Modifier.size(12.dp).testTag("root")) {}
                }
            }
            scene.prepare(100f, 120f)
            assertEquals(UiRect(0f, 0f, 80f, 32f), scene.bounds("base"))
            assertEquals(UiRect(4f, 4f, 8f, 8f), scene.bounds("baseChild"))
            assertEquals(UiRect(3f, 37f, 80f, 32f), scene.bounds("branch"))
            assertEquals(UiRect(13f, 47f, 8f, 8f), scene.bounds("branchChild"))
            assertEquals(UiRect(0f, 64f, 12f, 12f), scene.bounds("root"))
        } finally { scene.close() }
    }

    @Test fun preferredRequiredAndFillWrapOrderKeepTheirExistingConstraintBehavior() {
        val scene = UiScene(UiTextMeasurer { text, _ -> text.length * 8f })
        try {
            scene.setContent {
                Column(Modifier.width(100.dp), gap = 0f) {
                    Box(Modifier.requiredWidth(240.dp).width(80.dp).height(10.dp).testTag("preferred")) {}
                    Box(Modifier.width(80.dp).requiredWidth(240.dp).height(10.dp).testTag("required")) {}
                    Column(Modifier.fillMaxWidth().wrapContentWidth().testTag("wrap"), gap = 0f) { Spacer(Modifier.size(12.dp)) }
                    Column(Modifier.wrapContentWidth().fillMaxWidth().testTag("fill"), gap = 0f) { Spacer(Modifier.size(12.dp)) }
                }
            }
            scene.prepare(100f, 100f)
            assertEquals(80f, assertNotNull(scene.bounds("preferred")).width)
            assertEquals(240f, assertNotNull(scene.bounds("required")).width)
            assertEquals(12f, assertNotNull(scene.bounds("wrap")).width)
            assertEquals(100f, assertNotNull(scene.bounds("fill")).width)
        } finally { scene.close() }
    }
}
