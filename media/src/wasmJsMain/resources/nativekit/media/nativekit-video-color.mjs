import {MediaEngineError} from './nativekit-media-engine.mjs';

// CPU frame reads have a precise sRGB contract. Browser YUV -> RGBA shortcuts
// can omit the transfer curve, so read the original planes and convert once.
const gamut = {
    bt709: [0.64,0.33,0.30,0.60,0.15,0.06],
    bt470bg: [0.64,0.33,0.29,0.60,0.15,0.06],
    smpte170m: [0.630,0.340,0.310,0.595,0.155,0.070],
    bt2020: [0.708,0.292,0.170,0.797,0.131,0.046],
    smpte432: [0.680,0.320,0.265,0.690,0.150,0.060],
};
function multiply(a,b){return a.map((row,i)=>row.map((_,j)=>a[i][0]*b[0][j]+a[i][1]*b[1][j]+a[i][2]*b[2][j]));}
function inverse(m){
    const [a,b,c]=m[0],[d,e,f]=m[1],[g,h,i]=m[2];
    const n=[[e*i-f*h,c*h-b*i,b*f-c*e],[f*g-d*i,a*i-c*g,c*d-a*f],[d*h-e*g,b*g-a*h,a*e-b*d]];
    const determinant=a*n[0][0]+b*n[1][0]+c*n[2][0];
    return n.map(row=>row.map(v=>v/determinant));
}
function rgbXyz(p){
    const m=[[],[],[]];for(let i=0;i<3;i++){const x=p[i*2],y=p[i*2+1];m[0].push(x/y);m[1].push(1);m[2].push((1-x-y)/y);}
    const white=[0.3127/0.329,1,(1-0.3127-0.329)/0.329],inv=inverse(m);
    const scale=inv.map(row=>row.reduce((sum,v,j)=>sum+v*white[j],0));
    return m.map(row=>row.map((v,j)=>v*scale[j]));
}
const xyzSrgb=inverse(rgbXyz(gamut.bt709));
const toLinear={
    bt709:v=>v<0.081?v/4.5:Math.pow((v+0.099)/1.099,1/0.45),
    smpte170m:v=>v<0.081?v/4.5:Math.pow((v+0.099)/1.099,1/0.45),
    'iec61966-2-1':v=>v<=0.04045?v/12.92:Math.pow((v+0.055)/1.055,2.4),
    linear:v=>v,
    gamma22:v=>Math.sign(v)*Math.pow(Math.abs(v),2.2),
    gamma28:v=>Math.sign(v)*Math.pow(Math.abs(v),2.8),
    smpte240m:v=>v<0.0912?v/4:Math.pow((v+0.1115)/1.1115,1/0.45),
};
function srgb(v){return v<=0.0031308?v*12.92:1.055*Math.pow(v,1/2.4)-0.055;}
function byte(v){return Math.max(0,Math.min(255,Math.round(v*255)));}
const primariesIso={1:'bt709',5:'bt470bg',6:'smpte170m',9:'bt2020',12:'smpte432'};
const transferIso={1:'bt709',4:'gamma22',5:'gamma28',6:'smpte170m',7:'smpte240m',8:'linear',13:'iec61966-2-1',14:'bt709',15:'bt709'};
const matrixIso={0:'rgb',1:'bt709',5:'bt470bg',6:'smpte170m',7:'smpte240m',9:'bt2020-ncl'};
function unsupported(message){return new MediaEngineError('Unsupported',message);}
function unreadable(message){const error=unsupported(message);error.retrySoftware=true;return error;}

