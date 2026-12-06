@group(0) @binding(0) var image: texture_2d<f32>;
@group(0) @binding(1) var image_sampler: sampler;
struct Fragment { @builtin(position) position: vec4<f32>, @location(0) uv: vec2<f32> }
@vertex fn vertex_main(@builtin(vertex_index) vertex: u32) -> Fragment {
    let points = array<vec2<f32>,3>(vec2(-1.,-1.),vec2(3.,-1.),vec2(-1.,3.));
    var result: Fragment;
    result.position = vec4(points[vertex],0.,1.);
    result.uv = points[vertex]*vec2(.5,-.5)+vec2(.5);
    return result;
}
@fragment fn fragment_main(input: Fragment) -> @location(0) vec4<f32> {
    return textureSampleLevel(image,image_sampler,input.uv,0.);
}
@fragment fn fragment_srgb(input: Fragment) -> @location(0) vec4<f32> {
    let color = textureSampleLevel(image,image_sampler,input.uv,0.);
    let linear = select(pow((color.rgb+vec3(.055))/1.055,vec3(2.4)),color.rgb/12.92,color.rgb<=vec3(.04045));
    return vec4(linear,color.a);
}
