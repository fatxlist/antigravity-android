use crate::sha256::Sha256;
use memchr::memmem;
use regex::bytes::Regex as BytesRegex;
use regex::Regex;
use std::collections::{HashMap, HashSet};
use std::fs::{self, File};
use std::io::{BufRead, BufReader, Read, Seek, SeekFrom, Write};
use std::os::unix::ffi::OsStrExt;
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};

const PREFIX_PATTERN: &str = r"/data/(?:data|user/[0-9]+)/[^/ \t\r\n'\x22;:<>()]*/files/usr";
const MAX_PATCH_BYTES: u64 = 2 * 1024 * 1024;
const STZ_FIELDS: [&str; 11] = [
    "Package",
    "Version",
    "Architecture",
    "Essential",
    "Depends",
    "Pre-Depends",
    "Provides",
    "Conflicts",
    "Filename",
    "Size",
    "SHA256",
];

fn ord_byte(b: Option<u8>) -> i32 {
    match b {
        None => 0,
        Some(b'~') => -1,
        Some(c) if c.is_ascii_digit() => 0,
        Some(c) if c.is_ascii_alphabetic() => c as i32,
        Some(c) => (c as i32) + 256,
    }
}

fn verrevcmp(s: &str, t: &str) -> i32 {
    let sb = s.as_bytes();
    let tb = t.as_bytes();
    let (la, lb) = (sb.len(), tb.len());
    let (mut i, mut j) = (0usize, 0usize);
    while i < la || j < lb {
        while (i < la && !sb[i].is_ascii_digit()) || (j < lb && !tb[j].is_ascii_digit()) {
            let ca = sb.get(i).copied();
            let cb = tb.get(j).copied();
            if ca.is_none() && cb.is_none() {
                break;
            }
            let oa = ord_byte(ca);
            let ob = ord_byte(cb);
            if oa != ob {
                return if oa < ob { -1 } else { 1 };
            }
            i += 1;
            j += 1;
        }
        while i < la && sb[i] == b'0' {
            i += 1;
        }
        while j < lb && tb[j] == b'0' {
            j += 1;
        }
        let (si, sj) = (i, j);
        while i < la && sb[i].is_ascii_digit() {
            i += 1;
        }
        while j < lb && tb[j].is_ascii_digit() {
            j += 1;
        }
        let da = &sb[si..i];
        let db = &tb[sj..j];
        if da.len() != db.len() {
            return if da.len() < db.len() { -1 } else { 1 };
        }
        if da != db {
            return if da < db { -1 } else { 1 };
        }
    }
    0
}

pub fn vercmp(a: &str, b: &str) -> i32 {
    let (ea, ra_full) = match a.split_once(':') {
        Some((e, r)) if !e.is_empty() && e.bytes().all(|x| x.is_ascii_digit()) => {
            (e.parse::<i64>().unwrap_or(0), r)
        }
        Some((_, r)) => (0, r),
        None => (0, a),
    };
    let (eb, rb_full) = match b.split_once(':') {
        Some((e, r)) if !e.is_empty() && e.bytes().all(|x| x.is_ascii_digit()) => {
            (e.parse::<i64>().unwrap_or(0), r)
        }
        Some((_, r)) => (0, r),
        None => (0, b),
    };
    if ea != eb {
        return if ea < eb { -1 } else { 1 };
    }
    let (ua, ra) = ra_full.rsplit_once('-').unwrap_or((ra_full, ""));
    let (ub, rb) = rb_full.rsplit_once('-').unwrap_or((rb_full, ""));
    let r = verrevcmp(ua, ub);
    if r != 0 {
        r
    } else {
        verrevcmp(ra, rb)
    }
}

fn ver_satisfies(ver: &str, op: &str, want: &str) -> bool {
    let c = vercmp(ver, want);
    match op {
        ">=" => c != -1,
        "<=" => c != 1,
        "=" | "==" => c == 0,
        ">>" | ">" => c == 1,
        "<<" | "<" => c == -1,
        _ => true,
    }
}

fn is_valid_pkg_name(s: &str) -> bool {
    let mut bytes = s.bytes();
    let Some(first) = bytes.next() else { return false };
    first.is_ascii_alphanumeric()
        && bytes.all(|b| b.is_ascii_alphanumeric() || matches!(b, b'+' | b'.' | b'_' | b'-'))
}

fn parse_packages_to_tsv(packages_path: &Path, tsv_path: Option<&Path>) -> Result<Vec<String>, String> {
    let f = File::open(packages_path).map_err(|e| format!("open {}: {e}", packages_path.display()))?;
    let mut reader = BufReader::new(f);
    let mut rows = Vec::new();
    let mut rec: HashMap<String, String> = HashMap::new();
    let mut last = String::new();
    let mut raw = String::new();

    let emit = |rec: &HashMap<String, String>, rows: &mut Vec<String>| {
        let Some(pkg) = rec.get("Package").filter(|s| !s.is_empty()) else {
            return;
        };
        let get = |k: &str| rec.get(k).map(String::as_str).unwrap_or("");
        let cols = [
            pkg.as_str(),
            get("Version"),
            get("Architecture"),
            get("Essential"),
            &get("Depends").replace('\t', " "),
            &get("Pre-Depends").replace('\t', " "),
            &get("Provides").replace('\t', " "),
            &get("Conflicts").replace('\t', " "),
            get("Filename"),
            get("Size"),
            get("SHA256"),
        ];
        rows.push(cols.join("\t"));
    };

    loop {
        raw.clear();
        if reader.read_line(&mut raw).map_err(|e| e.to_string())? == 0 {
            break;
        }
        let line = raw.trim_end_matches(&['\r', '\n'][..]);
        if line.is_empty() {
            emit(&rec, &mut rows);
            rec.clear();
            last.clear();
            continue;
        }
        if line.starts_with(' ') || line.starts_with('\t') {
            if matches!(last.as_str(), "Depends" | "Pre-Depends" | "Provides" | "Conflicts") {
                let entry = rec.entry(last.clone()).or_default();
                if entry.is_empty() {
                    entry.push_str(&line[1..]);
                } else {
                    entry.push(' ');
                    entry.push_str(&line[1..]);
                }
            }
            continue;
        }
        if let Some((k, v)) = line.split_once(':') {
            if !k.is_empty() {
                let val = v.trim_start_matches(&[' ', '\t'][..]).to_string();
                if STZ_FIELDS.contains(&k) {
                    rec.insert(k.to_string(), val);
                }
                last = k.to_string();
            }
        }
    }
    emit(&rec, &mut rows);

    if let Some(tp) = tsv_path {
        let tmp = PathBuf::from(format!("{}.tmp", tp.display()));
        let mut out = File::create(&tmp).map_err(|e| e.to_string())?;
        if !rows.is_empty() {
            out.write_all(rows.join("\n").as_bytes()).map_err(|e| e.to_string())?;
            out.write_all(b"\n").map_err(|e| e.to_string())?;
        }
        out.flush().map_err(|e| e.to_string())?;
        drop(out);
        fs::rename(&tmp, tp).map_err(|e| e.to_string())?;
    }
    Ok(rows)
}

