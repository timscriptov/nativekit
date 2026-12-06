package com.mcal.ui.layout

import com.mcal.emoji.EmojiUnicode
import com.mcal.ui.render.UiTextMeasurer
import com.mcal.ui.text.AnnotatedString
import com.mcal.ui.text.SpanStyle
import com.mcal.ui.text.font.FontStyle
import com.mcal.ui.theme.UiTextStyle

/** One measured snapshot is shared by drawing, hit-testing and accessibility. No platform HTML. */
internal class UiRichText(val lines:List<Line>,val truncated:Boolean=false) {
    data class Run(val text:String,val x:Float,val width:Float,val style:UiTextStyle,val span:SpanStyle)
    data class Line(val runs:List<Run>,val width:Float)
    val width:Float get()=lines.maxOfOrNull{it.width} ?: 0f
    fun tagAt(x:Float,y:Float,lineHeight:Float):String? {
        val line=lines.getOrNull((y/lineHeight).toInt().takeIf{y>=0} ?: return null) ?: return null
        return line.runs.firstOrNull{x>=it.x && x<it.x+it.width}?.span?.tag
    }
    companion object {
        fun layout(value:AnnotatedString,style:UiTextStyle,width:Float,measure:UiTextMeasurer,maxLines:Int=Int.MAX_VALUE):UiRichText {
            if(width<=0 || value.isEmpty())return UiRichText(emptyList())
            val boundaries=(listOf(0,value.length)+value.spanStyles.flatMap{listOf(it.start,it.end)}).distinct().sorted()
            data class Atom(val text:String,val style:UiTextStyle,val span:SpanStyle)
            val atoms=ArrayList<Atom>()
            boundaries.zipWithNext().forEach{(start,end)->
                val spans=value.spanStyles.filter{it.start<=start && it.end>=end}.map{it.item}
                val span=SpanStyle(color=spans.lastOrNull{it.color!=null}?.color,fontStyle=spans.lastOrNull{it.fontStyle!=null}?.fontStyle,
                    emphasized=spans.any{it.emphasized},underline=spans.any{it.underline},strike=spans.any{it.strike},monospace=spans.any{it.monospace},
                    background=spans.lastOrNull{it.background!=null}?.background,tag=spans.lastOrNull{it.hidden && it.tag!=null}?.tag ?: spans.lastOrNull{it.tag!=null}?.tag,hidden=spans.any{it.hidden})
                val font=style.copy(emphasized=style.emphasized||span.emphasized,italic=style.italic||span.fontStyle==FontStyle.Italic,fontFamily=if(span.monospace)"mono" else style.fontFamily)
                val part=value.text.substring(start,end)
                val ranges=runCatching{EmojiUnicode.ranges(part).map{it.start until it.end}}.getOrElse{part.indices.map{it..it}}
                ranges.forEach{atoms+=Atom(part.substring(it.first,it.last+1),font,span)}
            }
            val lines=ArrayList<Line>();var runs=ArrayList<Run>();var used=0f
            fun flush(){lines+=Line(runs.toList(),used);runs=ArrayList();used=0f}
            fun append(atom:Atom){
                val last=runs.lastOrNull()
                if(last!=null && last.style==atom.style && last.span==atom.span){val joined=last.text+atom.text;val advance=measure.width(joined,atom.style);runs[runs.lastIndex]=last.copy(text=joined,width=advance);used+=advance-last.width}
                else {val advance=measure.width(atom.text,atom.style);runs+=Run(atom.text,used,advance,atom.style,atom.span);used+=advance}
            }
            var i=0
            while(i<atoms.size && lines.size<maxLines){
                if(atoms[i].text=="\n"){flush();i++;continue}
                var end=i+1
                if(!atoms[i].text.all{it.isWhitespace()})while(end<atoms.size && !atoms[end].text.any{it.isWhitespace()})end++
                // Look ahead at a word, retaining kerning within each styled run.
                var tokenWidth=0f;var at=i
                while(at<end){var stop=at+1;while(stop<end && atoms[stop].style==atoms[at].style && atoms[stop].span==atoms[at].span)stop++
                    tokenWidth+=measure.width(atoms.subList(at,stop).joinToString(""){it.text},atoms[at].style);at=stop}
                if(used>0 && used+tokenWidth>width && !atoms[i].text.all{it.isWhitespace()})flush()
                while(i<end && lines.size<maxLines){val atom=atoms[i++];val advance=measure.width(atom.text,atom.style)
                    if(used>0 && used+advance>width){flush();if(lines.size>=maxLines)break}
                    if(used==0f && atom.text.all{it.isWhitespace()} && atom.style.fontFamily!="mono")continue
                    append(atom)
                }
            }
            if(runs.isNotEmpty() && lines.size<maxLines)flush()
            if(atoms.lastOrNull()?.text=="\n" && lines.size<maxLines)flush()
            return UiRichText(lines,i<atoms.size)
        }
    }
}
