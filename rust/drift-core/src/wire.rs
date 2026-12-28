use crate::bencode::{self, BValue};
use crate::error::{DriftError, Result};
use crate::metainfo::InfoHash;
use rand::rngs::OsRng;
use rand::RngCore;
use std::collections::BTreeMap;
use std::net::{Ipv4Addr, Ipv6Addr, SocketAddr, SocketAddrV4, SocketAddrV6};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};

pub const PROTOCOL_STR: &[u8; 19] = b"BitTorrent protocol";
pub const BLOCK_SIZE: u32 = 16 * 1024;
pub const MAX_MESSAGE_LEN: u32 = 4 * 1024 * 1024;

// Reserved extension bytes (BEP 3, BEP 5, BEP 6, BEP 10, BEP 52).
pub const EXT_BIT_BEP10: u8 = 0x10; // byte 5
pub const EXT_BIT_BEP52: u8 = 0x10; // byte 7
pub const EXT_BIT_BEP6_FAST: u8 = 0x04; // byte 7
pub const EXT_BIT_BEP5_DHT: u8 = 0x01; // byte 7

// Standard BEP 10 local message IDs we advertise.
pub const LOCAL_EXT_METADATA_ID: u8 = 1;
pub const LOCAL_EXT_PEX_ID: u8 = 2;

pub const METADATA_PIECE_SIZE: usize = 16 * 1024;
pub const MAX_METADATA_SIZE: usize = 16 * 1024 * 1024;

pub fn generate_peer_id(anonymous: bool) -> [u8; 20] {
    let mut id = [0u8; 20];
    if anonymous {
        OsRng.fill_bytes(&mut id);
    } else {
        id[..8].copy_from_slice(b"-DR0100-");
        OsRng.fill_bytes(&mut id[8..]);
    }
    id
}

#[derive(Debug, Clone)]
pub struct Handshake {
    pub reserved: [u8; 8],
    pub info_hash: InfoHash,
    pub peer_id: [u8; 20],
}

impl Handshake {
    pub fn new(info_hash: InfoHash, peer_id: [u8; 20], enable_dht: bool) -> Self {
        Self::new_with_bep52(info_hash, peer_id, enable_dht, false)
    }

    pub fn new_with_bep52(
        info_hash: InfoHash,
        peer_id: [u8; 20],
        enable_dht: bool,
        enable_bep52: bool,
    ) -> Self {
        let mut reserved = [0u8; 8];
        reserved[5] |= EXT_BIT_BEP10;
        reserved[7] |= EXT_BIT_BEP6_FAST;
        if enable_bep52 {
            reserved[7] |= EXT_BIT_BEP52;
        }
        if enable_dht {
            reserved[7] |= EXT_BIT_BEP5_DHT;
        }
        Self {
            reserved,
            info_hash,
            peer_id,
        }
    }

    pub fn supports_extended(&self) -> bool {
        (self.reserved[5] & EXT_BIT_BEP10) != 0
    }

    pub fn supports_fast(&self) -> bool {
        (self.reserved[7] & EXT_BIT_BEP6_FAST) != 0
    }

    pub fn supports_v2(&self) -> bool {
        (self.reserved[7] & EXT_BIT_BEP52) != 0
    }

    pub fn encode(&self) -> [u8; 68] {
        let mut buf = [0u8; 68];
        buf[0] = 19;
        buf[1..20].copy_from_slice(PROTOCOL_STR);
        buf[20..28].copy_from_slice(&self.reserved);
        buf[28..48].copy_from_slice(&self.info_hash);
        buf[48..68].copy_from_slice(&self.peer_id);
        buf
    }

    pub fn decode(buf: &[u8; 68]) -> Result<Self> {
        if buf[0] != 19 || &buf[1..20] != PROTOCOL_STR {
            return Err(DriftError::Network("invalid BitTorrent protocol string".into()));
        }
        let mut reserved = [0u8; 8];
        let mut info_hash = [0u8; 20];
        let mut peer_id = [0u8; 20];
        reserved.copy_from_slice(&buf[20..28]);
        info_hash.copy_from_slice(&buf[28..48]);
        peer_id.copy_from_slice(&buf[48..68]);
        Ok(Self {
            reserved,
            info_hash,
            peer_id,
        })
    }
}

