use bytemuck::{Pod, Zeroable};

/// One instance in logical coordinates. Clip rectangles belong to the render pass.
#[repr(C)]
#[derive(Clone, Copy, Debug, Pod, Zeroable)]
pub struct Quad {
    pub rect: [f32; 4],
    pub tint: [f32; 4],
    pub uv_rect: [f32; 4],
    /// Corner radius, stroke width, brush mode, rotation in radians.
    pub shape: [f32; 4],
}

impl Quad {
    pub const SOLID: f32 = 0.0;
    pub const STROKE: f32 = 1.0;
    pub const GLYPH: f32 = 2.0;
    pub const GLASS: f32 = 3.0;
    pub const IMAGE: f32 = 4.0;

    pub fn from_argb(rect: [f32; 4], argb: u32, radius: f32) -> Self {
        Self {
            rect,
            tint: [
                ((argb >> 16) & 255) as f32 / 255.0,
                ((argb >> 8) & 255) as f32 / 255.0,
                (argb & 255) as f32 / 255.0,
                (argb >> 24) as f32 / 255.0,
            ],
            uv_rect: [0.0, 0.0, 1.0, 1.0],
            shape: [radius, 0.0, Self::SOLID, 0.0],
        }
    }
}

pub struct UiPipelines {
    pub draw: wgpu::RenderPipeline,
    pub blur_down: wgpu::RenderPipeline,
    pub blur_up: wgpu::RenderPipeline,
    pub globals_layout: wgpu::BindGroupLayout,
    pub image_layout: wgpu::BindGroupLayout,
    pub sampler: wgpu::Sampler,
}

impl UiPipelines {
    pub fn new(device: &wgpu::Device, format: wgpu::TextureFormat) -> Self {
        let globals_layout = device.create_bind_group_layout(&wgpu::BindGroupLayoutDescriptor {
            label: Some("NativeKit viewport"),
            entries: &[wgpu::BindGroupLayoutEntry {
                binding: 0,
                visibility: wgpu::ShaderStages::VERTEX_FRAGMENT,
                ty: wgpu::BindingType::Buffer {
                    ty: wgpu::BufferBindingType::Uniform,
                    has_dynamic_offset: false,
                    min_binding_size: wgpu::BufferSize::new(16),
                },
                count: None,
            }],
        });
        let image_layout = device.create_bind_group_layout(&wgpu::BindGroupLayoutDescriptor {
            label: Some("NativeKit image"),
            entries: &[
                wgpu::BindGroupLayoutEntry {
                    binding: 0,
                    visibility: wgpu::ShaderStages::FRAGMENT,
                    ty: wgpu::BindingType::Texture {
                        sample_type: wgpu::TextureSampleType::Float { filterable: true },
                        view_dimension: wgpu::TextureViewDimension::D2,
                        multisampled: false,
                    },
                    count: None,
                },
                wgpu::BindGroupLayoutEntry {
                    binding: 1,
                    visibility: wgpu::ShaderStages::FRAGMENT,
                    ty: wgpu::BindingType::Sampler(wgpu::SamplerBindingType::Filtering),
                    count: None,
                },
            ],
        });
        let layout = device.create_pipeline_layout(&wgpu::PipelineLayoutDescriptor {
            label: Some("NativeKit UI"),
            bind_group_layouts: &[Some(&globals_layout), Some(&image_layout)],
            immediate_size: 0,
        });
        let ui = device.create_shader_module(wgpu::include_wgsl!("shaders/ui.wgsl"));
        let attributes = wgpu::vertex_attr_array![0 => Float32x4, 1 => Float32x4, 2 => Float32x4, 3 => Float32x4];
        let buffers = [Some(wgpu::VertexBufferLayout {
            array_stride: size_of::<Quad>() as u64,
            step_mode: wgpu::VertexStepMode::Instance,
            attributes: &attributes,
        })];
        let draw = device.create_render_pipeline(&wgpu::RenderPipelineDescriptor {
            label: Some("NativeKit primitives, glyphs, images and glass"),
            layout: Some(&layout),
            vertex: wgpu::VertexState {
                module: &ui,
                entry_point: Some("vertex_main"),
                compilation_options: Default::default(),
                buffers: &buffers,
            },
            primitive: Default::default(),
            depth_stencil: None,
            multisample: Default::default(),
            fragment: Some(wgpu::FragmentState {
                module: &ui,
                entry_point: Some("fragment_main"),
                compilation_options: Default::default(),
                targets: &[Some(wgpu::ColorTargetState {
                    format,
                    blend: Some(wgpu::BlendState::PREMULTIPLIED_ALPHA_BLENDING),
                    write_mask: wgpu::ColorWrites::ALL,
                })],
            }),
            multiview_mask: None,
            cache: None,
        });
        let blur = device.create_shader_module(wgpu::include_wgsl!("shaders/blur.wgsl"));
        let blur_pipeline = |entry| {
            device.create_render_pipeline(&wgpu::RenderPipelineDescriptor {
                label: Some(entry),
                layout: Some(&layout),
                vertex: wgpu::VertexState {
                    module: &blur,
                    entry_point: Some("vertex_main"),
                    compilation_options: Default::default(),
                    buffers: &[],
                },
                primitive: Default::default(),
                depth_stencil: None,
                multisample: Default::default(),
                fragment: Some(wgpu::FragmentState {
                    module: &blur,
                    entry_point: Some(entry),
                    compilation_options: Default::default(),
                    targets: &[Some(wgpu::ColorTargetState {
                        format,
                        blend: None,
                        write_mask: wgpu::ColorWrites::ALL,
                    })],
                }),
                multiview_mask: None,
                cache: None,
            })
        };
        let blur_down = blur_pipeline("blur_down");
        let blur_up = blur_pipeline("blur_up");
        let sampler = device.create_sampler(&wgpu::SamplerDescriptor {
            label: Some("NativeKit linear clamp"),
            mag_filter: wgpu::FilterMode::Linear,
            min_filter: wgpu::FilterMode::Linear,
            ..Default::default()
        });
        Self {
            draw,
            blur_down,
            blur_up,
            globals_layout,
            image_layout,
            sampler,
        }
    }

    pub fn bind_image(&self, device: &wgpu::Device, view: &wgpu::TextureView) -> wgpu::BindGroup {
        device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("NativeKit sampled image"),
            layout: &self.image_layout,
            entries: &[
                wgpu::BindGroupEntry {
                    binding: 0,
                    resource: wgpu::BindingResource::TextureView(view),
                },
                wgpu::BindGroupEntry {
                    binding: 1,
                    resource: wgpu::BindingResource::Sampler(&self.sampler),
                },
            ],
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn shared_shaders_validate_without_platform_specific_extensions() {
        for source in [
            include_str!("shaders/ui.wgsl"),
            include_str!("shaders/blur.wgsl"),
            include_str!("shaders/present.wgsl"),
        ] {
            let module = naga::front::wgsl::parse_str(source).expect("WGSL syntax");
            naga::valid::Validator::new(
                naga::valid::ValidationFlags::all(),
                naga::valid::Capabilities::empty(),
            )
            .validate(&module)
            .expect("portable WGSL");
        }
    }

    #[test]
    fn quad_layout_matches_the_four_instance_attributes() {
        assert_eq!(size_of::<Quad>(), 64);
        let quad = Quad::from_argb([1.0, 2.0, 3.0, 4.0], 0x80402010, 5.0);
        assert_eq!(
            quad.tint,
            [64.0 / 255.0, 32.0 / 255.0, 16.0 / 255.0, 128.0 / 255.0]
        );
    }
}