fn ensure_indexes_fresh(pkg_index: &Path, force: bool) -> Result<Vec<PathBuf>, String> {
    let mut pkgs: Vec<PathBuf> = fs::read_dir(pkg_index)
        .ok()
        .into_iter()
        .flatten()
        .flatten()
        .map(|e| e.path())
        .filter(|p| {
            let n = p.file_name().and_then(|s| s.to_str()).unwrap_or("");
            n.starts_with("repo.") && n.ends_with(".Packages")
        })
        .collect();
    pkgs.sort();

    let mut tsvs = Vec::new();
    for pkg_file in pkgs {
        let s = pkg_file.to_string_lossy();
        let tsv_file = PathBuf::from(format!("{}.tsv", &s[..s.len() - ".Packages".len()]));
        let mut need = force || !tsv_file.is_file();
        if !need {
            if let (Ok(pm), Ok(tm)) = (fs::metadata(&pkg_file).and_then(|m| m.modified()), fs::metadata(&tsv_file).and_then(|m| m.modified())) {
                if pm > tm {
                    need = true;
                }
            } else {
                need = true;
            }
        }
        if need {
            parse_packages_to_tsv(&pkg_file, Some(&tsv_file))?;
        }
        if tsv_file.is_file() {
            tsvs.push(tsv_file);
        }
    }
    Ok(tsvs)
}

fn load_installed_db(pkg_db: &Path) -> HashMap<String, String> {
    let mut installed = HashMap::new();
    let Ok(entries) = fs::read_dir(pkg_db) else { return installed };
    for e in entries.flatten() {
        let p = e.path();
        let name_s = p.file_name().and_then(|s| s.to_str()).unwrap_or("");
        if !name_s.ends_with(".meta") {
            continue;
        }
        let pkg = &name_s[..name_s.len() - 5];
        let mut ver = String::new();
        if let Ok(raw) = fs::read_to_string(&p) {
            for line in raw.lines() {
                if let Some(v) = line.strip_prefix("version=") {
                    ver = v.trim().to_string();
                    break;
                }
            }
        }
        installed.insert(pkg.to_string(), ver);
    }
    installed
}

fn write_db_entry(pkg_db: &Path, name: &str, ver: &str, arch: &str, files: &[String]) -> Result<(), String> {
    fs::create_dir_all(pkg_db).map_err(|e| e.to_string())?;
    let meta = pkg_db.join(format!("{name}.meta"));
    let flist = pkg_db.join(format!("{name}.files"));
    let meta_tmp = pkg_db.join(format!("{name}.meta.tmp"));
    let flist_tmp = pkg_db.join(format!("{name}.files.tmp"));
    fs::write(&meta_tmp, format!("name={name}\nversion={ver}\narch={arch}\n")).map_err(|e| e.to_string())?;
    let body = if files.is_empty() { String::new() } else { format!("{}\n", files.join("\n")) };
    fs::write(&flist_tmp, body).map_err(|e| e.to_string())?;
    fs::rename(&meta_tmp, &meta).map_err(|e| e.to_string())?;
    fs::rename(&flist_tmp, &flist).map_err(|e| e.to_string())?;
    Ok(())
}

fn sync_dpkg_status(prefix: &Path, pkg_db: &Path) -> Result<usize, String> {
    use std::os::unix::fs::MetadataExt;
    let status_path = prefix.join("var").join("lib").join("dpkg").join("status");
    let Ok(meta) = fs::metadata(&status_path) else { return Ok(0) };
    if !meta.is_file() {
        return Ok(0);
    }
    fs::create_dir_all(pkg_db).map_err(|e| e.to_string())?;
    let stamp_path = pkg_db.join(".dpkg-sync.stamp");
    let st_sig = format!("{}:{}:{}", meta.mtime(), meta.mtime_nsec(), meta.len());
    if let Ok(prev) = fs::read_to_string(&stamp_path) {
        if prev.trim() == st_sig {
            return Ok(0);
        }
    }
    let mut existing = load_installed_db(pkg_db);
    let mut added = 0usize;
    let raw = fs::read_to_string(&status_path).map_err(|e| e.to_string())?;
    let (mut pkg, mut ver, mut arch, mut status) = (String::new(), String::new(), String::new(), String::new());
    for line in raw.lines() {
        if line.is_empty() {
            if !pkg.is_empty() && !ver.is_empty() && status.ends_with("installed") && !existing.contains_key(&pkg) {
                let a = if arch.is_empty() { "aarch64" } else { &arch };
                write_db_entry(pkg_db, &pkg, &ver, a, &[])?;
                existing.insert(pkg.clone(), ver.clone());
                added += 1;
            }
            pkg.clear(); ver.clear(); arch.clear(); status.clear();
            continue;
        }
        if let Some(v) = line.strip_prefix("Package:") { pkg = v.trim().to_string(); }
        else if let Some(v) = line.strip_prefix("Version:") { ver = v.trim().to_string(); }
        else if let Some(v) = line.strip_prefix("Architecture:") { arch = v.trim().to_string(); }
        else if let Some(v) = line.strip_prefix("Status:") { status = v.trim().to_string(); }
    }
    if !pkg.is_empty() && !ver.is_empty() && status.ends_with("installed") && !existing.contains_key(&pkg) {
        let a = if arch.is_empty() { "aarch64" } else { &arch };
        write_db_entry(pkg_db, &pkg, &ver, a, &[])?;
        added += 1;
    }
    let tmp = pkg_db.join(".dpkg-sync.stamp.tmp");
    let _ = fs::write(&tmp, format!("{st_sig}\n")).and_then(|_| fs::rename(&tmp, &stamp_path));
    Ok(added)
}

type IndexEntry = (String, Vec<String>);

fn load_index_map(pkg_index: &Path) -> (HashMap<String, IndexEntry>, HashMap<String, IndexEntry>) {
    let mut by_name: HashMap<String, IndexEntry> = HashMap::new();
    let mut by_prov: HashMap<String, IndexEntry> = HashMap::new();
    let mut tsvs: Vec<PathBuf> = fs::read_dir(pkg_index)
        .ok()
        .into_iter()
        .flatten()
        .flatten()
        .map(|e| e.path())
        .filter(|p| {
            let n = p.file_name().and_then(|s| s.to_str()).unwrap_or("");
            n.starts_with("repo.") && n.ends_with(".tsv")
        })
        .collect();
    tsvs.sort();

    for tsv_path in tsvs {
        let fname = tsv_path.file_name().and_then(|s| s.to_str()).unwrap_or("");
        let base = &fname[..fname.len() - 4];
        let Ok(f) = File::open(&tsv_path) else { continue };
        for line in BufReader::new(f).lines().flatten() {
            if line.is_empty() {
                continue;
            }
            let mut cols: Vec<String> = line.split('\t').map(str::to_string).collect();
            while cols.len() < 11 {
                cols.push(String::new());
            }
            let name = cols[0].clone();
            let ver = cols[1].clone();
            if name.is_empty() {
                continue;
            }
            let replace = match by_name.get(&name) {
                None => true,
                Some(prev) => vercmp(&ver, &prev.1[1]) == 1,
            };
            if replace {
                by_name.insert(name, (base.to_string(), cols.clone()));
            }
            let prov_str = &cols[6];
            if !prov_str.is_empty() {
                for p in prov_str.split(',') {
                    let pname = p.trim().split(' ').next().unwrap_or("").split('(').next().unwrap_or("").trim();
                    if !pname.is_empty() && !by_prov.contains_key(pname) {
                        by_prov.insert(pname.to_string(), (base.to_string(), cols.clone()));
                    }
                }
            }
        }
    }
    (by_name, by_prov)
}

