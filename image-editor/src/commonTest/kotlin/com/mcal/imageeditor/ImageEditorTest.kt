package com.mcal.imageeditor

import kotlin.test.*

class ImageEditorTest {
    @Test fun textMasksKeepTheirSourceAndApplyStraightAlphaOrARoundedBacking(){
        val mask=PixelImage(20,20,ByteArray(20*20*4))
        val center=(10*20+10)*4
        mask.rgba[center+3]=128.toByte()
        val before=mask.rgba.copyOf()
        val ink=colorText(mask,0x8064c832.toInt())
        assertContentEquals(byteArrayOf(100,200.toByte(),50,64),ink.rgba.copyOfRange(center,center+4))
        assertEquals(0,ink.rgba[3].toInt())
        val label=colorText(mask,0xff64c832.toInt(),background=true)
        assertEquals(255,label.rgba[center+3].toInt() and 255)
        assertEquals(0,label.rgba[3].toInt())
        assertContentEquals(before,mask.rgba)
        assertNotSame(mask.rgba,label.rgba)
    }
    private fun image(w:Int=4,h:Int=3)=PixelImage(w,h,ByteArray(w*h*4){i->when(i%4){0->(i*7%256).toByte();1->(i*11%256).toByte();2->(i*3%256).toByte();else->-1}})
    @Test fun neutralExportKeepsPixelsAndDoesNotMutateTheSource(){val source=image();val before=source.rgba.copyOf();val out=ImageEditor.render(source,EditSpec(),1280);assertContentEquals(before,out.rgba);assertContentEquals(before,source.rgba);assertNotSame(source.rgba,out.rgba)}
    @Test fun cropAndRotationUseTheSameOrientationInPreviewAndExport(){val source=image(4,2);val rotated=ImageEditor.render(source,EditSpec(quarterTurns=1),1280);assertEquals(2,rotated.width);assertEquals(4,rotated.height);assertContentEquals(source.rgba.copyOfRange(16,20),rotated.rgba.copyOfRange(0,4));val crop=ImageEditor.render(source,EditSpec(crop=Crop(0f,0f,.5f,1f)),1280);assertEquals(2,crop.width);assertContentEquals(source.rgba.copyOfRange(0,8),crop.rgba.copyOfRange(0,8))}
    @Test fun curvesAndHistogramAreChannelSpecific(){val source=PixelImage(1,1,byteArrayOf(100,120,(-116).toByte(),-1));val out=ImageEditor.render(source,EditSpec(curves=Curves(red=Curve(listOf(0f,0f,0f,0f,0f)))),1280);assertEquals(0,out.rgba[0].toInt());assertEquals(120,out.rgba[1].toInt());assertEquals(140,out.rgba[2].toInt() and 255);val h=ImageEditor.histogram(source);assertEquals(1,h.red[100]);assertEquals(1,h.blue[140]);assertEquals(1,h.luminance.sum())}
    @Test fun transparentLayersCompositeWithoutAWhitePhotoBackground(){val base=PixelImage(2,2,ByteArray(16){if(it%4==3)-1 else 0});val layer=PixelImage(1,1,byteArrayOf(-1,0,0,(-128).toByte()));val out=ImageEditor.render(base,EditSpec(layers=listOf(ImageLayer("red",layer,.5f,.5f,1f))),1280);assertTrue(out.rgba.filterIndexed{i,_->i%4==0}.all{(it.toInt() and 255) in 127..128});assertTrue(out.rgba.filterIndexed{i,_->i%4==1}.all{it==0.toByte()})}
    @Test fun blurPreservesUniformColorAndCancellationIsCooperative(){val source=PixelImage(20,20,ByteArray(1600){if(it%4==3)-1 else 80});val out=ImageEditor.render(source,EditSpec(blur=FocusBlur(BlurMode.RADIAL)),1280);assertContentEquals(source.rgba,out.rgba);var ticks=0;assertFailsWith<IllegalStateException>{ImageEditor.render(image(100,100),EditSpec(),1280){if(++ticks==3)error("cancelled")}}}
    @Test fun undoRedoSharesLayersAndAChangedBranchDropsRedo(){val history=EditHistory(2);val first=EditSpec();val second=first.copy(mirror=true);history.record(first);assertEquals(first,history.undo(second));assertEquals(second,history.redo(first));history.record(second);val third=second.copy(quarterTurns=1);assertEquals(second,history.undo(third));history.record(first);assertFalse(history.canRedo)}
    @Test fun malformedGeometryIsRejectedBeforeAllocation(){assertFailsWith<IllegalArgumentException>{Crop(right=Float.NaN)};assertFailsWith<IllegalArgumentException>{ImageEditor.render(image(),EditSpec(blur=FocusBlur(x=Float.NaN)),1280)};assertFailsWith<IllegalArgumentException>{PixelImage(Int.MAX_VALUE,4,ByteArray(0))}}
}
