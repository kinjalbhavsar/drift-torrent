use crate::bencode::{self, BValue};
use crate::metainfo::InfoHash;
use crate::proxy::NetworkGate;
use crate::wire::{decode_compact_v4, encode_compact_peers};
use parking_lot::Mutex;
use rand::rngs::OsRng;
use rand::RngCore;
use sha1::{Digest, Sha1};
use std::collections::{BTreeMap, HashMap, VecDeque};
use std::net::{IpAddr, Ipv4Addr, SocketAddr, SocketAddrV4};
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::net::UdpSocket;
use tokio::sync::mpsc;

pub const DEFAULT_BOOTSTRAP_NODES: &[&str] = &[
    "router.bittorrent.com:6881",
    "dht.transmissionbt.com:6881",
    "router.utorrent.com:6881",
];

const K_BUCKET_SIZE: usize = 8;
const MAX_STORED_HASHES: usize = 256;
const MAX_PEERS_PER_HASH: usize = 64;
const MAX_PACKETS_PER_SEC_GLOBAL: usize = 60;

/// Compute a BEP 42-compliant DHT node ID for an IPv4 address (defends against Sybil attacks).
pub fn bep42_node_id(ip: Ipv4Addr, rand_byte: u8) -> [u8; 20] {
    const V4_MASK: [u8; 4] = [0x03, 0x0f, 0x3f, 0xff];
    let octets = ip.octets();
    let r = rand_byte & 0x07;
    let mut masked = [0u8; 4];
    for i in 0..4 {
        masked[i] = octets[i] & V4_MASK[i];
    }
    masked[0] |= r << 5;
    let crc = crc32c::crc32c(&masked);
    let mut id = [0u8; 20];
    OsRng.fill_bytes(&mut id);
    id[0] = (crc >> 24) as u8;
    id[1] = (crc >> 16) as u8;
    id[2] = (((crc >> 8) as u8) & 0xf8) | (OsRng.next_u32() as u8 & 0x07);
    id[19] = rand_byte;
    id
}

#[derive(Debug, Clone)]
pub struct DhtNodeEntry {
    pub id: [u8; 20],
    pub addr: SocketAddr,
    pub last_seen: Instant,
}

fn xor_distance(a: &[u8; 20], b: &[u8; 20]) -> [u8; 20] {
    let mut out = [0u8; 20];
    for i in 0..20 {
        out[i] = a[i] ^ b[i];
    }
    out
}

fn bucket_index(self_id: &[u8; 20], other: &[u8; 20]) -> usize {
    for i in 0..20 {
        let x = self_id[i] ^ other[i];
        if x != 0 {
            return (19 - i) * 8 + (7 - x.leading_zeros() as usize);
        }
    }
    0
}

pub struct RoutingTable {
    self_id: [u8; 20],
    buckets: Vec<Vec<DhtNodeEntry>>,
}

impl RoutingTable {
    pub fn new(self_id: [u8; 20]) -> Self {
        Self {
            self_id,
            buckets: (0..160).map(|_| Vec::new()).collect(),
        }
    }

    pub fn insert(&mut self, id: [u8; 20], addr: SocketAddr) {
        if id == self.self_id || addr.port() == 0 {
            return;
        }
        let idx = bucket_index(&self.self_id, &id).min(159);
        let bucket = &mut self.buckets[idx];
        if let Some(pos) = bucket.iter().position(|n| n.id == id || n.addr == addr) {
            bucket[pos].id = id;
            bucket[pos].addr = addr;
            bucket[pos].last_seen = Instant::now();
            return;
        }
        if bucket.len() < K_BUCKET_SIZE {
            bucket.push(DhtNodeEntry {
                id,
                addr,
                last_seen: Instant::now(),
            });
        } else if let Some((oldest_i, _)) = bucket
            .iter()
            .enumerate()
            .min_by_key(|(_, e)| e.last_seen)
        {
            if bucket[oldest_i].last_seen.elapsed() > Duration::from_secs(900) {
                bucket[oldest_i] = DhtNodeEntry {
                    id,
                    addr,
                    last_seen: Instant::now(),
                };
            }
        }
    }

    pub fn closest(&self, target: &[u8; 20], count: usize) -> Vec<DhtNodeEntry> {
        let mut all: Vec<DhtNodeEntry> = self
            .buckets
            .iter()
            .flat_map(|b| b.iter().cloned())
            .collect();
        all.sort_by_key(|n| xor_distance(&n.id, target));
        all.truncate(count);
        all
    }

