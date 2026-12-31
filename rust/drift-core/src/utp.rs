use crate::error::{DriftError, Result};
use crate::proxy::NetworkGate;
use parking_lot::Mutex;
use rand::rngs::OsRng;
use rand::RngCore;
use std::collections::{BTreeMap, HashMap, VecDeque};
use std::net::SocketAddr;
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use tokio::net::UdpSocket;
use tokio::sync::{mpsc, watch};

pub const UTP_HEADER_LEN: usize = 20;
pub const UTP_VERSION: u8 = 1;
pub const ST_DATA: u8 = 0;
pub const ST_FIN: u8 = 1;
pub const ST_STATE: u8 = 2;
pub const ST_RESET: u8 = 3;
pub const ST_SYN: u8 = 4;

const MAX_PACKET_PAYLOAD: usize = 1380;
const LEDBAT_TARGET_US: i64 = 100_000; // 100 ms target queueing delay
const MIN_CWND: usize = 2 * MAX_PACKET_PAYLOAD;
const MAX_CWND: usize = 128 * 1024;
const INITIAL_RTO: Duration = Duration::from_millis(500);
const RECV_WINDOW_BYTES: u32 = 256 * 1024;
const MAX_UTP_CONNS: usize = 256;
const MAX_UTP_CONNS_PER_IP: usize = 8;
const MAX_HALF_OPEN_CONNS: usize = 64;
const MAX_HALF_OPEN_PER_IP: usize = 4;
const MAX_SYN_PER_SEC: usize = 32;
const HALF_OPEN_TTL: Duration = Duration::from_secs(10);
const MAX_REORDER_PACKETS: usize = 128;
const MAX_RETRIES: u8 = 8;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct UtpPacket {
    pub packet_type: u8,
    pub version: u8,
    pub extension: u8,
    pub connection_id: u16,
    pub timestamp_us: u32,
    pub timestamp_diff_us: u32,
    pub wnd_size: u32,
    pub seq_nr: u16,
    pub ack_nr: u16,
    pub payload: Vec<u8>,
}

impl UtpPacket {
    pub fn encode(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(UTP_HEADER_LEN + self.payload.len());
        out.push((self.packet_type << 4) | (self.version & 0x0f));
        out.push(self.extension);
        out.extend_from_slice(&self.connection_id.to_be_bytes());
        out.extend_from_slice(&self.timestamp_us.to_be_bytes());
        out.extend_from_slice(&self.timestamp_diff_us.to_be_bytes());
        out.extend_from_slice(&self.wnd_size.to_be_bytes());
        out.extend_from_slice(&self.seq_nr.to_be_bytes());
        out.extend_from_slice(&self.ack_nr.to_be_bytes());
        out.extend_from_slice(&self.payload);
        out
    }

    pub fn decode(bytes: &[u8]) -> Option<Self> {
        if bytes.len() < UTP_HEADER_LEN {
            return None;
        }
        let type_ver = bytes[0];
        let version = type_ver & 0x0f;
        if version != UTP_VERSION {
            return None;
        }
        let packet_type = type_ver >> 4;
        if packet_type > ST_SYN {
            return None;
        }
        let mut ext = bytes[1];
        let mut offset = UTP_HEADER_LEN;
        while ext != 0 {
            if offset + 2 > bytes.len() {
                return None;
            }
            let next_ext = bytes[offset];
            let ext_len = bytes[offset + 1] as usize;
            offset = offset.checked_add(2 + ext_len)?;
            if offset > bytes.len() {
                return None;
            }
            ext = next_ext;
        }
        Some(Self {
            packet_type,
            version,
            extension: 0,
            connection_id: u16::from_be_bytes(bytes[2..4].try_into().ok()?),
            timestamp_us: u32::from_be_bytes(bytes[4..8].try_into().ok()?),
            timestamp_diff_us: u32::from_be_bytes(bytes[8..12].try_into().ok()?),
            wnd_size: u32::from_be_bytes(bytes[12..16].try_into().ok()?),
            seq_nr: u16::from_be_bytes(bytes[16..18].try_into().ok()?),
            ack_nr: u16::from_be_bytes(bytes[18..20].try_into().ok()?),
            payload: bytes[offset..].to_vec(),
        })
    }
}

/// LEDBAT delay-based congestion controller (BEP 29) with wrapping signed 32-bit microsecond math.
#[derive(Debug, Clone)]
pub struct LedbatController {
    pub cwnd: usize,
    pub base_delay_us: Option<u32>,
    delay_buckets: VecDeque<(Instant, u32)>,
    pub srtt_ms: f64,
    pub rto: Duration,
}

impl Default for LedbatController {
    fn default() -> Self {
        Self {
            cwnd: 4 * MAX_PACKET_PAYLOAD,
            base_delay_us: None,
            delay_buckets: VecDeque::new(),
            srtt_ms: 200.0,
            rto: INITIAL_RTO,
        }
    }
}

impl LedbatController {
    pub fn on_ack(&mut self, sample_delay_us: u32, rtt: Duration, bytes_acked: usize) {
        if !(sample_delay_us == 0 && rtt > Duration::from_millis(1)) {
            let now = Instant::now();
            while let Some(&(ts, _)) = self.delay_buckets.front() {
                if now.duration_since(ts) > Duration::from_secs(120) {
                    self.delay_buckets.pop_front();
                } else {
                    break;
                }
            }
            if let Some((last_ts, last_min)) = self.delay_buckets.back_mut() {
                if now.duration_since(*last_ts) < Duration::from_secs(10) {
                    if (sample_delay_us.wrapping_sub(*last_min) as i32) < 0 {
                        *last_min = sample_delay_us;
                    }
                } else {
                    if self.delay_buckets.len() >= 12 {
                        self.delay_buckets.pop_front();
                    }
                    self.delay_buckets.push_back((now, sample_delay_us));
                }
            } else {
                self.delay_buckets.push_back((now, sample_delay_us));
            }
            // Select wrapping minimum across active buckets.
            let mut min_opt: Option<u32> = None;
            for &(_, v) in &self.delay_buckets {
                min_opt = match min_opt {
                    None => Some(v),
                    Some(cur) if (v.wrapping_sub(cur) as i32) < 0 => Some(v),
                    Some(cur) => Some(cur),
                };
            }
            self.base_delay_us = min_opt;
        }
        let base = self.base_delay_us.unwrap_or(sample_delay_us);
        // Signed wrapping difference prevents collapse on clock skew or 71.5-min u32 wraps.
        let queueing_delay = (sample_delay_us.wrapping_sub(base) as i32).max(0) as i64;
        let off_target = (LEDBAT_TARGET_US - queueing_delay) as f64 / LEDBAT_TARGET_US as f64;
        let delta = (off_target * (bytes_acked as f64) * (MAX_PACKET_PAYLOAD as f64))
            / (self.cwnd.max(MIN_CWND) as f64);
        let next = (self.cwnd as f64 + delta).clamp(MIN_CWND as f64, MAX_CWND as f64);
        self.cwnd = next as usize;

        let rtt_ms = rtt.as_secs_f64() * 1000.0;
        self.srtt_ms = self.srtt_ms * 0.875 + rtt_ms * 0.125;
        self.rto = Duration::from_millis((self.srtt_ms * 2.5).clamp(150.0, 5000.0) as u64);
    }

