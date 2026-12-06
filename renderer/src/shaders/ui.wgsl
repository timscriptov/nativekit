struct Viewport { size: vec2<f32>, scale: f32, unused: f32 }
@group(0) @binding(0) var<uniform> viewport: Viewport;
@group(1) @binding(0) var image: texture_2d<f32>;
@group(1) @binding(1) var image_sampler: sampler;

struct Fragment {
    @builtin(position) position: vec4<f32>,
    @location(0) local: vec2<f32>,
    @location(1) uv: vec2<f32>,
    @location(2) @interpolate(flat) tint: vec4<f32>,
    @location(3) @interpolate(flat) shape: vec4<f32>,
    @location(4) @interpolate(flat) size: vec2<f32>,
}

@vertex fn vertex_main(@builtin(vertex_index) vertex: u32,
    @location(0) rect: vec4<f32>, @location(1) tint: vec4<f32>,
    @location(2) uv_rect: vec4<f32>, @location(3) shape: vec4<f32>) -> Fragment {
    let corners = array<vec2<f32>, 6>(vec2(0.,0.), vec2(1.,0.), vec2(0.,1.), vec2(0.,1.), vec2(1.,0.), vec2(1.,1.));
    let local = corners[vertex];
    let centered = (local - vec2(.5)) * rect.zw;
    let rotation = mat2x2<f32>(vec2(cos(shape.w),sin(shape.w)),vec2(-sin(shape.w),cos(shape.w)));
    let point = rect.xy + rect.zw*.5 + rotation*centered;
    var result: Fragment;
    result.position = vec4(point / viewport.size * vec2(2.,-2.) + vec2(-1.,1.),0.,1.);
    result.local = local; result.uv = uv_rect.xy + local*uv_rect.zw;
    result.tint = tint; result.shape = shape; result.size = rect.zw;
    return result;
}

fn noise(point: vec2<f32>) -> f32 { return fract(sin(dot(point,vec2(12.9898,78.233)))*43758.5453); }

@fragment fn fragment_main(input: Fragment) -> @location(0) vec4<f32> {
    let radius = clamp(input.shape.x,0.,min(input.size.x,input.size.y)*.5);
    let q = abs((input.local-.5)*input.size) - (input.size*.5-vec2(radius));
    let distance = length(max(q,vec2(0.)))+min(max(q.x,q.y),0.)-radius;
    let aa = max(fwidth(distance),.5/viewport.scale);
    var coverage = 1.-smoothstep(-aa*.5,aa*.5,distance);
    let sampled = textureSample(image,image_sampler,input.uv);
    let mode = u32(input.shape.z+.5);
    var color = input.tint;
    if (mode == 1u) { coverage *= smoothstep(-input.shape.y-aa*.5,-input.shape.y+aa*.5,distance); }
    if (mode == 2u) { coverage *= sampled.r; }
    if (mode == 4u) { color *= sampled; }
    if (mode == 3u) {
        let screen = input.position.xy / vec2<f32>(textureDimensions(image));
        let normal = normalize((input.local-.5)*input.size+vec2(.001));
        let backdrop = textureSampleLevel(image,image_sampler,screen+normal*.0025,0.).rgb;
        let opacity = select(.73,input.tint.a,input.tint.a<.99);
        let edge = 1.-smoothstep(0.,1.4,abs(distance+1.));
        color = vec4(mix(backdrop,input.tint.rgb,opacity)+vec3(edge*.13*(1.-input.local.y*.7)+(noise(input.position.xy)-.5)*.006),.98);
    }
    let alpha = color.a*coverage;
    return vec4(color.rgb*alpha,alpha);
}
