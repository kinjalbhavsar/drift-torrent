use crate::error::{DriftError, Result};
use crate::metainfo::InfoHash;
use num_bigint::BigUint;
use rand::rngs::OsRng;
use rand::RngCore;
use serde::{Deserialize, Serialize};
use sha1::{Digest, Sha1};
use std::io;
use std::pin::Pin;
use std::task::{Context, Poll};
use subtle::ConstantTimeEq;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, ReadBuf};
use tokio::net::TcpStream;

/// Protocol encryption (MSE/PE) policy.
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum EncryptionMode {
    Off,
    #[default]
    Prefer,
    Require,
}

/// Standard 768-bit MSE/PE Diffie-Hellman prime P (96 bytes).
const DH_PRIME_HEX: &str = concat!(
    "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD1",
    "29024E088A67CC74020BBEA63B139B22514A08798E3404DD",
    "EF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245",
    "E485B576625E7EC6F44C42E9A63A36210000000000090563"
);
const DH_KEY_LEN: usize = 96;
const VC: [u8; 8] = [0u8; 8];
const CRYPTO_PLAINTEXT: u32 = 0x01;
const CRYPTO_RC4: u32 = 0x02;

/// RC4 stream cipher with standard MSE/PE 1024-byte keystream drop.
#[derive(Clone)]
pub struct Rc4 {
    s: [u8; 256],
    i: u8,
    j: u8,
}

impl Rc4 {
    pub fn new(key: &[u8]) -> Self {
        let mut s = [0u8; 256];
        for (idx, v) in s.iter_mut().enumerate() {
            *v = idx as u8;
        }
        let mut j: u8 = 0;
        for i in 0..256 {
            j = j.wrapping_add(s[i]).wrapping_add(key[i % key.len()]);
            s.swap(i, j as usize);
        }
        let mut cipher = Self { s, i: 0, j: 0 };
        // Drop first 1024 bytes per MSE/PE spec (RC4-drop1024).
        let mut discard = [0u8; 1024];
        cipher.apply(&mut discard);
        cipher
    }

    pub fn apply(&mut self, data: &mut [u8]) {
        for byte in data.iter_mut() {
            self.i = self.i.wrapping_add(1);
            self.j = self.j.wrapping_add(self.s[self.i as usize]);
            self.s.swap(self.i as usize, self.j as usize);
            let k = self.s[self.s[self.i as usize].wrapping_add(self.s[self.j as usize]) as usize];
            *byte ^= k;
        }
    }
}

/// Peer TCP/uTP stream optionally wrapped with MSE/PE RC4 encryption.
pub struct PeerStream {
    inner: Box<dyn AsyncPeerIo>,
    decrypt: Option<Rc4>,
    encrypt: Option<Rc4>,
    /// Unconsumed prefix bytes read ahead during handshake detection / MSE IA.
    read_prefix: Vec<u8>,
    prefix_pos: usize,
    /// Buffered ciphertext awaiting full flush to `inner` so partial writes or
    /// `Poll::Pending` NEVER re-encrypt bytes with an advanced RC4 keystream.
    write_buf: Vec<u8>,
    write_pos: usize,
    /// Plaintext byte length associated with the current buffered write so
    /// `poll_write` reports the caller's byte count accurately once queued.
    pub encrypted: bool,
}

pub trait AsyncPeerIo: AsyncRead + AsyncWrite + Unpin + Send {}
impl<T: AsyncRead + AsyncWrite + Unpin + Send> AsyncPeerIo for T {}

impl PeerStream {
    pub fn plain(stream: TcpStream) -> Self {
        Self::plain_io(Box::new(stream))
    }

    pub fn plain_io(stream: Box<dyn AsyncPeerIo>) -> Self {
        Self {
            inner: stream,
            decrypt: None,
            encrypt: None,
            read_prefix: Vec::new(),
            prefix_pos: 0,
            write_buf: Vec::new(),
            write_pos: 0,
            encrypted: false,
        }
    }

    pub fn with_prefix(stream: TcpStream, prefix: Vec<u8>) -> Self {
        Self::with_prefix_io(Box::new(stream), prefix)
    }

