package com.mcal.imageeditor

import kotlin.math.*

/** Straight-alpha RGBA, row-major. The owning editor never mutates a published image. */
public class PixelImage(public val width:Int,public val height:Int,public val rgba:ByteArray){init{require(width in 1..8192 && height in 1..8192 && width.toLong()*height<=16_777_216 && rgba.size==width*height*4)}}
public data class Point(public val x:Float,public val y:Float)
public data class Crop(public val left:Float=0f,public val top:Float=0f,public val right:Float=1f,public val bottom:Float=1f){init{require(listOf(left,top,right,bottom).all{it.isFinite() && it in 0f..1f} && right-left>=.05f && bottom-top>=.05f)}}
public data class Adjustments(public val enhance:Float=0f,public val brightness:Float=0f,public val contrast:Float=0f,public val saturation:Float=0f,public val warmth:Float=0f,public val fade:Float=0f,public val highlights:Float=0f,public val shadows:Float=0f,public val grain:Float=0f,public val vignette:Float=0f)
public enum class BlurMode { NONE, RADIAL, LINEAR }
public data class FocusBlur(public val mode:BlurMode=BlurMode.NONE,public val amount:Float=.5f,public val x:Float=.5f,public val y:Float=.5f,public val radius:Float=.25f,public val angle:Float=0f)
public data class Curve(public val values:List<Float> = listOf(0f,.25f,.5f,.75f,1f)){init{require(values.size==5 && values.all{it.isFinite() && it in 0f..1f})}}
public data class Curves(public val all:Curve=Curve(),public val red:Curve=Curve(),public val green:Curve=Curve(),public val blue:Curve=Curve())
public enum class Brush { PEN, MARKER, ARROW, NEON, ERASER }
public data class Stroke(public val points:List<Point>,public val color:Int=0xffff453a.toInt(),public val width:Float=.012f,public val brush:Brush=Brush.PEN)
public data class ImageLayer(public val id:String,public val image:PixelImage,public val x:Float=.5f,public val y:Float=.5f,public val width:Float=.35f,public val rotation:Float=0f,public val label:String?=null,public val font:String="sans",public val background:Boolean=false)
public data class EditSpec(public val crop:Crop=Crop(),public val quarterTurns:Int=0,public val mirror:Boolean=false,public val straighten:Float=0f,public val perspectiveX:Float=0f,public val perspectiveY:Float=0f,public val adjustments:Adjustments=Adjustments(),public val curves:Curves=Curves(),public val blur:FocusBlur=FocusBlur(),public val shadowTint:Int=0,public val highlightTint:Int=0,public val tintAmount:Float=.25f,public val strokes:List<Stroke> = emptyList(),public val layers:List<ImageLayer> = emptyList())
public data class Histogram(public val luminance:List<Int>,public val red:List<Int>,public val green:List<Int>,public val blue:List<Int>)

