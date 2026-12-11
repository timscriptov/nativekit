package com.mcal.text

import kotlinx.serialization.json.*

public data class TextFontRun(public val start:Int,public val end:Int,public val family:String?=null,public val weight:Int?=null,public val italic:Boolean?=null)
public data class TextInlineAttachment(public val start:Int,public val end:Int,public val width:Float,public val height:Float,public val baseline:Float?=null)
public data class TextPlacedAttachment(public val index:Int,public val start:Int,public val end:Int,public val bounds:TextRect)
/** Source UTF16 ranges are sorted, nonoverlapping and grapheme aligned. Attachments replace one grapheme. */
public data class TextLayoutOptions(public val fontRuns:List<TextFontRun> = emptyList(),public val attachments:List<TextInlineAttachment> = emptyList()) {
    public val isEmpty:Boolean get()=fontRuns.isEmpty()&&attachments.isEmpty()
    internal fun encode():ByteArray {
        require(fontRuns.size<=1024&&attachments.size<=2048)
        fun validate(start:Int,end:Int,previous:Int) {require(start>=previous&&end>start)}
        var previous=0
        for(run in fontRuns){validate(run.start,run.end,previous);previous=run.end;require(run.weight==null||run.weight in 1..1000);require(run.family==null||run.family.encodeToByteArray().size<=256)}
        previous=0
        for(image in attachments){validate(image.start,image.end,previous);previous=image.end;require(listOf(image.width,image.height).all{it.isFinite()&&it>0&&it<=4096});require(image.baseline==null||image.baseline.isFinite()&&image.baseline in 0f..4096f)}
        val json=buildJsonObject {
            put("fontRuns",buildJsonArray { for(run in fontRuns)add(buildJsonObject {put("start",run.start);put("end",run.end);run.family?.let{put("family",it)};run.weight?.let{put("weight",it)};run.italic?.let{put("italic",it)}}) })
            put("attachments",buildJsonArray { for(image in attachments)add(buildJsonObject {put("start",image.start);put("end",image.end);put("width",image.width);put("height",image.height);image.baseline?.let{put("baseline",it)}}) })
        }.toString().encodeToByteArray()
        require(json.size<=262144){"Text options exceed their byte limit"};return json
    }
}