    pub fn with_prefix_io(stream: Box<dyn AsyncPeerIo>, prefix: Vec<u8>) -> Self {
        Self {
            inner: stream,
            decrypt: None,
            encrypt: None,
            read_prefix: prefix,
            prefix_pos: 0,
            write_buf: Vec::new(),
            write_pos: 0,
            encrypted: false,
        }
    }

    pub fn rc4(stream: TcpStream, encrypt: Rc4, decrypt: Rc4, prefix: Vec<u8>) -> Self {
        Self::rc4_io(Box::new(stream), encrypt, decrypt, prefix)
    }

    pub fn rc4_io(
        stream: Box<dyn AsyncPeerIo>,
        encrypt: Rc4,
        decrypt: Rc4,
        prefix: Vec<u8>,
    ) -> Self {
        Self {
            inner: stream,
            decrypt: Some(decrypt),
            encrypt: Some(encrypt),
            read_prefix: prefix,
            prefix_pos: 0,
            write_buf: Vec::new(),
            write_pos: 0,
            encrypted: true,
        }
    }

    fn poll_drain_write_buf(&mut self, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        while self.write_pos < self.write_buf.len() {
            match Pin::new(&mut *self.inner).poll_write(cx, &self.write_buf[self.write_pos..]) {
                Poll::Ready(Ok(0)) => {
                    return Poll::Ready(Err(io::Error::new(
                        io::ErrorKind::WriteZero,
                        "failed to write encrypted buffer",
                    )));
                }
                Poll::Ready(Ok(n)) => {
                    self.write_pos += n;
                }
                Poll::Ready(Err(e)) => return Poll::Ready(Err(e)),
                Poll::Pending => return Poll::Pending,
            }
        }
        self.write_buf.clear();
        self.write_pos = 0;
        Poll::Ready(Ok(()))
    }
}

impl AsyncRead for PeerStream {
    fn poll_read(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        if self.prefix_pos < self.read_prefix.len() {
            let remaining = &self.read_prefix[self.prefix_pos..];
            let take = remaining.len().min(buf.remaining());
            buf.put_slice(&remaining[..take]);
            self.prefix_pos += take;
            if self.prefix_pos == self.read_prefix.len() {
                self.read_prefix.clear();
                self.prefix_pos = 0;
            }
            return Poll::Ready(Ok(()));
        }

        let before = buf.filled().len();
        let poll = Pin::new(&mut *self.inner).poll_read(cx, buf);
        if let Poll::Ready(Ok(())) = &poll {
            let after = buf.filled().len();
            if after > before {
                if let Some(ref mut dec) = self.decrypt {
                    dec.apply(&mut buf.filled_mut()[before..after]);
                }
            }
        }
        poll
    }
}

impl AsyncWrite for PeerStream {
    fn poll_write(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &[u8],
    ) -> Poll<io::Result<usize>> {
        if buf.is_empty() {
            return Poll::Ready(Ok(0));
        }
        if self.encrypt.is_some() {
            // Drain any previously encrypted bytes first before advancing RC4 again.
            if self.write_pos < self.write_buf.len() {
                match self.poll_drain_write_buf(cx) {
                    Poll::Ready(Ok(())) => {}
                    Poll::Ready(Err(e)) => return Poll::Ready(Err(e)),
                    Poll::Pending => return Poll::Pending,
                }
            }
            let chunk_len = buf.len().min(64 * 1024);
            let mut enc_buf = buf[..chunk_len].to_vec();
            if let Some(ref mut enc) = self.encrypt {
                enc.apply(&mut enc_buf);
            }
            self.write_buf = enc_buf;
            self.write_pos = 0;
            // Best-effort immediate write; any unwritten remainder stays in write_buf.
            let _ = match self.poll_drain_write_buf(cx) {
                Poll::Ready(Err(e)) => return Poll::Ready(Err(e)),
                other => other,
            };
            Poll::Ready(Ok(chunk_len))
        } else {
            Pin::new(&mut *self.inner).poll_write(cx, buf)
        }
    }

    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        if self.write_pos < self.write_buf.len() {
            match self.poll_drain_write_buf(cx) {
                Poll::Ready(Ok(())) => {}
                Poll::Ready(Err(e)) => return Poll::Ready(Err(e)),
                Poll::Pending => return Poll::Pending,
            }
        }
        Pin::new(&mut *self.inner).poll_flush(cx)
    }

    fn poll_shutdown(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        if self.write_pos < self.write_buf.len() {
            match self.poll_drain_write_buf(cx) {
                Poll::Ready(Ok(())) => {}
                Poll::Ready(Err(e)) => return Poll::Ready(Err(e)),
                Poll::Pending => return Poll::Pending,
            }
        }
        Pin::new(&mut *self.inner).poll_shutdown(cx)
    }
}