    pub fn on_loss(&mut self) {
        self.cwnd = (self.cwnd / 2).max(MIN_CWND);
        self.rto = (self.rto * 2).min(Duration::from_secs(6));
    }
}

struct ConnSlot {
    tx: mpsc::Sender<UtpPacket>,
    last_activity: Instant,
    syn_seq: Option<u16>,
    syn_ack_seq: u16,
}

struct HalfOpenSlot {
    peer_init_seq: u16,
    our_init_seq: u16,
    send_id: u16,
    created_at: Instant,
    bad_probes: u8,
}

/// Shared UDP µTP endpoint demultiplexing connections by `(remote_addr, recv_conn_id)`.
pub struct UtpEndpoint {
    pub local_port: u16,
    socket: Arc<UdpSocket>,
    gate: Arc<NetworkGate>,
    conns: Arc<Mutex<HashMap<(SocketAddr, u16), ConnSlot>>>,
    half_open: Arc<Mutex<HashMap<(SocketAddr, u16), HalfOpenSlot>>>,
    accept_rx: Mutex<Option<mpsc::Receiver<UtpConnection>>>,
    stop_tx: watch::Sender<bool>,
}

impl UtpEndpoint {
    pub async fn bind(bind_addr: SocketAddr, gate: Arc<NetworkGate>) -> Result<Arc<Self>> {
        let socket = Arc::new(UdpSocket::bind(bind_addr).await?);
        let local_port = socket.local_addr()?.port();
        let conns: Arc<Mutex<HashMap<(SocketAddr, u16), ConnSlot>>> =
            Arc::new(Mutex::new(HashMap::new()));
        let half_open: Arc<Mutex<HashMap<(SocketAddr, u16), HalfOpenSlot>>> =
            Arc::new(Mutex::new(HashMap::new()));
        let (accept_tx, accept_rx) = mpsc::channel(64);
        let (stop_tx, mut stop_rx) = watch::channel(false);

        let ep = Arc::new(Self {
            local_port,
            socket: socket.clone(),
            gate: gate.clone(),
            conns: conns.clone(),
            half_open: half_open.clone(),
            accept_rx: Mutex::new(Some(accept_rx)),
            stop_tx,
        });

        let ep_weak = Arc::downgrade(&ep);
        let mut syn_window: VecDeque<Instant> = VecDeque::new();
        tokio::spawn(async move {
            let mut buf = vec![0u8; 2048];
            loop {
                tokio::select! {
                    _ = stop_rx.changed() => {
                        if *stop_rx.borrow() {
                            break;
                        }
                    }
                    r = socket.recv_from(&mut buf) => {
                        let Ok((n, src)) = r else { continue };
                        if gate.check_ip(src.ip()).is_err() || gate.proxy_config().blocks_direct_peers() {
                            continue;
                        }
                        let Some(pkt) = UtpPacket::decode(&buf[..n]) else {
                            continue;
                        };
                        let lookup_id = if pkt.packet_type == ST_SYN {
                            pkt.connection_id.wrapping_add(1)
                        } else {
                            pkt.connection_id
                        };
                        let existing = conns
                            .lock()
                            .get_mut(&(src, lookup_id))
                            .map(|c| {
                                c.last_activity = Instant::now();
                                (c.tx.clone(), c.syn_seq, c.syn_ack_seq)
                            });
                        if let Some((tx, syn_seq, syn_ack_seq)) = existing {
                            if pkt.packet_type == ST_SYN && syn_seq == Some(pkt.seq_nr) {
                                // Re-ACK duplicate ST_SYN for established connections.
                                let state_pkt = UtpPacket {
                                    packet_type: ST_STATE,
                                    version: UTP_VERSION,
                                    extension: 0,
                                    connection_id: pkt.connection_id,
                                    timestamp_us: now_micros(),
                                    timestamp_diff_us: now_micros().wrapping_sub(pkt.timestamp_us),
                                    wnd_size: RECV_WINDOW_BYTES,
                                    seq_nr: syn_ack_seq,
                                    ack_nr: pkt.seq_nr,
                                    payload: Vec::new(),
                                };
                                let _ = socket.send_to(&state_pkt.encode(), src).await;
                            } else {
                                let _ = tx.try_send(pkt);
                            }
                            continue;
                        }

                        if pkt.packet_type == ST_SYN {
                            let recv_id = pkt.connection_id.wrapping_add(1);
                            let send_id = pkt.connection_id;
                            let now = Instant::now();
                            // Check if duplicate ST_SYN matches an existing half-open entry (re-ACK it).
                            let dup_our_seq = {
                                let mut ho = half_open.lock();
                                ho.retain(|_, s| now.duration_since(s.created_at) < HALF_OPEN_TTL);
                                ho.get(&(src, recv_id)).and_then(|s| {
                                    if s.peer_init_seq == pkt.seq_nr {
                                        Some(s.our_init_seq)
                                    } else {
                                        None
                                    }
                                })
                            };
                            if let Some(our_seq) = dup_our_seq {
                                let state_pkt = UtpPacket {
                                    packet_type: ST_STATE,
                                    version: UTP_VERSION,
                                    extension: 0,
                                    connection_id: send_id,
                                    timestamp_us: now_micros(),
                                    timestamp_diff_us: now_micros().wrapping_sub(pkt.timestamp_us),
                                    wnd_size: RECV_WINDOW_BYTES,
                                    seq_nr: our_seq,
                                    ack_nr: pkt.seq_nr,
                                    payload: Vec::new(),
                                };
                                let _ = socket.send_to(&state_pkt.encode(), src).await;
                                continue;
                            }
                            // Global incoming ST_SYN rate limit (P0-R5).
                            while let Some(&ts) = syn_window.front() {
                                if now.duration_since(ts) > Duration::from_secs(1) {
                                    syn_window.pop_front();
                                } else {
                                    break;
                                }
                            }
                            if syn_window.len() >= MAX_SYN_PER_SEC {
                                continue;
                            }
                            let our_init_seq = OsRng.next_u32() as u16;
                            let accepted = {
                                let mut ho = half_open.lock();
                                let per_ip = ho.keys().filter(|(a, _)| a.ip() == src.ip()).count();
                                let total_conns = conns.lock().len();
                                if total_conns >= MAX_UTP_CONNS
                                    || ho.len() >= MAX_HALF_OPEN_CONNS
                                    || per_ip >= MAX_HALF_OPEN_PER_IP
                                    || ho.contains_key(&(src, recv_id))
                                {
                                    false
                                } else {
                                    ho.insert(
                                        (src, recv_id),
                                        HalfOpenSlot {
                                            peer_init_seq: pkt.seq_nr,
                                            our_init_seq,
                                            send_id,
                                            created_at: now,
                                            bad_probes: 0,
                                        },
                                    );
                                    true
                                }
                            };
                            if accepted {
                                syn_window.push_back(now);
                                let state_pkt = UtpPacket {
                                    packet_type: ST_STATE,
                                    version: UTP_VERSION,
                                    extension: 0,
                                    connection_id: send_id,
                                    timestamp_us: now_micros(),
                                    timestamp_diff_us: now_micros().wrapping_sub(pkt.timestamp_us),
                                    wnd_size: RECV_WINDOW_BYTES,
                                    seq_nr: our_init_seq,
                                    ack_nr: pkt.seq_nr,
                                    payload: Vec::new(),
                                };
                                let _ = socket.send_to(&state_pkt.encode(), src).await;
                            }
                        } else if matches!(pkt.packet_type, ST_DATA | ST_STATE) {
                            // Promote half-open only once peer proves source-IP reachability with matching our_init_seq ack_nr.
                            let promoted = {
                                let now = Instant::now();
                                let mut ho = half_open.lock();
                                ho.retain(|_, s| now.duration_since(s.created_at) < HALF_OPEN_TTL);
                                if let Some(slot) = ho.get_mut(&(src, pkt.connection_id)) {
                                    let ack_ok = pkt.ack_nr == slot.our_init_seq
                                        || pkt.ack_nr == slot.our_init_seq.wrapping_sub(1);
                                    let valid_followup = match pkt.packet_type {
                                        ST_DATA => {
                                            pkt.seq_nr == slot.peer_init_seq.wrapping_add(1) && ack_ok
                                        }
                                        ST_STATE => pkt.ack_nr == slot.our_init_seq,
                                        _ => false,
                                    };
                                    if valid_followup {
                                        ho.remove(&(src, pkt.connection_id))
                                    } else {
                                        slot.bad_probes = slot.bad_probes.saturating_add(1);
                                        if slot.bad_probes >= 2 {
                                            ho.remove(&(src, pkt.connection_id));
                                        }
                                        None
                                    }
                                } else {
                                    None
                                }
                            };
                            if let (Some(slot), Some(ep_arc)) = (promoted, ep_weak.upgrade()) {
                                let (tx, rx) = mpsc::channel(256);
                                let inserted = {
                                    let mut map = conns.lock();
                                    let now = Instant::now();
                                    map.retain(|_, s| {
                                        !s.tx.is_closed()
                                            && now.duration_since(s.last_activity)
                                                < Duration::from_secs(600)
                                    });
                                    let per_ip = map.keys().filter(|(a, _)| a.ip() == src.ip()).count();
                                    if map.len() >= MAX_UTP_CONNS
                                        || per_ip >= MAX_UTP_CONNS_PER_IP
                                        || map.contains_key(&(src, pkt.connection_id))
                                    {
                                        false
                                    } else {
                                        map.insert(
                                            (src, pkt.connection_id),
                                            ConnSlot {
                                                tx: tx.clone(),
                                                last_activity: now,
                                                syn_seq: Some(slot.peer_init_seq),
                                                syn_ack_seq: slot.our_init_seq,
                                            },
                                        );
                                        true
                                    }
                                };
                                if inserted {
                                    let conn = UtpConnection::new(
                                        ep_arc,
                                        src,
                                        pkt.connection_id,
                                        slot.send_id,
                                        slot.peer_init_seq,
                                        slot.our_init_seq,
                                        rx,
                                    );
                                    conn.state.lock().peer_wnd_size = pkt.wnd_size as usize;
                                    let _ = tx.try_send(pkt);
                                    if accept_tx.try_send(conn).is_err() {
                                        conns.lock().remove(&(src, slot.send_id.wrapping_add(1)));
                                    }
                                }
                            }
                        }
                    }
                }
            }
        });

        Ok(ep)
    }

