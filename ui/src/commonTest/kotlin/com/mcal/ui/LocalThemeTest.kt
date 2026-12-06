package com.mcal.ui

import com.mcal.ui.geometry.UiRect
import com.mcal.ui.render.*
import com.mcal.ui.runtime.UiScene
import com.mcal.ui.theme.*
import com.mcal.ui.widget.UiImage
import kotlin.test.*

class LocalThemeTest {
    @Test fun anOverlayInheritsTheLocalThemeOfItsOpeningScreen(){
        val scene=UiScene(UiTextMeasurer{value,_->value.length*8f});scene.theme=UiTheme(colors=UiColors.Light)
        scene.setContent { WithTheme(theme.copy(colors=UiColors.Dark)) { BottomSheet({},240f){Text("overlay text")} } }
        scene.prepare(390f,844f);val canvas=ThemeCanvas();scene.draw(canvas)
        assertEquals(UiColors.Dark.onSurface,canvas.texts["overlay text"])
        assertEquals(UiColors.Light,scene.theme.colors)
    }
    @Test fun anEditorKeepsItsDarkTextFieldsInsideALightApplication() {
        val scene=UiScene(UiTextMeasurer{value,_->value.length*8f})
        scene.theme=UiTheme(colors=UiColors.Light)
        scene.setContent { Column(Modifier.fillMaxSize()) {
            Text("outside")
            WithTheme(theme.copy(colors=UiColors.Dark)) {
                Column { Text("inside");TextField("input text",{},Modifier.fillMaxWidth().height(56f)) }
            }
        } }
        scene.prepare(390f,844f);val canvas=ThemeCanvas();scene.draw(canvas)
        assertEquals(UiColors.Light.onSurface,canvas.texts["outside"])
        assertEquals(UiColors.Dark.onSurface,canvas.texts["inside"])
        assertEquals(UiColors.Dark.onSurface,canvas.texts["input text"])
        assertEquals(UiColors.Light,scene.theme.colors)
    }
}
private class ThemeCanvas:UiCanvas {
    val texts=mutableMapOf<String,Int>()
    override fun pushClip(rect:UiRect){};override fun popClip(){}
    override fun roundRect(rect:UiRect,radius:Float,color:Int){};override fun strokeRoundRect(rect:UiRect,radius:Float,width:Float,color:Int){}
    override fun line(x1:Float,y1:Float,x2:Float,y2:Float,width:Float,color:Int){};override fun glassRect(rect:UiRect,radius:Float,tint:Int){}
    override fun image(image:UiImage,rect:UiRect,tint:Int){};override fun image(image:UiImage,rect:UiRect,tint:Int,source:UiRect,cornerRadius:Float){}
    override fun text(text:String,x:Float,y:Float,style:UiTextStyle,color:Int){texts[text]=color}
}
