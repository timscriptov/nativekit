package com.mcal.ui.widget

/** Visual shape only; pointer, keyboard, focus and accessibility remain the same Slider control. */
public data class UiSliderStyle(
    public val thumbWidth:Float=4f,
    public val thumbHeight:Float=28f,
    public val thumbRadius:Float=2f,
    public val trackColor:Int?=null,
    public val activeColor:Int?=null,
    public val thumbColor:Int?=null,
    public val fromZero:Boolean=false,
){
    init{require(thumbWidth.isFinite() && thumbWidth>0f && thumbHeight.isFinite() && thumbHeight>0f && thumbRadius.isFinite() && thumbRadius>=0f)}
}