    pub fn take_accept_rx(&self) -> Option<mpsc::Receiver<UtpConnection>> {
        self.accept_rx.lock().take()
    }

    pub async fn connect(self: &Arc<Self>, addr: SocketAddr, timeout: Duration) -> Result<UtpConnection> {
        self.gate.check_ip(addr.ip())?;
        if self.gate.proxy_config().blocks_direct_peers() {
            return Err(DriftError::Proxy(
                "uTP disabled while SOCKS5/HTTP proxy is active".into(),
            ));
        }
        let init_seq = OsRng.next_u32() as u16;
        let (tx, mut rx) = mpsc::channel(256);
        let (recv_id, send_id) = {
            let mut map = self.conns.lock();
            if map.len() >= MAX_UTP_CONNS {
                return Err(DriftError::Network("uTP connection table full".into()));
            }
            let mut chosen = None;
            for _ in 0..8 {
                let candidate = (OsRng.next_u32() & 0xfffe) as u16;
                if !map.contains_key(&(addr, candidate)) {
                    chosen = Some(candidate);
                    break;
                }
            }
            let Some(rid) = chosen else {
                return Err(DriftError::Network("uTP connection id collision".into()));
            };
            map.insert(
                (addr, rid),
                ConnSlot {
                    tx,
                    last_activity: Instant::now(),
                    syn_seq: None,
                    syn_ack_seq: init_seq,
                },
            );
            (rid, rid.wrapping_add(1))
        };

        struct ConnectSlotGuard<'a> {
            conns: &'a Arc<Mutex<HashMap<(SocketAddr, u16), ConnSlot>>>,
            key: (SocketAddr, u16),
            armed: bool,
        }
        impl Drop for ConnectSlotGuard<'_> {
            fn drop(&mut self) {
                if self.armed {
                    self.conns.lock().remove(&self.key);
                }
            }
        }
        let mut slot_guard = ConnectSlotGuard {
            conns: &self.conns,
            key: (addr, recv_id),
            armed: true,
        };

        let syn = UtpPacket {
            packet_type: ST_SYN,
            version: UTP_VERSION,
            extension: 0,
            connection_id: recv_id,
            timestamp_us: now_micros(),
            timestamp_diff_us: 0,
            wnd_size: RECV_WINDOW_BYTES,
            seq_nr: init_seq,
            ack_nr: 0,
            payload: Vec::new(),
        };
        let encoded = syn.encode();
        let deadline = tokio::time::Instant::now() + timeout;
        let per_try = (timeout / 3).max(Duration::from_millis(400));
        let mut ack_opt = None;
        for attempt in 0..3 {
            if self.gate.check_ip(addr.ip()).is_err()
                || self.gate.proxy_config().blocks_direct_peers()
            {
                return Err(DriftError::Network("uTP connect blocked".into()));
            }
            self.socket.send_to(&encoded, addr).await?;
            let wait = if attempt == 2 {
                deadline.saturating_duration_since(tokio::time::Instant::now())
            } else {
                per_try.min(deadline.saturating_duration_since(tokio::time::Instant::now()))
            };
            if wait.is_zero() {
                break;
            }
            match tokio::time::timeout(wait, rx.recv()).await {
                Ok(Some(p)) if p.packet_type == ST_STATE && p.ack_nr == init_seq => {
                    ack_opt = Some(p);
                    break;
                }
                Ok(Some(_)) => {
                    return Err(DriftError::Network("uTP SYN rejected".into()));
                }
                Ok(None) => {
                    return Err(DriftError::Network("uTP endpoint closed".into()));
                }
                Err(_) => continue,
            }
        }
        let Some(ack) = ack_opt else {
            return Err(DriftError::Network("uTP connect timed out".into()));
        };
        slot_guard.armed = false;
        let conn = UtpConnection::new(
            self.clone(),
            addr,
            recv_id,
            send_id,
            ack.seq_nr.wrapping_sub(1),
            init_seq.wrapping_add(1),
            rx,
        );
        conn.state.lock().peer_wnd_size = ack.wnd_size as usize;
        Ok(conn)
    }

    pub fn stop(&self) {
        let _ = self.stop_tx.send(true);
        self.conns.lock().clear();
        self.half_open.lock().clear();
    }
}

