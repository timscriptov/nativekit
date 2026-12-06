#![cfg(all(feature = "gpu-tests", not(target_arch = "wasm32")))]

use nativekit_renderer::{Draw, Presenter, Quad, Renderer};

#[test]
fn presentation_preserves_rgb_and_orientation_on_unorm_and_srgb_targets() {
    pollster::block_on(async {
        let instance = wgpu::Instance::new(wgpu::InstanceDescriptor {
            backends: wgpu::Backends::VULKAN,
            ..wgpu::InstanceDescriptor::new_without_display_handle()
        });
        let adapter = instance
            .request_adapter(&wgpu::RequestAdapterOptions {
                force_fallback_adapter: true,
                ..Default::default()
            })
            .await
            .unwrap();
        let mut renderer = Renderer::new(&adapter, 8, 8, 1.).await.unwrap();
        let draw = |rect, color| Draw {
            quad: Quad::from_argb(rect, color, 0.),
            image: None,
            clip: None,
        };
        renderer
            .render(
                0xff000000,
                &[
                    draw([0., 0., 4., 4.], 0xff123456),
                    draw([4., 0., 4., 4.], 0xffe14209),
                    draw([0., 4., 4., 4.], 0xff00ff80),
                    draw([4., 4., 4., 4.], 0xffa0b0c0),
                ],
            )
            .unwrap();
        let errors = renderer
            .device
            .push_error_scope(wgpu::ErrorFilter::Validation);
        for format in [
            wgpu::TextureFormat::Rgba8Unorm,
            wgpu::TextureFormat::Rgba8UnormSrgb,
        ] {
            let target = renderer.device.create_texture(&wgpu::TextureDescriptor {
                label: Some("Presentation verification"),
                size: wgpu::Extent3d {
                    width: 8,
                    height: 8,
                    depth_or_array_layers: 1,
                },
                mip_level_count: 1,
                sample_count: 1,
                dimension: wgpu::TextureDimension::D2,
                format,
                usage: wgpu::TextureUsages::RENDER_ATTACHMENT | wgpu::TextureUsages::COPY_SRC,
                view_formats: &[],
                texture_binding_view_dimension: None,
            });
            let presenter = Presenter::new(&renderer.device, format);
            let mut encoder = renderer.device.create_command_encoder(&Default::default());
            presenter.encode(
                &renderer.device,
                &mut encoder,
                &renderer.output().create_view(&Default::default()),
                &target.create_view(&Default::default()),
            );
            let buffer = renderer.device.create_buffer(&wgpu::BufferDescriptor {
                label: Some("Presented pixels"),
                size: 256 * 8,
                usage: wgpu::BufferUsages::MAP_READ | wgpu::BufferUsages::COPY_DST,
                mapped_at_creation: false,
            });
            encoder.copy_texture_to_buffer(
                target.as_image_copy(),
                wgpu::TexelCopyBufferInfo {
                    buffer: &buffer,
                    layout: wgpu::TexelCopyBufferLayout {
                        offset: 0,
                        bytes_per_row: Some(256),
                        rows_per_image: Some(8),
                    },
                },
                target.size(),
            );
            let index = renderer.queue.submit([encoder.finish()]);
            let (tx, rx) = std::sync::mpsc::channel();
            buffer.slice(..).map_async(wgpu::MapMode::Read, move |r| {
                tx.send(r).unwrap();
            });
            renderer
                .device
                .poll(wgpu::PollType::Wait {
                    submission_index: index,
                    timeout: Some(std::time::Duration::from_secs(30)),
                })
                .unwrap();
            rx.recv_timeout(std::time::Duration::from_secs(5))
                .unwrap()
                .unwrap();
            let view = buffer.slice(..).get_mapped_range().unwrap();
            for (x, y, expected) in [
                (1, 1, [0x12u8, 0x34, 0x56, 255]),
                (6, 1, [0xe1, 0x42, 9, 255]),
                (1, 6, [0, 255, 128, 255]),
                (6, 6, [160, 176, 192, 255]),
            ] {
                let actual = &view[y * 256 + x * 4..y * 256 + x * 4 + 4];
                assert!(
                    actual
                        .iter()
                        .zip(expected)
                        .all(|(&a, b)| a.abs_diff(b) <= 1),
                    "{format:?} ({x},{y}): {actual:?} != {expected:?}"
                );
            }
            drop(view);
            buffer.unmap();
        }
        assert!(errors.pop().await.is_none());
    });
}
