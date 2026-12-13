#[cfg(any(target_os = "android", target_os = "linux"))]
use std::fs;

#[cfg(all(any(target_os = "android", target_os = "linux"), target_arch = "aarch64"))]
const SYS_PIDFD_OPEN: libc::c_long = 434;
#[cfg(all(any(target_os = "android", target_os = "linux"), target_arch = "aarch64"))]
const SYS_PROCESS_MADVISE: libc::c_long = 440;

#[cfg(all(
    any(target_os = "android", target_os = "linux"),
    not(target_arch = "aarch64")
))]
const SYS_PIDFD_OPEN: libc::c_long = libc::SYS_pidfd_open;
#[cfg(all(
    any(target_os = "android", target_os = "linux"),
    not(target_arch = "aarch64")
))]
const SYS_PROCESS_MADVISE: libc::c_long = libc::SYS_process_madvise;

const MADV_COLD_VAL: libc::c_int = 20;
const MADV_PAGEOUT_VAL: libc::c_int = 21;
const DEFAULT_MIN_BYTES: usize = 64 * 1024;
const BATCH_IOV_MAX: usize = 64;

#[derive(Clone, Copy, PartialEq, Eq)]
pub enum ReclaimMode {
    Cold,
    Pageout,
    Both,
}

/// Parses `/proc/<pid>/maps` into `(start, len)` ranges eligible for `process_madvise`.
pub fn parse_reclaimable_ranges(
    maps_text: &str,
    anon_only: bool,
    min_bytes: usize,
) -> Vec<(usize, usize)> {
    let mut out = Vec::new();
    for raw in maps_text.lines() {
        let line = raw.trim();
        if line.is_empty() {
            continue;
        }
        let mut parts = line.split_whitespace();
        let addr_range = match parts.next() {
            Some(v) => v,
            None => continue,
        };
        let perms = match parts.next() {
            Some(v) => v,
            None => continue,
        };
        let _offset = parts.next();
        let _dev = parts.next();
        let _inode = parts.next();
        let pathname = parts.next().unwrap_or("");

        // Only writable, private mappings (`rw-p`), never shared (`s`) or executable (`x`).
        if !perms.starts_with("rw") || perms.contains('x') || !perms.ends_with('p') {
            continue;
        }
        if pathname == "[vdso]"
            || pathname == "[vvar]"
            || pathname == "[vsyscall]"
            || pathname == "[stack]"
            || pathname == "[uprobes]"
        {
            continue;
        }
        let is_anon = pathname.is_empty()
            || pathname == "[anon]"
            || pathname.starts_with("[anon:")
            || pathname == "[heap]";
        if anon_only && !is_anon {
            continue;
        }

        let Some((s_hex, e_hex)) = addr_range.split_once('-') else {
            continue;
        };
        let Ok(start) = usize::from_str_radix(s_hex, 16) else {
            continue;
        };
        let Ok(end) = usize::from_str_radix(e_hex, 16) else {
            continue;
        };
        if end <= start {
            continue;
        }
        let len = end - start;
        if len < min_bytes {
            continue;
        }
        out.push((start, len));
    }
    out
}

#[cfg(any(target_os = "android", target_os = "linux"))]
fn check_same_uid(pid: i32) -> Result<(), String> {
    let status_path = format!("/proc/{pid}/status");
    let raw = fs::read_to_string(&status_path)
        .map_err(|e| format!("cannot read {status_path}: {e}"))?;
    let my_uid = unsafe { libc::getuid() };
    for line in raw.lines() {
        if let Some(rest) = line.strip_prefix("Uid:") {
            if let Some(first) = rest.split_whitespace().next() {
                if let Ok(proc_uid) = first.parse::<u32>() {
                    if proc_uid == my_uid {
                        return Ok(());
                    }
                    return Err(format!("uid mismatch: target={proc_uid} self={my_uid}"));
                }
            }
        }
    }
    Err("Uid line not found in /proc/<pid>/status".to_string())
}

#[cfg(any(target_os = "android", target_os = "linux"))]
fn advise_batch(pidfd: libc::c_int, iovs: &[libc::iovec], advice: libc::c_int) -> usize {
    if iovs.is_empty() {
        return 0;
    }
    let ret = unsafe {
        libc::syscall(
            SYS_PROCESS_MADVISE,
            pidfd,
            iovs.as_ptr(),
            iovs.len(),
            advice,
            0usize,
        )
    };
    if ret >= 0 {
        return ret as usize;
    }
    let mut advised = 0usize;
    for iov in iovs {
        let single = unsafe {
            libc::syscall(
                SYS_PROCESS_MADVISE,
                pidfd,
                iov as *const libc::iovec,
                1usize,
                advice,
                0usize,
            )
        };
        if single > 0 {
            advised += single as usize;
        }
    }
    advised
}