fn resolve_packages(
    names: &[String],
    by_name: &HashMap<String, IndexEntry>,
    by_prov: &HashMap<String, IndexEntry>,
    installed: &HashMap<String, String>,
) -> Result<Vec<String>, String> {
    let mut done = HashSet::new();
    let mut doing = HashSet::new();
    let mut order = Vec::new();
    let vc_re = Regex::new(r"^([^ \t\r\n(\[:]+)(?:[ \t\r\n]*\(([^)]+)\))?").unwrap();

    fn choose_dep<'a>(
        term: &str,
        vc_re: &Regex,
        by_name: &'a HashMap<String, IndexEntry>,
        by_prov: &'a HashMap<String, IndexEntry>,
    ) -> Option<&'a Vec<String>> {
        for alt in term.split('|').map(str::trim).filter(|s| !s.is_empty()) {
            let caps = vc_re.captures(alt)?;
            let dep_name = caps.get(1)?.as_str().split(':').next().unwrap_or("").trim();
            let constraint = caps.get(2).map(|m| m.as_str()).unwrap_or("");
            let entry = by_name.get(dep_name).or_else(|| by_prov.get(dep_name));
            let Some(e) = entry else { continue };
            let cols = &e.1;
            if !constraint.is_empty() {
                let parts: Vec<&str> = constraint.split_whitespace().collect();
                if parts.len() >= 2 && !ver_satisfies(&cols[1], parts[0], parts[1]) {
                    continue;
                }
            }
            return Some(cols);
        }
        None
    }

    fn visit(
        pkg: &str,
        vc_re: &Regex,
        by_name: &HashMap<String, IndexEntry>,
        by_prov: &HashMap<String, IndexEntry>,
        installed: &HashMap<String, String>,
        done: &mut HashSet<String>,
        doing: &mut HashSet<String>,
        order: &mut Vec<String>,
    ) -> Result<(), String> {
        if !is_valid_pkg_name(pkg) {
            return Err(format!("invalid package name in index: {pkg}"));
        }
        if done.contains(pkg) || installed.contains_key(pkg) {
            return Ok(());
        }
        if doing.contains(pkg) {
            return Err(format!("dependency cycle at: {pkg}"));
        }
        let entry = by_name.get(pkg).ok_or_else(|| format!("unknown package in dependency closure: {pkg}"))?;
        doing.insert(pkg.to_string());
        let cols = &entry.1;
        for field in [&cols[4], &cols[5]] {
            if field.trim().is_empty() {
                continue;
            }
            for term in field.split(',').map(str::trim).filter(|s| !s.is_empty()) {
                let cand = choose_dep(term, vc_re, by_name, by_prov)
                    .ok_or_else(|| format!("cannot resolve dependency: {term} (for {pkg})"))?;
                visit(&cand[0], vc_re, by_name, by_prov, installed, done, doing, order)?;
            }
        }
        doing.remove(pkg);
        done.insert(pkg.to_string());
        order.push(pkg.to_string());
        Ok(())
    }

    for req in names {
        if !is_valid_pkg_name(req) {
            return Err(format!("invalid package name: {req}"));
        }
        if installed.contains_key(req) {
            continue;
        }
        let entry = by_name
            .get(req)
            .or_else(|| by_prov.get(req))
            .ok_or_else(|| format!("unknown package or provider: {req}"))?;
        visit(&entry.1[0], &vc_re, by_name, by_prov, installed, &mut done, &mut doing, &mut order)?;
    }
    Ok(order)
}

fn ar_list_members(deb_path: &Path) -> Result<Vec<(String, u64, u64)>, String> {
    let mut f = File::open(deb_path).map_err(|e| e.to_string())?;
    let mut magic = [0u8; 8];
    f.read_exact(&mut magic).map_err(|_| format!("not an ar archive: {}", deb_path.display()))?;
    if &magic != b"!<arch>\n" {
        return Err(format!("not an ar archive: {}", deb_path.display()));
    }
    let mut out = Vec::new();
    let mut off = 8u64;
    loop {
        if f.seek(SeekFrom::Start(off)).is_err() {
            break;
        }
        let mut hdr = [0u8; 60];
        if f.read_exact(&mut hdr).is_err() {
            break;
        }
        let raw_name = String::from_utf8_lossy(&hdr[..16]).trim_end_matches(' ').trim_end_matches('/').to_string();
        let size_str = String::from_utf8_lossy(&hdr[48..58]).trim().to_string();
        let Ok(sz) = size_str.parse::<u64>() else { break };
        if raw_name.is_empty() {
            break;
        }
        let data_off = off + 60;
        out.push((raw_name, data_off, sz));
        off = data_off + sz + (sz % 2);
    }
    Ok(out)
}

enum TarMemberKind {
    Dir,
    File,
    Symlink,
    Hardlink,
    Skip,
}

struct TarEntry {
    name: String,
    kind: TarMemberKind,
    mode: u32,
    size: u64,
    linkname: String,
}

fn parse_octal(buf: &[u8]) -> u64 {
    let s = String::from_utf8_lossy(buf);
    let t = s.trim_matches(|c: char| c == '\0' || c.is_ascii_whitespace());
    u64::from_str_radix(t, 8).unwrap_or(0)
}

fn parse_cstr(buf: &[u8]) -> String {
    let end = memchr::memchr(0, buf).unwrap_or(buf.len());
    String::from_utf8_lossy(&buf[..end]).into_owned()
}

fn read_tar_exact_and_pad<R: Read>(r: &mut R, size: u64) -> Result<Vec<u8>, String> {
    if size > 8 * 1024 * 1024 {
        return Err("tar metadata entry too large".to_string());
    }
    let mut buf = vec![0u8; size as usize];
    r.read_exact(&mut buf).map_err(|e| e.to_string())?;
    let pad = (512 - (size % 512)) % 512;
    if pad > 0 {
        let mut pbuf = [0u8; 512];
        r.read_exact(&mut pbuf[..pad as usize]).map_err(|e| e.to_string())?;
    }
    Ok(buf)
}

fn skip_tar_data_and_pad<R: Read>(r: &mut R, size: u64) -> Result<(), String> {
    let pad = (512 - (size % 512)) % 512;
    let mut rem = size + pad;
    let mut buf = [0u8; 8192];
    while rem > 0 {
        let want = rem.min(buf.len() as u64) as usize;
        r.read_exact(&mut buf[..want]).map_err(|e| e.to_string())?;
        rem -= want as u64;
    }
    Ok(())
}