    pub fn len(&self) -> usize {
        self.buckets.iter().map(|b| b.len()).sum()
    }
}

struct DhtInner {
    table: RoutingTable,
    peers_store: HashMap<InfoHash, Vec<SocketAddr>>,
    token_secret: [u8; 32],
    prev_secret: [u8; 32],
    secret_rotated: Instant,
    tx_counter: u16,
    pending_tx: HashMap<Vec<u8>, (InfoHash, bool)>, // (info_hash, should_announce)
    out_window: VecDeque<Instant>,
}

impl DhtInner {
    fn new(self_id: [u8; 20]) -> Self {
        let mut s1 = [0u8; 32];
        let mut s2 = [0u8; 32];
        OsRng.fill_bytes(&mut s1);
        OsRng.fill_bytes(&mut s2);
        Self {
            table: RoutingTable::new(self_id),
            peers_store: HashMap::new(),
            token_secret: s1,
            prev_secret: s2,
            secret_rotated: Instant::now(),
            tx_counter: 0,
            pending_tx: HashMap::new(),
            out_window: VecDeque::new(),
        }
    }

    fn make_token(&mut self, ip: IpAddr) -> [u8; 8] {
        if self.secret_rotated.elapsed() > Duration::from_secs(300) {
            self.prev_secret = self.token_secret;
            OsRng.fill_bytes(&mut self.token_secret);
            self.secret_rotated = Instant::now();
        }
        token_for(&self.token_secret, ip)
    }

    fn verify_token(&self, ip: IpAddr, tok: &[u8]) -> bool {
        tok == token_for(&self.token_secret, ip) || tok == token_for(&self.prev_secret, ip)
    }

    fn next_tx(&mut self) -> Vec<u8> {
        self.tx_counter = self.tx_counter.wrapping_add(1);
        self.tx_counter.to_be_bytes().to_vec()
    }

    fn allow_send(&mut self) -> bool {
        let now = Instant::now();
        while let Some(&front) = self.out_window.front() {
            if now.duration_since(front) > Duration::from_secs(1) {
                self.out_window.pop_front();
            } else {
                break;
            }
        }
        if self.out_window.len() >= MAX_PACKETS_PER_SEC_GLOBAL {
            return false;
        }
        self.out_window.push_back(now);
        true
    }
}

fn token_for(secret: &[u8; 32], ip: IpAddr) -> [u8; 8] {
    let mut h = Sha1::new();
    h.update(secret);
    match ip {
        IpAddr::V4(v4) => h.update(v4.octets()),
        IpAddr::V6(v6) => h.update(v6.octets()),
    }
    let d = h.finalize();
    let mut out = [0u8; 8];
    out.copy_from_slice(&d[..8]);
    out
}

/// Event emitted when DHT discovers peers for an info_hash.
#[derive(Debug, Clone)]
pub struct DhtPeersFound {
    pub info_hash: InfoHash,
    pub peers: Vec<SocketAddr>,
}

/// Handle to the running Mainline DHT node.
#[derive(Clone)]
pub struct DhtHandle {
    pub self_id: [u8; 20],
    pub local_port: u16,
    socket: Arc<UdpSocket>,
    inner: Arc<Mutex<DhtInner>>,
    gate: Arc<NetworkGate>,
}

impl DhtHandle {
    pub async fn start(
        bind_addr: SocketAddr,
        gate: Arc<NetworkGate>,
    ) -> std::io::Result<(Self, mpsc::UnboundedReceiver<DhtPeersFound>)> {
        let socket = Arc::new(UdpSocket::bind(bind_addr).await?);
        let local_port = socket.local_addr()?.port();
        let ip = match bind_addr.ip() {
            IpAddr::V4(v4) => v4,
            IpAddr::V6(_) => Ipv4Addr::UNSPECIFIED,
        };
        let self_id = bep42_node_id(ip, OsRng.next_u32() as u8);
        let inner = Arc::new(Mutex::new(DhtInner::new(self_id)));
        let (tx, rx) = mpsc::unbounded_channel();

        let handle = Self {
            self_id,
            local_port,
            socket: socket.clone(),
            inner: inner.clone(),
            gate: gate.clone(),
        };

        tokio::spawn(run_recv_loop(socket, self_id, inner, gate, tx));
        Ok((handle, rx))
    }

