use crate::bencode::{self, BValue};
use crate::metainfo::InfoHash;
use crate::proxy::NetworkGate;
use crate::wire::{decode_compact_v4, decode_compact_v6, encode_compact_peers};
use parking_lot::Mutex;
use rand::rngs::OsRng;
use rand::RngCore;
use sha1::{Digest, Sha1};
use std::collections::{BTreeMap, HashMap, HashSet, VecDeque};
use std::net::{IpAddr, Ipv4Addr, SocketAddr, SocketAddrV4};
use std::sync::atomic::{AtomicU16, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};
use subtle::ConstantTimeEq;
use tokio::net::UdpSocket;
use tokio::sync::{mpsc, watch};

pub const DEFAULT_BOOTSTRAP_NODES: &[&str] = &[
    "router.bittorrent.com:6881",
    "dht.transmissionbt.com:6881",
    "router.utorrent.com:6881",
];

const K_BUCKET_SIZE: usize = 8;
const MAX_STORED_HASHES: usize = 256;
const MAX_PEERS_PER_HASH: usize = 64;
const PEER_TTL_SECS: u64 = 1800; // 30 minutes
const MAX_PACKETS_PER_SEC_GLOBAL: usize = 80;
const ALPHA: usize = 3;
const MAX_LOOKUP_ROUNDS: usize = 6;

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
    pub verified: bool,
}

pub fn is_bep42_valid(id: &[u8; 20], ip: Ipv4Addr) -> bool {
    const V4_MASK: [u8; 4] = [0x03, 0x0f, 0x3f, 0xff];
    let octets = ip.octets();
    let r = id[19] & 0x07;
    let mut masked = [0u8; 4];
    for i in 0..4 {
        masked[i] = octets[i] & V4_MASK[i];
    }
    masked[0] |= r << 5;
    let crc = crc32c::crc32c(&masked);
    id[0] == (crc >> 24) as u8
        && id[1] == (crc >> 16) as u8
        && (id[2] & 0xf8) == (((crc >> 8) as u8) & 0xf8)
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

    pub fn rekey(&mut self, new_id: [u8; 20]) {
        if self.self_id == new_id {
            return;
        }
        let entries: Vec<DhtNodeEntry> = self.buckets.drain(..).flatten().collect();
        self.self_id = new_id;
        self.buckets = (0..160).map(|_| Vec::new()).collect();
        for e in entries {
            self.insert(e.id, e.addr, e.verified);
        }
    }

    pub fn insert(&mut self, id: [u8; 20], addr: SocketAddr, verified: bool) {
        if id == self.self_id || addr.port() == 0 {
            return;
        }
        let idx = bucket_index(&self.self_id, &id).min(159);
        let bucket = &mut self.buckets[idx];
        if let Some(pos) = bucket.iter().position(|n| n.id == id || n.addr == addr) {
            if !verified
                && (bucket[pos].verified
                    || (bucket[pos].addr != addr
                        && bucket[pos].last_seen.elapsed() <= Duration::from_secs(900)))
            {
                return;
            }
            bucket[pos].id = id;
            bucket[pos].addr = addr;
            if verified {
                bucket[pos].last_seen = Instant::now();
                bucket[pos].verified = true;
            }
            return;
        }
        if bucket.len() < K_BUCKET_SIZE {
            bucket.push(DhtNodeEntry {
                id,
                addr,
                last_seen: Instant::now(),
                verified,
            });
        } else if verified {
            // Verified nodes may immediately evict unverified entries (or stale entries >15m).
            if let Some((evict_i, _)) = bucket
                .iter()
                .enumerate()
                .filter(|(_, e)| !e.verified)
                .min_by_key(|(_, e)| e.last_seen)
            {
                bucket[evict_i] = DhtNodeEntry {
                    id,
                    addr,
                    last_seen: Instant::now(),
                    verified: true,
                };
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
                        verified: true,
                    };
                }
            }
        }
    }

    pub fn closest(&self, target: &[u8; 20], count: usize) -> Vec<DhtNodeEntry> {
        let mut all: Vec<DhtNodeEntry> = self
            .buckets
            .iter()
            .flat_map(|b| b.iter().cloned())
            .collect();
        all.sort_by_key(|n| (!n.verified, xor_distance(&n.id, target)));
        all.truncate(count);
        all
    }

    pub fn len(&self) -> usize {
        self.buckets.iter().map(|b| b.len()).sum()
    }

    pub fn is_empty(&self) -> bool {
        self.buckets.iter().all(|b| b.is_empty())
    }
}