fn stream_ar_member_tar<F>(deb_path: &Path, member_prefix: &str, mut on_entry: F) -> Result<(), String>
where
    F: FnMut(TarEntry, &mut dyn Read) -> Result<bool, String>,
{
    let members = ar_list_members(deb_path)?;
    let (mname, off, sz) = members
        .into_iter()
        .find(|(n, _, _)| n.starts_with(&format!("{member_prefix}.tar.")) || n == &format!("{member_prefix}.tar"))
        .ok_or_else(|| format!("missing {member_prefix}.tar.* in {}", deb_path.display()))?;

    let mut f = File::open(deb_path).map_err(|e| e.to_string())?;
    f.seek(SeekFrom::Start(off)).map_err(|e| e.to_string())?;
    let mut slice = f.take(sz);

    let tool = if mname.ends_with(".xz") {
        Some("xz")
    } else if mname.ends_with(".gz") {
        Some("gzip")
    } else if mname.ends_with(".bz2") {
        Some("bzip2")
    } else if mname.ends_with(".zst") {
        Some("zstd")
    } else {
        None
    };

    if let Some(dec_cmd) = tool {
        let prefix = crate::gateway::resolve_prefix_and_home().prefix;
        let cand = prefix.join("bin").join(dec_cmd);
        let exe = if cand.is_file() { cand } else { PathBuf::from(dec_cmd) };
        let mut child = Command::new(exe)
            .arg("-dc")
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .spawn()
            .map_err(|e| format!("spawn {dec_cmd} failed: {e}"))?;

        let mut child_in = child.stdin.take().unwrap();
        let feeder = std::thread::spawn(move || -> std::io::Result<()> {
            let mut buf = [0u8; 64 * 1024];
            loop {
                let n = slice.read(&mut buf)?;
                if n == 0 {
                    break;
                }
                child_in.write_all(&buf[..n])?;
            }
            Ok(())
        });

        let mut child_out = BufReader::new(child.stdout.take().unwrap());
        let res = read_tar_stream(&mut child_out, &mut on_entry);
        drop(child_out);
        let _ = feeder.join();
        let status = child.wait().map_err(|e| e.to_string())?;
        let stopped_early = matches!(res, Ok(false));
        res?;
        if !stopped_early && !status.success() {
            return Err(format!("{dec_cmd} decompression failed (exit {:?})", status.code()));
        }
        Ok(())
    } else {
        let mut reader = BufReader::new(slice);
        let _ = read_tar_stream(&mut reader, &mut on_entry)?;
        Ok(())
    }
}

fn read_tar_stream<R: Read, F>(reader: &mut R, on_entry: &mut F) -> Result<bool, String>
where
    F: FnMut(TarEntry, &mut dyn Read) -> Result<bool, String>,
{
    let mut hdr = [0u8; 512];
    let mut pending_name: Option<String> = None;
    let mut pending_link: Option<String> = None;

    loop {
        let mut off = 0usize;
        while off < 512 {
            match reader.read(&mut hdr[off..]) {
                Ok(0) => return Ok(true),
                Ok(n) => off += n,
                Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
                Err(e) => return Err(e.to_string()),
            }
        }
        if hdr.iter().all(|&b| b == 0) {
            break;
        }
        let mut name = parse_cstr(&hdr[0..100]);
        let mode = parse_octal(&hdr[100..108]) as u32;
        let size = parse_octal(&hdr[124..136]);
        let mut typ = hdr[156];
        if typ == 0 {
            typ = b'0';
        }
        let mut linkname = parse_cstr(&hdr[157..257]);
        let dir_prefix = parse_cstr(&hdr[345..500]);

        if typ == b'L' {
            let b = read_tar_exact_and_pad(reader, size)?;
            pending_name = Some(String::from_utf8_lossy(&b).trim_end_matches('\0').trim().to_string());
            continue;
        }
        if typ == b'K' {
            let b = read_tar_exact_and_pad(reader, size)?;
            pending_link = Some(String::from_utf8_lossy(&b).trim_end_matches('\0').trim().to_string());
            continue;
        }
        if typ == b'x' || typ == b'g' {
            skip_tar_data_and_pad(reader, size)?;
            continue;
        }
        if let Some(pn) = pending_name.take() {
            name = pn;
        } else if !dir_prefix.is_empty() {
            name = format!("{dir_prefix}/{name}");
        }
        if let Some(pl) = pending_link.take() {
            linkname = pl;
        }

        let kind = match typ {
            b'5' => TarMemberKind::Dir,
            b'0' => TarMemberKind::File,
            b'2' => TarMemberKind::Symlink,
            b'1' => TarMemberKind::Hardlink,
            _ => TarMemberKind::Skip,
        };

        let is_file = matches!(kind, TarMemberKind::File);
        if is_file {
            let mut limited = reader.take(size);
            let cont = on_entry(TarEntry { name, kind, mode, size, linkname }, &mut limited)?;
            // Drain any unread bytes of this file entry + padding
            let left = limited.limit();
            if left > 0 {
                skip_tar_data_and_pad(reader, left)?;
            }
            let pad = (512 - (size % 512)) % 512;
            if pad > 0 {
                skip_tar_data_and_pad(reader, pad)?;
            }
            if !cont {
                return Ok(false);
            }
        } else {
            skip_tar_data_and_pad(reader, size)?;
            let mut empty = std::io::empty();
            if !on_entry(TarEntry { name, kind, mode, size: 0, linkname }, &mut empty)? {
                return Ok(false);
            }
        }
    }
    Ok(true)
}

fn strip_data_member_path(raw_path: &str, strip_count: Option<usize>) -> (bool, String) {
    if raw_path.is_empty() || raw_path.starts_with('/') || raw_path.contains('\\') {
        return (false, String::new());
    }
    if raw_path == "." || raw_path == "./" {
        return (true, String::new());
    }
    if !raw_path.starts_with("./") {
        return (false, String::new());
    }
    let rel = raw_path[2..].trim_end_matches('/');
    if rel.is_empty() {
        return (true, String::new());
    }
    let parts: Vec<&str> = rel.split('/').collect();
    if parts.iter().any(|&p| p == "." || p == "..") {
        return (false, String::new());
    }
    if !parts.is_empty() && parts[0] != "data" {
        return (false, String::new());
    }
    if parts.len() < 2 {
        return (true, String::new());
    }
    if parts[1] != "data" && parts[1] != "user" {
        return (false, String::new());
    }
    let effective_strip = if parts[1] == "data" {
        if parts.len() >= 3 && !is_valid_pkg_name(parts[2]) {
            return (false, String::new());
        }
        if parts.len() >= 4 && parts[3] != "files" {
            return (false, String::new());
        }
        if parts.len() >= 5 && parts[4] != "usr" {
            return (false, String::new());
        }
        strip_count.map(|s| s.saturating_sub(1).max(5)).unwrap_or(5)
    } else {
        if parts.len() >= 3 && (parts[2].is_empty() || !parts[2].bytes().all(|b| b.is_ascii_digit())) {
            return (false, String::new());
        }
        if parts.len() >= 4 && !is_valid_pkg_name(parts[3]) {
            return (false, String::new());
        }
        if parts.len() >= 5 && parts[4] != "files" {
            return (false, String::new());
        }
        if parts.len() >= 6 && parts[5] != "usr" {
            return (false, String::new());
        }
        strip_count.unwrap_or(6)
    };

    if parts.len() <= effective_strip {
        (true, String::new())
    } else {
        (true, parts[effective_strip..].join("/"))
    }
}

