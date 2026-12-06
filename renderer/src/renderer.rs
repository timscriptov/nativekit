use crate::{Quad, UiPipelines};
use std::collections::HashMap;

#[derive(Clone, Copy, Debug)]
pub struct Draw {
    pub quad: Quad,
    pub image: Option<u64>,
    /// Logical x, y, width and height. None uses the entire viewport.
    pub clip: Option<[f32; 4]>,
}

struct Image {
    texture: wgpu::Texture,
    group: wgpu::BindGroup,
}

/// The same offscreen UI pass graph is used before presentation on every backend.
/// Window creation, input and platform lifecycle stay with the host.
pub struct Renderer {
    pub device: wgpu::Device,
    pub queue: wgpu::Queue,
    pub adapter_info: wgpu::AdapterInfo,
    pipelines: UiPipelines,
    globals: wgpu::Buffer,
    viewport_group: wgpu::BindGroup,
    instances: wgpu::Buffer,
    instance_capacity: usize,
    scene: Image,
    blur: Vec<Image>,
    white: Image,
    images: HashMap<u64, Image>,
    width: u32,
    height: u32,
    scale: f32,
}

impl Renderer {
    pub async fn new(
        adapter: &wgpu::Adapter,
        width: u32,
        height: u32,
        scale: f32,
    ) -> Result<Self, String> {
        let (device, queue) = adapter
            .request_device(&wgpu::DeviceDescriptor {
                label: Some("NativeKit renderer"),
                required_limits: wgpu::Limits::downlevel_webgl2_defaults()
                    .using_resolution(adapter.limits()),
                ..Default::default()
            })
            .await
            .map_err(|error| error.to_string())?;
        let validation = device.push_error_scope(wgpu::ErrorFilter::Validation);
        let pipelines = UiPipelines::new(&device, wgpu::TextureFormat::Rgba8Unorm);
        let globals = device.create_buffer(&wgpu::BufferDescriptor {
            label: Some("NativeKit viewport"),
            size: 16,
            usage: wgpu::BufferUsages::UNIFORM | wgpu::BufferUsages::COPY_DST,
            mapped_at_creation: false,
        });
        let viewport_group = device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("NativeKit viewport"),
            layout: &pipelines.globals_layout,
            entries: &[wgpu::BindGroupEntry {
                binding: 0,
                resource: globals.as_entire_binding(),
            }],
        });
        let instances = Self::instance_buffer(&device, 256);
        let white = Self::image(
            &device,
            &pipelines,
            1,
            1,
            wgpu::TextureFormat::Rgba8Unorm,
            false,
        );
        queue.write_texture(
            white.texture.as_image_copy(),
            &[255, 255, 255, 255],
            wgpu::TexelCopyBufferLayout {
                offset: 0,
                bytes_per_row: Some(4),
                rows_per_image: Some(1),
            },
            white.texture.size(),
        );
        let scene = Self::image(
            &device,
            &pipelines,
            1,
            1,
            wgpu::TextureFormat::Rgba8Unorm,
            true,
        );
        if let Some(error) = validation.pop().await {
            return Err(error.to_string());
        }
        let mut renderer = Self {
            device,
            queue,
            adapter_info: adapter.get_info(),
            pipelines,
            globals,
            viewport_group,
            instances,
            instance_capacity: 256,
            scene,
            blur: Vec::new(),
            white,
            images: HashMap::new(),
            width: 0,
            height: 0,
            scale: 1.,
        };
        renderer.resize(width, height, scale)?;
        Ok(renderer)
    }

    fn instance_buffer(device: &wgpu::Device, capacity: usize) -> wgpu::Buffer {
        device.create_buffer(&wgpu::BufferDescriptor {
            label: Some("NativeKit quad instances"),
            size: (capacity * size_of::<Quad>()) as u64,
            usage: wgpu::BufferUsages::VERTEX | wgpu::BufferUsages::COPY_DST,
            mapped_at_creation: false,
        })
    }

    fn image(
        device: &wgpu::Device,
        pipelines: &UiPipelines,
        width: u32,
        height: u32,
        format: wgpu::TextureFormat,
        target: bool,
    ) -> Image {
        let usage = if target {
            wgpu::TextureUsages::RENDER_ATTACHMENT | wgpu::TextureUsages::COPY_SRC
        } else {
            wgpu::TextureUsages::COPY_DST
        };
        let texture = device.create_texture(&wgpu::TextureDescriptor {
            label: Some("NativeKit image"),
            size: wgpu::Extent3d {
                width,
                height,
                depth_or_array_layers: 1,
            },
            mip_level_count: 1,
            sample_count: 1,
            dimension: wgpu::TextureDimension::D2,
            format,
            usage: usage | wgpu::TextureUsages::TEXTURE_BINDING,
            view_formats: &[],
            texture_binding_view_dimension: Some(wgpu::TextureViewDimension::D2),
        });
        let group = pipelines.bind_image(device, &texture.create_view(&Default::default()));
        Image { texture, group }
    }

    fn valid_size(&self, width: u32, height: u32) -> Result<(), String> {
        let maximum = self.device.limits().max_texture_dimension_2d;
        if width == 0 || height == 0 || width > maximum || height > maximum {
            return Err("Texture dimensions exceed device limits".into());
        }
        Ok(())
    }

    pub fn resize(&mut self, width: u32, height: u32, scale: f32) -> Result<(), String> {
        self.valid_size(width, height)?;
        if !scale.is_finite() || scale <= 0. {
            return Err("Viewport scale must be finite and positive".into());
        }
        if (self.width, self.height, self.scale) == (width, height, scale) {
            return Ok(());
        }
        self.scene = Self::image(
            &self.device,
            &self.pipelines,
            width,
            height,
            wgpu::TextureFormat::Rgba8Unorm,
            true,
        );
        self.blur = [
            (width / 2, height / 2),
            (width / 4, height / 4),
            (width / 2, height / 2),
            (width, height),
        ]
        .into_iter()
        .map(|(w, h)| {
            Self::image(
                &self.device,
                &self.pipelines,
                w.max(1),
                h.max(1),
                wgpu::TextureFormat::Rgba8Unorm,
                true,
            )
        })
        .collect();
        self.width = width;
        self.height = height;
        self.scale = scale;
        self.queue.write_buffer(
            &self.globals,
            0,
            bytemuck::cast_slice(&[width as f32 / scale, height as f32 / scale, scale, 0.]),
        );
        Ok(())
    }

    /// RGBA images use straight alpha; glyph atlas pages use a single coverage channel.
    pub fn upload(
        &mut self,
        id: u64,
        width: u32,
        height: u32,
        mask: bool,
        bytes: &[u8],
    ) -> Result<(), String> {
        self.valid_size(width, height)?;
        let channels = if mask { 1usize } else { 4usize };
        let expected = (width as usize)
            .checked_mul(height as usize)
            .and_then(|n| n.checked_mul(channels));
        if expected != Some(bytes.len()) {
            return Err("Pixel buffer length does not match the image".into());
        }
        let format = if mask {
            wgpu::TextureFormat::R8Unorm
        } else {
            wgpu::TextureFormat::Rgba8Unorm
        };
        if !self.images.get(&id).is_some_and(|image| {
            image.texture.width() == width
                && image.texture.height() == height
                && image.texture.format() == format
        }) {
            self.images.insert(
                id,
                Self::image(&self.device, &self.pipelines, width, height, format, false),
            );
        }
        let image = &self.images[&id];
        self.queue.write_texture(
            image.texture.as_image_copy(),
            bytes,
            wgpu::TexelCopyBufferLayout {
                offset: 0,
                bytes_per_row: Some(width * channels as u32),
                rows_per_image: Some(height),
            },
            image.texture.size(),
        );
        Ok(())
    }

    pub fn remove_image(&mut self, id: u64) {
        self.images.remove(&id);
    }
    pub fn output(&self) -> &wgpu::Texture {
        &self.scene.texture
    }

    fn scissors(&self, draw: &Draw) -> Option<(u32, u32, u32, u32)> {
        if draw.quad.rect[2] <= 0. || draw.quad.rect[3] <= 0. {
            return None;
        }
        let [x, y, w, h] = draw.clip.unwrap_or([
            0.,
            0.,
            self.width as f32 / self.scale,
            self.height as f32 / self.scale,
        ]);
        if w <= 0. || h <= 0. {
            return None;
        }
        let left = (x * self.scale).floor().clamp(0., self.width as f32) as u32;
        let top = (y * self.scale).floor().clamp(0., self.height as f32) as u32;
        let right = ((x + w) * self.scale).ceil().clamp(0., self.width as f32) as u32;
        let bottom = ((y + h) * self.scale).ceil().clamp(0., self.height as f32) as u32;
        (right > left && bottom > top).then_some((
            left,
            top,
            right.saturating_sub(left),
            bottom.saturating_sub(top),
        ))
    }

    fn draw_range(
        &self,
        encoder: &mut wgpu::CommandEncoder,
        draws: &[Draw],
        range: std::ops::Range<usize>,
        glass: bool,
    ) {
        if range.is_empty() {
            return;
        }
        let view = self.scene.texture.create_view(&Default::default());
        let mut pass = encoder.begin_render_pass(&wgpu::RenderPassDescriptor {
            label: Some("NativeKit UI"),
            color_attachments: &[Some(wgpu::RenderPassColorAttachment {
                view: &view,
                depth_slice: None,
                resolve_target: None,
                ops: wgpu::Operations {
                    load: wgpu::LoadOp::Load,
                    store: wgpu::StoreOp::Store,
                },
            })],
            ..Default::default()
        });
        pass.set_pipeline(&self.pipelines.draw);
        pass.set_bind_group(0, &self.viewport_group, &[]);
        pass.set_vertex_buffer(0, self.instances.slice(..));
        for index in range {
            let draw = &draws[index];
            let Some((x, y, w, h)) = self.scissors(draw) else {
                continue;
            };
            let image = if glass {
                self.blur.last().unwrap()
            } else {
                draw.image
                    .and_then(|id| self.images.get(&id))
                    .unwrap_or(&self.white)
            };
            pass.set_scissor_rect(x, y, w, h);
            pass.set_bind_group(1, &image.group, &[]);
            pass.draw(0..6, index as u32..index as u32 + 1);
        }
    }

    fn blur(&self, encoder: &mut wgpu::CommandEncoder) {
        let mut source = &self.scene;
        for (index, target) in self.blur.iter().enumerate() {
            let view = target.texture.create_view(&Default::default());
            let mut pass = encoder.begin_render_pass(&wgpu::RenderPassDescriptor {
                label: Some("NativeKit glass backdrop"),
                color_attachments: &[Some(wgpu::RenderPassColorAttachment {
                    view: &view,
                    depth_slice: None,
                    resolve_target: None,
                    ops: wgpu::Operations {
                        load: wgpu::LoadOp::Clear(wgpu::Color::TRANSPARENT),
                        store: wgpu::StoreOp::Store,
                    },
                })],
                ..Default::default()
            });
            pass.set_pipeline(if index < 2 {
                &self.pipelines.blur_down
            } else {
                &self.pipelines.blur_up
            });
            pass.set_bind_group(0, &self.viewport_group, &[]);
            pass.set_bind_group(1, &source.group, &[]);
            pass.draw(0..3, 0..1);
            drop(pass);
            source = target;
        }
    }

    /// Uploads one instance batch and submits one ordered pass graph for the complete frame.
    pub fn render(
        &mut self,
        clear: u32,
        draws: &[Draw],
    ) -> Result<Option<wgpu::SubmissionIndex>, String> {
        let encoder = self.encode(clear, draws)?;
        Ok(self.queue.submit([encoder.finish()]))
    }

    /// Hosts append presentation to this encoder so the complete frame uses one submission.
    pub(crate) fn encode(
        &mut self,
        clear: u32,
        draws: &[Draw],
    ) -> Result<wgpu::CommandEncoder, String> {
        if draws.len() > 100_000 {
            return Err("UI frame exceeds its command limit".into());
        }
        for draw in draws {
            let quad = &draw.quad;
            if !quad
                .rect
                .iter()
                .chain(&quad.tint)
                .chain(&quad.uv_rect)
                .chain(&quad.shape)
                .all(|n| n.is_finite())
                || draw
                    .clip
                    .is_some_and(|clip| clip.iter().any(|n| !n.is_finite()))
                || quad.shape[0] < 0.
                || quad.shape[1] < 0.
                || ![
                    Quad::SOLID,
                    Quad::STROKE,
                    Quad::GLYPH,
                    Quad::GLASS,
                    Quad::IMAGE,
                ]
                .contains(&quad.shape[2])
            {
                return Err("Invalid UI command".into());
            }
            if [Quad::GLYPH, Quad::IMAGE].contains(&quad.shape[2])
                && !draw.image.is_some_and(|id| self.images.contains_key(&id))
            {
                return Err("UI command refers to an unavailable image".into());
            }
        }
        if draws.len() > self.instance_capacity {
            self.instance_capacity = draws.len().next_power_of_two();
            self.instances = Self::instance_buffer(&self.device, self.instance_capacity);
        }
        if !draws.is_empty() {
            let quads: Vec<_> = draws.iter().map(|draw| draw.quad).collect();
            self.queue
                .write_buffer(&self.instances, 0, bytemuck::cast_slice(&quads));
        }
        let mut encoder = self.device.create_command_encoder(&Default::default());
        {
            let view = self.scene.texture.create_view(&Default::default());
            let alpha = (clear >> 24) as f64 / 255.;
            let pass = encoder.begin_render_pass(&wgpu::RenderPassDescriptor {
                label: Some("NativeKit clear"),
                color_attachments: &[Some(wgpu::RenderPassColorAttachment {
                    view: &view,
                    depth_slice: None,
                    resolve_target: None,
                    ops: wgpu::Operations {
                        load: wgpu::LoadOp::Clear(wgpu::Color {
                            r: ((clear >> 16) & 255) as f64 / 255. * alpha,
                            g: ((clear >> 8) & 255) as f64 / 255. * alpha,
                            b: (clear & 255) as f64 / 255. * alpha,
                            a: alpha,
                        }),
                        store: wgpu::StoreOp::Store,
                    },
                })],
                ..Default::default()
            });
            drop(pass);
        }
        let mut start = 0;
        for (index, draw) in draws.iter().enumerate() {
            if draw.quad.shape[2] == Quad::GLASS && self.scissors(draw).is_some() {
                self.draw_range(&mut encoder, draws, start..index, false);
                self.blur(&mut encoder);
                self.draw_range(&mut encoder, draws, index..index + 1, true);
                start = index + 1;
            }
        }
        self.draw_range(&mut encoder, draws, start..draws.len(), false);
        Ok(encoder)
    }
}