type NodesBatchTx = mpsc::UnboundedSender<Vec<([u8; 20], SocketAddr)>>;

struct PendingLookup {
    info_hash: InfoHash,
    should_announce: bool,
    expected_addr: SocketAddr,
    created_at: Instant,
    nodes_tx: Option<NodesBatchTx>,
}

struct DhtInner {
    self_id: [u8; 20],
    table: RoutingTable,
    peers_store: HashMap<InfoHash, Vec<(SocketAddr, Instant)>>,
    token_secret: [u8; 32],
    prev_secret: [u8; 32],
    secret_rotated: Instant,
    pending_tx: HashMap<Vec<u8>, PendingLookup>,
    out_window: VecDeque<Instant>,
    reply_window: VecDeque<Instant>,
    reply_per_ip: HashMap<IpAddr, (u32, Instant)>,
    /// Votes from distinct responder IPs reporting our external IPv4 (BEP 42 `"ip"` field).
    ext_ip_votes: HashMap<Ipv4Addr, HashSet<IpAddr>>,
    ext_ip_applied: bool,
}

impl DhtInner {
    fn new(self_id: [u8; 20]) -> Self {
        let mut s1 = [0u8; 32];
        let mut s2 = [0u8; 32];
        OsRng.fill_bytes(&mut s1);
        OsRng.fill_bytes(&mut s2);
        Self {
            self_id,
            table: RoutingTable::new(self_id),
            peers_store: HashMap::new(),
            token_secret: s1,
            prev_secret: s2,
            secret_rotated: Instant::now(),
            pending_tx: HashMap::new(),
            out_window: VecDeque::new(),
            reply_window: VecDeque::new(),
            reply_per_ip: HashMap::new(),
            ext_ip_votes: HashMap::new(),
            ext_ip_applied: false,
        }
    }