pub async fn write_handshake<S: AsyncWrite + Unpin>(stream: &mut S, hs: &Handshake) -> Result<()> {
    stream.write_all(&hs.encode()).await?;
    stream.flush().await?;
    Ok(())
}

pub async fn read_handshake<S: AsyncRead + Unpin>(stream: &mut S) -> Result<Handshake> {
    let mut buf = [0u8; 68];
    stream.read_exact(&mut buf).await?;
    Handshake::decode(&buf)
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum PeerMessage {
    KeepAlive,
    Choke,
    Unchoke,
    Interested,
    NotInterested,
    Have(u32),
    Bitfield(Vec<u8>),
    Request { index: u32, begin: u32, length: u32 },
    Piece { index: u32, begin: u32, block: Vec<u8> },
    Cancel { index: u32, begin: u32, length: u32 },
    Port(u16),
    SuggestPiece(u32),
    HaveAll,
    HaveNone,
    RejectRequest { index: u32, begin: u32, length: u32 },
    AllowedFast(u32),
    Extended { ext_id: u8, payload: Vec<u8> },
    // BEP 52 BitTorrent v2 Merkle hash exchange
    HashRequest {
        pieces_root: [u8; 32],
        base_layer: u32,
        index: u32,
        length: u32,
        proof_layers: u32,
    },
    Hashes {
        pieces_root: [u8; 32],
        base_layer: u32,
        index: u32,
        length: u32,
        proof_layers: u32,
        hashes: Vec<[u8; 32]>,
    },
    HashReject {
        pieces_root: [u8; 32],
        base_layer: u32,
        index: u32,
        length: u32,
        proof_layers: u32,
    },
}

impl PeerMessage {
    pub fn encode(&self) -> Vec<u8> {
        match self {
            PeerMessage::KeepAlive => vec![0, 0, 0, 0],
            PeerMessage::Choke => vec![0, 0, 0, 1, 0],
            PeerMessage::Unchoke => vec![0, 0, 0, 1, 1],
            PeerMessage::Interested => vec![0, 0, 0, 1, 2],
            PeerMessage::NotInterested => vec![0, 0, 0, 1, 3],
            PeerMessage::Have(idx) => {
                let mut v = Vec::with_capacity(9);
                v.extend_from_slice(&5u32.to_be_bytes());
                v.push(4);
                v.extend_from_slice(&idx.to_be_bytes());
                v
            }
            PeerMessage::Bitfield(bf) => {
                let len = (1 + bf.len()) as u32;
                let mut v = Vec::with_capacity(4 + len as usize);
                v.extend_from_slice(&len.to_be_bytes());
                v.push(5);
                v.extend_from_slice(bf);
                v
            }
            PeerMessage::Request { index, begin, length } => {
                encode_triple(6, *index, *begin, *length)
            }
            PeerMessage::Piece { index, begin, block } => {
                let len = (9 + block.len()) as u32;
                let mut v = Vec::with_capacity(4 + len as usize);
                v.extend_from_slice(&len.to_be_bytes());
                v.push(7);
                v.extend_from_slice(&index.to_be_bytes());
                v.extend_from_slice(&begin.to_be_bytes());
                v.extend_from_slice(block);
                v
            }
            PeerMessage::Cancel { index, begin, length } => {
                encode_triple(8, *index, *begin, *length)
            }
            PeerMessage::Port(port) => {
                let mut v = Vec::with_capacity(7);
                v.extend_from_slice(&3u32.to_be_bytes());
                v.push(9);
                v.extend_from_slice(&port.to_be_bytes());
                v
            }
            PeerMessage::SuggestPiece(idx) => {
                let mut v = Vec::with_capacity(9);
                v.extend_from_slice(&5u32.to_be_bytes());
                v.push(13);
                v.extend_from_slice(&idx.to_be_bytes());
                v
            }
            PeerMessage::HaveAll => vec![0, 0, 0, 1, 14],
            PeerMessage::HaveNone => vec![0, 0, 0, 1, 15],
            PeerMessage::RejectRequest { index, begin, length } => {
                encode_triple(16, *index, *begin, *length)
            }
            PeerMessage::AllowedFast(idx) => {
                let mut v = Vec::with_capacity(9);
                v.extend_from_slice(&5u32.to_be_bytes());
                v.push(17);
                v.extend_from_slice(&idx.to_be_bytes());
                v
            }
            PeerMessage::Extended { ext_id, payload } => {
                let len = (2 + payload.len()) as u32;
                let mut v = Vec::with_capacity(4 + len as usize);
                v.extend_from_slice(&len.to_be_bytes());
                v.push(20);
                v.push(*ext_id);
                v.extend_from_slice(payload);
                v
            }
            PeerMessage::HashRequest {
                pieces_root,
                base_layer,
                index,
                length,
                proof_layers,
            } => encode_bep52_header(21, pieces_root, *base_layer, *index, *length, *proof_layers, &[]),
            PeerMessage::Hashes {
                pieces_root,
                base_layer,
                index,
                length,
                proof_layers,
                hashes,
            } => encode_bep52_header(22, pieces_root, *base_layer, *index, *length, *proof_layers, hashes),
            PeerMessage::HashReject {
                pieces_root,
                base_layer,
                index,
                length,
                proof_layers,
            } => encode_bep52_header(23, pieces_root, *base_layer, *index, *length, *proof_layers, &[]),
        }
    }
}

fn encode_bep52_header(
    id: u8,
    pieces_root: &[u8; 32],
    base_layer: u32,
    index: u32,
    length: u32,
    proof_layers: u32,
    hashes: &[[u8; 32]],
) -> Vec<u8> {
    let body_len = 1 + 32 + 16 + hashes.len() * 32;
    let mut v = Vec::with_capacity(4 + body_len);
    v.extend_from_slice(&(body_len as u32).to_be_bytes());
    v.push(id);
    v.extend_from_slice(pieces_root);
    v.extend_from_slice(&base_layer.to_be_bytes());
    v.extend_from_slice(&index.to_be_bytes());
    v.extend_from_slice(&length.to_be_bytes());
    v.extend_from_slice(&proof_layers.to_be_bytes());
    for h in hashes {
        v.extend_from_slice(h);
    }
    v
}

fn encode_triple(id: u8, index: u32, begin: u32, length: u32) -> Vec<u8> {
    let mut v = Vec::with_capacity(17);
    v.extend_from_slice(&13u32.to_be_bytes());
    v.push(id);
    v.extend_from_slice(&index.to_be_bytes());
    v.extend_from_slice(&begin.to_be_bytes());
    v.extend_from_slice(&length.to_be_bytes());
    v
}

pub async fn write_message<S: AsyncWrite + Unpin>(
    stream: &mut S,
    msg: &PeerMessage,
) -> Result<()> {
    stream.write_all(&msg.encode()).await?;
    stream.flush().await?;
    Ok(())
}

/// Cancel-safe framed BitTorrent wire reader for use inside `tokio::select!`.
/// Preserves partial header/body bytes across dropped futures so sibling select
/// branches (`have_rx`, keep-alive, PEX) NEVER corrupt wire framing or RC4 state.
pub struct FramedPeerReader {
    buf: bytes::BytesMut,
}

impl Default for FramedPeerReader {
    fn default() -> Self {
        Self::new()
    }
}

fn validate_message_len(id: u8, len: u32) -> Result<()> {
    let ok = match id {
        0..=3 | 14 | 15 => len == 1,
        4 | 13 | 17 => len == 5,
        6 | 8 | 16 => len == 13,
        9 => len == 3,
        7 => len <= 9 + 64 * 1024,          // Piece: 1 id + 4 idx + 4 begin + <= 64 KiB block
        5 => len <= 1 + 256 * 1024,         // Bitfield: up to 2M pieces
        20 => len <= 2 + 256 * 1024,        // Extended: metadata pieces are 16 KiB, PEX/hs small
        _ => len <= 64 * 1024,              // Unknown/other message IDs
    };
    if !ok {
        return Err(DriftError::Network(format!(
            "peer message id={id} invalid/oversized length: {len}"
        )));
    }
    Ok(())
}

impl FramedPeerReader {
    pub fn new() -> Self {
        Self {
            buf: bytes::BytesMut::with_capacity(16 * 1024),
        }
    }

    pub async fn read_next<S: AsyncRead + Unpin>(&mut self, stream: &mut S) -> Result<PeerMessage> {
        let mut chunk = [0u8; 16 * 1024];
        loop {
            if self.buf.len() >= 4 {
                let len = u32::from_be_bytes([self.buf[0], self.buf[1], self.buf[2], self.buf[3]]);
                if len == 0 {
                    bytes::Buf::advance(&mut self.buf, 4);
                    return Ok(PeerMessage::KeepAlive);
                }
                if len > MAX_MESSAGE_LEN {
                    return Err(DriftError::Network(format!(
                        "peer message exceeds max length: {len}"
                    )));
                }
                if self.buf.len() >= 5 {
                    validate_message_len(self.buf[4], len)?;
                }
                let frame_len = 4usize + len as usize;
                if self.buf.len() >= frame_len {
                    bytes::Buf::advance(&mut self.buf, 4);
                    let body = self.buf.split_to(len as usize);
                    return decode_message_body(&body);
                }
            }
            // Grow incrementally as actual bytes arrive rather than eagerly reserving `frame_len`.
            let n = stream.read(&mut chunk).await?;
            if n == 0 {
                return Err(DriftError::Network("peer closed connection".into()));
            }
            self.buf.extend_from_slice(&chunk[..n]);
        }
    }
}

fn decode_message_body(body: &[u8]) -> Result<PeerMessage> {
    if body.is_empty() {
        return Ok(PeerMessage::KeepAlive);
    }
    let id = body[0];
    let p = &body[1..];
    match id {
        0 => Ok(PeerMessage::Choke),
        1 => Ok(PeerMessage::Unchoke),
        2 => Ok(PeerMessage::Interested),
        3 => Ok(PeerMessage::NotInterested),
        4 if p.len() == 4 => Ok(PeerMessage::Have(u32::from_be_bytes(p.try_into().unwrap()))),
        5 => Ok(PeerMessage::Bitfield(p.to_vec())),
        6 if p.len() == 12 => Ok(PeerMessage::Request {
            index: u32::from_be_bytes(p[0..4].try_into().unwrap()),
            begin: u32::from_be_bytes(p[4..8].try_into().unwrap()),
            length: u32::from_be_bytes(p[8..12].try_into().unwrap()),
        }),
        7 if p.len() >= 8 => Ok(PeerMessage::Piece {
            index: u32::from_be_bytes(p[0..4].try_into().unwrap()),
            begin: u32::from_be_bytes(p[4..8].try_into().unwrap()),
            block: p[8..].to_vec(),
        }),
        8 if p.len() == 12 => Ok(PeerMessage::Cancel {
            index: u32::from_be_bytes(p[0..4].try_into().unwrap()),
            begin: u32::from_be_bytes(p[4..8].try_into().unwrap()),
            length: u32::from_be_bytes(p[8..12].try_into().unwrap()),
        }),
        9 if p.len() == 2 => Ok(PeerMessage::Port(u16::from_be_bytes(p.try_into().unwrap()))),
        13 if p.len() == 4 => Ok(PeerMessage::SuggestPiece(u32::from_be_bytes(
            p.try_into().unwrap(),
        ))),
        14 => Ok(PeerMessage::HaveAll),
        15 => Ok(PeerMessage::HaveNone),
        16 if p.len() == 12 => Ok(PeerMessage::RejectRequest {
            index: u32::from_be_bytes(p[0..4].try_into().unwrap()),
            begin: u32::from_be_bytes(p[4..8].try_into().unwrap()),
            length: u32::from_be_bytes(p[8..12].try_into().unwrap()),
        }),
        17 if p.len() == 4 => Ok(PeerMessage::AllowedFast(u32::from_be_bytes(
            p.try_into().unwrap(),
        ))),
        20 if !p.is_empty() => Ok(PeerMessage::Extended {
            ext_id: p[0],
            payload: p[1..].to_vec(),
        }),
        21 if p.len() == 48 => {
            let (root, base, idx, len, pl) = decode_bep52_hdr(p);
            Ok(PeerMessage::HashRequest {
                pieces_root: root,
                base_layer: base,
                index: idx,
                length: len,
                proof_layers: pl,
            })
        }
        22 if p.len() >= 48 && (p.len() - 48).is_multiple_of(32) => {
            let (root, base, idx, len, pl) = decode_bep52_hdr(p);
            let hashes = p[48..].as_chunks::<32>().0.to_vec();
            Ok(PeerMessage::Hashes {
                pieces_root: root,
                base_layer: base,
                index: idx,
                length: len,
                proof_layers: pl,
                hashes,
            })
        }
        23 if p.len() == 48 => {
            let (root, base, idx, len, pl) = decode_bep52_hdr(p);
            Ok(PeerMessage::HashReject {
                pieces_root: root,
                base_layer: base,
                index: idx,
                length: len,
                proof_layers: pl,
            })
        }
        other => Err(DriftError::Network(format!(
            "malformed peer message id={other} len={}",
            p.len()
        ))),
    }
}

fn decode_bep52_hdr(p: &[u8]) -> ([u8; 32], u32, u32, u32, u32) {
    let mut root = [0u8; 32];
    root.copy_from_slice(&p[0..32]);
    (
        root,
        u32::from_be_bytes(p[32..36].try_into().unwrap()),
        u32::from_be_bytes(p[36..40].try_into().unwrap()),
        u32::from_be_bytes(p[40..44].try_into().unwrap()),
        u32::from_be_bytes(p[44..48].try_into().unwrap()),
    )
}

/// Decoded BEP 10 extended handshake metadata.
#[derive(Debug, Clone, Default)]
pub struct ExtHandshake {
    pub ut_metadata: Option<u8>,
    pub ut_pex: Option<u8>,
    pub metadata_size: Option<usize>,
    pub client: Option<String>,
    pub listen_port: Option<u16>,
    pub reqq: Option<u32>,
}

pub fn encode_ext_handshake(
    metadata_size: Option<usize>,
    enable_pex: bool,
    listen_port: Option<u16>,
    anonymous: bool,
) -> PeerMessage {
    let mut m = BTreeMap::new();
    m.insert(
        b"ut_metadata".to_vec(),
        BValue::Int(LOCAL_EXT_METADATA_ID as i64),
    );
    if enable_pex {
        m.insert(b"ut_pex".to_vec(), BValue::Int(LOCAL_EXT_PEX_ID as i64));
    }
    let mut dict = BTreeMap::new();
    dict.insert(b"m".to_vec(), BValue::Dict(m));
    dict.insert(b"reqq".to_vec(), BValue::Int(250));
    if let Some(sz) = metadata_size {
        dict.insert(b"metadata_size".to_vec(), BValue::Int(sz as i64));
    }
    if let Some(port) = listen_port {
        if !anonymous {
            dict.insert(b"p".to_vec(), BValue::Int(port as i64));
        }
    }
    if !anonymous {
        dict.insert(b"v".to_vec(), BValue::Bytes(b"Drift 0.1.0".to_vec()));
    }
    PeerMessage::Extended {
        ext_id: 0,
        payload: BValue::Dict(dict).encode(),
    }
}

pub fn decode_ext_handshake(payload: &[u8]) -> Result<ExtHandshake> {
    let val = bencode::decode_relaxed(payload)?;
    let mut out = ExtHandshake::default();
    if let Some(m) = val.dict_get(b"m") {
        out.ut_metadata = m.dict_get_int(b"ut_metadata").and_then(|v| u8::try_from(v).ok());
        out.ut_pex = m.dict_get_int(b"ut_pex").and_then(|v| u8::try_from(v).ok());
    }
    out.metadata_size = val
        .dict_get_int(b"metadata_size")
        .and_then(|v| usize::try_from(v).ok())
        .filter(|&sz| sz > 0 && sz <= MAX_METADATA_SIZE);
    out.client = val.dict_get_str(b"v").map(|s| s.to_string());
    out.listen_port = val.dict_get_int(b"p").and_then(|v| u16::try_from(v).ok());
    out.reqq = val.dict_get_int(b"reqq").and_then(|v| u32::try_from(v).ok());
    Ok(out)
}

/// BEP 9 `ut_metadata` messages.
#[derive(Debug, Clone)]
pub enum MetadataMessage {
    Request(u32),
    Data { piece: u32, total_size: usize, data: Vec<u8> },
    Reject(u32),
}

pub fn encode_metadata_msg(peer_ext_id: u8, msg: MetadataMessage) -> PeerMessage {
    let mut dict = BTreeMap::new();
    let mut payload = match msg {
        MetadataMessage::Request(piece) => {
            dict.insert(b"msg_type".to_vec(), BValue::Int(0));
            dict.insert(b"piece".to_vec(), BValue::Int(piece as i64));
            BValue::Dict(dict).encode()
        }
        MetadataMessage::Data {
            piece,
            total_size,
            data,
        } => {
            dict.insert(b"msg_type".to_vec(), BValue::Int(1));
            dict.insert(b"piece".to_vec(), BValue::Int(piece as i64));
            dict.insert(b"total_size".to_vec(), BValue::Int(total_size as i64));
            let mut p = BValue::Dict(dict).encode();
            p.extend_from_slice(&data);
            p
        }
        MetadataMessage::Reject(piece) => {
            dict.insert(b"msg_type".to_vec(), BValue::Int(2));
            dict.insert(b"piece".to_vec(), BValue::Int(piece as i64));
            BValue::Dict(dict).encode()
        }
    };
    payload.shrink_to_fit();
    PeerMessage::Extended {
        ext_id: peer_ext_id,
        payload,
    }
}

pub fn decode_metadata_msg(payload: &[u8]) -> Result<MetadataMessage> {
    let (dict, consumed) = bencode::decode_prefix(payload)?;
    let msg_type = dict
        .dict_get_int(b"msg_type")
        .ok_or_else(|| DriftError::Metainfo("ut_metadata missing msg_type".into()))?;
    let piece = dict
        .dict_get_int(b"piece")
        .and_then(|v| u32::try_from(v).ok())
        .ok_or_else(|| DriftError::Metainfo("ut_metadata invalid piece".into()))?;
    match msg_type {
        0 => Ok(MetadataMessage::Request(piece)),
        1 => {
            let total_size = dict
                .dict_get_int(b"total_size")
                .and_then(|v| usize::try_from(v).ok())
                .ok_or_else(|| DriftError::Metainfo("ut_metadata missing total_size".into()))?;
            if total_size > MAX_METADATA_SIZE {
                return Err(DriftError::Metainfo("ut_metadata exceeds limit".into()));
            }
            Ok(MetadataMessage::Data {
                piece,
                total_size,
                data: payload[consumed..].to_vec(),
            })
        }
        2 => Ok(MetadataMessage::Reject(piece)),
        _ => Err(DriftError::Metainfo("unknown ut_metadata msg_type".into())),
    }
}

/// BEP 11 `ut_pex` encoding/decoding of compact IPv4 & IPv6 peer addresses.
pub fn encode_pex(peer_ext_id: u8, added: &[SocketAddr], dropped: &[SocketAddr]) -> PeerMessage {
    let (add4, add6) = encode_compact_peers(added);
    let (drop4, drop6) = encode_compact_peers(dropped);
    let mut dict = BTreeMap::new();
    if !add4.is_empty() {
        dict.insert(b"added".to_vec(), BValue::Bytes(add4));
        dict.insert(
            b"added.f".to_vec(),
            BValue::Bytes(vec![0u8; added.iter().filter(|a| a.is_ipv4()).count()]),
        );
    }
    if !add6.is_empty() {
        dict.insert(b"added6".to_vec(), BValue::Bytes(add6));
        dict.insert(
            b"added6.f".to_vec(),
            BValue::Bytes(vec![0u8; added.iter().filter(|a| a.is_ipv6()).count()]),
        );
    }
    if !drop4.is_empty() {
        dict.insert(b"dropped".to_vec(), BValue::Bytes(drop4));
    }
    if !drop6.is_empty() {
        dict.insert(b"dropped6".to_vec(), BValue::Bytes(drop6));
    }
    PeerMessage::Extended {
        ext_id: peer_ext_id,
        payload: BValue::Dict(dict).encode(),
    }
}

pub fn decode_pex_added(payload: &[u8]) -> Result<Vec<SocketAddr>> {
    let dict = bencode::decode_relaxed(payload)?;
    let mut out = Vec::new();
    if let Some(b) = dict.dict_get(b"added").and_then(|v| v.as_bytes()) {
        out.extend(decode_compact_v4(b));
    }
    if let Some(b) = dict.dict_get(b"added6").and_then(|v| v.as_bytes()) {
        out.extend(decode_compact_v6(b));
    }
    Ok(out)
}

pub fn encode_compact_peers(addrs: &[SocketAddr]) -> (Vec<u8>, Vec<u8>) {
    let mut v4 = Vec::new();
    let mut v6 = Vec::new();
    for a in addrs {
        match a {
            SocketAddr::V4(s) => {
                v4.extend_from_slice(&s.ip().octets());
                v4.extend_from_slice(&s.port().to_be_bytes());
            }
            SocketAddr::V6(s) => {
                v6.extend_from_slice(&s.ip().octets());
                v6.extend_from_slice(&s.port().to_be_bytes());
            }
        }
    }
    (v4, v6)
}

pub fn decode_compact_v4(bytes: &[u8]) -> Vec<SocketAddr> {
    bytes
        .as_chunks::<6>()
        .0
        .iter()
        .map(|c| {
            let ip = Ipv4Addr::new(c[0], c[1], c[2], c[3]);
            let port = u16::from_be_bytes([c[4], c[5]]);
            SocketAddr::V4(SocketAddrV4::new(ip, port))
        })
        .filter(|a| a.port() > 0)
        .collect()
}

pub fn decode_compact_v6(bytes: &[u8]) -> Vec<SocketAddr> {
    bytes
        .as_chunks::<18>()
        .0
        .iter()
        .map(|c| {
            let mut octets = [0u8; 16];
            octets.copy_from_slice(&c[..16]);
            let ip = Ipv6Addr::from(octets);
            let port = u16::from_be_bytes([c[16], c[17]]);
            SocketAddr::V6(SocketAddrV6::new(ip, port, 0, 0))
        })
        .filter(|a| a.port() > 0)
        .collect()
}

/// Helper to pack/unpack BEP 3 bitfields.
pub fn bitfield_to_bytes(bits: &[bool]) -> Vec<u8> {
    let mut out = vec![0u8; bits.len().div_ceil(8)];
    for (i, &set) in bits.iter().enumerate() {
        if set {
            out[i / 8] |= 1 << (7 - (i % 8));
        }
    }
    out
}

pub fn bitfield_from_bytes(bytes: &[u8], piece_count: usize) -> Vec<bool> {
    let mut out = vec![false; piece_count];
    for (i, slot) in out.iter_mut().enumerate() {
        if let Some(&byte) = bytes.get(i / 8) {
            *slot = (byte & (1 << (7 - (i % 8)))) != 0;
        }
    }
    out
}

/// Friendly BEP 10/PeerID client decoder (e.g., "-qB4650-" -> "qBittorrent 4.6.5").
pub fn parse_client_name(peer_id: &[u8; 20], ext_client: Option<&str>) -> String {
    if let Some(v) = ext_client {
        let clean = v.trim();
        if !clean.is_empty() && clean.len() <= 40 {
            return clean.to_string();
        }
    }
    if peer_id[0] == b'-' && peer_id[7] == b'-' {
        let code = std::str::from_utf8(&peer_id[1..3]).unwrap_or("");
        let name = match code {
            "DR" => "Drift",
            "qB" => "qBittorrent",
            "TR" => "Transmission",
            "LT" => "libtorrent",
            "DE" => "Deluge",
            "UT" => "uTorrent",
            "AZ" => "BiglyBT/Vuze",
            "BT" => "BitTorrent",
            "RQ" => "rqbit",
            _ => "BitTorrent Peer",
        };
        let ver = std::str::from_utf8(&peer_id[3..7]).unwrap_or("");
        return format!("{name} {ver}").trim().to_string();
    }
    "Unknown Peer".to_string()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn bitfield_and_pex_roundtrip() {
        let bits = vec![true, false, true, true, false, false, false, true, true];
        let packed = bitfield_to_bytes(&bits);
        assert_eq!(bitfield_from_bytes(&packed, bits.len()), bits);

        let peers: Vec<SocketAddr> = vec![
            "127.0.0.1:6881".parse().unwrap(),
            "[::1]:6882".parse().unwrap(),
        ];
        let msg = encode_pex(LOCAL_EXT_PEX_ID, &peers, &[]);
        if let PeerMessage::Extended { payload, .. } = msg {
            let decoded = decode_pex_added(&payload).unwrap();
            assert_eq!(decoded, peers);
        } else {
            panic!("expected extended msg");
        }
    }
}