fn dh_prime() -> BigUint {
    let bytes = hex::decode(DH_PRIME_HEX).expect("valid DH prime hex");
    BigUint::from_bytes_be(&bytes)
}

fn dh_keypair() -> (BigUint, [u8; DH_KEY_LEN]) {
    let p = dh_prime();
    let g = BigUint::from(2u32);
    let mut priv_bytes = [0u8; 20]; // 160-bit private exponent (standard MSE/PE)
    OsRng.fill_bytes(&mut priv_bytes);
    let priv_key = BigUint::from_bytes_be(&priv_bytes);
    let pub_key = g.modpow(&priv_key, &p);
    (priv_key, to_fixed_96(&pub_key))
}

fn dh_shared(peer_pub: &[u8; DH_KEY_LEN], priv_key: &BigUint) -> Result<[u8; DH_KEY_LEN]> {
    let p = dh_prime();
    let yb = BigUint::from_bytes_be(peer_pub);
    let one = BigUint::from(1u32);
    let p_minus_1 = &p - &one;
    if yb <= one || yb >= p_minus_1 {
        return Err(DriftError::Crypto("invalid DH public key (out of range)".into()));
    }
    let s = yb.modpow(priv_key, &p);
    if s <= one || s >= p_minus_1 {
        return Err(DriftError::Crypto("weak DH shared secret rejected".into()));
    }
    Ok(to_fixed_96(&s))
}

fn to_fixed_96(val: &BigUint) -> [u8; DH_KEY_LEN] {
    let raw = val.to_bytes_be();
    let mut out = [0u8; DH_KEY_LEN];
    if raw.len() >= DH_KEY_LEN {
        out.copy_from_slice(&raw[raw.len() - DH_KEY_LEN..]);
    } else {
        out[DH_KEY_LEN - raw.len()..].copy_from_slice(&raw);
    }
    out
}

fn sha1_concat(parts: &[&[u8]]) -> [u8; 20] {
    let mut h = Sha1::new();
    for p in parts {
        h.update(p);
    }
    let d = h.finalize();
    let mut out = [0u8; 20];
    out.copy_from_slice(&d);
    out
}

fn derive_keys(secret: &[u8; DH_KEY_LEN], skey: &InfoHash) -> (Rc4, Rc4) {
    let key_a = sha1_concat(&[b"keyA", secret, skey]);
    let key_b = sha1_concat(&[b"keyB", secret, skey]);
    (Rc4::new(&key_a), Rc4::new(&key_b))
}

fn random_pad(max_len: usize) -> Vec<u8> {
    let len = (OsRng.next_u32() as usize) % (max_len + 1);
    let mut pad = vec![0u8; len];
    OsRng.fill_bytes(&mut pad);
    pad
}

