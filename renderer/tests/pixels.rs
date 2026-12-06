#![cfg(all(feature = "gpu-tests", not(target_arch = "wasm32")))]

use nativekit_renderer::{Quad, UiPipelines};
use wgpu::util::DeviceExt;

#[test]
fn primitives_images_and_atlas_preserve_pixel_and_alpha_contracts() {
    pollster::block_on(async {
        let instance = wgpu::Instance::new(wgpu::InstanceDescriptor {
            backends: wgpu::Backends::VULKAN | wgpu::Backends::GL,
            ..wgpu::InstanceDescriptor::new_without_display_handle()
        });
        let adapter = instance
            .request_adapter(&wgpu::RequestAdapterOptions {
                force_fallback_adapter: true,
                ..Default::default()
            })
            .await
            .expect("GPU verification requires a software adapter");
        eprintln!("NativeKit GPU verification: {:?}", adapter.get_info());
        let (device, queue) = adapter
            .request_device(&wgpu::DeviceDescriptor {
                label: Some("NativeKit pixel verification"),
                ..Default::default()
            })
            .await
            .expect("device");
        let errors = device.push_error_scope(wgpu::ErrorFilter::Validation);
        let pipelines = UiPipelines::new(&device, wgpu::TextureFormat::Rgba8Unorm);
        if let Some(error) = errors.pop().await {
            panic!("GPU pipeline validation: {error}");
        }
        let errors = device.push_error_scope(wgpu::ErrorFilter::Validation);
        let viewport = device.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some("viewport"),
            contents: bytemuck::cast_slice(&[64f32, 64f32, 1f32, 0f32]),
            usage: wgpu::BufferUsages::UNIFORM,
        });
        let globals = device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("viewport"),
            layout: &pipelines.globals_layout,
            entries: &[wgpu::BindGroupEntry {
                binding: 0,
                resource: viewport.as_entire_binding(),
            }],
        });
        let image = |format, bytes: &[u8]| {
            let texture = device.create_texture(&wgpu::TextureDescriptor {
                label: Some("fixture"),
                size: wgpu::Extent3d {
                    width: 1,
                    height: 1,
                    depth_or_array_layers: 1,
                },
                mip_level_count: 1,
                sample_count: 1,
                dimension: wgpu::TextureDimension::D2,
                format,
                usage: wgpu::TextureUsages::TEXTURE_BINDING | wgpu::TextureUsages::COPY_DST,
                view_formats: &[],
                texture_binding_view_dimension: None,
            });
            queue.write_texture(
                texture.as_image_copy(),
                bytes,
                wgpu::TexelCopyBufferLayout {
                    offset: 0,
                    bytes_per_row: Some(bytes.len() as u32),
                    rows_per_image: Some(1),
                },
                texture.size(),
            );
            let group = pipelines.bind_image(&device, &texture.create_view(&Default::default()));
            (texture, group)
        };
        let (_white, white) = image(wgpu::TextureFormat::Rgba8Unorm, &[255, 255, 255, 255]);
        let (_picture, picture) = image(wgpu::TextureFormat::Rgba8Unorm, &[200, 100, 50, 128]);
        let (_mask, mask) = image(wgpu::TextureFormat::R8Unorm, &[128]);
        let mut quads = [
            Quad::from_argb([0., 0., 32., 32.], 0x80402010, 6.),
            Quad::from_argb([32., 0., 32., 32.], 0xffffffff, 0.),
            Quad::from_argb([0., 32., 32., 32.], 0xff00ff00, 0.),
            Quad::from_argb([32., 32., 32., 32.], 0xffffff00, 6.),
        ];
        quads[1].shape[2] = Quad::IMAGE;
        quads[2].shape[2] = Quad::GLYPH;
        quads[3].shape[1] = 2.;
        quads[3].shape[2] = Quad::STROKE;
        let instances = device.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some("quads"),
            contents: bytemuck::cast_slice(&quads),
            usage: wgpu::BufferUsages::VERTEX,
        });
        let output = device.create_texture(&wgpu::TextureDescriptor {
            label: Some("pixels"),
            size: wgpu::Extent3d {
                width: 64,
                height: 64,
                depth_or_array_layers: 1,
            },
            mip_level_count: 1,
            sample_count: 1,
            dimension: wgpu::TextureDimension::D2,
            format: wgpu::TextureFormat::Rgba8Unorm,
            usage: wgpu::TextureUsages::RENDER_ATTACHMENT | wgpu::TextureUsages::COPY_SRC,
            view_formats: &[],
            texture_binding_view_dimension: None,
        });
        let view = output.create_view(&Default::default());
        let readback = device.create_buffer(&wgpu::BufferDescriptor {
            label: Some("readback"),
            size: 64 * 64 * 4,
            usage: wgpu::BufferUsages::COPY_DST | wgpu::BufferUsages::MAP_READ,
            mapped_at_creation: false,
        });
        let mut commands = device.create_command_encoder(&Default::default());
        {
            let mut pass = commands.begin_render_pass(&wgpu::RenderPassDescriptor {
                label: Some("UI pixels"),
                color_attachments: &[Some(wgpu::RenderPassColorAttachment {
                    view: &view,
                    depth_slice: None,
                    resolve_target: None,
                    ops: wgpu::Operations {
                        load: wgpu::LoadOp::Clear(wgpu::Color::BLACK),
                        store: wgpu::StoreOp::Store,
                    },
                })],
                ..Default::default()
            });
            pass.set_pipeline(&pipelines.draw);
            pass.set_bind_group(0, &globals, &[]);
            pass.set_vertex_buffer(0, instances.slice(..));
            for (index, group) in [&white, &picture, &mask, &white].into_iter().enumerate() {
                pass.set_bind_group(1, group, &[]);
                pass.draw(0..6, index as u32..index as u32 + 1);
            }
        }
        commands.copy_texture_to_buffer(
            output.as_image_copy(),
            wgpu::TexelCopyBufferInfo {
                buffer: &readback,
                layout: wgpu::TexelCopyBufferLayout {
                    offset: 0,
                    bytes_per_row: Some(256),
                    rows_per_image: Some(64),
                },
            },
            output.size(),
        );
        let submission = queue.submit([commands.finish()]);
        let (tx, rx) = std::sync::mpsc::channel();
        readback
            .slice(..)
            .map_async(wgpu::MapMode::Read, move |result| {
                tx.send(result).unwrap();
            });
        device
            .poll(wgpu::PollType::Wait {
                submission_index: submission,
                timeout: Some(std::time::Duration::from_secs(30)),
            })
            .unwrap();
        rx.recv_timeout(std::time::Duration::from_secs(5))
            .unwrap()
            .unwrap();
        let bytes = readback
            .slice(..)
            .get_mapped_range()
            .expect("mapped readback");
        let pixel = |x: usize, y: usize| {
            <[u8; 4]>::try_from(&bytes[(y * 64 + x) * 4..(y * 64 + x + 1) * 4]).unwrap()
        };
        let near = |actual: [u8; 4], expected: [u8; 4]| {
            assert!(
                actual
                    .into_iter()
                    .zip(expected)
                    .all(|(a, b)| a.abs_diff(b) <= 1),
                "{actual:?} != {expected:?}"
            );
        };
        near(pixel(16, 16), [32, 16, 8, 255]);
        near(pixel(48, 16), [100, 50, 25, 255]);
        near(pixel(16, 48), [0, 128, 0, 255]);
        near(pixel(48, 48), [0, 0, 0, 255]);
        near(pixel(33, 48), [255, 255, 0, 255]);
        near(pixel(0, 0), [0, 0, 0, 255]);
        drop(bytes);
        readback.unmap();
        assert!(errors.pop().await.is_none(), "GPU validation failed");
    });
}