    pub fn node_count(&self) -> usize {
        self.inner.lock().table.len()
    }

    pub async fn bootstrap(&self, nodes: &[String]) {
        if self.gate.is_vpn_blocked() || self.gate.proxy_config().is_active_for_trackers() {
            return;
        }
        for entry in nodes {
            if let Ok(addrs) = tokio::net::lookup_host(entry.as_str()).await {
                for addr in addrs.take(2) {
                    if addr.is_ipv4() && !self.gate.is_ip_blocked(addr.ip()) {
                        self.send_find_node(addr, self.self_id).await;
                    }
                }
            }
        }
    }

    pub async fn add_node(&self, id: [u8; 20], addr: SocketAddr) {
        self.inner.lock().table.insert(id, addr);
    }

    pub async fn get_peers(&self, info_hash: InfoHash, announce_after: bool) {
        if self.gate.is_vpn_blocked() || self.gate.proxy_config().is_active_for_trackers() {
            return;
        }
        let targets = self.inner.lock().table.closest(&info_hash, 8);
        for node in targets {
            let tx = {
                let mut guard = self.inner.lock();
                if !guard.allow_send() {
                    break;
                }
                let tx = guard.next_tx();
                guard.pending_tx.insert(tx.clone(), (info_hash, announce_after));
                if guard.pending_tx.len() > 2048 {
                    guard.pending_tx.clear();
                }
                tx
            };
            let mut a = BTreeMap::new();
            a.insert(b"id".to_vec(), BValue::Bytes(self.self_id.to_vec()));
            a.insert(b"info_hash".to_vec(), BValue::Bytes(info_hash.to_vec()));
            let msg = krpc_query(tx, b"get_peers", a);
            let _ = self.socket.send_to(&msg, node.addr).await;
        }
    }

    async fn send_find_node(&self, addr: SocketAddr, target: [u8; 20]) {
        let tx = {
            let mut guard = self.inner.lock();
            if !guard.allow_send() {
                return;
            }
            guard.next_tx()
        };
        let mut a = BTreeMap::new();
        a.insert(b"id".to_vec(), BValue::Bytes(self.self_id.to_vec()));
        a.insert(b"target".to_vec(), BValue::Bytes(target.to_vec()));
        let msg = krpc_query(tx, b"find_node", a);
        let _ = self.socket.send_to(&msg, addr).await;
    }
}

fn krpc_query(tx: Vec<u8>, q: &[u8], a: BTreeMap<Vec<u8>, BValue>) -> Vec<u8> {
    let mut dict = BTreeMap::new();
    dict.insert(b"t".to_vec(), BValue::Bytes(tx));
    dict.insert(b"y".to_vec(), BValue::Bytes(b"q".to_vec()));
    dict.insert(b"q".to_vec(), BValue::Bytes(q.to_vec()));
    dict.insert(b"a".to_vec(), BValue::Dict(a));
    BValue::Dict(dict).encode()
}

fn krpc_response(tx: &[u8], r: BTreeMap<Vec<u8>, BValue>) -> Vec<u8> {
    let mut dict = BTreeMap::new();
    dict.insert(b"t".to_vec(), BValue::Bytes(tx.to_vec()));
    dict.insert(b"y".to_vec(), BValue::Bytes(b"r".to_vec()));
    dict.insert(b"r".to_vec(), BValue::Dict(r));
    BValue::Dict(dict).encode()
}

fn encode_compact_nodes(nodes: &[DhtNodeEntry]) -> Vec<u8> {
    let mut out = Vec::with_capacity(nodes.len() * 26);
    for n in nodes {
        if let SocketAddr::V4(v4) = n.addr {
            out.extend_from_slice(&n.id);
            out.extend_from_slice(&v4.ip().octets());
            out.extend_from_slice(&v4.port().to_be_bytes());
        }
    }
    out
}

fn decode_compact_nodes(bytes: &[u8]) -> Vec<([u8; 20], SocketAddr)> {
    bytes
        .chunks_exact(26)
        .filter_map(|c| {
            let mut id = [0u8; 20];
            id.copy_from_slice(&c[..20]);
            let ip = Ipv4Addr::new(c[20], c[21], c[22], c[23]);
            let port = u16::from_be_bytes([c[24], c[25]]);
            if port == 0 {
                None
            } else {
                Some((id, SocketAddr::V4(SocketAddrV4::new(ip, port))))
            }
        })
        .collect()
}