export class VideoFrameColor {
    constructor(space){
        this.space=space;const linear=toLinear[space.transfer];
        if(!linear||!gamut[space.primaries])throw unsupported('Unsupported SDR video color profile');
        this.identity=space.primaries==='bt709';
        this.matrix=this.identity?null:multiply(xyzSrgb,rgbXyz(gamut[space.primaries]));
        this.linear=linear;
        this.input=new Float64Array(4097);this.output=new Uint8Array(4097);
        for(let i=0;i<=4096;i++){this.input[i]=linear(i/4096*3-1);this.output[i]=byte(srgb(i/4096));}
        this.direct=new Uint8Array(4097);
        for(let i=0;i<=4096;i++)this.direct[i]=byte(srgb(linear(i/4096)));
    }
    static profile(frame,info){
        const c=info.color,hd=c?.matrix===1||info.height>576;
        const fallback=hd?'bt709':'smpte170m',s=frame.colorSpace??{};
        if([16,18].includes(c?.transfer)||['pq','hlg'].includes(s.transfer))throw unsupported('HDR video output is not supported');
        for(const [code,table]of [[c?.primaries,primariesIso],[c?.transfer,transferIso],[c?.matrix,matrixIso]]){
            if(code!=null&&code!==2&&!Object.hasOwn(table,code))throw unsupported('Unsupported declared video color profile');
        }
        return {primaries:primariesIso[c?.primaries]??s.primaries??fallback,
            transfer:transferIso[c?.transfer]??s.transfer??'bt709',
            matrix:matrixIso[c?.matrix]??s.matrix??fallback,
            fullRange:c?.full_range??s.fullRange??false};
    }
    rgb(r,g,b,out,at){
        if(this.identity){const t=this.direct;out[at]=t[Math.max(0,Math.min(4096,Math.round(r*4096)))];out[at+1]=t[Math.max(0,Math.min(4096,Math.round(g*4096)))];out[at+2]=t[Math.max(0,Math.min(4096,Math.round(b*4096)))];return;}
        const input=v=>v< -1||v>2?this.linear(v):this.input[Math.round((v+1)*4096/3)];
        const x=input(r),y=input(g),z=input(b),m=this.matrix,t=this.output;
        for(let i=0;i<3;i++)out[at+i]=t[Math.max(0,Math.min(4096,Math.round((m[i][0]*x+m[i][1]*y+m[i][2]*z)*4096)))];
    }
    async read(frame,width,height){
        const format=frame.format,rect=frame.visibleRect;
        if(!format||!rect)throw unreadable('Video decoder does not expose readable color planes');
        const match=/^I(420|422|444)(A|P10|P12)?$/.exec(format);
        const rgb=['RGBA','RGBX','BGRA','BGRX'].includes(format);
        if(!match&&format!=='NV12'&&!rgb)throw unreadable('Unsupported decoded video pixel format: '+format);
        // Bound visible plane storage, including high bit depth, before allocating.
        const count=frame.allocationSize({rect});
        if(count>width*height*8)throw new MediaEngineError('Limit','Decoded video planes exceed storage bounds');
        const raw=new Uint8Array(count),layout=await frame.copyTo(raw,{rect});
        const sampleBytes=match?.[2]?.startsWith('P')?2:1,depth=sampleBytes===2?Number(match[2].slice(1)):8;
        const max=(1<<depth)-1,scale=1<<(depth-8),full=this.space.fullRange;
        const yOffset=full?0:16*scale,yRange=full?max:219*scale,cRange=full?max:224*scale;
        const coefficients={bt709:[0.2126,0.0722],bt470bg:[0.299,0.114],smpte170m:[0.299,0.114],smpte240m:[0.212,0.087],'bt2020-ncl':[0.2627,0.0593]};
        const k=coefficients[this.space.matrix];if(!rgb&&!k)throw unsupported('Unsupported video YUV matrix');
        const xDiv=match?.[1]==='444'?1:2,yDiv=match?.[1]==='420'||format==='NV12'?2:1;
        const plane=(p,x,y,components=1,channel=0)=>{
            const entry=layout[p];if(!entry)throw new MediaEngineError('Decode','Missing decoded video plane');
            const at=entry.offset+y*entry.stride+(x*components+channel)*sampleBytes;
            if(at<0||at+sampleBytes>raw.length)throw new MediaEngineError('Decode','Invalid decoded video plane bounds');
            return sampleBytes===2?raw[at]+raw[at+1]*256:raw[at];
        };
        const rgba=new Uint8Array(width*height*4);
        for(let y=0;y<height;y++)for(let x=0;x<width;x++){
            const sx=Math.min(rect.width-1,Math.floor(x*rect.width/width)),sy=Math.min(rect.height-1,Math.floor(y*rect.height/height));
            const at=(y*width+x)*4;
            if(rgb){const entry=layout[0],p=entry.offset+sy*entry.stride+sx*4;
                if(p+4>raw.length)throw new MediaEngineError('Decode','Invalid decoded RGB plane bounds');
                this.rgb(raw[p+(format[0]==='B'?2:0)]/255,raw[p+1]/255,raw[p+(format[0]==='B'?0:2)]/255,rgba,at);
                rgba[at+3]=format.endsWith('A')?raw[p+3]:255;
            }else{
                const yy=(plane(0,sx,sy)-yOffset)/yRange,cx=Math.floor(sx/xDiv),cy=Math.floor(sy/yDiv);
                const u=((format==='NV12'?plane(1,cx,cy,2,0):plane(1,cx,cy))-128*scale)/cRange;
                const v=((format==='NV12'?plane(1,cx,cy,2,1):plane(2,cx,cy))-128*scale)/cRange;
                const [kr,kb]=k,kg=1-kr-kb;
                this.rgb(yy+2*(1-kr)*v,yy-2*kb*(1-kb)/kg*u-2*kr*(1-kr)/kg*v,yy+2*(1-kb)*u,rgba,at);
                rgba[at+3]=match?.[2]==='A'?plane(3,sx,sy):255;
            }
        }
        return rgba;
    }
}