#[test]
fn frame_graph_preserves_clips_and_renders_the_glass_backdrop() {
    use nativekit_renderer::{Draw, Renderer};
    pollster::block_on(async {
        let instance = wgpu::Instance::new(wgpu::InstanceDescriptor {
            backends: wgpu::Backends::VULKAN | wgpu::Backends::GL,
            ..wgpu::InstanceDescriptor::new_without_display_handle()
        });
        let adapter = instance
            .request_adapter(&wgpu::RequestAdapterOptions {
                force_fallback_adapter: true,
                ..Default::default()
            })
            .await
            .expect("software adapter");
        let mut renderer = Renderer::new(&adapter, 64, 64, 2.).await.unwrap();
        let errors = renderer
            .device
            .push_error_scope(wgpu::ErrorFilter::Validation);
        renderer.upload(1, 1, 1, false, &[0, 255, 0, 255]).unwrap();
        let left = Draw {
            quad: Quad::from_argb([0., 0., 32., 32.], 0xffff0000, 0.),
            image: None,
            clip: Some([0., 0., 16., 32.]),
        };
        let mut right = Draw {
            quad: Quad::from_argb([16., 0., 16., 32.], 0xffffffff, 0.),
            image: Some(1),
            clip: None,
        };
        right.quad.shape[2] = Quad::IMAGE;
        let mut glass = Draw {
            quad: Quad::from_argb([8., 8., 16., 16.], 0x800000ff, 2.),
            image: None,
            clip: None,
        };
        glass.quad.shape[2] = Quad::GLASS;
        renderer.render(0xff000000, &[left, right, glass]).unwrap();
        let bytes = read_output(&renderer);
        let pixel = |x: usize, y: usize| {
            <[u8; 4]>::try_from(&bytes[(y * 64 + x) * 4..(y * 64 + x + 1) * 4]).unwrap()
        };
        assert_eq!(pixel(0, 0), [255, 0, 0, 255]);
        assert_eq!(pixel(63, 0), [0, 255, 0, 255]);
        let middle = pixel(32, 32);
        assert!(
            middle[0] > 20 && middle[1] > 20 && middle[2] > 80 && middle[3] == 255,
            "Glass backdrop missing: {middle:?}"
        );
        renderer.upload(1, 1, 1, false, &[0, 0, 255, 255]).unwrap();
        renderer.render(0xff000000, &[right]).unwrap();
        let updated = read_output(&renderer);
        assert_eq!(
            &updated[(16 * 64 + 48) * 4..(16 * 64 + 49) * 4],
            &[0, 0, 255, 255]
        );
        renderer.remove_image(1);
        assert!(renderer.render(0xffffffff, &[right]).is_err());
        assert_eq!(
            updated,
            read_output(&renderer),
            "Rejected frame changed the existing image"
        );
        assert!(renderer.resize(0, 64, 1.).is_err());
        assert!(renderer.resize(64, 64, f32::NAN).is_err());
        assert!(errors.pop().await.is_none());
    });
}