async fn run_recv_loop(
    socket: Arc<UdpSocket>,
    self_id: [u8; 20],
    inner: Arc<Mutex<DhtInner>>,
    gate: Arc<NetworkGate>,
    peers_tx: mpsc::UnboundedSender<DhtPeersFound>,
) {
    let mut buf = [0u8; 2048];
    loop {
        let Ok((n, src)) = socket.recv_from(&mut buf).await else {
            continue;
        };
        if gate.is_vpn_blocked()
            || gate.is_ip_blocked(src.ip())
            || gate.proxy_config().is_active_for_trackers()
        {
            continue;
        }
        let Ok(msg) = bencode::decode_relaxed(&buf[..n]) else {
            continue;
        };
        let Some(tx) = msg.dict_get(b"t").and_then(|v| v.as_bytes()) else {
            continue;
        };
        match msg.dict_get(b"y").and_then(|v| v.as_bytes()) {
            Some(b"q") => {
                let Some(q) = msg.dict_get(b"q").and_then(|v| v.as_bytes()) else {
                    continue;
                };
                let Some(a) = msg.dict_get(b"a") else {
                    continue;
                };
                if let Some(id_b) = a.dict_get(b"id").and_then(|v| v.as_bytes()) {
                    if id_b.len() == 20 {
                        let mut id = [0u8; 20];
                        id.copy_from_slice(id_b);
                        inner.lock().table.insert(id, src);
                    }
                }
                let reply = handle_query(q, a, tx, src, self_id, &inner);
                if let Some(pkt) = reply {
                    if inner.lock().allow_send() {
                        let _ = socket.send_to(&pkt, src).await;
                    }
                }
            }
            Some(b"r") => {
                let Some(r) = msg.dict_get(b"r") else {
                    continue;
                };
                if let Some(id_b) = r.dict_get(b"id").and_then(|v| v.as_bytes()) {
                    if id_b.len() == 20 {
                        let mut id = [0u8; 20];
                        id.copy_from_slice(id_b);
                        inner.lock().table.insert(id, src);
                    }
                }
                if let Some(nodes_b) = r.dict_get(b"nodes").and_then(|v| v.as_bytes()) {
                    let mut guard = inner.lock();
                    for (id, addr) in decode_compact_nodes(nodes_b) {
                        if !gate.is_ip_blocked(addr.ip()) {
                            guard.table.insert(id, addr);
                        }
                    }
                }
                let pending = inner.lock().pending_tx.remove(tx);
                if let Some((info_hash, should_announce)) = pending {
                    if let Some(BValue::List(values)) = r.dict_get(b"values") {
                        let mut found = Vec::new();
                        for v in values {
                            if let Some(raw) = v.as_bytes() {
                                found.extend(decode_compact_v4(raw));
                            }
                        }
                        if !found.is_empty() {
                            let _ = peers_tx.send(DhtPeersFound {
                                info_hash,
                                peers: found,
                            });
                        }
                    }
                    if should_announce {
                        if let Some(tok) = r.dict_get(b"token").and_then(|v| v.as_bytes()) {
                            if inner.lock().allow_send() {
                                let atx = inner.lock().next_tx();
                                let mut a = BTreeMap::new();
                                a.insert(b"id".to_vec(), BValue::Bytes(self_id.to_vec()));
                                a.insert(b"implied_port".to_vec(), BValue::Int(1));
                                a.insert(b"info_hash".to_vec(), BValue::Bytes(info_hash.to_vec()));
                                a.insert(b"port".to_vec(), BValue::Int(0));
                                a.insert(b"token".to_vec(), BValue::Bytes(tok.to_vec()));
                                let pkt = krpc_query(atx, b"announce_peer", a);
                                let _ = socket.send_to(&pkt, src).await;
                            }
                        }
                    }
                }
            }
            _ => {}
        }
    }
}