#[cfg(any(target_os = "android", target_os = "linux"))]
pub fn reclaim_pid(
    pid: i32,
    mode: ReclaimMode,
    anon_only: bool,
    min_bytes: usize,
) -> Result<(usize, usize), String> {
    if pid <= 1 {
        return Err("invalid pid".to_string());
    }
    check_same_uid(pid)?;
    let maps_path = format!("/proc/{pid}/maps");
    let maps_text =
        fs::read_to_string(&maps_path).map_err(|e| format!("cannot read {maps_path}: {e}"))?;
    let ranges = parse_reclaimable_ranges(&maps_text, anon_only, min_bytes);
    if ranges.is_empty() {
        return Ok((0, 0));
    }

    let pidfd = unsafe { libc::syscall(SYS_PIDFD_OPEN, pid, 0usize) } as libc::c_int;
    if pidfd < 0 {
        let err = std::io::Error::last_os_error();
        return Err(format!("pidfd_open({pid}) failed: {err}"));
    }

    let mut advised_bytes = 0usize;
    let iovs: Vec<libc::iovec> = ranges
        .iter()
        .map(|&(start, len)| libc::iovec {
            iov_base: start as *mut libc::c_void,
            iov_len: len,
        })
        .collect();

    for chunk in iovs.chunks(BATCH_IOV_MAX) {
        match mode {
            ReclaimMode::Cold => {
                advised_bytes += advise_batch(pidfd, chunk, MADV_COLD_VAL);
            }
            ReclaimMode::Pageout => {
                advised_bytes += advise_batch(pidfd, chunk, MADV_PAGEOUT_VAL);
            }
            ReclaimMode::Both => {
                let _ = advise_batch(pidfd, chunk, MADV_COLD_VAL);
                advised_bytes += advise_batch(pidfd, chunk, MADV_PAGEOUT_VAL);
            }
        }
    }

    unsafe {
        libc::close(pidfd);
    }
    Ok((ranges.len(), advised_bytes))
}

#[cfg(not(any(target_os = "android", target_os = "linux")))]
pub fn reclaim_pid(
    _pid: i32,
    _mode: ReclaimMode,
    _anon_only: bool,
    _min_bytes: usize,
) -> Result<(usize, usize), String> {
    Err("process_madvise is only supported on Linux/Android".to_string())
}

pub fn run(args: &[String]) -> i32 {
    if args.is_empty() || args[0] == "-h" || args[0] == "--help" {
        eprintln!("Usage: agy mem-reclaim <pid> [--mode cold|pageout|both] [--anon-only] [--min-kb N]");
        return if args.is_empty() { 2 } else { 0 };
    }
    let Ok(pid) = args[0].parse::<i32>() else {
        eprintln!("mem-reclaim: invalid pid '{}'", args[0]);
        return 2;
    };
    let mut mode = ReclaimMode::Pageout;
    let mut anon_only = false;
    let mut min_bytes = DEFAULT_MIN_BYTES;
    let mut i = 1usize;
    while i < args.len() {
        match args[i].as_str() {
            "--mode" => {
                if i + 1 >= args.len() {
                    eprintln!("mem-reclaim: --mode requires an argument");
                    return 2;
                }
                mode = match args[i + 1].as_str() {
                    "cold" => ReclaimMode::Cold,
                    "pageout" => ReclaimMode::Pageout,
                    "both" => ReclaimMode::Both,
                    other => {
                        eprintln!("mem-reclaim: unknown mode '{other}'");
                        return 2;
                    }
                };
                i += 2;
            }
            "--anon-only" => {
                anon_only = true;
                i += 1;
            }
            "--min-kb" => {
                if i + 1 >= args.len() {
                    eprintln!("mem-reclaim: --min-kb requires an argument");
                    return 2;
                }
                let Ok(kb) = args[i + 1].parse::<usize>() else {
                    eprintln!("mem-reclaim: invalid --min-kb '{}'", args[i + 1]);
                    return 2;
                };
                min_bytes = kb.saturating_mul(1024);
                i += 2;
            }
            other => {
                eprintln!("mem-reclaim: unknown flag '{other}'");
                return 2;
            }
        }
    }

    match reclaim_pid(pid, mode, anon_only, min_bytes) {
        Ok((regions, advised_bytes)) => {
            println!("{{\"ok\":true,\"pid\":{pid},\"regions\":{regions},\"advised_bytes\":{advised_bytes}}}");
            0
        }
        Err(err) => {
            eprintln!("mem-reclaim: {err}");
            1
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_reclaimable_maps_safely() {
        let sample = "\
5564f45000-5564f55000 r-xp 00000000 fc:00 100  /data/user/0/com.agy/files/runtime/bin/liblanguage_server.so\n\
5564f60000-5565060000 rw-p 09c00000 fc:00 100  /data/user/0/com.agy/files/runtime/bin/liblanguage_server.so\n\
5565060000-5565062000 rw-p 00000000 00:00 0    [anon:small]\n\
5565070000-5565270000 rw-p 00000000 00:00 0    [anon:go_heap]\n\
5565270000-5565370000 rw-p 00000000 00:00 0    [heap]\n\
5565370000-5565470000 rw-s 00000000 00:01 200  /dev/ashmem/shared\n\
7fec000000-7fec021000 rw-p 00000000 00:00 0    [stack]\n\
7fec030000-7fec032000 r-xp 00000000 00:00 0    [vdso]\n";

        let all = parse_reclaimable_ranges(sample, false, 64 * 1024);
        assert_eq!(
            all,
            vec![
                (0x5564f60000, 0x100000),
                (0x5565070000, 0x200000),
                (0x5565270000, 0x100000),
            ]
        );

        let anon = parse_reclaimable_ranges(sample, true, 64 * 1024);
        assert_eq!(
            anon,
            vec![
                (0x5565070000, 0x200000),
                (0x5565270000, 0x100000),
            ]
        );
    }
}