    fn record_external_ip_vote(&mut self, ip: Ipv4Addr, voter_ip: IpAddr) {
        if self.ext_ip_applied || crate::http_client::is_non_public_ip(IpAddr::V4(ip)) {
            return;
        }
        if self.ext_ip_votes.len() >= 64 && !self.ext_ip_votes.contains_key(&ip) {
            return;
        }
        let voters = self.ext_ip_votes.entry(ip).or_default();
        voters.insert(voter_ip);
        if voters.len() >= 4 {
            let new_id = bep42_node_id(ip, OsRng.next_u32() as u8);
            self.self_id = new_id;
            self.table.rekey(new_id);
            self.ext_ip_applied = true;
            self.ext_ip_votes.clear();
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
        let a = token_for(&self.token_secret, ip);
        let b = token_for(&self.prev_secret, ip);
        bool::from(tok.ct_eq(&a)) || bool::from(tok.ct_eq(&b))
    }

    fn next_tx(&mut self) -> Vec<u8> {
        let mut b = [0u8; 4];
        OsRng.fill_bytes(&mut b);
        b.to_vec()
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

    fn allow_reply(&mut self, ip: IpAddr) -> bool {
        let now = Instant::now();
        while let Some(&front) = self.reply_window.front() {
            if now.duration_since(front) > Duration::from_secs(1) {
                self.reply_window.pop_front();
            } else {
                break;
            }
        }
        if self.reply_window.len() >= 40 {
            return false;
        }
        if self.reply_per_ip.len() >= 2048 && !self.reply_per_ip.contains_key(&ip) {
            self.reply_per_ip.retain(|_, (_, ts)| now.duration_since(*ts) <= Duration::from_secs(1));
            if self.reply_per_ip.len() >= 2048 {
                return false;
            }
        }
        let entry = self.reply_per_ip.entry(ip).or_insert((0, now));
        if now.duration_since(entry.1) > Duration::from_secs(1) {
            *entry = (0, now);
        }
        if entry.0 >= 5 {
            return false;
        }
        entry.0 += 1;
        self.reply_window.push_back(now);
        true
    }

    fn prune_expired(&mut self) {
        let ttl = Duration::from_secs(PEER_TTL_SECS);
        let now = Instant::now();
        self.peers_store.retain(|_, list| {
            list.retain(|(_, ts)| now.duration_since(*ts) < ttl);
            !list.is_empty()
        });
        let tx_ttl = Duration::from_secs(15);
        self.pending_tx.retain(|_, p| now.duration_since(p.created_at) < tx_ttl);
    }
}

fn is_allowed_dht_node_ip(ip: IpAddr, responder_is_loopback: bool) -> bool {
    if ip.is_unspecified() || ip.is_multicast() {
        return false;
    }
    if let IpAddr::V4(v4) = ip {
        if v4.is_broadcast() {
            return false;
        }
    }
    if responder_is_loopback && ip.is_loopback() {
        return true;
    }
    !crate::http_client::is_non_public_ip(ip)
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

/// Handle to the running Mainline DHT node (BEP 5 / BEP 32 IPv6 / BEP 42).
#[derive(Clone)]
pub struct DhtHandle {
    pub self_id: [u8; 20],
    pub local_port: u16,
    is_ipv4: bool,
    announce_port: Arc<AtomicU16>,
    socket: Arc<UdpSocket>,
    inner: Arc<Mutex<DhtInner>>,
    gate: Arc<NetworkGate>,
    stop_tx: Arc<watch::Sender<bool>>,
}

impl DhtHandle {
    pub async fn start(
        bind_addr: SocketAddr,
        gate: Arc<NetworkGate>,
    ) -> std::io::Result<(Self, mpsc::UnboundedReceiver<DhtPeersFound>)> {
        Self::start_with_announce_port(bind_addr, gate, 0).await
    }

    pub async fn start_with_announce_port(
        bind_addr: SocketAddr,
        gate: Arc<NetworkGate>,
        announce_port: u16,
    ) -> std::io::Result<(Self, mpsc::UnboundedReceiver<DhtPeersFound>)> {
        let socket = Arc::new(UdpSocket::bind(bind_addr).await?);
        let local_addr = socket.local_addr()?;
        let local_port = local_addr.port();
        let is_ipv4 = local_addr.is_ipv4();
        let initial_id = match bind_addr.ip() {
            IpAddr::V4(v4) if !v4.is_unspecified() => bep42_node_id(v4, OsRng.next_u32() as u8),
            _ => {
                let mut id = [0u8; 20];
                OsRng.fill_bytes(&mut id);
                id
            }
        };
        let inner = Arc::new(Mutex::new(DhtInner::new(initial_id)));
        let (tx, rx) = mpsc::unbounded_channel();
        let (stop_tx, stop_rx) = watch::channel(false);

        let handle = Self {
            self_id: initial_id,
            local_port,
            is_ipv4,
            announce_port: Arc::new(AtomicU16::new(announce_port)),
            socket: socket.clone(),
            inner: inner.clone(),
            gate: gate.clone(),
            stop_tx: Arc::new(stop_tx),
        };

        tokio::spawn(run_recv_loop(
            socket,
            is_ipv4,
            inner,
            gate,
            tx,
            handle.announce_port.clone(),
            stop_rx,
        ));
        Ok((handle, rx))
    }

    pub fn set_announce_port(&self, port: u16) {
        self.announce_port.store(port, Ordering::Relaxed);
    }

    pub fn stop(&self) {
        let _ = self.stop_tx.send(true);
    }

    pub fn current_node_id(&self) -> [u8; 20] {
        self.inner.lock().self_id
    }

    pub fn node_count(&self) -> usize {
        self.inner.lock().table.len()
    }

    fn dht_proxy_blocked(gate: &NetworkGate) -> bool {
        let p = gate.proxy_config();
        p.blocks_direct_peers() || p.is_active_for_trackers()
    }

    pub async fn bootstrap(&self, nodes: &[String]) {
        let mut stop_rx = self.stop_tx.subscribe();
        if *stop_rx.borrow() || self.gate.is_vpn_blocked() || Self::dht_proxy_blocked(&self.gate) {
            return;
        }
        let target = self.current_node_id();
        let (nodes_tx, mut nodes_rx) = mpsc::unbounded_channel();
        let mut queried = HashSet::new();
        for entry in nodes {
            if *stop_rx.borrow() || self.gate.is_vpn_blocked() || Self::dht_proxy_blocked(&self.gate) {
                return;
            }
            let lookup = tokio::select! {
                _ = stop_rx.changed() => return,
                r = tokio::time::timeout(Duration::from_secs(4), tokio::net::lookup_host(entry.as_str())) => r,
            };
            if let Ok(Ok(addrs)) = lookup {
                for addr in addrs.filter(|a| a.is_ipv4() == self.is_ipv4).take(2) {
                    if *stop_rx.borrow() || self.gate.is_vpn_blocked() || Self::dht_proxy_blocked(&self.gate) {
                        return;
                    }
                    if !self.gate.is_ip_blocked(addr.ip()) && queried.insert(addr) {
                        self.send_find_node(addr, target, Some(nodes_tx.clone())).await;
                    }
                }
            }
        }
        drop(nodes_tx);
        // Perform up to 2 iterative rounds to populate routing buckets around self_id.
        let mut rounds = 0;
        while rounds < 2 {
            if *stop_rx.borrow() || self.gate.is_vpn_blocked() || Self::dht_proxy_blocked(&self.gate) {
                return;
            }
            let next_batch = tokio::select! {
                _ = stop_rx.changed() => return,
                b = tokio::time::timeout(Duration::from_millis(900), nodes_rx.recv()) => b,
            };
            match next_batch {
                Ok(Some(batch)) => {
                    rounds += 1;
                    let target = self.current_node_id();
                    for (_, addr) in batch.into_iter().take(ALPHA) {
                        if *stop_rx.borrow() || self.gate.is_vpn_blocked() || Self::dht_proxy_blocked(&self.gate) {
                            return;
                        }
                        if addr.is_ipv4() == self.is_ipv4
                            && !self.gate.is_ip_blocked(addr.ip())
                            && queried.insert(addr)
                        {
                            self.send_find_node(addr, target, None).await;
                        }
                    }
                }
                _ => break,
            }
        }
    }

    pub async fn add_node(&self, id: [u8; 20], addr: SocketAddr) {
        if addr.is_ipv4() == self.is_ipv4 {
            self.inner.lock().table.insert(id, addr, true);
        }
    }

    /// Iterative Kademlia `get_peers` lookup (alpha = 3, up to `MAX_LOOKUP_ROUNDS`).
    pub async fn get_peers(&self, info_hash: InfoHash, announce_after: bool) {
        if self.gate.is_vpn_blocked() || Self::dht_proxy_blocked(&self.gate) {
            return;
        }
        let (nodes_tx, mut nodes_rx) = mpsc::unbounded_channel();
        let mut queried: HashSet<SocketAddr> = HashSet::new();
        let mut frontier: Vec<([u8; 20], SocketAddr)> = self
            .inner
            .lock()
            .table
            .closest(&info_hash, 8)
            .into_iter()
            .filter(|n| n.addr.is_ipv4() == self.is_ipv4)
            .map(|n| (n.id, n.addr))
            .collect();

        for _round in 0..MAX_LOOKUP_ROUNDS {
            if *self.stop_tx.borrow()
                || self.gate.is_vpn_blocked()
                || Self::dht_proxy_blocked(&self.gate)
            {
                break;
            }
            frontier.sort_by_key(|(id, _)| xor_distance(id, &info_hash));
            let mut sent = 0usize;
            let mut remaining = Vec::new();
            for (id, addr) in frontier.drain(..) {
                if sent < ALPHA
                    && addr.is_ipv4() == self.is_ipv4
                    && !self.gate.is_ip_blocked(addr.ip())
                    && queried.insert(addr)
                {
                    self.send_get_peers(addr, info_hash, announce_after, Some(nodes_tx.clone()))
                        .await;
                    sent += 1;
                } else if !queried.contains(&addr) {
                    remaining.push((id, addr));
                }
            }
            frontier = remaining;
            if sent == 0 {
                break;
            }
            // Wait briefly for closer node referrals.
            let deadline = tokio::time::Instant::now() + Duration::from_millis(650);
            while tokio::time::Instant::now() < deadline {
                let wait = deadline.saturating_duration_since(tokio::time::Instant::now());
                match tokio::time::timeout(wait, nodes_rx.recv()).await {
                    Ok(Some(batch)) => {
                        for item in batch {
                            if !queried.contains(&item.1) && frontier.len() < 48 {
                                frontier.push(item);
                            }
                        }
                    }
                    _ => break,
                }
            }
        }
    }

    async fn send_get_peers(
        &self,
        addr: SocketAddr,
        info_hash: InfoHash,
        announce_after: bool,
        nodes_tx: Option<NodesBatchTx>,
    ) {
        let (tx, self_id) = {
            let mut guard = self.inner.lock();
            if !guard.allow_send() {
                return;
            }
            let tx = guard.next_tx();
            if guard.pending_tx.len() > 2048 {
                guard.prune_expired();
            }
            guard.pending_tx.insert(
                tx.clone(),
                PendingLookup {
                    info_hash,
                    should_announce: announce_after,
                    expected_addr: addr,
                    created_at: Instant::now(),
                    nodes_tx,
                },
            );
            (tx, guard.self_id)
        };
        let mut a = BTreeMap::new();
        a.insert(b"id".to_vec(), BValue::Bytes(self_id.to_vec()));
        a.insert(b"info_hash".to_vec(), BValue::Bytes(info_hash.to_vec()));
        let want_tag: &[u8] = if self.is_ipv4 { b"n4" } else { b"n6" };
        a.insert(
            b"want".to_vec(),
            BValue::List(vec![BValue::Bytes(want_tag.to_vec())]),
        );
        let msg = krpc_query(tx, b"get_peers", a);
        let _ = self.socket.send_to(&msg, addr).await;
    }

    async fn send_find_node(
        &self,
        addr: SocketAddr,
        target: [u8; 20],
        nodes_tx: Option<NodesBatchTx>,
    ) {
        let (tx, self_id) = {
            let mut guard = self.inner.lock();
            if !guard.allow_send() {
                return;
            }
            let tx = guard.next_tx();
            if guard.pending_tx.len() > 2048 {
                guard.prune_expired();
            }
            guard.pending_tx.insert(
                tx.clone(),
                PendingLookup {
                    info_hash: target,
                    should_announce: false,
                    expected_addr: addr,
                    created_at: Instant::now(),
                    nodes_tx,
                },
            );
            (tx, guard.self_id)
        };
        let mut a = BTreeMap::new();
        a.insert(b"id".to_vec(), BValue::Bytes(self_id.to_vec()));
        a.insert(b"target".to_vec(), BValue::Bytes(target.to_vec()));
        let want_tag: &[u8] = if self.is_ipv4 { b"n4" } else { b"n6" };
        a.insert(
            b"want".to_vec(),
            BValue::List(vec![BValue::Bytes(want_tag.to_vec())]),
        );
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

fn encode_compact_nodes6(nodes: &[DhtNodeEntry]) -> Vec<u8> {
    let mut out = Vec::with_capacity(nodes.len() * 38);
    for n in nodes {
        if let SocketAddr::V6(v6) = n.addr {
            out.extend_from_slice(&n.id);
            out.extend_from_slice(&v6.ip().octets());
            out.extend_from_slice(&v6.port().to_be_bytes());
        }
    }
    out
}

fn decode_compact_nodes(bytes: &[u8]) -> Vec<([u8; 20], SocketAddr)> {
    bytes
        .as_chunks::<26>()
        .0
        .iter()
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

fn decode_compact_nodes6(bytes: &[u8]) -> Vec<([u8; 20], SocketAddr)> {
    bytes
        .as_chunks::<38>()
        .0
        .iter()
        .filter_map(|c| {
            let mut id = [0u8; 20];
            id.copy_from_slice(&c[..20]);
            let mut ip_b = [0u8; 16];
            ip_b.copy_from_slice(&c[20..36]);
            let ip = std::net::Ipv6Addr::from(ip_b);
            let port = u16::from_be_bytes([c[36], c[37]]);
            if port == 0 {
                None
            } else {
                Some((id, SocketAddr::V6(std::net::SocketAddrV6::new(ip, port, 0, 0))))
            }
        })
        .collect()
}

async fn run_recv_loop(
    socket: Arc<UdpSocket>,
    is_ipv4: bool,
    inner: Arc<Mutex<DhtInner>>,
    gate: Arc<NetworkGate>,
    peers_tx: mpsc::UnboundedSender<DhtPeersFound>,
    announce_port: Arc<AtomicU16>,
    mut stop_rx: watch::Receiver<bool>,
) {
    let mut buf = [0u8; 2048];
    let mut prune_tick = tokio::time::interval(Duration::from_secs(60));
    prune_tick.tick().await;
    loop {
        tokio::select! {
            _ = stop_rx.changed() => {
                if *stop_rx.borrow() {
                    break;
                }
            }
            _ = prune_tick.tick() => {
                inner.lock().prune_expired();
            }
            res = socket.recv_from(&mut buf) => {
                let Ok((n, src)) = res else {
                    continue;
                };
                if gate.is_vpn_blocked()
                    || gate.is_ip_blocked(src.ip())
                    || DhtHandle::dht_proxy_blocked(&gate)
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
                        if tx.len() > 32 {
                            continue;
                        }
                        if !inner.lock().allow_reply(src.ip()) {
                            continue;
                        }
                        let Some(q) = msg.dict_get(b"q").and_then(|v| v.as_bytes()) else {
                            continue;
                        };
                        let Some(a) = msg.dict_get(b"a") else {
                            continue;
                        };
                        if let Some(id_b) = a.dict_get(b"id").and_then(|v| v.as_bytes()) {
                            if id_b.len() == 20 && src.is_ipv4() == is_ipv4 {
                                let mut id = [0u8; 20];
                                id.copy_from_slice(id_b);
                                inner.lock().table.insert(id, src, false);
                            }
                        }
                        if let Some(pkt) = handle_query(q, a, tx, src, &inner) {
                            let _ = socket.send_to(&pkt, src).await;
                        }
                    }
                    Some(b"r") => {
                        let Some(r) = msg.dict_get(b"r") else {
                            continue;
                        };
                        // Verify matching transaction ID AND responder source before mutating ANY state.
                        let pending = {
                            let mut guard = inner.lock();
                            if guard
                                .pending_tx
                                .get(tx)
                                .map(|p| p.expected_addr == src)
                                .unwrap_or(false)
                            {
                                guard.pending_tx.remove(tx)
                            } else {
                                None
                            }
                        };
                        let Some(pl) = pending else {
                            continue;
                        };
                        // BEP 42: learn our external IPv4 from top-level `"ip"` (with `"r.ip"` fallback).
                        let ext_ip_bytes = msg
                            .dict_get(b"ip")
                            .or_else(|| r.dict_get(b"ip"))
                            .and_then(|v| v.as_bytes());
                        if let Some(ip_b) = ext_ip_bytes {
                            if ip_b.len() == 6 {
                                let ext = Ipv4Addr::new(ip_b[0], ip_b[1], ip_b[2], ip_b[3]);
                                inner.lock().record_external_ip_vote(ext, src.ip());
                            }
                        }
                        if let Some(id_b) = r.dict_get(b"id").and_then(|v| v.as_bytes()) {
                            if id_b.len() == 20 && src.is_ipv4() == is_ipv4 {
                                let mut id = [0u8; 20];
                                id.copy_from_slice(id_b);
                                // Prefer BEP 42-compliant IDs for public IPv4 responders.
                                let bep42_ok = match src.ip() {
                                    IpAddr::V4(v4) if !crate::http_client::is_non_public_ip(IpAddr::V4(v4)) => {
                                        is_bep42_valid(&id, v4)
                                    }
                                    _ => true,
                                };
                                inner.lock().table.insert(id, src, bep42_ok);
                            }
                        }
                        let responder_loopback = src.ip().is_loopback();
                        let mut referred = Vec::new();
                        if is_ipv4 {
                            if let Some(nodes_b) = r.dict_get(b"nodes").and_then(|v| v.as_bytes()) {
                                let mut guard = inner.lock();
                                for (id, addr) in decode_compact_nodes(nodes_b) {
                                    if is_allowed_dht_node_ip(addr.ip(), responder_loopback)
                                        && !gate.is_ip_blocked(addr.ip())
                                    {
                                        guard.table.insert(id, addr, false);
                                        referred.push((id, addr));
                                    }
                                }
                            }
                        } else if let Some(nodes6_b) = r.dict_get(b"nodes6").and_then(|v| v.as_bytes()) {
                            let mut guard = inner.lock();
                            for (id, addr) in decode_compact_nodes6(nodes6_b) {
                                if is_allowed_dht_node_ip(addr.ip(), responder_loopback)
                                    && !gate.is_ip_blocked(addr.ip())
                                {
                                    guard.table.insert(id, addr, false);
                                    referred.push((id, addr));
                                }
                            }
                        }
                        if !referred.is_empty() {
                            if let Some(ntx) = pl.nodes_tx {
                                let _ = ntx.send(referred);
                            }
                        }
                        if let Some(BValue::List(values)) = r.dict_get(b"values") {
                            let mut found = Vec::new();
                            for v in values {
                                if let Some(raw) = v.as_bytes() {
                                    if raw.len() == 6 {
                                        found.extend(
                                            decode_compact_v4(raw)
                                                .into_iter()
                                                .filter(|a| !gate.is_ip_blocked(a.ip())),
                                        );
                                    } else if raw.len() == 18 {
                                        found.extend(
                                            decode_compact_v6(raw)
                                                .into_iter()
                                                .filter(|a| !gate.is_ip_blocked(a.ip())),
                                        );
                                    }
                                }
                            }
                            if !found.is_empty() {
                                let _ = peers_tx.send(DhtPeersFound {
                                    info_hash: pl.info_hash,
                                    peers: found,
                                });
                            }
                        }
                        if pl.should_announce {
                            if let Some(tok) = r.dict_get(b"token").and_then(|v| v.as_bytes()) {
                                let port = announce_port.load(Ordering::Relaxed);
                                let (allowed, atx, self_id) = {
                                    let mut guard = inner.lock();
                                    (guard.allow_send(), guard.next_tx(), guard.self_id)
                                };
                                if allowed {
                                    let mut a = BTreeMap::new();
                                    a.insert(b"id".to_vec(), BValue::Bytes(self_id.to_vec()));
                                    if port > 0 {
                                        a.insert(b"implied_port".to_vec(), BValue::Int(0));
                                        a.insert(b"port".to_vec(), BValue::Int(port as i64));
                                    } else {
                                        a.insert(b"implied_port".to_vec(), BValue::Int(1));
                                        a.insert(b"port".to_vec(), BValue::Int(0));
                                    }
                                    a.insert(b"info_hash".to_vec(), BValue::Bytes(pl.info_hash.to_vec()));
                                    a.insert(b"token".to_vec(), BValue::Bytes(tok.to_vec()));
                                    let pkt = krpc_query(atx, b"announce_peer", a);
                                    let _ = socket.send_to(&pkt, src).await;
                                }
                            }
                        }
                    }
                    _ => {}
                }
            }
        }
    }
}

fn handle_query(
    q: &[u8],
    a: &BValue,
    tx: &[u8],
    src: SocketAddr,
    inner: &Arc<Mutex<DhtInner>>,
) -> Option<Vec<u8>> {
    let mut r = BTreeMap::new();
    let self_id = inner.lock().self_id;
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
            let n4 = encode_compact_nodes(&nodes);
            if !n4.is_empty() {
                r.insert(b"nodes".to_vec(), BValue::Bytes(n4));
            }
            let n6 = encode_compact_nodes6(&nodes);
            if !n6.is_empty() {
                r.insert(b"nodes6".to_vec(), BValue::Bytes(n6));
            }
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
                let vals: Vec<SocketAddr> = guard
                    .peers_store
                    .get(&ih)
                    .map(|v| v.iter().map(|(a, _)| *a).collect())
                    .unwrap_or_default();
                let closest = guard.table.closest(&ih, 8);
                (tok, vals, closest)
            };
            r.insert(b"token".to_vec(), BValue::Bytes(token.to_vec()));
            if !values.is_empty() {
                let (v4, v6) = encode_compact_peers(&values);
                let mut items: Vec<BValue> = v4
                    .as_chunks::<6>()
                    .0
                    .iter()
                    .map(|c| BValue::Bytes(c.to_vec()))
                    .collect();
                items.extend(
                    v6.as_chunks::<18>()
                        .0
                        .iter()
                        .map(|c| BValue::Bytes(c.to_vec())),
                );
                r.insert(b"values".to_vec(), BValue::List(items));
            } else {
                let n4 = encode_compact_nodes(&nodes);
                if !n4.is_empty() {
                    r.insert(b"nodes".to_vec(), BValue::Bytes(n4));
                }
                let n6 = encode_compact_nodes6(&nodes);
                if !n6.is_empty() {
                    r.insert(b"nodes6".to_vec(), BValue::Bytes(n6));
                }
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
            let now = Instant::now();
            if let Some(existing) = list.iter_mut().find(|(a, _)| *a == peer_addr) {
                existing.1 = now;
            } else {
                if list.len() >= MAX_PEERS_PER_HASH {
                    list.remove(0);
                }
                list.push((peer_addr, now));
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
    async fn dht_iterative_get_peers_and_announce_tcp_port() {
        let gate = NetworkGate::new();
        let (n1, _rx1) = DhtHandle::start_with_announce_port(
            "127.0.0.1:0".parse().unwrap(),
            gate.clone(),
            51413,
        )
        .await
        .unwrap();
        let (n2, _rx2) = DhtHandle::start("127.0.0.1:0".parse().unwrap(), gate.clone())
            .await
            .unwrap();
        let (n3, _rx3) = DhtHandle::start("127.0.0.1:0".parse().unwrap(), gate.clone())
            .await
            .unwrap();
        let (n4, mut rx4) = DhtHandle::start("127.0.0.1:0".parse().unwrap(), gate.clone())
            .await
            .unwrap();

        // n4 only knows n3; n3 knows n2; n1 announced TCP port 51413 to n2.
        n1.add_node(n2.current_node_id(), format!("127.0.0.1:{}", n2.local_port).parse().unwrap()).await;
        n3.add_node(n2.current_node_id(), format!("127.0.0.1:{}", n2.local_port).parse().unwrap()).await;
        n4.add_node(n3.current_node_id(), format!("127.0.0.1:{}", n3.local_port).parse().unwrap()).await;

        let ih = [0x99u8; 20];
        n1.get_peers(ih, true).await;
        tokio::time::sleep(Duration::from_millis(120)).await;
        n4.get_peers(ih, false).await;

        let found = tokio::time::timeout(Duration::from_secs(4), rx4.recv())
            .await
            .unwrap()
            .unwrap();
        assert_eq!(found.info_hash, ih);
        assert!(
            found.peers.iter().any(|p| p.port() == 51413),
            "expected announced TCP port 51413, got {:?}",
            found.peers
        );

        n1.stop();
        n2.stop();
        n3.stop();
        n4.stop();
    }
}
