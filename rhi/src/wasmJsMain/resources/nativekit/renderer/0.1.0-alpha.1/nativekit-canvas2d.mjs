// Compatibility driver for the same bounded quad/image ABI as the wgpu renderer.
const leases = new WeakMap();
const MAX_EDGE=4096, MAX_BYTES=64*1024*1024, MAX_IMAGES=1024, MAX_DRAWS=100000;
const error=(status,message)=>Object.assign(new Error(message),{status});
const key=(low,high)=>`${high>>>0}:${low>>>0}`;
const canvasFor=id=>id===null?document.createElement('canvas'):document.getElementById(id);
export function canvasRendererInUse(id) { return id!==null && leases.has(canvasFor(id)); }
export function browserGpuAvailable() {
    if(globalThis.navigator?.gpu) return true;
    try {const probe=document.createElement('canvas'), gl=probe.getContext('webgl2');
        if(!gl)return false;gl.getExtension('WEBGL_lose_context')?.loseContext();return true;
    } catch {return false;}
}
function dimensions(width,height,empty=false) {
    if(!Number.isInteger(width)||!Number.isInteger(height)||width<(empty?0:1)||height<(empty?0:1)||width>MAX_EDGE||height>MAX_EDGE||width*height*4>MAX_BYTES)
        throw error(-6,'Canvas dimensions exceed the compatibility renderer limits');
}
function rgba(red,green,blue,alpha) {return `rgba(${Math.round(red*255)},${Math.round(green*255)},${Math.round(blue*255)},${alpha})`;}
function packed(color) {return rgba((color>>>16&255)/255,(color>>>8&255)/255,(color&255)/255,(color>>>24)/255);}
function rounded(ctx,x,y,width,height,radius) {
    const r=Math.max(0,Math.min(radius,width/2,height/2));
    ctx.beginPath();ctx.moveTo(x+r,y);ctx.lineTo(x+width-r,y);ctx.quadraticCurveTo(x+width,y,x+width,y+r);
    ctx.lineTo(x+width,y+height-r);ctx.quadraticCurveTo(x+width,y+height,x+width-r,y+height);
    ctx.lineTo(x+r,y+height);ctx.quadraticCurveTo(x,y+height,x,y+height-r);
    ctx.lineTo(x,y+r);ctx.quadraticCurveTo(x,y,x+r,y);ctx.closePath();
}
function bitmap(width,height) {
    const canvas=document.createElement('canvas');canvas.width=width;canvas.height=height;
    const context=canvas.getContext('2d',{alpha:true});
    if(!context)throw error(-4,'Canvas 2D is unavailable');return {canvas,context};
}
export function createCanvasRenderer(id,width,height,scale) {
    dimensions(width,height);
    if(!Number.isFinite(scale)||scale<=0)throw error(-6,'Invalid canvas scale');
    const canvas=canvasFor(id);
    if(!(canvas instanceof HTMLCanvasElement))throw error(-6,'Renderer canvas was not found');
    if(leases.has(canvas))throw error(-6,'Canvas already has an active NativeKit renderer');
    const context=canvas.getContext('2d',{alpha:true,willReadFrequently:true});
    if(!context)throw error(-4,'Canvas is bound to another graphics context; a fresh canvas is required');
    const token={};leases.set(canvas,token);
    const images=new Map(),reads=new Set();let closed=false,suspended=false,bytes=0;
    let scratch=null;
    const alive=()=>{if(closed)throw error(-2,'Canvas context is closed');};
    const resize=(w,h,s)=>{
        alive();dimensions(w,h,true);if(!Number.isFinite(s)||s<=0)throw error(-6,'Invalid canvas scale');
        suspended=w===0||h===0;scale=s;
        if(!suspended){canvas.width=w;canvas.height=h;width=w;height=h;}
    };
    const temporary=(w,h)=>{
        w=Math.min(MAX_EDGE,Math.max(1,Math.ceil(w)));h=Math.min(MAX_EDGE,Math.max(1,Math.ceil(h)));dimensions(w,h);
        scratch??=bitmap(w,h);if(scratch.canvas.width!==w)scratch.canvas.width=w;if(scratch.canvas.height!==h)scratch.canvas.height=h;
        const ctx=scratch.context;ctx.setTransform(1,0,0,1,0,0);ctx.globalAlpha=1;ctx.globalCompositeOperation='source-over';ctx.filter='none';ctx.clearRect(0,0,w,h);return scratch;
    };
    try {resize(width,height,scale);} catch(failure){leases.delete(canvas);throw failure;}
    return Object.freeze({
        backend:7,adapterName:'Canvas 2D compatibility renderer',hardwareAccelerated:null,maxTextureSize:MAX_EDGE,
        resize,
        upload(low,high,w,h,mask,pixels) {
            alive();dimensions(w,h);const id=key(low,high);if(id==='0:0')throw error(-6,'Invalid image ID');
            if(pixels.byteLength!==w*h*(mask?1:4))throw error(-6,'Image dimensions do not match pixels');
            const previous=images.get(id),nextBytes=bytes-(previous?.bytes??0)+w*h*4;
            if(nextBytes>MAX_BYTES||!previous&&images.size>=MAX_IMAGES)throw error(-6,'Canvas image budget exceeded');
            const image=bitmap(w,h),data=image.context.createImageData(w,h);
            if(mask){for(let i=0;i<pixels.length;i++){data.data[i*4]=255;data.data[i*4+1]=255;data.data[i*4+2]=255;data.data[i*4+3]=pixels[i];}}
            else data.data.set(pixels);
            image.context.putImageData(data,0,0);images.set(id,{...image,bytes:w*h*4});bytes=nextBytes;
            if(previous){previous.canvas.width=0;previous.canvas.height=0;}
        },
        removeImage(low,high) {alive();const id=key(low,high),image=images.get(id);if(image){bytes-=image.bytes;image.canvas.width=0;image.canvas.height=0;images.delete(id);}},
        render(clear,floats,integers) {
            alive();const count=integers.length/3;
            if(!Number.isInteger(count)||count>MAX_DRAWS||floats.length!==count*20)throw error(-6,'Invalid quad batch');
            // Validate before changing the presented frame.
            for(let i=0;i<count;i++) {
                const v=floats.subarray(i*20,i*20+20),flags=integers[i*3+2];
                if(!v.every(Number.isFinite)||v[2]<0||v[3]<0||v[12]<0||v[13]<0||!Number.isInteger(v[14])||v[14]<0||v[14]>4||flags>1)
                    throw error(-6,'Invalid canvas quad');
                for(let c=4;c<8;c++)if(v[c]<0||v[c]>1)throw error(-6,'Invalid quad color');
                if((v[14]===2||v[14]===4)&&!images.has(key(integers[i*3],integers[i*3+1])))throw error(-6,'Quad image is not uploaded');
            }
            if(suspended)return 2;
            context.setTransform(1,0,0,1,0,0);context.globalCompositeOperation='copy';context.fillStyle=packed(clear);context.fillRect(0,0,width,height);context.globalCompositeOperation='source-over';
            context.setTransform(scale,0,0,scale,0,0);
            for(let i=0;i<count;i++) {
                const v=floats.subarray(i*20,i*20+20),brush=v[14],w=v[2],h=v[3];if(!w||!h)continue;
                context.save();
                try {
                    if(integers[i*3+2]) {context.beginPath();context.rect(v[16],v[17],Math.max(0,v[18]),Math.max(0,v[19]));context.clip();}
                    context.translate(v[0]+w/2,v[1]+h/2);context.rotate(v[15]);
                    const x=-w/2,y=-h/2;rounded(context,x,y,w,h,v[12]);
                    if(brush===0){context.fillStyle=rgba(v[4],v[5],v[6],v[7]);context.fill();}
                    else if(brush===1){context.clip();context.lineWidth=v[13]*2;context.strokeStyle=rgba(v[4],v[5],v[6],v[7]);context.stroke();}
                    else if(brush===3){
                        // Glass uses the available Canvas blur plus tint; refraction remains a GPU effect.
                        context.clip();const copy=temporary(w*scale,h*scale);
                        copy.context.drawImage(canvas,v[0]*scale,v[1]*scale,w*scale,h*scale,0,0,copy.canvas.width,copy.canvas.height);
                        context.filter='blur(8px)';context.drawImage(copy.canvas,x,y,w,h);context.filter='none';
                        context.fillStyle=rgba(v[4],v[5],v[6],v[7]);context.fillRect(x,y,w,h);
                    } else {
                        context.clip();const image=images.get(key(integers[i*3],integers[i*3+1])).canvas;
                        const sx=v[8]*image.width,sy=v[9]*image.height,sw=v[10]*image.width,sh=v[11]*image.height;
                        if(sw<=0||sh<=0)continue;
                        if(v[4]===1&&v[5]===1&&v[6]===1){context.globalAlpha=v[7];context.drawImage(image,sx,sy,sw,sh,x,y,w,h);}
                        else {
                            const tinted=temporary(w*scale,h*scale),ctx=tinted.context;
                            ctx.drawImage(image,sx,sy,sw,sh,0,0,tinted.canvas.width,tinted.canvas.height);
                            if(brush===4) {
                                const pixels=ctx.getImageData(0,0,tinted.canvas.width,tinted.canvas.height);
                                for(let p=0;p<pixels.data.length;p+=4)for(let c=0;c<4;c++)pixels.data[p+c]=Math.round(pixels.data[p+c]*v[4+c]);
                                ctx.putImageData(pixels,0,0);
                            } else {
                                ctx.globalCompositeOperation='source-in';ctx.fillStyle=rgba(v[4],v[5],v[6],v[7]);ctx.fillRect(0,0,tinted.canvas.width,tinted.canvas.height);
                            }
                            context.drawImage(tinted.canvas,x,y,w,h);
                        }
                    }
                } finally {context.restore();}
            }
            context.setTransform(1,0,0,1,0,0);return 0;
        },
        readPixels(signal) {
            alive();if(reads.size>=4)throw error(-6,'Too many pending canvas readbacks');
            const pixels=context.getImageData(0,0,width,height).data;
            // Match the common snapshot contract: premultiplied RGBA, top-to-bottom rows.
            for(let i=0;i<pixels.length;i+=4){const alpha=pixels[i+3]/255;for(let c=0;c<3;c++)pixels[i+c]=Math.round(pixels[i+c]*alpha);}
            const token={};reads.add(token);
            return Promise.resolve().then(()=>{alive();if(signal.aborted)throw error(-5,'Readback cancelled');return new Uint8Array(pixels.buffer);}).finally(()=>reads.delete(token));
        },
        close(){if(closed)return;closed=true;images.forEach(image=>{image.canvas.width=0;image.canvas.height=0;});images.clear();bytes=0;
            if(scratch){scratch.canvas.width=0;scratch.canvas.height=0;scratch=null;}
            canvas.width=0;canvas.height=0;if(leases.get(canvas)===token)leases.delete(canvas);},
        free(){},
    });
}