fn posix_normpath(p: &str) -> String {
    let abs = p.starts_with('/');
    let mut stack: Vec<&str> = Vec::new();
    for seg in p.split('/') {
        if seg.is_empty() || seg == "." {
            continue;
        }
        if seg == ".." {
            if let Some(&top) = stack.last() {
                if top != ".." {
                    stack.pop();
                    continue;
                }
            }
            if !abs {
                stack.push("..");
            }
        } else {
            stack.push(seg);
        }
    }
    if abs {
        format!("/{}", stack.join("/"))
    } else if stack.is_empty() {
        ".".to_string()
    } else {
        stack.join("/")
    }
}

fn validate_target_link(linkname: &str, dest_root: &str, rel_parent: &str, prefix_re: &Regex) -> (bool, String) {
    if linkname.is_empty() || linkname.contains('\0') {
        return (false, linkname.to_string());
    }
    let rewritten = prefix_re.replace_all(linkname, dest_root).into_owned();
    if rewritten.starts_with('/') {
        let norm = posix_normpath(&rewritten);
        let root_norm = posix_normpath(dest_root);
        if norm != root_norm && !norm.starts_with(&format!("{root_norm}/")) {
            return (false, linkname.to_string());
        }
        return (true, rewritten);
    }
    let joined = if rel_parent == "." || rel_parent.is_empty() {
        rewritten.clone()
    } else {
        format!("{rel_parent}/{rewritten}")
    };
    let resolved = posix_normpath(&joined);
    if resolved == ".." || resolved.starts_with("../") {
        return (false, linkname.to_string());
    }
    (true, rewritten)
}

fn patch_bytes_if_text(data: &[u8], prefix: &str, re: &BytesRegex) -> Option<Vec<u8>> {
    if data.is_empty() || data.len() as u64 > MAX_PATCH_BYTES || data.starts_with(b"\x7fELF") {
        return None;
    }
    let probe_len = data.len().min(8192);
    if memchr::memchr(0, &data[..probe_len]).is_some() {
        return None;
    }
    if memmem::find(data, b"/files/usr").is_none() {
        return None;
    }
    let repl = prefix.as_bytes();
    let updated = re.replace_all(data, repl);
    if updated.as_ref() == data {
        None
    } else {
        Some(updated.into_owned())
    }
}

fn stage_install_deb(
    deb_path: &Path,
    prefix: &Path,
    pkg_db: &Path,
    name: &str,
    ver: &str,
    arch: &str,
    strip_count: Option<usize>,
) -> Result<Vec<String>, String> {
    fs::create_dir_all(prefix).map_err(|e| e.to_string())?;
    let tmp_root = prefix.join("var").join("lib").join("pkg").join("tmp");
    fs::create_dir_all(&tmp_root).map_err(|e| e.to_string())?;
    let stage_dir = tmp_root.join(format!("stage-{name}-{}", std::process::id()));
    let _ = fs::remove_dir_all(&stage_dir);
    fs::create_dir_all(&stage_dir).map_err(|e| e.to_string())?;

    let prefix_str = prefix.to_string_lossy().into_owned();
    let re_str = Regex::new(PREFIX_PATTERN).unwrap();
    let re_bytes = BytesRegex::new(PREFIX_PATTERN).unwrap();

    let mut rel_files = Vec::new();
    let mut seen = HashSet::new();
    let mut created_dirs: HashSet<PathBuf> = HashSet::new();
    let mut dir_modes: HashMap<String, u32> = HashMap::new();
    let mut hardlinks: Vec<(String, String)> = Vec::new();

    let res = stream_ar_member_tar(deb_path, "data", |entry, body| {
        let (ok, rel) = strip_data_member_path(&entry.name, strip_count);
        if !ok {
            return Err(format!("unsafe archive path rejected: {}", entry.name));
        }
        if rel.is_empty() {
            return Ok(true);
        }
        let dst = stage_dir.join(&rel);
        let rel_parent = Path::new(&rel)
            .parent()
            .map(|p| p.to_string_lossy().into_owned())
            .filter(|s| !s.is_empty())
            .unwrap_or_else(|| ".".to_string());
        if let Some(p) = dst.parent() {
            if !created_dirs.contains(p) {
                fs::create_dir_all(p).map_err(|e| e.to_string())?;
                created_dirs.insert(p.to_path_buf());
            }
        }

        match entry.kind {
            TarMemberKind::Dir => {
                fs::create_dir_all(&dst).map_err(|e| e.to_string())?;
                dir_modes.insert(rel, if entry.mode != 0 { entry.mode & 0o7777 } else { 0o755 });
            }
            TarMemberKind::Symlink => {
                let (ok_l, target) = validate_target_link(&entry.linkname, &prefix_str, &rel_parent, &re_str);
                if !ok_l {
                    return Err(format!("unsafe symlink rejected: {rel} -> {}", entry.linkname));
                }
                let _ = fs::remove_file(&dst);
                std::os::unix::fs::symlink(&target, &dst).map_err(|e| e.to_string())?;
                if seen.insert(rel.clone()) {
                    rel_files.push(rel);
                }
            }
            TarMemberKind::Hardlink => {
                let norm_link = format!("./{}", entry.linkname.trim_start_matches("./"));
                let (ok_l, target_rel) = strip_data_member_path(&norm_link, strip_count);
                if !ok_l || target_rel.is_empty() {
                    return Err(format!("unsafe hardlink rejected: {rel} -> {}", entry.linkname));
                }
                hardlinks.push((rel.clone(), target_rel));
                if seen.insert(rel.clone()) {
                    rel_files.push(rel);
                }
            }
            TarMemberKind::File => {
                if entry.size <= MAX_PATCH_BYTES {
                    let mut buf = Vec::with_capacity(entry.size as usize);
                    body.read_to_end(&mut buf).map_err(|e| e.to_string())?;
                    if let Some(patched) = patch_bytes_if_text(&buf, &prefix_str, &re_bytes) {
                        fs::write(&dst, &patched).map_err(|e| e.to_string())?;
                    } else {
                        fs::write(&dst, &buf).map_err(|e| e.to_string())?;
                    }
                } else {
                    let mut out = File::create(&dst).map_err(|e| e.to_string())?;
                    std::io::copy(body, &mut out).map_err(|e| e.to_string())?;
                }
                let mode = if entry.mode != 0 { entry.mode & 0o7777 } else { 0o644 };
                let _ = fs::set_permissions(&dst, fs::Permissions::from_mode(mode));
                if seen.insert(rel.clone()) {
                    rel_files.push(rel);
                }
            }
            TarMemberKind::Skip => {}
        }
        Ok(true)
    });

    if let Err(e) = res {
        let _ = fs::remove_dir_all(&stage_dir);
        return Err(e);
    }

    for (rel, target_rel) in hardlinks {
        let src_hl = stage_dir.join(&target_rel);
        let dst_hl = stage_dir.join(&rel);
        let _ = fs::remove_file(&dst_hl);
        fs::hard_link(&src_hl, &dst_hl).map_err(|e| e.to_string())?;
    }

    rel_files.sort();
    merge_stage_into_prefix(&stage_dir, prefix, &dir_modes)?;
    let mut final_ver = ver.to_string();
    if let Ok(cver) = read_control_field(deb_path, "Version") {
        if !cver.is_empty() {
            final_ver = cver;
        }
    }
    write_db_entry(pkg_db, name, &final_ver, arch, &rel_files)?;
    post_install_hooks(prefix, &rel_files);
    let _ = fs::remove_dir_all(&stage_dir);
    Ok(rel_files)
}