/// Framed message-oriented µTP connection with ordered reassembly, retransmit, and LEDBAT pacing.
pub struct UtpConnection {
    endpoint: Arc<UtpEndpoint>,
    pub remote_addr: SocketAddr,
    recv_id: u16,
    send_id: u16,
    queued_delivery_bytes: Arc<std::sync::atomic::AtomicUsize>,
    wnd_was_full: std::sync::atomic::AtomicBool,
    state: Mutex<ConnState>,
    rx: tokio::sync::Mutex<mpsc::Receiver<UtpPacket>>,
}

struct InflightPkt {
    wire: Vec<u8>,
    sent_at: Instant,
    payload_len: usize,
    retries: u8,
}

struct ConnState {
    next_seq: u16,
    last_ack_sent: u16,
    last_ack_nr: Option<u16>,
    dup_ack_count: u8,
    last_timestamp_diff_us: u32,
    peer_wnd_size: usize,
    reorder_buf: BTreeMap<u16, Vec<u8>>,
    delivered: Vec<u8>,
    inflight: HashMap<u16, InflightPkt>,
    cc: LedbatController,
    fin_seq: Option<u16>,
    closed: bool,
}

impl UtpConnection {
    fn new(
        endpoint: Arc<UtpEndpoint>,
        remote_addr: SocketAddr,
        recv_id: u16,
        send_id: u16,
        peer_init_seq: u16,
        our_next_seq: u16,
        rx: mpsc::Receiver<UtpPacket>,
    ) -> Self {
        Self {
            endpoint,
            remote_addr,
            recv_id,
            send_id,
            queued_delivery_bytes: Arc::new(std::sync::atomic::AtomicUsize::new(0)),
            wnd_was_full: std::sync::atomic::AtomicBool::new(false),
            state: Mutex::new(ConnState {
                next_seq: our_next_seq,
                last_ack_sent: peer_init_seq,
                last_ack_nr: None,
                dup_ack_count: 0,
                last_timestamp_diff_us: 0,
                peer_wnd_size: RECV_WINDOW_BYTES as usize,
                reorder_buf: BTreeMap::new(),
                delivered: Vec::new(),
                inflight: HashMap::new(),
                cc: LedbatController::default(),
                fin_seq: None,
                closed: false,
            }),
            rx: tokio::sync::Mutex::new(rx),
        }
    }

    fn advertised_wnd_size(&self) -> u32 {
        let queued = self
            .queued_delivery_bytes
            .load(std::sync::atomic::Ordering::SeqCst);
        let wnd = RECV_WINDOW_BYTES.saturating_sub(queued.min(RECV_WINDOW_BYTES as usize) as u32);
        if wnd < MAX_PACKET_PAYLOAD as u32 {
            self.wnd_was_full
                .store(true, std::sync::atomic::Ordering::SeqCst);
            let requeued = self
                .queued_delivery_bytes
                .load(std::sync::atomic::Ordering::SeqCst);
            return RECV_WINDOW_BYTES
                .saturating_sub(requeued.min(RECV_WINDOW_BYTES as usize) as u32);
        }
        wnd
    }

    fn check_egress_allowed(&self) -> Result<()> {
        self.endpoint.gate.check_ip(self.remote_addr.ip())?;
        if self.endpoint.gate.proxy_config().blocks_direct_peers() {
            return Err(DriftError::Proxy(
                "uTP egress blocked while proxy is active".into(),
            ));
        }
        Ok(())
    }

    async fn send_state(&self, peer_ts_us: u32) -> Result<()> {
        self.check_egress_allowed()?;
        let now = now_micros();
        let diff = now.wrapping_sub(peer_ts_us);
        let (seq, ack) = {
            let mut st = self.state.lock();
            st.last_timestamp_diff_us = diff;
            (st.next_seq, st.last_ack_sent)
        };
        let pkt = UtpPacket {
            packet_type: ST_STATE,
            version: UTP_VERSION,
            extension: 0,
            connection_id: self.send_id,
            timestamp_us: now,
            timestamp_diff_us: diff,
            wnd_size: self.advertised_wnd_size(),
            seq_nr: seq,
            ack_nr: ack,
            payload: Vec::new(),
        };
        self.endpoint
            .socket
            .send_to(&pkt.encode(), self.remote_addr)
            .await?;
        Ok(())
    }

    async fn send_state_keep_diff(&self) -> Result<()> {
        self.check_egress_allowed()?;
        let (seq, ack, diff) = {
            let st = self.state.lock();
            (st.next_seq, st.last_ack_sent, st.last_timestamp_diff_us)
        };
        let pkt = UtpPacket {
            packet_type: ST_STATE,
            version: UTP_VERSION,
            extension: 0,
            connection_id: self.send_id,
            timestamp_us: now_micros(),
            timestamp_diff_us: diff,
            wnd_size: self.advertised_wnd_size(),
            seq_nr: seq,
            ack_nr: ack,
            payload: Vec::new(),
        };
        self.endpoint
            .socket
            .send_to(&pkt.encode(), self.remote_addr)
            .await?;
        Ok(())
    }