fn handle_query(
    q: &[u8],
    a: &BValue,
    tx: &[u8],
    src: SocketAddr,
    self_id: [u8; 20],
    inner: &Arc<Mutex<DhtInner>>,
) -> Option<Vec<u8>> {
    let mut r = BTreeMap::new();
    r.insert(b"id".to_vec(), BValue::Bytes(self_id.to_vec()));
    match q {
        b"ping" => Some(krpc_response(tx, r)),
        b"find_node" => {
            let target_b = a.dict_get(b"target")?.as_bytes()?;
            if target_b.len() != 20 {
                return None;
            }
            let mut target = [0u8; 20];
            target.copy_from_slice(target_b);
            let nodes = inner.lock().table.closest(&target, 8);
            r.insert(b"nodes".to_vec(), BValue::Bytes(encode_compact_nodes(&nodes)));
            Some(krpc_response(tx, r))
        }
        b"get_peers" => {
            let ih_b = a.dict_get(b"info_hash")?.as_bytes()?;
            if ih_b.len() != 20 {
                return None;
            }
            let mut ih = [0u8; 20];
            ih.copy_from_slice(ih_b);
            let (token, values, nodes) = {
                let mut guard = inner.lock();
                let tok = guard.make_token(src.ip());
                let vals = guard.peers_store.get(&ih).cloned().unwrap_or_default();
                let closest = guard.table.closest(&ih, 8);
                (tok, vals, closest)
            };
            r.insert(b"token".to_vec(), BValue::Bytes(token.to_vec()));
            if !values.is_empty() {
                let (v4, _) = encode_compact_peers(&values);
                let items: Vec<BValue> = v4
                    .chunks_exact(6)
                    .map(|c| BValue::Bytes(c.to_vec()))
                    .collect();
                r.insert(b"values".to_vec(), BValue::List(items));
            } else {
                r.insert(b"nodes".to_vec(), BValue::Bytes(encode_compact_nodes(&nodes)));
            }
            Some(krpc_response(tx, r))
        }
        b"announce_peer" => {
            let ih_b = a.dict_get(b"info_hash")?.as_bytes()?;
            let tok = a.dict_get(b"token")?.as_bytes()?;
            if ih_b.len() != 20 {
                return None;
            }
            let mut ih = [0u8; 20];
            ih.copy_from_slice(ih_b);
            let port = if a.dict_get_int(b"implied_port").unwrap_or(0) != 0 {
                src.port()
            } else {
                a.dict_get_int(b"port").and_then(|p| u16::try_from(p).ok())?
            };
            if port == 0 {
                return None;
            }
            let mut guard = inner.lock();
            if !guard.verify_token(src.ip(), tok) {
                return None;
            }
            if guard.peers_store.len() >= MAX_STORED_HASHES && !guard.peers_store.contains_key(&ih) {
                if let Some(first_key) = guard.peers_store.keys().next().copied() {
                    guard.peers_store.remove(&first_key);
                }
            }
            let list = guard.peers_store.entry(ih).or_default();
            let peer_addr = SocketAddr::new(src.ip(), port);
            if !list.contains(&peer_addr) {
                if list.len() >= MAX_PEERS_PER_HASH {
                    list.remove(0);
                }
                list.push(peer_addr);
            }
            Some(krpc_response(tx, r))
        }
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn dht_loopback_get_peers_and_announce() {
        let gate = NetworkGate::new();
        let (n1, _rx1) = DhtHandle::start("127.0.0.1:0".parse().unwrap(), gate.clone())
            .await
            .unwrap();
        let (n2, _rx2) = DhtHandle::start("127.0.0.1:0".parse().unwrap(), gate.clone())
            .await
            .unwrap();
        let (n3, mut rx3) = DhtHandle::start("127.0.0.1:0".parse().unwrap(), gate.clone())
            .await
            .unwrap();

        n1.add_node(n2.self_id, format!("127.0.0.1:{}", n2.local_port).parse().unwrap()).await;
        n3.add_node(n2.self_id, format!("127.0.0.1:{}", n2.local_port).parse().unwrap()).await;

        let ih = [0x99u8; 20];
        // n1 announces itself to n2 for ih
        n1.get_peers(ih, true).await;
        tokio::time::sleep(Duration::from_millis(120)).await;
        // n3 queries n2 for ih and discovers n1
        n3.get_peers(ih, false).await;
        let found = tokio::time::timeout(Duration::from_secs(2), rx3.recv())
            .await
            .unwrap()
            .unwrap();
        assert_eq!(found.info_hash, ih);
        assert!(found.peers.iter().any(|p| p.port() == n1.local_port));
    }
}
