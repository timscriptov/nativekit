use std::collections::VecDeque;

pub(crate) fn hardware_accelerated(device: wgpu::DeviceType) -> bool {
    matches!(
        device,
        wgpu::DeviceType::IntegratedGpu
            | wgpu::DeviceType::DiscreteGpu
            | wgpu::DeviceType::VirtualGpu
    )
}

#[derive(Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Debug)]
pub(crate) enum AdapterTier {
    Hardware,
    Unknown,
    Software,
}
impl AdapterTier {
    fn of(device: wgpu::DeviceType) -> Self {
        if hardware_accelerated(device) {
            Self::Hardware
        } else if device == wgpu::DeviceType::Cpu {
            Self::Software
        } else {
            Self::Unknown
        }
    }
}

/// Probe known hardware first, unclassified adapters next, then known software.
/// The caller drops each unsuccessful probe before creating another native surface.
pub(crate) struct AdapterPreference {
    primary: VecDeque<wgpu::Backends>,
    unknown: VecDeque<wgpu::Backends>,
    fallback: VecDeque<wgpu::Backends>,
    prefer_hardware: bool,
}
impl AdapterPreference {
    pub(crate) fn new(backends: &[wgpu::Backends], prefer_hardware: bool) -> Self {
        Self {
            primary: backends.iter().copied().collect(),
            unknown: VecDeque::new(),
            fallback: VecDeque::new(),
            prefer_hardware,
        }
    }

    pub(crate) fn next(&mut self) -> Option<(wgpu::Backends, AdapterTier)> {
        if let Some(backend) = self.primary.pop_front() {
            Some((
                backend,
                if self.prefer_hardware {
                    AdapterTier::Hardware
                } else {
                    AdapterTier::Software
                },
            ))
        } else if let Some(backend) = self.unknown.pop_front() {
            Some((backend, AdapterTier::Unknown))
        } else {
            self.fallback
                .pop_front()
                .map(|backend| (backend, AdapterTier::Software))
        }
    }

    pub(crate) fn defer(
        &mut self,
        backend: wgpu::Backends,
        device: wgpu::DeviceType,
        accept: AdapterTier,
    ) -> bool {
        let tier = AdapterTier::of(device);
        if tier <= accept {
            return false;
        }
        match tier {
            AdapterTier::Unknown => self.unknown.push_back(backend),
            AdapterTier::Software => self.fallback.push_back(backend),
            AdapterTier::Hardware => unreachable!(),
        }
        true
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
        assert_eq!(policy.next(), Some((B::VULKAN, AdapterTier::Hardware))); // An unavailable backend adds no fallback.
        let (backend, software) = policy.next().unwrap();
        assert_eq!(backend, B::GL);
        assert!(policy.defer(backend, D::Cpu, software));
        assert_eq!(policy.next(), Some((B::DX12, AdapterTier::Unknown)));
        let (backend, software) = policy.next().unwrap();
        assert_eq!(backend, B::GL);
        assert!(!policy.defer(backend, D::Cpu, software));
        assert_eq!(policy.next(), None); // Fallback probes cannot enqueue themselves indefinitely.
    }

    #[test]
    fn unclassified_gl_devices_are_not_mistaken_for_known_software_adapters() {
        let mut policy = AdapterPreference::new(&[B::VULKAN, B::GL], true);
        let (backend, tier) = policy.next().unwrap();
        assert!(policy.defer(backend, D::Cpu, tier));
        let (backend, tier) = policy.next().unwrap();
        assert!(policy.defer(backend, D::Other, tier));
        let (backend, tier) = policy.next().unwrap();
        assert_eq!(backend, B::GL);
        assert!(!policy.defer(backend, D::Other, tier));
        assert!(!hardware_accelerated(D::Other)); // The capability still does not claim known hardware.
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