    pub async fn send_bytes(&self, data: &[u8]) -> Result<()> {
        self.check_egress_allowed()?;
        let mut offset = 0usize;
        while offset < data.len() {
            // Pace sends against min(LEDBAT cwnd, peer advertised window) and send 1-byte ST_DATA zero-window probes.
            let wait_deadline = Instant::now() + Duration::from_secs(10);
            let mut zero_wnd_since: Option<Instant> = None;
            let send_len = loop {
                self.check_egress_allowed()?;
                let (action, closed) = {
                    let st = self.state.lock();
                    if st.closed {
                        (None, true)
                    } else {
                        let inflight_bytes: usize =
                            st.inflight.values().map(|p| p.payload_len).sum();
                        if st.peer_wnd_size == 0 {
                            if inflight_bytes == 0 {
                                let since = *zero_wnd_since.get_or_insert_with(Instant::now);
                                if since.elapsed() >= Duration::from_millis(500) {
                                    zero_wnd_since = Some(Instant::now());
                                    (Some(1usize), false)
                                } else {
                                    (None, false)
                                }
                            } else {
                                (None, false)
                            }
                        } else {
                            zero_wnd_since = None;
                            let want = (data.len() - offset).min(MAX_PACKET_PAYLOAD);
                            let eff_win = st.cc.cwnd.min(st.peer_wnd_size);
                            let avail = eff_win.saturating_sub(inflight_bytes);
                            if avail >= want {
                                (Some(want), false)
                            } else if inflight_bytes == 0 {
                                (Some(want.min(st.peer_wnd_size)), false)
                            } else {
                                (None, false)
                            }
                        }
                    }
                };
                if closed {
                    return Err(DriftError::Network("uTP connection closed".into()));
                }
                if let Some(n) = action {
                    break n;
                }
                if Instant::now() >= wait_deadline {
                    return Err(DriftError::Network("uTP send window stalled".into()));
                }
                tokio::time::sleep(Duration::from_millis(5)).await;
            };
            let chunk = &data[offset..offset + send_len];
            let (seq, ack, diff) = {
                let mut st = self.state.lock();
                if st.closed {
                    return Err(DriftError::Network("uTP connection closed".into()));
                }
                let s = st.next_seq;
                st.next_seq = st.next_seq.wrapping_add(1);
                (s, st.last_ack_sent, st.last_timestamp_diff_us)
            };
            let pkt = UtpPacket {
                packet_type: ST_DATA,
                version: UTP_VERSION,
                extension: 0,
                connection_id: self.send_id,
                timestamp_us: now_micros(),
                timestamp_diff_us: diff,
                wnd_size: self.advertised_wnd_size(),
                seq_nr: seq,
                ack_nr: ack,
                payload: chunk.to_vec(),
            };
            let wire = pkt.encode();
            self.state.lock().inflight.insert(
                seq,
                InflightPkt {
                    wire: wire.clone(),
                    sent_at: Instant::now(),
                    payload_len: chunk.len(),
                    retries: 0,
                },
            );
            self.endpoint
                .socket
                .send_to(&wire, self.remote_addr)
                .await?;
            offset += send_len;
        }
        Ok(())
    }

    pub async fn recv_bytes(&self, timeout: Duration) -> Result<Vec<u8>> {
        let deadline = Instant::now() + timeout;
        loop {
            self.check_egress_allowed()?;
            let next_rto = {
                let mut st = self.state.lock();
                if !st.delivered.is_empty() {
                    return Ok(std::mem::take(&mut st.delivered));
                }
                if st.closed {
                    return Err(DriftError::Network("uTP EOF".into()));
                }
                let rto = st.cc.rto;
                st.inflight.values().map(|p| p.sent_at + rto).min()
            };
            let now = Instant::now();
            if let Some(rto_at) = next_rto {
                if now >= rto_at {
                    self.retransmit_expired().await;
                    if self.state.lock().closed {
                        return Err(DriftError::Network("uTP max retries exceeded".into()));
                    }
                    continue;
                }
            }
            let effective_deadline = match next_rto {
                Some(rto_at) => deadline.min(rto_at),
                None => deadline,
            };
            let wait = effective_deadline.saturating_duration_since(now);
            if wait.is_zero() {
                if next_rto.is_some() {
                    self.retransmit_expired().await;
                    if self.state.lock().closed {
                        return Err(DriftError::Network("uTP max retries exceeded".into()));
                    }
                }
                if Instant::now() >= deadline {
                    return Err(DriftError::Network("uTP read timed out".into()));
                }
                continue;
            }
            let maybe_pkt = {
                let mut rx = self.rx.lock().await;
                tokio::time::timeout(wait, rx.recv()).await
            };
            match maybe_pkt {
                Ok(Some(pkt)) => self.process_incoming(pkt).await?,
                Ok(None) => {
                    self.state.lock().closed = true;
                    return Err(DriftError::Network("uTP channel closed".into()));
                }
                Err(_) => {
                    self.retransmit_expired().await;
                    if self.state.lock().closed {
                        return Err(DriftError::Network("uTP max retries exceeded".into()));
                    }
                    if Instant::now() >= deadline {
                        return Err(DriftError::Network("uTP read timed out".into()));
                    }
                }
            }
        }
    }

    pub async fn retransmit_expired(&self) {
        if self.check_egress_allowed().is_err() {
            self.state.lock().closed = true;
            return;
        }
        let to_resend: Vec<Vec<u8>> = {
            let mut st = self.state.lock();
            let rto = st.cc.rto;
            let now = Instant::now();
            let mut list = Vec::new();
            let mut exceeded = false;
            for pkt in st.inflight.values_mut() {
                if now.duration_since(pkt.sent_at) >= rto {
                    if pkt.retries >= MAX_RETRIES {
                        exceeded = true;
                        break;
                    }
                    pkt.retries += 1;
                    pkt.sent_at = now;
                    list.push(pkt.wire.clone());
                }
            }
            if exceeded {
                st.closed = true;
                st.inflight.clear();
                return;
            }
            if !list.is_empty() {
                st.cc.on_loss();
            }
            list
        };
        for wire in to_resend {
            if self.check_egress_allowed().is_err() {
                self.state.lock().closed = true;
                return;
            }
            let _ = self.endpoint.socket.send_to(&wire, self.remote_addr).await;
        }
    }

