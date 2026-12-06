use std::collections::VecDeque;

pub(crate) fn hardware_accelerated(device: wgpu::DeviceType) -> bool {
    matches!(
        device,
        wgpu::DeviceType::IntegratedGpu
            | wgpu::DeviceType::DiscreteGpu
            | wgpu::DeviceType::VirtualGpu
    )
}

/// Probe hardware in platform order before retrying software backends in that order.
/// The caller drops each unsuccessful probe before creating another native surface.
pub(crate) struct AdapterPreference {
    primary: VecDeque<wgpu::Backends>,
    fallback: VecDeque<wgpu::Backends>,
    prefer_hardware: bool,
}
impl AdapterPreference {
    pub(crate) fn new(backends: &[wgpu::Backends], prefer_hardware: bool) -> Self {
        Self {
            primary: backends.iter().copied().collect(),
            fallback: VecDeque::new(),
            prefer_hardware,
        }
    }

    pub(crate) fn next(&mut self) -> Option<(wgpu::Backends, bool)> {
        if let Some(backend) = self.primary.pop_front() {
            Some((backend, !self.prefer_hardware))
        } else {
            self.fallback.pop_front().map(|backend| (backend, true))
        }
    }

    pub(crate) fn defer(
        &mut self,
        backend: wgpu::Backends,
        device: wgpu::DeviceType,
        accept_software: bool,
    ) -> bool {
        if !accept_software && !hardware_accelerated(device) {
            self.fallback.push_back(backend);
            true
        } else {
            false
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use wgpu::{Backends as B, DeviceType as D};

    #[test]
    fn hardware_on_a_later_backend_beats_software_on_the_preferred_backend() {
        let mut policy = AdapterPreference::new(&[B::VULKAN, B::GL], true);
        let (backend, software) = policy.next().unwrap();
        assert_eq!(backend, B::VULKAN);
        assert!(policy.defer(backend, D::Cpu, software));
        let (backend, software) = policy.next().unwrap();
        assert_eq!(backend, B::GL);
        assert!(!policy.defer(backend, D::IntegratedGpu, software));
    }

    #[test]
    fn software_is_retried_in_platform_order_only_after_all_hardware_probes() {
        let mut policy = AdapterPreference::new(&[B::DX12, B::VULKAN, B::GL], true);
        let (backend, software) = policy.next().unwrap();
        assert_eq!(backend, B::DX12);
        assert!(policy.defer(backend, D::Other, software));
        assert_eq!(policy.next(), Some((B::VULKAN, false))); // An unavailable backend adds no fallback.
        let (backend, software) = policy.next().unwrap();
        assert_eq!(backend, B::GL);
        assert!(policy.defer(backend, D::Cpu, software));
        assert_eq!(policy.next(), Some((B::DX12, true)));
        let (backend, software) = policy.next().unwrap();
        assert_eq!(backend, B::GL);
        assert!(!policy.defer(backend, D::Cpu, software));
        assert_eq!(policy.next(), None); // Fallback probes cannot enqueue themselves indefinitely.
    }

    #[test]
    fn explicit_or_forced_software_selection_keeps_the_requested_backend() {
        let mut policy = AdapterPreference::new(&[B::VULKAN], false);
        let (backend, software) = policy.next().unwrap();
        assert!(!policy.defer(backend, D::Cpu, software));
        assert_eq!(policy.next(), None);
        assert!(!hardware_accelerated(D::Cpu));
        assert!(!hardware_accelerated(D::Other));
        assert!(hardware_accelerated(D::VirtualGpu));
        assert!(hardware_accelerated(D::IntegratedGpu));
        assert!(hardware_accelerated(D::DiscreteGpu));
    }
}