/// Initiator side MSE/PE handshake over any async byte stream (TCP or µTP).
/// When `allow_plaintext` is true, both `CRYPTO_RC4 | CRYPTO_PLAINTEXT` are offered; otherwise RC4 only.
pub async fn initiate_mse_io(
    mut stream: Box<dyn AsyncPeerIo>,
    info_hash: &InfoHash,
    allow_plaintext: bool,
) -> Result<PeerStream> {
    let (xa, ya) = tokio::task::spawn_blocking(dh_keypair)
        .await
        .map_err(|e| DriftError::Crypto(format!("DH worker failed: {e}")))?;
    let pad_a = random_pad(64); // compact random pad for fast handshake
    let mut msg1 = Vec::with_capacity(DH_KEY_LEN + pad_a.len());
    msg1.extend_from_slice(&ya);
    msg1.extend_from_slice(&pad_a);
    stream.write_all(&msg1).await?;

    // Step 2: Receive Yb (96 bytes) + optional PadB.
    let mut yb = [0u8; DH_KEY_LEN];
    stream
        .read_exact(&mut yb)
        .await
        .map_err(|e| DriftError::Crypto(format!("MSE read Yb failed: {e}")))?;

    let secret = tokio::task::spawn_blocking(move || dh_shared(&yb, &xa))
        .await
        .map_err(|e| DriftError::Crypto(format!("DH worker failed: {e}")))??;
    let req1 = sha1_concat(&[b"req1", &secret]);
    let req2 = sha1_concat(&[b"req2", info_hash]);
    let req3 = sha1_concat(&[b"req3", &secret]);
    let mut req23 = [0u8; 20];
    for i in 0..20 {
        req23[i] = req2[i] ^ req3[i];
    }

    let (mut rc4_enc, mut rc4_dec) = derive_keys(&secret, info_hash);

    // Step 3: Send HASH("req1", S) || req2^req3 || ENCRYPT_A(VC || provide || len(PadC) || PadC || len(IA)=0)
    let provide = if allow_plaintext {
        CRYPTO_RC4 | CRYPTO_PLAINTEXT
    } else {
        CRYPTO_RC4
    };
    let pad_c = random_pad(16);
    let mut payload3 = Vec::with_capacity(8 + 4 + 2 + pad_c.len() + 2);
    payload3.extend_from_slice(&VC);
    payload3.extend_from_slice(&provide.to_be_bytes());
    payload3.extend_from_slice(&(pad_c.len() as u16).to_be_bytes());
    payload3.extend_from_slice(&pad_c);
    payload3.extend_from_slice(&0u16.to_be_bytes()); // len(IA) = 0
    rc4_enc.apply(&mut payload3);

    let mut msg3 = Vec::with_capacity(40 + payload3.len());
    msg3.extend_from_slice(&req1);
    msg3.extend_from_slice(&req23);
    msg3.extend_from_slice(&payload3);
    stream.write_all(&msg3).await?;

    // Step 4: Scan for ENCRYPT_B(VC) across any trailing PadB bytes (up to 640 bytes).
    let mut vc_enc = VC;
    let mut probe_dec = rc4_dec.clone();
    probe_dec.apply(&mut vc_enc);

    let mut sync_buf = Vec::with_capacity(128);
    let mut tmp = [0u8; 64];
    let pos = loop {
        if let Some(idx) = find_subslice(&sync_buf, &vc_enc) {
            break idx;
        }
        if sync_buf.len() > 640 {
            return Err(DriftError::Crypto("MSE failed to synchronize VC".into()));
        }
        let n = stream.read(&mut tmp).await?;
        if n == 0 {
            return Err(DriftError::Crypto("MSE EOF waiting for VC".into()));
        }
        sync_buf.extend_from_slice(&tmp[..n]);
    };

    let mut after_vc = sync_buf[pos + 8..].to_vec();
    while after_vc.len() < 6 {
        let n = stream.read(&mut tmp).await?;
        if n == 0 {
            return Err(DriftError::Crypto("MSE EOF waiting for crypto_select".into()));
        }
        after_vc.extend_from_slice(&tmp[..n]);
    }
    // Advance decryptor past VC.
    let mut dummy_vc = vc_enc;
    rc4_dec.apply(&mut dummy_vc);

    let mut hdr = after_vc[..6].to_vec();
    rc4_dec.apply(&mut hdr);
    let crypto_select = u32::from_be_bytes([hdr[0], hdr[1], hdr[2], hdr[3]]);
    let pad_d_len = u16::from_be_bytes([hdr[4], hdr[5]]) as usize;
    if pad_d_len > 512 {
        return Err(DriftError::Crypto("MSE PadD too large".into()));
    }
    let mut rest = after_vc[6..].to_vec();
    while rest.len() < pad_d_len {
        let n = stream.read(&mut tmp).await?;
        if n == 0 {
            return Err(DriftError::Crypto("MSE EOF reading PadD".into()));
        }
        rest.extend_from_slice(&tmp[..n]);
    }
    rc4_dec.apply(&mut rest[..pad_d_len]);
    let trailing = rest[pad_d_len..].to_vec();

    if crypto_select & CRYPTO_RC4 != 0 {
        // Any bytes after PadD arrived encrypted.
        let mut leftover = trailing;
        if !leftover.is_empty() {
            rc4_dec.apply(&mut leftover);
        }
        Ok(PeerStream::rc4_io(stream, rc4_enc, rc4_dec, leftover))
    } else if allow_plaintext && (crypto_select & CRYPTO_PLAINTEXT != 0) {
        Ok(PeerStream::with_prefix_io(stream, trailing))
    } else {
        Err(DriftError::Crypto(format!(
            "MSE peer selected disallowed cipher 0x{crypto_select:x}"
        )))
    }
}