    async fn process_incoming(&self, pkt: UtpPacket) -> Result<()> {
        let mut need_ack = false;
        let mut fast_retx: Option<Vec<u8>> = None;
        let now = now_micros();
        {
            let mut st = self.state.lock();
            st.peer_wnd_size = pkt.wnd_size as usize;
            // Acknowledge any inflight frames <= pkt.ack_nr (wrapping arithmetic).
            let acked_seqs: Vec<u16> = st
                .inflight
                .keys()
                .copied()
                .filter(|&s| pkt.ack_nr.wrapping_sub(s) < 32_768)
                .collect();
            let had_acks = !acked_seqs.is_empty();
            for s in acked_seqs {
                if let Some(p) = st.inflight.remove(&s) {
                    st.cc.on_ack(pkt.timestamp_diff_us, p.sent_at.elapsed(), p.payload_len);
                }
            }
            if had_acks {
                st.last_ack_nr = Some(pkt.ack_nr);
                st.dup_ack_count = 0;
            } else if pkt.packet_type == ST_STATE && !st.inflight.is_empty() {
                if st.last_ack_nr == Some(pkt.ack_nr) {
                    st.dup_ack_count = st.dup_ack_count.saturating_add(1);
                    if st.dup_ack_count == 3 {
                        let missing = pkt.ack_nr.wrapping_add(1);
                        if let Some(ipkt) = st.inflight.get_mut(&missing) {
                            if ipkt.retries < MAX_RETRIES {
                                ipkt.retries += 1;
                                ipkt.sent_at = Instant::now();
                                fast_retx = Some(ipkt.wire.clone());
                                st.cc.on_loss();
                            }
                        }
                        st.dup_ack_count = 0;
                    }
                } else {
                    st.last_ack_nr = Some(pkt.ack_nr);
                    st.dup_ack_count = 1;
                }
            }

            match pkt.packet_type {
                ST_DATA => {
                    st.last_timestamp_diff_us = now.wrapping_sub(pkt.timestamp_us);
                    let queued_now = self
                        .queued_delivery_bytes
                        .load(std::sync::atomic::Ordering::SeqCst);
                    let hard_cap = (RECV_WINDOW_BYTES as usize).saturating_mul(4);
                    if queued_now >= hard_cap {
                        // Advertise zero window and keep ACKs/RTOs alive without unbounded buffering.
                        self.wnd_was_full.store(true, std::sync::atomic::Ordering::SeqCst);
                        need_ack = true;
                    } else {
                        let expected = st.last_ack_sent.wrapping_add(1);
                        if pkt.seq_nr == expected {
                            if st.fin_seq == Some(pkt.seq_nr) {
                                st.last_ack_sent = pkt.seq_nr;
                                st.closed = true;
                                st.reorder_buf.clear();
                            } else {
                                st.delivered.extend_from_slice(&pkt.payload);
                                st.last_ack_sent = pkt.seq_nr;
                                loop {
                                    let next = st.last_ack_sent.wrapping_add(1);
                                    if st.fin_seq == Some(next) {
                                        st.last_ack_sent = next;
                                        st.closed = true;
                                        st.reorder_buf.clear();
                                        break;
                                    }
                                    if let Some(chunk) = st.reorder_buf.remove(&next) {
                                        st.delivered.extend_from_slice(&chunk);
                                        st.last_ack_sent = next;
                                    } else {
                                        break;
                                    }
                                }
                                if let Some(fseq) = st.fin_seq {
                                    if st.last_ack_sent.wrapping_add(1) == fseq
                                        || st.last_ack_sent == fseq
                                    {
                                        st.last_ack_sent = fseq;
                                        st.closed = true;
                                        st.reorder_buf.clear();
                                    }
                                }
                            }
                        } else if pkt.seq_nr.wrapping_sub(expected) < 32_768
                            && st
                                .fin_seq
                                .is_none_or(|fseq| pkt.seq_nr.wrapping_sub(fseq) >= 32_768)
                            && st.reorder_buf.len() < MAX_REORDER_PACKETS
                        {
                            st.reorder_buf.entry(pkt.seq_nr).or_insert(pkt.payload);
                        }
                        need_ack = true;
                    }
                }
                ST_FIN => {
                    need_ack = true;
                    let expected = st.last_ack_sent.wrapping_add(1);
                    if pkt.seq_nr == expected {
                        st.last_ack_sent = pkt.seq_nr;
                        st.closed = true;
                        st.reorder_buf.clear();
                    } else if st.reorder_buf.is_empty() && pkt.seq_nr == st.last_ack_sent {
                        st.closed = true;
                    } else if pkt.seq_nr.wrapping_sub(expected) < 32_768
                        && st.fin_seq.is_none()
                    {
                        st.fin_seq = Some(pkt.seq_nr);
                        let fseq = pkt.seq_nr;
                        st.reorder_buf
                            .retain(|&k, _| k.wrapping_sub(fseq) >= 32_768);
                    }
                }
                ST_RESET => {
                    st.closed = true;
                }
                _ => {}
            }
        }
        if let Some(wire) = fast_retx {
            if self.check_egress_allowed().is_ok() {
                let _ = self.endpoint.socket.send_to(&wire, self.remote_addr).await;
            }
        }
        if need_ack {
            let _ = self.send_state(pkt.timestamp_us).await;
        }
        Ok(())
    }

    pub async fn close(&self) {
        let (seq, ack, diff) = {
            let mut st = self.state.lock();
            st.closed = true;
            (st.next_seq, st.last_ack_sent, st.last_timestamp_diff_us)
        };
        if self.check_egress_allowed().is_ok() {
            let fin = UtpPacket {
                packet_type: ST_FIN,
                version: UTP_VERSION,
                extension: 0,
                connection_id: self.send_id,
                timestamp_us: now_micros(),
                timestamp_diff_us: diff,
                wnd_size: self.advertised_wnd_size(),
                seq_nr: seq,
                ack_nr: ack,
                payload: Vec::new(),
            };
            let _ = self
                .endpoint
                .socket
                .send_to(&fin.encode(), self.remote_addr)
                .await;
        }
        self.endpoint
            .conns
            .lock()
            .remove(&(self.remote_addr, self.recv_id));
    }

    /// Adapt this µTP connection into a `tokio::io::{AsyncRead, AsyncWrite}` stream
    /// compatible with `PeerStream::plain_io` and MSE/PE encryption.
    pub fn into_stream(self) -> UtpStream {
        let (app_io, bridge_io) = tokio::io::duplex(64 * 1024);
        let queued = self.queued_delivery_bytes.clone();
        let queued_w = queued.clone();
        let conn = Arc::new(self);
        let conn_r = conn.clone();
        let conn_notify = conn.clone();
        let conn_w = conn;
        let (mut bridge_r, mut bridge_w) = tokio::io::split(bridge_io);
        let (deliver_tx, mut deliver_rx) = mpsc::channel::<Vec<u8>>(64);
        // Separate writer task drains into app duplex without blocking uTP ACKs/retransmits.
        tokio::spawn(async move {
            use tokio::io::AsyncWriteExt;
            let wnd_thresh = RECV_WINDOW_BYTES as usize;
            while let Some(data) = deliver_rx.recv().await {
                let len = data.len();
                let res = bridge_w.write_all(&data).await;
                let prev = queued_w.fetch_sub(len, std::sync::atomic::Ordering::SeqCst);
                if res.is_err() {
                    break;
                }
                let now_queued = prev.saturating_sub(len);
                if now_queued <= wnd_thresh / 2
                    && conn_notify
                        .wnd_was_full
                        .swap(false, std::sync::atomic::Ordering::SeqCst)
                    && !conn_notify.state.lock().closed
                {
                    let _ = conn_notify.send_state_keep_diff().await;
                }
            }
            let _ = bridge_w.shutdown().await;
        });
        tokio::spawn(async move {
            let mut idle_since = Instant::now();
            let mut pending: std::collections::VecDeque<Vec<u8>> = std::collections::VecDeque::new();
            let mut pending_bytes = 0usize;
            let mut eof_drain = false;
            loop {
                if deliver_tx.is_closed() {
                    break;
                }
                if pending.front().is_some() {
                    match deliver_tx.try_reserve() {
                        Ok(permit) => {
                            let item = pending.pop_front().unwrap();
                            pending_bytes = pending_bytes.saturating_sub(item.len());
                            permit.send(item);
                            continue;
                        }
                        Err(mpsc::error::TrySendError::Closed(_)) => break,
                        Err(mpsc::error::TrySendError::Full(_)) => {
                            // Keep draining uTP socket for ACKs/RTOs while waiting for space.
                        }
                    }
                }
                let poll_ms = if pending.is_empty() && conn_r.state.lock().inflight.is_empty() {
                    250
                } else {
                    50
                };
                match conn_r.recv_bytes(Duration::from_millis(poll_ms)).await {
                    Ok(data) if !data.is_empty() => {
                        idle_since = Instant::now();
                        let len = data.len();
                        queued.fetch_add(len, std::sync::atomic::Ordering::SeqCst);
                        pending_bytes = pending_bytes.saturating_add(len);
                        pending.push_back(data);
                    }
                    Ok(_) => continue,
                    Err(e) => {
                        let msg = e.to_string();
                        if msg.contains("read timed out")
                            && !conn_r.state.lock().closed
                            && conn_r.check_egress_allowed().is_ok()
                            && idle_since.elapsed() < Duration::from_secs(180)
                        {
                            continue;
                        }
                        if msg.contains("EOF") {
                            eof_drain = true;
                        }
                        break;
                    }
                }
            }
            if eof_drain {
                while let Some(item) = pending.pop_front() {
                    let len = item.len();
                    pending_bytes = pending_bytes.saturating_sub(len);
                    if deliver_tx.send(item).await.is_err() {
                        queued.fetch_sub(len, std::sync::atomic::Ordering::SeqCst);
                        break;
                    }
                }
            }
            if pending_bytes > 0 {
                queued.fetch_sub(pending_bytes, std::sync::atomic::Ordering::SeqCst);
            }
        });
        tokio::spawn(async move {
            use tokio::io::AsyncReadExt;
            let mut buf = vec![0u8; 4096];
            loop {
                match bridge_r.read(&mut buf).await {
                    Ok(0) | Err(_) => break,
                    Ok(n) => {
                        if conn_w.send_bytes(&buf[..n]).await.is_err() {
                            break;
                        }
                    }
                }
            }
            conn_w.close().await;
        });
        UtpStream { inner: app_io }
    }
}

