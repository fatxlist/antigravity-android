/// Zero-dependency RFC 4648 standard Base64 encoder/decoder.

const ENCODE_TABLE: &[u8; 64] =
    b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

const fn build_decode_table() -> [u8; 256] {
    let mut t = [0xFFu8; 256];
    let mut i = 0;
    while i < 64 {
        t[ENCODE_TABLE[i] as usize] = i as u8;
        i += 1;
    }
    t
}

const DECODE_TABLE: [u8; 256] = build_decode_table();

pub fn encode(input: &[u8]) -> String {
    if input.is_empty() {
        return String::new();
    }
    let mut out = Vec::with_capacity(((input.len() + 2) / 3) * 4);
    let mut i = 0;
    while i + 3 <= input.len() {
        let n = ((input[i] as u32) << 16) | ((input[i + 1] as u32) << 8) | (input[i + 2] as u32);
        out.extend_from_slice(&[
            ENCODE_TABLE[((n >> 18) & 0x3f) as usize],
            ENCODE_TABLE[((n >> 12) & 0x3f) as usize],
            ENCODE_TABLE[((n >> 6) & 0x3f) as usize],
            ENCODE_TABLE[(n & 0x3f) as usize],
        ]);
        i += 3;
    }
    let rem = input.len() - i;
    if rem == 1 {
        let n = (input[i] as u32) << 16;
        out.extend_from_slice(&[
            ENCODE_TABLE[((n >> 18) & 0x3f) as usize],
            ENCODE_TABLE[((n >> 12) & 0x3f) as usize],
            b'=',
            b'=',
        ]);
    } else if rem == 2 {
        let n = ((input[i] as u32) << 16) | ((input[i + 1] as u32) << 8);
        out.extend_from_slice(&[
            ENCODE_TABLE[((n >> 18) & 0x3f) as usize],
            ENCODE_TABLE[((n >> 12) & 0x3f) as usize],
            ENCODE_TABLE[((n >> 6) & 0x3f) as usize],
            b'=',
        ]);
    }
    // SAFETY: ENCODE_TABLE and '=' contain valid ASCII bytes only.
    unsafe { String::from_utf8_unchecked(out) }
}

pub fn decode_lossy(input: &str) -> Vec<u8> {
    let mut out = Vec::with_capacity((input.len() * 3) / 4);
    let mut buf: u32 = 0;
    let mut bits: u8 = 0;
    for &b in input.as_bytes() {
        let val = DECODE_TABLE[b as usize];
        if val == 0xFF {
            continue;
        }
        buf = (buf << 6) | (val as u32);
        bits += 6;
        if bits >= 8 {
            bits -= 8;
            out.push(((buf >> bits) & 0xff) as u8);
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn roundtrip_vectors() {
        assert_eq!(encode(b""), "");
        assert_eq!(encode(b"f"), "Zg==");
        assert_eq!(encode(b"fo"), "Zm8=");
        assert_eq!(encode(b"foo"), "Zm9v");
        assert_eq!(encode(b"foobar"), "Zm9vYmFy");
        assert_eq!(decode_lossy("Zm9v\nYmFy"), b"foobar");
        assert_eq!(decode_lossy("Zg=="), b"f");
    }
}