fn read_output(renderer: &nativekit_renderer::Renderer) -> Vec<u8> {
    let buffer = renderer.device.create_buffer(&wgpu::BufferDescriptor {
        label: Some("readback"),
        size: 64 * 64 * 4,
        usage: wgpu::BufferUsages::MAP_READ | wgpu::BufferUsages::COPY_DST,
        mapped_at_creation: false,
    });
    let mut encoder = renderer.device.create_command_encoder(&Default::default());
    encoder.copy_texture_to_buffer(
        renderer.output().as_image_copy(),
        wgpu::TexelCopyBufferInfo {
            buffer: &buffer,
            layout: wgpu::TexelCopyBufferLayout {
                offset: 0,
                bytes_per_row: Some(256),
                rows_per_image: Some(64),
            },
        },
        renderer.output().size(),
    );
    let submission = renderer.queue.submit([encoder.finish()]);
    let (tx, rx) = std::sync::mpsc::channel();
    buffer
        .slice(..)
        .map_async(wgpu::MapMode::Read, move |result| {
            tx.send(result).unwrap();
        });
    renderer
        .device
        .poll(wgpu::PollType::Wait {
            submission_index: submission,
            timeout: Some(std::time::Duration::from_secs(30)),
        })
        .unwrap();
    rx.recv_timeout(std::time::Duration::from_secs(5))
        .unwrap()
        .unwrap();
    let view = buffer.slice(..).get_mapped_range().unwrap();
    let bytes = view.to_vec();
    drop(view);
    buffer.unmap();
    bytes
}