pub struct UtpStream {
    inner: tokio::io::DuplexStream,
}

impl tokio::io::AsyncRead for UtpStream {
    fn poll_read(
        mut self: std::pin::Pin<&mut Self>,
        cx: &mut std::task::Context<'_>,
        buf: &mut tokio::io::ReadBuf<'_>,
    ) -> std::task::Poll<std::io::Result<()>> {
        std::pin::Pin::new(&mut self.inner).poll_read(cx, buf)
    }
}

impl tokio::io::AsyncWrite for UtpStream {
    fn poll_write(
        mut self: std::pin::Pin<&mut Self>,
        cx: &mut std::task::Context<'_>,
        buf: &[u8],
    ) -> std::task::Poll<std::io::Result<usize>> {
        std::pin::Pin::new(&mut self.inner).poll_write(cx, buf)
    }

    fn poll_flush(
        mut self: std::pin::Pin<&mut Self>,
        cx: &mut std::task::Context<'_>,
    ) -> std::task::Poll<std::io::Result<()>> {
        std::pin::Pin::new(&mut self.inner).poll_flush(cx)
    }

    fn poll_shutdown(
        mut self: std::pin::Pin<&mut Self>,
        cx: &mut std::task::Context<'_>,
    ) -> std::task::Poll<std::io::Result<()>> {
        std::pin::Pin::new(&mut self.inner).poll_shutdown(cx)
    }
}

impl Drop for UtpConnection {
    fn drop(&mut self) {
        self.endpoint
            .conns
            .lock()
            .remove(&(self.remote_addr, self.recv_id));
    }
}

