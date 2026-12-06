#[cfg(any(target_os = "android", target_os = "linux"))]
use std::fs;

/// Given `(cpu_id, max_freq_khz)` pairs, returns the IDs of the lowest-frequency
/// efficiency cores if and only if the SoC is heterogeneous (`min_freq < max_freq`).
pub fn parse_efficiency_cpus(max_freqs: &[(usize, u64)]) -> Vec<usize> {
    if max_freqs.is_empty() {
        return Vec::new();
    }
    let mut min_freq = u64::MAX;
    let mut max_freq = 0u64;
    for &(_, freq) in max_freqs {
        if freq == 0 {
            continue;
        }
        if freq < min_freq {
            min_freq = freq;
        }
        if freq > max_freq {
            max_freq = freq;
        }
    }
    if min_freq == u64::MAX || min_freq >= max_freq {
        return Vec::new();
    }
    max_freqs
        .iter()
        .filter(|&&(_, freq)| freq == min_freq)
        .map(|&(cpu, _)| cpu)
        .collect()
}

#[cfg(any(target_os = "android", target_os = "linux"))]
pub fn detect_efficiency_cpus() -> Vec<usize> {
    let mut freqs = Vec::new();
    for cpu in 0..32usize {
        let path = format!("/sys/devices/system/cpu/cpu{cpu}/cpufreq/cpuinfo_max_freq");
        if let Ok(raw) = fs::read_to_string(&path) {
            if let Ok(freq) = raw.trim().parse::<u64>() {
                freqs.push((cpu, freq));
            }
        }
    }
    parse_efficiency_cpus(&freqs)
}

#[cfg(not(any(target_os = "android", target_os = "linux")))]
pub fn detect_efficiency_cpus() -> Vec<usize> {
    Vec::new()
}

#[cfg(any(target_os = "android", target_os = "linux"))]
pub fn apply_background_priority(nice_delta: i32, pin_efficiency: bool) {
    unsafe {
        let _ = libc::setpriority(libc::PRIO_PROCESS, 0, nice_delta);
        if pin_efficiency {
            let cpus = detect_efficiency_cpus();
            if !cpus.is_empty() {
                let mut set: libc::cpu_set_t = std::mem::zeroed();
                libc::CPU_ZERO(&mut set);
                let mut any = false;
                for cpu in cpus {
                    if cpu < libc::CPU_SETSIZE as usize {
                        libc::CPU_SET(cpu, &mut set);
                        any = true;
                    }
                }
                if any {
                    let _ = libc::sched_setaffinity(
                        0,
                        std::mem::size_of::<libc::cpu_set_t>(),
                        &set,
                    );
                }
            }
        }
    }
}

#[cfg(not(any(target_os = "android", target_os = "linux")))]
pub fn apply_background_priority(_nice_delta: i32, _pin_efficiency: bool) {}

#[cfg(any(target_os = "android", target_os = "linux"))]
pub fn reset_child_priority() {
    unsafe {
        let _ = libc::setpriority(libc::PRIO_PROCESS, 0, 0);
    }
}

#[cfg(not(any(target_os = "android", target_os = "linux")))]
pub fn reset_child_priority() {}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn detects_tensor_g5_efficiency_cores() {
        let g5 = [
            (0, 2_246_000),
            (1, 2_246_000),
            (2, 3_052_000),
            (3, 3_052_000),
            (4, 3_052_000),
            (5, 3_052_000),
            (6, 3_052_000),
            (7, 3_782_000),
        ];
        assert_eq!(parse_efficiency_cpus(&g5), vec![0, 1]);
    }

    #[test]
    fn skips_homogeneous_or_empty_cpus() {
        assert!(parse_efficiency_cpus(&[]).is_empty());
        assert!(parse_efficiency_cpus(&[(0, 2_000_000), (1, 2_000_000)]).is_empty());
    }
}