/** Bounded immutable undo history. Pixel buffers in layers are shared, never duplicated. */
public class EditHistory(private val maximum:Int=30){
    private val past=ArrayDeque<EditSpec>();private val future=ArrayDeque<EditSpec>()
    public fun record(previous:EditSpec){past.addLast(previous);while(past.size>maximum)past.removeFirst();future.clear()}
    public fun undo(current:EditSpec):EditSpec?=past.removeLastOrNull()?.also{future.addLast(current)}
    public fun redo(current:EditSpec):EditSpec?=future.removeLastOrNull()?.also{past.addLast(current)}
    public fun clear(){past.clear();future.clear()}
    public val canUndo:Boolean get()=past.isNotEmpty()
    public val canRedo:Boolean get()=future.isNotEmpty()
}
public object ImageEditor {
    public fun resize(source:PixelImage,edge:Int,checkpoint:()->Unit={}):PixelImage=transform(source,EditSpec(),edge,checkpoint)
    public fun render(source:PixelImage,spec:EditSpec,edge:Int=1280,checkpoint:()->Unit={}):PixelImage {
        require(edge in 32..4096 && spec.strokes.size<=100 && spec.layers.size<=32)
        require(listOf(spec.straighten,spec.perspectiveX,spec.perspectiveY,spec.tintAmount,spec.blur.amount,spec.blur.x,spec.blur.y,spec.blur.radius,spec.blur.angle).all{it.isFinite()})
        val image=transform(source,spec,edge,checkpoint)
        adjust(image,spec,checkpoint)
        val blurred=if(spec.blur.mode!=BlurMode.NONE && spec.blur.amount>0)boxBlur(image,maxOf(1,(minOf(image.width,image.height)*.035f*spec.blur.amount.coerceIn(0f,1f)).toInt()),checkpoint)else null
        if(blurred!=null){val b=spec.blur;val angle=b.angle/180f*PI.toFloat();val ca=cos(angle);val sa=sin(angle)
            for(y in 0 until image.height){if(y%16==0)checkpoint();for(x in 0 until image.width){val dx=(x.toFloat()/image.width-b.x)*image.width/minOf(image.width,image.height);val dy=(y.toFloat()/image.height-b.y)*image.height/minOf(image.width,image.height);val distance=if(b.mode==BlurMode.RADIAL)sqrt(dx*dx+dy*dy)else abs(dx*sa+dy*ca);val amount=((distance-b.radius.coerceIn(.03f,.7f))/maxOf(.025f,b.radius*.5f)).coerceIn(0f,1f);val at=(y*image.width+x)*4;for(c in 0..2)image.rgba[at+c]=mix(u(image.rgba[at+c]),u(blurred.rgba[at+c]),amount).toByte()}}
        }
        val base=if(spec.strokes.any{it.brush==Brush.ERASER})image.rgba.copyOf()else null
        for(stroke in spec.strokes){checkpoint();paint(image,stroke,base)}
        for(layer in spec.layers){checkpoint();composite(image,layer,checkpoint)}
        return image
    }
    public fun curveSamples(curve:Curve):List<Float> = lut(curve).map{it/255f}
    public fun histogram(image:PixelImage,checkpoint:()->Unit={}):Histogram {
        val channels=Array(4){IntArray(256)}
        for(y in 0 until image.height){if(y%32==0)checkpoint();for(x in 0 until image.width){val i=(y*image.width+x)*4;if(u(image.rgba[i+3])==0)continue;val r=u(image.rgba[i]);val g=u(image.rgba[i+1]);val b=u(image.rgba[i+2]);channels[0][((r*54+g*183+b*19) shr 8).coerceIn(0,255)]++;channels[1][r]++;channels[2][g]++;channels[3][b]++}}
        return Histogram(channels[0].toList(),channels[1].toList(),channels[2].toList(),channels[3].toList())
    }
    private fun u(b:Byte)=b.toInt() and 255
    private fun mix(a:Int,b:Int,t:Float)=(a+(b-a)*t).roundToInt().coerceIn(0,255)
    private fun transform(source:PixelImage,s:EditSpec,edge:Int,checkpoint:()->Unit):PixelImage {
        val turns=((s.quarterTurns%4)+4)%4;val rotatedW=if(turns%2==0)source.width else source.height;val rotatedH=if(turns%2==0)source.height else source.width
        val cw=rotatedW*(s.crop.right-s.crop.left);val ch=rotatedH*(s.crop.bottom-s.crop.top);val scale=minOf(1f,edge/maxOf(cw,ch));val w=maxOf(1,(cw*scale).roundToInt());val h=maxOf(1,(ch*scale).roundToInt())
        val out=PixelImage(w,h,ByteArray(w*h*4));val angle=s.straighten.coerceIn(-45f,45f)/180f*PI.toFloat();val ca=cos(angle);val sa=sin(angle)
        val zoom=abs(ca)+abs(sa)*maxOf(rotatedW.toFloat()/rotatedH,rotatedH.toFloat()/rotatedW)
        for(y in 0 until h){if(y%16==0)checkpoint();for(x in 0 until w){var nx=s.crop.left+(x+.5f)/w*(s.crop.right-s.crop.left);var ny=s.crop.top+(y+.5f)/h*(s.crop.bottom-s.crop.top)
            val px=(nx-.5f)/zoom;val py=(ny-.5f)/zoom;nx=.5f+(px*ca-py*sa)/(1+s.perspectiveY.coerceIn(-.7f,.7f)*py);ny=.5f+(px*sa+py*ca)/(1+s.perspectiveX.coerceIn(-.7f,.7f)*px)
            if(s.mirror)nx=1-nx
            val (sx,sy)=when(turns){1->ny to 1-nx;2->1-nx to 1-ny;3->1-ny to nx;else->nx to ny}
            sample(source,sx*source.width-.5f,sy*source.height-.5f,out.rgba,(y*w+x)*4)
        }};return out
    }
    private fun sample(image:PixelImage,x:Float,y:Float,out:ByteArray,at:Int){
        val fx=x.coerceIn(0f,(image.width-1).toFloat());val fy=y.coerceIn(0f,(image.height-1).toFloat());val x0=fx.toInt();val y0=fy.toInt();val x1=minOf(x0+1,image.width-1);val y1=minOf(y0+1,image.height-1);val tx=fx-x0;val ty=fy-y0
        for(c in 0..3){val a=u(image.rgba[(y0*image.width+x0)*4+c]);val b=u(image.rgba[(y0*image.width+x1)*4+c]);val d=u(image.rgba[(y1*image.width+x0)*4+c]);val e=u(image.rgba[(y1*image.width+x1)*4+c]);out[at+c]=((a+(b-a)*tx)*(1-ty)+(d+(e-d)*tx)*ty).roundToInt().coerceIn(0,255).toByte()}
    }
    private fun lut(curve:Curve)=IntArray(256){index->val p=index/255f*4;val k=p.toInt().coerceAtMost(3);val t=p-k;val b=curve.values[k];val c=curve.values[k+1];val a=if(k==0)2*b-c else curve.values[k-1];val d=if(k==3)2*c-b else curve.values[k+2];((.5f*((2*b)+(-a+c)*t+(2*a-5*b+4*c-d)*t*t+(-a+3*b-3*c+d)*t*t*t))*255).roundToInt().coerceIn(0,255)}
    private fun adjust(image:PixelImage,s:EditSpec,checkpoint:()->Unit){
        val a=s.adjustments;require(listOf(a.enhance,a.brightness,a.contrast,a.saturation,a.warmth,a.fade,a.highlights,a.shadows,a.grain,a.vignette).all{it.isFinite() && it in -1f..1f})
        val master=lut(s.curves.all);val curves=arrayOf(lut(s.curves.red),lut(s.curves.green),lut(s.curves.blue));val contrast=1+a.contrast*.9f+a.enhance*.25f;val saturation=1+a.saturation+a.enhance*.2f
        for(y in 0 until image.height){if(y%16==0)checkpoint();for(x in 0 until image.width){val at=(y*image.width+x)*4;val r=u(image.rgba[at]);val g=u(image.rgba[at+1]);val b=u(image.rgba[at+2]);val l=(r*.2126f+g*.7152f+b*.0722f)/255
            val shadow=(1-l).pow(3);val light=l.pow(3);val nx=(x.toFloat()/image.width-.5f)*2;val ny=(y.toFloat()/image.height-.5f)*2
            val vignette=(1-a.vignette.coerceAtLeast(0f)*.7f*(nx*nx+ny*ny).coerceIn(0f,1f));val noise=(((x*374761393+y*668265263) xor ((x*374761393+y*668265263) ushr 13)) and 255)/255f-.5f
            for(c in 0..2){val value=when(c){0->r;1->g;else->b};var v=(l+(value/255f-l)*saturation-.5f)*contrast+.5f+a.brightness*.35f+a.shadows*shadow*.4f+a.highlights*light*.4f
                v+=a.warmth*when(c){0->.12f;1->.015f;else->-.12f};v=v*(1-a.fade.coerceAtLeast(0f)*.4f)+a.fade.coerceAtLeast(0f)*.15f;v=v*vignette+noise*a.grain.coerceAtLeast(0f)*.15f
                var result=curves[c][master[(v*255).roundToInt().coerceIn(0,255)]]
                if(s.shadowTint!=0)result=mix(result,(s.shadowTint ushr ((2-c)*8)) and 255,shadow*s.tintAmount.coerceIn(0f,1f))
                if(s.highlightTint!=0)result=mix(result,(s.highlightTint ushr ((2-c)*8)) and 255,light*s.tintAmount.coerceIn(0f,1f))
                image.rgba[at+c]=result.toByte()
            }
        }}
    }
    private fun boxBlur(image:PixelImage,radius:Int,checkpoint:()->Unit):PixelImage {
        var src=image.rgba.copyOf();var dest=ByteArray(src.size);val w=image.width;val h=image.height
        repeat(3){for(horizontal in listOf(true,false)){val length=if(horizontal)w else h;val lines=if(horizontal)h else w
            for(line in 0 until lines){if(line%16==0)checkpoint();for(c in 0..3){var sum=0;var left=0;var right=-1
                for(i in 0 until length){val end=minOf(length-1,i+radius);while(right<end){right++;val at=if(horizontal)(line*w+right)*4 else (right*w+line)*4;sum+=u(src[at+c])};val start=maxOf(0,i-radius);while(left<start){val at=if(horizontal)(line*w+left)*4 else (left*w+line)*4;sum-=u(src[at+c]);left++};val at=if(horizontal)(line*w+i)*4 else (i*w+line)*4;dest[at+c]=(sum/(right-left+1)).toByte()}
            }};val old=src;src=dest;dest=old
        }};return PixelImage(w,h,src)
    }
    private fun blend(image:PixelImage,x:Int,y:Int,color:Int,coverage:Float=1f,restore:ByteArray?=null){
        if(x !in 0 until image.width || y !in 0 until image.height)return;val at=(y*image.width+x)*4;val a=((color ushr 24)/255f*coverage).coerceIn(0f,1f)
        for(c in 0..2)image.rgba[at+c]=mix(u(image.rgba[at+c]),if(restore!=null)u(restore[at+c])else(color ushr ((2-c)*8)) and 255,a).toByte()
        image.rgba[at+3]=mix(u(image.rgba[at+3]),if(restore!=null)u(restore[at+3])else 255,a).toByte()
    }
    private fun paint(image:PixelImage,stroke:Stroke,base:ByteArray?){
        require(stroke.points.size<=4096 && stroke.width.isFinite() && stroke.points.all{it.x.isFinite() && it.y.isFinite()})
        val radius=(stroke.width.coerceIn(.001f,.08f)*minOf(image.width,image.height)/2).coerceAtLeast(.5f)
        fun line(a:Point,b:Point,r:Float,color:Int){val ax=a.x*image.width;val ay=a.y*image.height;val bx=b.x*image.width;val by=b.y*image.height;val dx=bx-ax;val dy=by-ay;val length=dx*dx+dy*dy
            for(y in maxOf(0,floor(minOf(ay,by)-r-1).toInt())..minOf(image.height-1,ceil(maxOf(ay,by)+r+1).toInt()))for(x in maxOf(0,floor(minOf(ax,bx)-r-1).toInt())..minOf(image.width-1,ceil(maxOf(ax,bx)+r+1).toInt())){val t=if(length>0)((x-ax)*dx+(y-ay)*dy).div(length).coerceIn(0f,1f)else 0f;val distance=hypot(x-ax-t*dx,y-ay-t*dy);val coverage=(r+.5f-distance).coerceIn(0f,1f);if(coverage>0)blend(image,x,y,color,coverage,base.takeIf{stroke.brush==Brush.ERASER})}
        }
        val points=stroke.points;if(points.isEmpty())return
        val color=if(stroke.brush==Brush.MARKER)(stroke.color and 0xffffff) or 0x66000000 else if(stroke.brush==Brush.ERASER)-1 else stroke.color
        val pairs=if(points.size==1)listOf(points.first() to points.first())else points.zipWithNext()
        if(stroke.brush==Brush.NEON)pairs.forEach{(a,b)->line(a,b,radius*2.5f,(stroke.color and 0xffffff) or 0x30000000)}
        pairs.forEach{(a,b)->line(a,b,radius,color)}
        if(stroke.brush==Brush.ARROW && points.size>1){val a=points.first();val b=points.last();val angle=atan2((b.y-a.y)*image.height,(b.x-a.x)*image.width);val length=maxOf(radius*5,12f)
            for(sign in listOf(-1,1)){val end=Point(b.x-cos(angle+sign*.55f)*length/image.width,b.y-sin(angle+sign*.55f)*length/image.height);line(b,end,radius,color)}
        }
    }
    private fun composite(target:PixelImage,layer:ImageLayer,checkpoint:()->Unit){
        require(listOf(layer.x,layer.y,layer.width,layer.rotation).all{it.isFinite()});val w=layer.width.coerceIn(.02f,2f)*target.width;val h=w*layer.image.height/layer.image.width;val angle=layer.rotation/180f*PI.toFloat();val ca=cos(angle);val sa=sin(angle);val cx=layer.x*target.width;val cy=layer.y*target.height;val radius=hypot(w,h)/2;val pixel=ByteArray(4)
        for(y in maxOf(0,(cy-radius).toInt())..minOf(target.height-1,(cy+radius).toInt())){if(y%16==0)checkpoint();for(x in maxOf(0,(cx-radius).toInt())..minOf(target.width-1,(cx+radius).toInt())){val dx=x-cx;val dy=y-cy;val sx=(dx*ca+dy*sa)/w+.5f;val sy=(-dx*sa+dy*ca)/h+.5f;if(sx !in 0f..1f || sy !in 0f..1f)continue;sample(layer.image,sx*(layer.image.width-1),sy*(layer.image.height-1),pixel,0);val color=(u(pixel[3]) shl 24) or (u(pixel[0]) shl 16) or (u(pixel[1]) shl 8) or u(pixel[2]);blend(target,x,y,color)}}
    }
}

/** Color an RGBA alpha mask; the source stays unchanged. Background adds a rounded white backing. */
public fun colorText(mask:PixelImage,color:Int,background:Boolean=false):PixelImage {
    val out=ByteArray(mask.rgba.size)
    for(y in 0 until mask.height)for(x in 0 until mask.width){val i=(y*mask.width+x)*4;val alpha=(mask.rgba[i+3].toInt() and 255)/255f
        for(c in 0..2){val value=(color ushr ((2-c)*8)) and 255;out[i+c]=(if(background)255+(value-255)*alpha else value.toFloat()).toInt().toByte()}
        val radius=8f;val dx=maxOf(radius-x,0f,x-(mask.width-1-radius));val dy=maxOf(radius-y,0f,y-(mask.height-1-radius))
        out[i+3]=(if(background)if(dx*dx+dy*dy<=radius*radius)255 else 0 else (alpha*(color ushr 24)).toInt()).toByte()
    };return PixelImage(mask.width,mask.height,out)
}