/// Initiator side MSE/PE handshake over TCP.
/// When `allow_plaintext` is true, both `CRYPTO_RC4 | CRYPTO_PLAINTEXT` are offered; otherwise RC4 only.
pub async fn initiate_mse(
    stream: TcpStream,
    info_hash: &InfoHash,
    allow_plaintext: bool,
) -> Result<PeerStream> {
    initiate_mse_io(Box::new(stream), info_hash, allow_plaintext).await
}

/// Responder side: auto-detects plaintext BitTorrent handshake (`\x13BitTorrent protocol`)
/// vs MSE/PE encrypted handshake, matching against all active `info_hashes`.
pub async fn accept_incoming(
    mut stream: Box<dyn AsyncPeerIo>,
    active_hashes: &[InfoHash],
    mode: EncryptionMode,
) -> Result<(PeerStream, Option<InfoHash>)> {
    let mut first20 = [0u8; 20];
    stream
        .read_exact(&mut first20)
        .await
        .map_err(|e| DriftError::Crypto(format!("incoming read failed: {e}")))?;

    if &first20 == b"\x13BitTorrent protocol" {
        if mode == EncryptionMode::Require {
            return Err(DriftError::Crypto(
                "rejected plaintext peer (encryption required)".into(),
            ));
        }
        return Ok((PeerStream::with_prefix_io(stream, first20.to_vec()), None));
    }

    if mode == EncryptionMode::Off {
        return Err(DriftError::Crypto(
            "rejected non-plaintext peer (encryption disabled)".into(),
        ));
    }

    // MSE/PE responder: first20 are the beginning of Ya (96 bytes total).
    let mut ya = [0u8; DH_KEY_LEN];
    ya[..20].copy_from_slice(&first20);
    stream.read_exact(&mut ya[20..]).await?;

    // Offload 768-bit DH keygen/modpow and validate Ya BEFORE sending Yb.
    let (secret, yb) = tokio::task::spawn_blocking(move || -> Result<([u8; DH_KEY_LEN], [u8; DH_KEY_LEN])> {
        let (xb, yb) = dh_keypair();
        let secret = dh_shared(&ya, &xb)?;
        Ok((secret, yb))
    })
    .await
    .map_err(|e| DriftError::Crypto(format!("DH worker failed: {e}")))??;

    let pad_b = random_pad(32);
    let mut msg2 = Vec::with_capacity(DH_KEY_LEN + pad_b.len());
    msg2.extend_from_slice(&yb);
    msg2.extend_from_slice(&pad_b);
    stream.write_all(&msg2).await?;

    let req1 = sha1_concat(&[b"req1", &secret]);
    let req3 = sha1_concat(&[b"req3", &secret]);

    let mut sync_buf = Vec::with_capacity(128);
    let mut tmp = [0u8; 64];
    let pos = loop {
        if let Some(idx) = find_subslice(&sync_buf, &req1) {
            break idx;
        }
        if sync_buf.len() > 640 {
            return Err(DriftError::Crypto("MSE responder failed to find req1".into()));
        }
        let n = stream.read(&mut tmp).await?;
        if n == 0 {
            return Err(DriftError::Crypto("MSE responder EOF waiting for req1".into()));
        }
        sync_buf.extend_from_slice(&tmp[..n]);
    };

    let mut after = sync_buf[pos + 20..].to_vec();
    while after.len() < 20 + 8 + 4 + 2 {
        let n = stream.read(&mut tmp).await?;
        if n == 0 {
            return Err(DriftError::Crypto("MSE responder EOF reading req2^req3".into()));
        }
        after.extend_from_slice(&tmp[..n]);
    }

    let xored = &after[..20];
    let matched_hash = active_hashes
        .iter()
        .find(|ih| {
            let req2 = sha1_concat(&[b"req2", *ih]);
            let mut expected = [0u8; 20];
            for i in 0..20 {
                expected[i] = req2[i] ^ req3[i];
            }
            expected.ct_eq(xored).into()
        })
        .copied()
        .ok_or_else(|| DriftError::Crypto("MSE unknown info_hash".into()))?;

    let (mut rc4_dec, mut rc4_enc) = derive_keys(&secret, &matched_hash); // responder decrypts A, encrypts B

    let mut rest = after[20..].to_vec();
    let mut vc_and_hdr = rest[..14].to_vec();
    rc4_dec.apply(&mut vc_and_hdr);
    if !bool::from(vc_and_hdr[..8].ct_eq(&VC)) {
        return Err(DriftError::Crypto("MSE VC verification failed".into()));
    }
    let crypto_provide = u32::from_be_bytes([
        vc_and_hdr[8],
        vc_and_hdr[9],
        vc_and_hdr[10],
        vc_and_hdr[11],
    ]);
    let pad_c_len = u16::from_be_bytes([vc_and_hdr[12], vc_and_hdr[13]]) as usize;
    if pad_c_len > 512 {
        return Err(DriftError::Crypto("MSE PadC too large".into()));
    }
    while rest.len() < 14 + pad_c_len + 2 {
        let n = stream.read(&mut tmp).await?;
        if n == 0 {
            return Err(DriftError::Crypto("MSE EOF reading PadC".into()));
        }
        rest.extend_from_slice(&tmp[..n]);
    }
    let mut pad_and_ia_len = rest[14..14 + pad_c_len + 2].to_vec();
    rc4_dec.apply(&mut pad_and_ia_len);
    let ia_len = u16::from_be_bytes([
        pad_and_ia_len[pad_c_len],
        pad_and_ia_len[pad_c_len + 1],
    ]) as usize;
    if ia_len > 16384 {
        return Err(DriftError::Crypto("MSE IA too large".into()));
    }
    let ia_start = 14 + pad_c_len + 2;
    while rest.len() < ia_start + ia_len {
        let n = stream.read(&mut tmp).await?;
        if n == 0 {
            return Err(DriftError::Crypto("MSE EOF reading IA".into()));
        }
        rest.extend_from_slice(&tmp[..n]);
    }
    let mut ia = rest[ia_start..ia_start + ia_len].to_vec();
    let mut leftover = rest[ia_start + ia_len..].to_vec();

    let crypto_select = if crypto_provide & CRYPTO_RC4 != 0 {
        CRYPTO_RC4
    } else if mode != EncryptionMode::Require && (crypto_provide & CRYPTO_PLAINTEXT != 0) {
        CRYPTO_PLAINTEXT
    } else {
        return Err(DriftError::Crypto("MSE no mutually supported cipher".into()));
    };

    let pad_d = random_pad(16);
    let mut reply = Vec::with_capacity(8 + 4 + 2 + pad_d.len());
    reply.extend_from_slice(&VC);
    reply.extend_from_slice(&crypto_select.to_be_bytes());
    reply.extend_from_slice(&(pad_d.len() as u16).to_be_bytes());
    reply.extend_from_slice(&pad_d);
    rc4_enc.apply(&mut reply);
    stream.write_all(&reply).await?;

    // Per MSE spec, IA is always RC4-encrypted under A's stream key regardless of crypto_select.
    if !ia.is_empty() {
        rc4_dec.apply(&mut ia);
    }
    if crypto_select == CRYPTO_RC4 {
        if !leftover.is_empty() {
            rc4_dec.apply(&mut leftover);
        }
        ia.extend_from_slice(&leftover);
        Ok((PeerStream::rc4_io(stream, rc4_enc, rc4_dec, ia), Some(matched_hash)))
    } else {
        ia.extend_from_slice(&leftover);
        Ok((PeerStream::with_prefix_io(stream, ia), Some(matched_hash)))
    }
}