fn merge_stage_into_prefix(stage_dir: &Path, prefix: &Path, dir_modes: &HashMap<String, u32>) -> Result<(), String> {
    let mut stack = vec![stage_dir.to_path_buf()];
    while let Some(dir) = stack.pop() {
        let rel_dir = dir.strip_prefix(stage_dir).unwrap_or(Path::new(""));
        let dst_dir = if rel_dir.as_os_str().is_empty() {
            prefix.to_path_buf()
        } else {
            prefix.join(rel_dir)
        };
        fs::create_dir_all(&dst_dir).map_err(|e| e.to_string())?;
        let Ok(entries) = fs::read_dir(&dir) else { continue };
        for entry in entries.flatten() {
            let sp = entry.path();
            let name = entry.file_name();
            let dp = dst_dir.join(&name);
            let Ok(ft) = entry.file_type() else { continue };
            if ft.is_symlink() {
                let target = fs::read_link(&sp).map_err(|e| e.to_string())?;
                let _ = fs::remove_file(&dp);
                std::os::unix::fs::symlink(target, &dp).map_err(|e| e.to_string())?;
            } else if ft.is_dir() {
                fs::create_dir_all(&dp).map_err(|e| e.to_string())?;
                if let Ok(rel_sp) = sp.strip_prefix(stage_dir) {
                    if let Some(&mode) = dir_modes.get(&rel_sp.to_string_lossy().into_owned()) {
                        let _ = fs::set_permissions(&dp, fs::Permissions::from_mode(mode));
                    }
                }
                stack.push(sp);
            } else {
                if dp.is_dir() && !fs::symlink_metadata(&dp).map(|m| m.file_type().is_symlink()).unwrap_or(false) {
                    let _ = fs::remove_dir_all(&dp);
                } else {
                    let _ = fs::remove_file(&dp);
                }
                fs::rename(&sp, &dp).map_err(|e| e.to_string())?;
            }
        }
    }
    Ok(())
}

fn is_agy_fallback_shim(path: &Path) -> bool {
    let Ok(meta) = fs::symlink_metadata(path) else {
        return false;
    };
    if meta.file_type().is_symlink() || !meta.is_file() || meta.len() > 512 {
        return false;
    }
    fs::read_to_string(path)
        .map(|s| s.contains("# AGY fallback"))
        .unwrap_or(false)
}

fn post_install_hooks(prefix: &Path, pkg_files: &[String]) {
    let jvm_tools = ["java", "javac", "jar", "jarsigner", "javap", "javadoc", "keytool", "jps"];
    let bin_dir = prefix.join("bin");
    for rel in pkg_files {
        if rel.starts_with("lib/jvm/") && rel.contains("-openjdk/bin/") {
            if let Some(tool) = Path::new(rel).file_name().and_then(|s| s.to_str()) {
                if jvm_tools.contains(&tool) {
                    let target = prefix.join(rel);
                    let dst = bin_dir.join(tool);
                    if target.is_file() && fs::symlink_metadata(&dst).is_err() {
                        let _ = fs::create_dir_all(&bin_dir);
                        let _ = std::os::unix::fs::symlink(&target, &dst);
                    }
                }
            }
        }
    }

    let Some(runtime_bin) = prefix.parent().map(|h| h.join("runtime").join("bin")) else {
        return;
    };
    if !runtime_bin.is_dir() {
        return;
    }
    let has_native_agy = runtime_bin.join("agy").is_file();
    for rel in pkg_files {
        let Some(bname) = rel.strip_prefix("bin/") else { continue };
        if bname.is_empty() || bname.contains('/') {
            continue;
        }
        let bin_file = bin_dir.join(bname);
        if fs::symlink_metadata(&bin_file).is_err() {
            continue;
        }
        let bridge_path = runtime_bin.join(bname);
        if bridge_path.exists() && !is_agy_fallback_shim(&bridge_path) {
            continue;
        }
        if has_native_agy && std::os::unix::fs::symlink("agy", &bridge_path).is_ok() {
            continue;
        }
        let script = format!(
            "#!/system/bin/sh\nPREFIX='{}'\nexport PREFIX\n\
             if [ -f \"$PREFIX/lib/libtermux-exec.so\" ]; then\n  export LD_PRELOAD=\"$PREFIX/lib/libtermux-exec.so\"\nelse\n  unset LD_PRELOAD\nfi\n\
             export LD_LIBRARY_PATH=\"$PREFIX/lib\"\nexport PATH=\"$PREFIX/bin:/system/bin\"\n\
             export OPENSSL_CONF=\"$PREFIX/etc/tls/openssl.cnf\"\nexport SSL_CERT_FILE=\"$PREFIX/etc/tls/cert.pem\"\n\
             exec \"$PREFIX/bin/{bname}\" \"$@\"\n",
            prefix.display()
        );
        if fs::write(&bridge_path, script).is_ok() {
            let _ = fs::set_permissions(&bridge_path, fs::Permissions::from_mode(0o755));
        }
    }
}

fn read_control_field(deb_path: &Path, field: &str) -> Result<String, String> {
    let prefix_key = format!("{field}:");
    let mut found = String::new();
    stream_ar_member_tar(deb_path, "control", |entry, body| {
        if !matches!(entry.kind, TarMemberKind::File) {
            return Ok(true);
        }
        if entry.name.trim_start_matches("./") != "control" {
            return Ok(true);
        }
        let mut raw = String::new();
        body.read_to_string(&mut raw).map_err(|e| e.to_string())?;
        for line in raw.lines() {
            if let Some(val) = line.strip_prefix(&prefix_key) {
                found = val.trim().to_string();
                return Ok(false);
            }
        }
        Ok(false)
    })?;
    Ok(found)
}

fn sha256_file(path: &Path) -> Result<String, String> {
    let mut f = File::open(path).map_err(|e| e.to_string())?;
    let mut hasher = Sha256::new();
    let mut buf = [0u8; 65536];
    loop {
        let n = f.read(&mut buf).map_err(|e| e.to_string())?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
    }
    Ok(hasher.finalize_hex())
}

fn free_space_bytes(prefix: &Path) -> u64 {
    let probe = if prefix.exists() {
        prefix
    } else {
        prefix.parent().unwrap_or_else(|| Path::new("/"))
    };
    let Ok(cpath) = std::ffi::CString::new(probe.as_os_str().as_bytes()) else {
        return u64::MAX;
    };
    unsafe {
        let mut st: libc::statvfs = std::mem::zeroed();
        if libc::statvfs(cpath.as_ptr(), &mut st) == 0 {
            (st.f_bavail as u64).saturating_mul(st.f_frsize as u64)
        } else {
            u64::MAX
        }
    }
}

