@group(1) @binding(0) var image: texture_2d<f32>;
@group(1) @binding(1) var image_sampler: sampler;
struct Fragment { @builtin(position) position: vec4<f32>, @location(0) uv: vec2<f32> }
@vertex fn vertex_main(@builtin(vertex_index) vertex: u32) -> Fragment {
    let points = array<vec2<f32>,3>(vec2(-1.,-1.),vec2(3.,-1.),vec2(-1.,3.));
    var result: Fragment;
    result.position = vec4(points[vertex],0.,1.);
    result.uv = points[vertex]*vec2(.5,-.5)+vec2(.5);
    return result;
}
fn sample_at(uv: vec2<f32>, offset: vec2<f32>) -> vec4<f32> {
    return textureSampleLevel(image,image_sampler,uv+offset/vec2<f32>(textureDimensions(image)),0.);
}
@fragment fn blur_down(input: Fragment) -> @location(0) vec4<f32> {
    let uv=input.uv;
    return (sample_at(uv,vec2(0.))*4.+sample_at(uv,vec2(-1.,-1.))+sample_at(uv,vec2(1.,-1.))+
        sample_at(uv,vec2(-1.,1.))+sample_at(uv,vec2(1.,1.)))/8.;
}
@fragment fn blur_up(input: Fragment) -> @location(0) vec4<f32> {
    let uv=input.uv;
    return (sample_at(uv,vec2(-2.,0.))+sample_at(uv,vec2(0.,2.))+sample_at(uv,vec2(2.,0.))+sample_at(uv,vec2(0.,-2.))+
        2.*(sample_at(uv,vec2(-1.,1.))+sample_at(uv,vec2(1.,1.))+sample_at(uv,vec2(1.,-1.))+sample_at(uv,vec2(-1.,-1.))))/12.;
}