fn now_micros() -> u32 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_micros() as u32
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn utp_header_roundtrip_and_ledbat_response() {
        let pkt = UtpPacket {
            packet_type: ST_DATA,
            version: UTP_VERSION,
            extension: 0,
            connection_id: 0x1234,
            timestamp_us: 100_000,
            timestamp_diff_us: 25_000,
            wnd_size: 65_536,
            seq_nr: 7,
            ack_nr: 6,
            payload: b"hello utp".to_vec(),
        };
        let decoded = UtpPacket::decode(&pkt.encode()).unwrap();
        assert_eq!(decoded, pkt);

        let mut cc = LedbatController::default();
        let initial = cc.cwnd;
        cc.on_ack(50_000, Duration::from_millis(40), MAX_PACKET_PAYLOAD);
        assert!(cc.cwnd > initial);
        cc.on_ack(300_000, Duration::from_millis(200), MAX_PACKET_PAYLOAD);
        assert!(cc.cwnd < initial + 2 * MAX_PACKET_PAYLOAD);
    }

    #[tokio::test]
    async fn utp_loopback_handshake_and_ordered_transfer() {
        let gate = NetworkGate::new();
        let server = UtpEndpoint::bind("127.0.0.1:0".parse().unwrap(), gate.clone())
            .await
            .unwrap();
        let client = UtpEndpoint::bind("127.0.0.1:0".parse().unwrap(), gate)
            .await
            .unwrap();
        let mut accept_rx = server.take_accept_rx().unwrap();

        let srv_addr: SocketAddr = format!("127.0.0.1:{}", server.local_port).parse().unwrap();
        let srv_task = tokio::spawn(async move {
            let conn = tokio::time::timeout(Duration::from_secs(3), accept_rx.recv())
                .await
                .unwrap()
                .unwrap();
            let got = conn.recv_bytes(Duration::from_secs(3)).await.unwrap();
            assert_eq!(got, b"drift-utp-payload");
            conn.send_bytes(b"utp-ack-ok").await.unwrap();
            tokio::time::sleep(Duration::from_millis(40)).await;
        });

        let c_conn = client.connect(srv_addr, Duration::from_secs(3)).await.unwrap();
        c_conn.send_bytes(b"drift-utp-payload").await.unwrap();
        let reply = c_conn.recv_bytes(Duration::from_secs(3)).await.unwrap();
        assert_eq!(reply, b"utp-ack-ok");
        c_conn.close().await;
        srv_task.await.unwrap();
        server.stop();
        client.stop();
    }

    #[tokio::test]
    async fn utp_rejects_st_data_with_wrong_ack_nr() {
        let gate = NetworkGate::new();
        let server = UtpEndpoint::bind("127.0.0.1:0".parse().unwrap(), gate)
            .await
            .unwrap();
        let mut accept_rx = server.take_accept_rx().unwrap();
        let srv_addr: SocketAddr = format!("127.0.0.1:{}", server.local_port).parse().unwrap();

        let raw = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let syn_id: u16 = 0x4242;
        let syn = UtpPacket {
            packet_type: ST_SYN,
            version: UTP_VERSION,
            extension: 0,
            connection_id: syn_id,
            timestamp_us: now_micros(),
            timestamp_diff_us: 0,
            wnd_size: RECV_WINDOW_BYTES,
            seq_nr: 100,
            ack_nr: 0,
            payload: Vec::new(),
        };
        raw.send_to(&syn.encode(), srv_addr).await.unwrap();

        let mut buf = [0u8; 1500];
        let (n, _) = tokio::time::timeout(Duration::from_secs(2), raw.recv_from(&mut buf))
            .await
            .unwrap()
            .unwrap();
        let state_pkt = UtpPacket::decode(&buf[..n]).unwrap();
        assert_eq!(state_pkt.packet_type, ST_STATE);

        // Send ST_DATA with an incorrect ack_nr (off by +7 from our_init_seq).
        let bad_data = UtpPacket {
            packet_type: ST_DATA,
            version: UTP_VERSION,
            extension: 0,
            connection_id: syn_id.wrapping_add(1),
            timestamp_us: now_micros(),
            timestamp_diff_us: 0,
            wnd_size: RECV_WINDOW_BYTES,
            seq_nr: 101,
            ack_nr: state_pkt.seq_nr.wrapping_add(7),
            payload: b"spoofed".to_vec(),
        };
        raw.send_to(&bad_data.encode(), srv_addr).await.unwrap();
        let res = tokio::time::timeout(Duration::from_millis(150), accept_rx.recv()).await;
        assert!(res.is_err(), "ST_DATA with wrong ack_nr must not promote");
        assert_eq!(server.half_open.lock().len(), 1);

        // Second invalid probe must evict the HalfOpenSlot completely.
        raw.send_to(&bad_data.encode(), srv_addr).await.unwrap();
        tokio::time::sleep(Duration::from_millis(100)).await;
        assert!(server.half_open.lock().is_empty(), "2nd bad probe must evict half-open slot");

        // Cancelling connect() against a silent UDP socket forces mid-flight drop; ConnectSlotGuard must release the slot.
        let silent = tokio::net::UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let silent_addr = silent.local_addr().unwrap();
        let gate = NetworkGate::new();
        let client = UtpEndpoint::bind("127.0.0.1:0".parse().unwrap(), gate)
            .await
            .unwrap();
        let drop_fut = client.connect(silent_addr, Duration::from_secs(10));
        let res = tokio::time::timeout(Duration::from_millis(50), drop_fut).await;
        assert!(res.is_err(), "connect to silent socket must time out while waiting for SYN-ACK");
        assert!(client.conns.lock().is_empty(), "cancelled connect() must not leak conns slot");
        client.stop();
        server.stop();
    }

    #[tokio::test]
    async fn fin_defers_close_until_missing_data_and_wnd_latch_keeps_diff() {
        let gate = NetworkGate::new();
        let ep = UtpEndpoint::bind("127.0.0.1:0".parse().unwrap(), gate).await.unwrap();
        let peer_sock = tokio::net::UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let peer_addr = peer_sock.local_addr().unwrap();
        let (_tx, rx) = mpsc::channel(8);
        let conn = UtpConnection::new(ep, peer_addr, 100, 101, 10, 1, rx);

        conn.state.lock().last_timestamp_diff_us = 42_000;
        let pkt12 = UtpPacket {
            packet_type: ST_DATA,
            version: UTP_VERSION,
            extension: 0,
            connection_id: 100,
            timestamp_us: now_micros(),
            timestamp_diff_us: 0,
            wnd_size: RECV_WINDOW_BYTES,
            seq_nr: 12,
            ack_nr: 0,
            payload: b"world".to_vec(),
        };
        let pkt_fin = UtpPacket {
            packet_type: ST_FIN,
            version: UTP_VERSION,
            extension: 0,
            connection_id: 100,
            timestamp_us: now_micros(),
            timestamp_diff_us: 0,
            wnd_size: RECV_WINDOW_BYTES,
            seq_nr: 13,
            ack_nr: 0,
            payload: Vec::new(),
        };
        conn.process_incoming(pkt12).await.unwrap();
        conn.process_incoming(pkt_fin).await.unwrap();
        assert!(!conn.state.lock().closed, "FIN ahead of missing DATA must not close early");
        assert_eq!(conn.state.lock().fin_seq, Some(13));

        let pkt14 = UtpPacket {
            packet_type: ST_DATA,
            version: UTP_VERSION,
            extension: 0,
            connection_id: 100,
            timestamp_us: now_micros(),
            timestamp_diff_us: 0,
            wnd_size: RECV_WINDOW_BYTES,
            seq_nr: 14,
            ack_nr: 0,
            payload: b"extra".to_vec(),
        };
        conn.process_incoming(pkt14).await.unwrap();
        assert!(!conn.state.lock().reorder_buf.contains_key(&14), "post-FIN data must be dropped");

        let pkt11 = UtpPacket {
            packet_type: ST_DATA,
            version: UTP_VERSION,
            extension: 0,
            connection_id: 100,
            timestamp_us: now_micros(),
            timestamp_diff_us: 0,
            wnd_size: RECV_WINDOW_BYTES,
            seq_nr: 11,
            ack_nr: 0,
            payload: b"hello".to_vec(),
        };
        conn.process_incoming(pkt11).await.unwrap();
        assert!(conn.state.lock().closed, "FIN must close once contiguous seq completes");
        assert_eq!(conn.state.lock().last_ack_sent, 13, "last_ack_sent must advance over FIN");
        assert_eq!(conn.state.lock().delivered, b"helloworld");

        conn.queued_delivery_bytes.store(
            RECV_WINDOW_BYTES as usize - 100,
            std::sync::atomic::Ordering::SeqCst,
        );
        assert!(conn.advertised_wnd_size() < MAX_PACKET_PAYLOAD as u32);
        assert!(conn.wnd_was_full.load(std::sync::atomic::Ordering::SeqCst));
        conn.state.lock().last_timestamp_diff_us = 12_345;
        conn.send_state_keep_diff().await.unwrap();
        assert_eq!(conn.state.lock().last_timestamp_diff_us, 12_345);
    }

    #[tokio::test]
    async fn sender_respects_zero_window_and_probes_with_one_byte_data() {
        let gate = NetworkGate::new();
        let ep = UtpEndpoint::bind("127.0.0.1:0".parse().unwrap(), gate).await.unwrap();
        let peer_sock = tokio::net::UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let peer_addr = peer_sock.local_addr().unwrap();
        let (_tx, rx) = mpsc::channel(8);
        let conn = Arc::new(UtpConnection::new(ep, peer_addr, 200, 201, 1, 1, rx));

        conn.state.lock().peer_wnd_size = 0;
        let conn_send = conn.clone();
        let send_task = tokio::spawn(async move {
            conn_send.send_bytes(b"blocked").await
        });

        let mut buf = [0u8; 2048];
        // No immediate ST_DATA burst while peer_wnd_size == 0.
        assert!(
            tokio::time::timeout(Duration::from_millis(200), peer_sock.recv_from(&mut buf))
                .await
                .is_err(),
            "must pause before sending zero-window persist probe"
        );

        let (n, _) = tokio::time::timeout(Duration::from_millis(800), peer_sock.recv_from(&mut buf))
            .await
            .expect("must send 1-byte ST_DATA zero-window probe after 500ms")
            .unwrap();
        let pkt = UtpPacket::decode(&buf[..n]).unwrap();
        assert_eq!(pkt.packet_type, ST_DATA, "persist probe must be ST_DATA so BEP 29 peers reply");
        assert_eq!(pkt.payload, b"b", "persist probe must carry exactly 1 byte");

        // Reopen window and confirm remaining payload flows cleanly.
        conn.state.lock().peer_wnd_size = MAX_PACKET_PAYLOAD;
        let (n2, _) = tokio::time::timeout(Duration::from_millis(500), peer_sock.recv_from(&mut buf))
            .await
            .expect("must send remaining ST_DATA after window reopens")
            .unwrap();
        let pkt2 = UtpPacket::decode(&buf[..n2]).unwrap();
        assert_eq!(pkt2.packet_type, ST_DATA);
        assert_eq!(pkt2.payload, b"locked");
        send_task.await.unwrap().unwrap();
    }
}