fn find_subslice(haystack: &[u8], needle: &[u8]) -> Option<usize> {
    if needle.is_empty() || haystack.len() < needle.len() {
        return None;
    }
    haystack.windows(needle.len()).position(|w| w == needle)
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::net::TcpListener;

    #[tokio::test]
    async fn mse_rc4_roundtrip_and_require_rejection() {
        let info_hash = [0x42u8; 20];
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();

        let server = tokio::spawn(async move {
            let (sock, _) = listener.accept().await.unwrap();
            let (mut ps, ih) = accept_incoming(Box::new(sock), &[info_hash], EncryptionMode::Require)
                .await
                .unwrap();
            assert!(ps.encrypted);
            assert_eq!(ih, Some(info_hash));
            let mut buf = [0u8; 11];
            ps.read_exact(&mut buf).await.unwrap();
            assert_eq!(&buf, b"hello-drift");
            ps.write_all(b"world-rc4!").await.unwrap();
        });

        let client_sock = TcpStream::connect(addr).await.unwrap();
        let mut client = initiate_mse(client_sock, &info_hash, false).await.unwrap();
        assert!(client.encrypted);
        client.write_all(b"hello-drift").await.unwrap();
        let mut reply = [0u8; 10];
        client.read_exact(&mut reply).await.unwrap();
        assert_eq!(&reply, b"world-rc4!");
        server.await.unwrap();

        // Plaintext must be rejected when Require is set.
        let listener2 = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr2 = listener2.local_addr().unwrap();
        let server2 = tokio::spawn(async move {
            let (sock, _) = listener2.accept().await.unwrap();
            accept_incoming(Box::new(sock), &[info_hash], EncryptionMode::Require).await
        });
        let mut plain = TcpStream::connect(addr2).await.unwrap();
        plain.write_all(b"\x13BitTorrent protocol").await.unwrap();
        assert!(server2.await.unwrap().is_err());
    }

    #[tokio::test]
    async fn rc4_backpressure_partial_writes_and_dh_bounds() {
        use std::sync::{Arc, Mutex};

        // DH bounds check: yb = 1 must be rejected.
        let (priv_k, _) = dh_keypair();
        let mut bad_pub = [0u8; DH_KEY_LEN];
        bad_pub[DH_KEY_LEN - 1] = 1;
        assert!(dh_shared(&bad_pub, &priv_k).is_err());
        let zero_pub = [0u8; DH_KEY_LEN];
        assert!(dh_shared(&zero_pub, &priv_k).is_err());

        // Custom AsyncWrite that injects Poll::Pending and accepts only 3 bytes per write.
        struct TrickleWriter {
            out: Arc<Mutex<Vec<u8>>>,
            step: usize,
        }
        impl AsyncRead for TrickleWriter {
            fn poll_read(
                self: Pin<&mut Self>,
                _cx: &mut Context<'_>,
                _buf: &mut ReadBuf<'_>,
            ) -> Poll<io::Result<()>> {
                Poll::Ready(Ok(()))
            }
        }
        impl AsyncWrite for TrickleWriter {
            fn poll_write(
                mut self: Pin<&mut Self>,
                cx: &mut Context<'_>,
                buf: &[u8],
            ) -> Poll<io::Result<usize>> {
                self.step += 1;
                if self.step % 2 == 1 {
                    cx.waker().wake_by_ref();
                    return Poll::Pending;
                }
                let take = buf.len().min(3);
                self.out.lock().unwrap().extend_from_slice(&buf[..take]);
                Poll::Ready(Ok(take))
            }
            fn poll_flush(self: Pin<&mut Self>, _cx: &mut Context<'_>) -> Poll<io::Result<()>> {
                Poll::Ready(Ok(()))
            }
            fn poll_shutdown(self: Pin<&mut Self>, _cx: &mut Context<'_>) -> Poll<io::Result<()>> {
                Poll::Ready(Ok(()))
            }
        }

        let captured = Arc::new(Mutex::new(Vec::new()));
        let key = b"drift-backpressure-key";
        let enc = Rc4::new(key);
        let mut verify_dec = Rc4::new(key);
        let writer = TrickleWriter {
            out: captured.clone(),
            step: 0,
        };
        let mut ps = PeerStream::rc4_io(Box::new(writer), enc, Rc4::new(b"unused"), vec![]);
        let msg: Vec<u8> = (0..257u32).map(|i| (i * 17 % 256) as u8).collect();
        ps.write_all(&msg).await.unwrap();
        ps.flush().await.unwrap();
        let mut cipher = captured.lock().unwrap().clone();
        verify_dec.apply(&mut cipher);
        assert_eq!(cipher, msg, "RC4 stream corrupted under partial writes/Poll::Pending");
    }
}