pub fn run(args: &[String]) -> i32 {
    let Some(cmd) = args.first().map(String::as_str) else {
        eprintln!("pkg_core error: missing subcommand");
        return 1;
    };
    let rest = &args[1..];
    match execute(cmd, rest) {
        Ok(code) => code,
        Err(err) => {
            eprintln!("pkg_core error: {err}");
            1
        }
    }
}

fn execute(cmd: &str, args: &[String]) -> Result<i32, String> {
    match cmd {
        "vercmp" => {
            if args.len() < 2 { return Err("vercmp requires 2 args".to_string()); }
            println!("{}", vercmp(&args[0], &args[1]));
            Ok(0)
        }
        "index-parse" => {
            if args.is_empty() { return Err("index-parse requires file".to_string()); }
            for row in parse_packages_to_tsv(Path::new(&args[0]), None)? {
                println!("{row}");
            }
            Ok(0)
        }
        "index-rebuild" => {
            if args.is_empty() { return Err("index-rebuild requires pkg_index".to_string()); }
            let force = args.iter().any(|a| a == "--force");
            ensure_indexes_fresh(Path::new(&args[0]), force)?;
            Ok(0)
        }
        "index-lookup" => {
            if args.len() < 2 { return Err("index-lookup requires pkg_index and name".to_string()); }
            let (by_name, _) = load_index_map(Path::new(&args[0]));
            if let Some((base, cols)) = by_name.get(&args[1]) {
                println!("{base}\t{}", cols.join("\t"));
            }
            Ok(0)
        }
        "index-provider" => {
            if args.len() < 2 { return Err("index-provider requires pkg_index and name".to_string()); }
            let (_, by_prov) = load_index_map(Path::new(&args[0]));
            if let Some((base, cols)) = by_prov.get(&args[1]) {
                println!("{base}\t{}", cols.join("\t"));
            }
            Ok(0)
        }
        "search" => {
            if args.is_empty() { return Err("search requires pkg_index".to_string()); }
            let idx = Path::new(&args[0]);
            ensure_indexes_fresh(idx, false)?;
            let (by_name, _) = load_index_map(idx);
            let rx = if let Some(pat) = args.get(1).filter(|s| !s.is_empty()) {
                Some(Regex::new(pat).map_err(|e| e.to_string())?)
            } else {
                None
            };
            let mut names: Vec<&String> = by_name.keys().collect();
            names.sort();
            for name in names {
                if rx.as_ref().map(|r| r.is_match(name)).unwrap_or(true) {
                    println!("{name:<24} {}", by_name[name].1[1]);
                }
            }
            Ok(0)
        }
        "sync-dpkg" => {
            if args.len() < 2 { return Err("sync-dpkg requires prefix and pkg_db".to_string()); }
            sync_dpkg_status(Path::new(&args[0]), Path::new(&args[1]))?;
            Ok(0)
        }
        "resolve" => {
            if args.len() < 3 { return Err("resolve requires pkg_index pkg_db packages...".to_string()); }
            let idx = Path::new(&args[0]);
            let db = Path::new(&args[1]);
            ensure_indexes_fresh(idx, false)?;
            let installed = load_installed_db(db);
            let (by_name, by_prov) = load_index_map(idx);
            for p in resolve_packages(&args[2..], &by_name, &by_prov, &installed)? {
                println!("{p}");
            }
            Ok(0)
        }
        "plan" => {
            if args.len() < 4 { return Err("plan requires pkg_index pkg_db pkg_cache prefix".to_string()); }
            let idx = Path::new(&args[0]);
            let db = Path::new(&args[1]);
            let cache = Path::new(&args[2]);
            let prefix = Path::new(&args[3]);
            let mut upgrade = false;
            let mut pkgs = Vec::new();
            for a in &args[4..] {
                if a == "--upgrade" { upgrade = true; } else { pkgs.push(a.clone()); }
            }
            ensure_indexes_fresh(idx, false)?;
            sync_dpkg_status(prefix, db)?;
            let installed = load_installed_db(db);
            let (by_name, by_prov) = load_index_map(idx);

            let planned = if upgrade {
                let mut names: Vec<String> = installed.keys().cloned().collect();
                names.sort();
                names.into_iter().filter(|n| {
                    by_name.get(n).map(|e| vercmp(&e.1[1], &installed[n]) == 1).unwrap_or(false)
                }).collect()
            } else {
                resolve_packages(&pkgs, &by_name, &by_prov, &installed)?
            };

            let mut needed_dl = 0u64;
            let mut rows = Vec::new();
            let mut repo_urls: HashMap<String, String> = HashMap::new();
            for pkg in planned {
                let Some((base, cols)) = by_name.get(&pkg) else { continue };
                let (ver, arch, fn_rel, sz_s, sha) = (&cols[1], &cols[2], &cols[8], &cols[9], &cols[10]);
                let repo_base = repo_urls
                    .entry(base.clone())
                    .or_insert_with(|| {
                        fs::read_to_string(idx.join(format!("{base}.url")))
                            .map(|s| s.trim().trim_end_matches('/').to_string())
                            .unwrap_or_default()
                    })
                    .clone();
                let url = if !repo_base.is_empty() && !fn_rel.is_empty() { format!("{repo_base}/{fn_rel}") } else { String::new() };
                let cache_path = Path::new(fn_rel).file_name().map(|f| cache.join(f)).unwrap_or_default();
                let sz: u64 = sz_s.parse().unwrap_or(0);
                let cached = if !cache_path.as_os_str().is_empty()
                    && cache_path.is_file()
                    && !sha.is_empty()
                    && sha256_file(&cache_path).map(|h| h == *sha).unwrap_or(false)
                {
                    "1"
                } else {
                    needed_dl += sz;
                    "0"
                };
                rows.push(format!("{pkg}|{fn_rel}|{url}|{sha}|{}|{sz}|{ver}|{arch}|{cached}", cache_path.display()));
            }
            if !rows.is_empty() && needed_dl > 0 {
                let free_b = free_space_bytes(prefix);
                let req_b = ((needed_dl as f64) * 2.5) as u64 + 16 * 1024 * 1024;
                if free_b < req_b {
                    eprintln!("insufficient disk space: free={}MB required~={}MB", free_b / (1024 * 1024), req_b / (1024 * 1024));
                    return Ok(2);
                }
            }
            for r in rows {
                println!("{r}");
            }
            Ok(0)
        }
        "deb-members" => {
            if args.is_empty() { return Err("deb-members requires file".to_string()); }
            for (name, _, _) in ar_list_members(Path::new(&args[0]))? {
                println!("{name}");
            }
            Ok(0)
        }
        "deb-field" => {
            if args.len() < 2 { return Err("deb-field requires file and field".to_string()); }
            let val = read_control_field(Path::new(&args[0]), &args[1])?;
            if val.is_empty() { return Ok(1); }
            println!("{val}");
            Ok(0)
        }
        "deb-validate" | "deb-files" => {
            if args.is_empty() { return Err(format!("{cmd} requires file")); }
            let mut strip: Option<usize> = None;
            let mut i = 1;
            while i < args.len() {
                if args[i] == "--strip" && i + 1 < args.len() {
                    strip = args[i + 1].parse().ok();
                    i += 2;
                } else {
                    i += 1;
                }
            }
            if cmd == "deb-validate" && strip.is_none() {
                if let Ok(v) = std::env::var("PKG_DEB_STRIP") {
                    if v != "6" { strip = v.parse().ok(); }
                }
            }
            let eff = strip.filter(|&s| s != 6);
            let mut files = Vec::new();
            let mut seen = HashSet::new();
            stream_ar_member_tar(Path::new(&args[0]), "data", |entry, _| {
                let (ok, rel) = strip_data_member_path(&entry.name, eff);
                if !ok {
                    return Err(format!("unsafe deb path: {}", entry.name));
                }
                if !rel.is_empty() && seen.insert(rel.clone()) {
                    files.push(rel);
                }
                Ok(true)
            })?;
            files.sort();
            if cmd == "deb-files" {
                for r in files { println!("{r}"); }
            }
            Ok(0)
        }
        "deb-extract" => {
            if args.len() < 2 { return Err("deb-extract requires file and dest".to_string()); }
            let mut strip: Option<usize> = None;
            let mut i = 2;
            while i < args.len() {
                if args[i] == "--strip" && i + 1 < args.len() {
                    strip = args[i + 1].parse().ok();
                    i += 2;
                } else {
                    i += 1;
                }
            }
            let dest = Path::new(&args[1]);
            let dest_str = dest.to_string_lossy().into_owned();
            let re_str = Regex::new(PREFIX_PATTERN).unwrap();
            fs::create_dir_all(dest).map_err(|e| e.to_string())?;
            stream_ar_member_tar(Path::new(&args[0]), "data", |entry, body| {
                let (ok, rel) = strip_data_member_path(&entry.name, strip);
                if !ok { return Err(format!("unsafe archive path rejected: {}", entry.name)); }
                if rel.is_empty() { return Ok(true); }
                let dst = dest.join(&rel);
                if let Some(p) = dst.parent() { fs::create_dir_all(p).map_err(|e| e.to_string())?; }
                match entry.kind {
                    TarMemberKind::Dir => { fs::create_dir_all(&dst).map_err(|e| e.to_string())?; }
                    TarMemberKind::Symlink => {
                        let rel_parent = Path::new(&rel).parent().map(|p| p.to_string_lossy().into_owned()).filter(|s| !s.is_empty()).unwrap_or_else(|| ".".to_string());
                        let (ok_l, target) = validate_target_link(&entry.linkname, &dest_str, &rel_parent, &re_str);
                        if !ok_l { return Err(format!("unsafe symlink rejected: {rel} -> {}", entry.linkname)); }
                        let _ = fs::remove_file(&dst);
                        std::os::unix::fs::symlink(target, &dst).map_err(|e| e.to_string())?;
                    }
                    TarMemberKind::File => {
                        let mut out = File::create(&dst).map_err(|e| e.to_string())?;
                        std::io::copy(body, &mut out).map_err(|e| e.to_string())?;
                        let mode = if entry.mode != 0 { entry.mode & 0o7777 } else { 0o644 };
                        let _ = fs::set_permissions(&dst, fs::Permissions::from_mode(mode));
                    }
                    _ => {}
                }
                Ok(true)
            })?;
            Ok(0)
        }
        "stage-install" => {
            if args.len() < 6 { return Err("stage-install requires file prefix pkg_db name ver arch".to_string()); }
            let mut strip: Option<usize> = None;
            let mut i = 6;
            while i < args.len() {
                if args[i] == "--strip" && i + 1 < args.len() {
                    strip = args[i + 1].parse().ok();
                    i += 2;
                } else {
                    i += 1;
                }
            }
            stage_install_deb(Path::new(&args[0]), Path::new(&args[1]), Path::new(&args[2]), &args[3], &args[4], &args[5], strip)?;
            Ok(0)
        }
        "rewrite-prefix" => {
            if args.is_empty() { return Err("rewrite-prefix requires prefix".to_string()); }
            let prefix = &args[0];
            let mut targets: Vec<PathBuf> = if args.len() > 1 {
                args[1..].iter().map(PathBuf::from).collect()
            } else if unsafe { libc::isatty(0) } == 0 {
                std::io::stdin()
                    .lock()
                    .lines()
                    .flatten()
                    .map(|l| l.trim().to_string())
                    .filter(|l| !l.is_empty())
                    .map(PathBuf::from)
                    .collect()
            } else {
                Vec::new()
            };
            if targets.is_empty() {
                targets.push(PathBuf::from(prefix));
            }
            let re_bytes = BytesRegex::new(PREFIX_PATTERN).unwrap();
            let mut stack = targets;
            while let Some(p) = stack.pop() {
                let Ok(meta) = fs::symlink_metadata(&p) else { continue };
                if meta.file_type().is_symlink() { continue; }
                if meta.is_dir() {
                    if let Ok(rd) = fs::read_dir(&p) {
                        for e in rd.flatten() { stack.push(e.path()); }
                    }
                } else if meta.is_file() && meta.len() >= 10 && meta.len() <= MAX_PATCH_BYTES {
                    if let Ok(buf) = fs::read(&p) {
                        if let Some(updated) = patch_bytes_if_text(&buf, prefix, &re_bytes) {
                            let tmp = PathBuf::from(format!("{}.agy_rw", p.display()));
                            if fs::write(&tmp, &updated).is_ok() {
                                let _ = fs::set_permissions(&tmp, meta.permissions());
                                let _ = fs::rename(&tmp, &p);
                            }
                        }
                    }
                }
            }
            Ok(0)
        }
        other => Err(format!("unknown pkg-core command: {other}")),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn dpkg_vercmp_matches_debian_rules() {
        assert_eq!(vercmp("1.0~rc1", "1.0"), -1);
        assert_eq!(vercmp("1.0", "1.0-1"), -1);
        assert_eq!(vercmp("1:1.0", "2.0"), 1);
        assert_eq!(vercmp("2.10", "2.2"), 1);
        assert_eq!(vercmp("1.0.0", "1.0.0"), 0);
    }

    #[test]
    fn rejects_unsafe_deb_paths_and_escaping_symlinks() {
        assert!(!strip_data_member_path("/etc/passwd", None).0);
        assert!(!strip_data_member_path("./data/data/com.termux/files/usr/../../etc/passwd", None).0);
        assert_eq!(strip_data_member_path("./data/data/com.termux/files/usr/bin/git", None), (true, "bin/git".to_string()));
        let re = Regex::new(PREFIX_PATTERN).unwrap();
        assert!(!validate_target_link("../../etc/passwd", "/data/user/0/com.agy/files/usr", "bin", &re).0);
        assert!(validate_target_link("/data/data/com.termux/files/usr/bin/bash", "/data/user/0/com.agy/files/usr", "bin", &re).0);
    }
}
