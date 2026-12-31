use crate::metainfo::{FilePriority, TorrentMeta};
use crate::wire::BLOCK_SIZE;
use rand::seq::SliceRandom;
use std::collections::{HashMap, HashSet};
use std::net::SocketAddr;
use std::time::Instant;

const DEFAULT_MAX_ACTIVE_PIECES: usize = 8;
const MAX_ACTIVE_BYTES: usize = 32 * 1024 * 1024;
const MAX_PAROLE_ACTIVE_BYTES: usize = 32 * 1024 * 1024;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct BlockReq {
    pub piece: u32,
    pub begin: u32,
    pub length: u32,
}

pub type CompletedPiece = (Vec<u8>, HashSet<std::net::IpAddr>);
pub type RecordBlockOutcome = (bool, Option<CompletedPiece>, Vec<BlockReq>);

#[derive(Debug)]
struct ActivePiece {
    data: Vec<u8>,
    received: Vec<bool>,
    requested: Vec<Option<Instant>>,
    /// Duplicate requests issued during endgame so Cancel frames can be emitted on completion.
    dup_requested: HashSet<usize>,
    /// Distinct peer IPs that supplied accepted blocks for this piece.
    contributors: HashSet<std::net::IpAddr>,
    /// If set, only this paroled IP may supply blocks for this piece (solo-piece isolation).
    parole_owner: Option<std::net::IpAddr>,
    opened_at: Instant,
    last_progress: Instant,
    block_count: usize,
    piece_size: u32,
}

impl ActivePiece {
    fn new(piece_size: u32, parole_owner: Option<std::net::IpAddr>) -> Self {
        let block_count = (piece_size as usize).div_ceil(BLOCK_SIZE as usize);
        let now = Instant::now();
        Self {
            data: vec![0u8; piece_size as usize],
            received: vec![false; block_count],
            requested: vec![None; block_count],
            dup_requested: HashSet::new(),
            contributors: HashSet::new(),
            parole_owner,
            opened_at: now,
            last_progress: now,
            block_count,
            piece_size,
        }
    }

    fn block_bounds(&self, block_idx: usize) -> (u32, u32) {
        let begin = block_idx as u32 * BLOCK_SIZE;
        let len = (self.piece_size - begin).min(BLOCK_SIZE);
        (begin, len)
    }

    fn is_complete(&self) -> bool {
        self.received.iter().all(|&r| r)
    }

    fn has_missing_unrequested(&self) -> bool {
        for i in 0..self.block_count {
            if !self.received[i] && self.requested[i].is_none() {
                return true;
            }
        }
        false
    }
}

/// Piece & 16 KiB block picker with rarest-first (true random tie-break), sequential,
/// first/last edge priority, dynamic streaming seek cursor, RAM-capped active pieces,
/// endgame Cancel tracking, BEP 47 padding exclusion, and BEP 16 super-seeding.
pub struct PiecePicker {
    pub piece_count: usize,
    pub piece_length: u64,
    pub total_length: u64,
    /// Explicit per-piece lengths (populated for pure BEP 52 v2 where each file's last piece may be shorter).
    per_piece_sizes: Option<Vec<u32>>,
    have: Vec<bool>,
    piece_priority: Vec<FilePriority>,
    edge_pieces: HashSet<usize>,
    active: HashMap<u32, ActivePiece>,
    /// Pieces currently undergoing async hash verification / disk write so they are not re-downloaded.
    verifying: HashSet<usize>,
    /// Peers implicated in multi-contributor corrupt pieces; decaying strikes (isolated onto solo pieces until 0).
    parole_strikes: HashMap<std::net::IpAddr, u8>,
    availability: Vec<u32>,
    /// Shuffled index permutation used for unbiased tie-breaking without re-shuffling per block.
    tie_order: Vec<usize>,
    pub sequential: bool,
    pub first_last_priority: bool,
    pub max_active_pieces: usize,
    pub max_active_bytes: usize,
    pub super_seed: bool,
    /// BEP 16: piece currently offered to each peer `(peer -> (piece, offered_at))` + offer count.
    super_seed_offered: HashMap<SocketAddr, (u32, Instant)>,
    super_seed_counts: HashMap<u32, u32>,
    stream_window: Option<(usize, usize)>,
    /// Bounded RAM-only Direct Play window (`Some(max_pieces)` for ephemeral RAM torrents).
    pub ram_window_pieces: Option<usize>,
    /// Last active streaming cursor floor (kept on clear so ephemeral RAM never re-downloads piece 0).
    stream_floor: usize,
    meta_files: Vec<(u64, u64, bool)>, // (offset, length, is_padding)
}

impl PiecePicker {
    pub fn new(meta: &TorrentMeta, have: Vec<bool>, priorities: &[FilePriority]) -> Self {
        let piece_count = meta.piece_count();
        let mut h = have;
        if h.len() != piece_count {
            h = vec![false; piece_count];
        }
        let per_piece_sizes = if meta.version == crate::metainfo::TorrentVersion::V2 {
            let mut sizes = Vec::with_capacity(piece_count);
            let mut overflowed = false;
            'outer: for f in &meta.files {
                if f.is_padding || f.length == 0 {
                    continue;
                }
                let mut rem = f.length;
                while rem > 0 {
                    if sizes.len() >= piece_count {
                        overflowed = true;
                        break 'outer;
                    }
                    let take = rem.min(meta.piece_length) as u32;
                    sizes.push(take);
                    rem -= take as u64;
                }
            }
            if !overflowed && sizes.len() == piece_count {
                Some(sizes)
            } else {
                None
            }
        } else {
            None
        };
        let mut tie_order: Vec<usize> = (0..piece_count).collect();
        tie_order.shuffle(&mut rand::thread_rng());
        let meta_files = meta
            .files
            .iter()
            .map(|f| (f.offset, f.length, f.is_padding))
            .collect();
        let mut picker = Self {
            piece_count,
            piece_length: meta.piece_length,
            total_length: meta.total_length,
            per_piece_sizes,
            have: h,
            piece_priority: vec![FilePriority::Normal; piece_count],
            edge_pieces: HashSet::new(),
            active: HashMap::new(),
            verifying: HashSet::new(),
            parole_strikes: HashMap::new(),
            availability: vec![0; piece_count],
            tie_order,
            sequential: false,
            first_last_priority: true,
            max_active_pieces: DEFAULT_MAX_ACTIVE_PIECES,
            max_active_bytes: MAX_ACTIVE_BYTES,
            super_seed: false,
            super_seed_offered: HashMap::new(),
            super_seed_counts: HashMap::new(),
            stream_window: None,
            ram_window_pieces: None,
            stream_floor: 0,
            meta_files,
        };
        picker.recompute_priorities(priorities);
        picker
    }

    pub fn recompute_priorities(&mut self, file_priorities: &[FilePriority]) {
        self.piece_priority.fill(FilePriority::Skip);
        self.edge_pieces.clear();
        if self.piece_count == 0 {
            self.active.clear();
            return;
        }
        for (idx, &(offset, length, is_padding)) in self.meta_files.iter().enumerate() {
            let prio = file_priorities.get(idx).copied().unwrap_or(FilePriority::Normal);
            if is_padding || prio == FilePriority::Skip || length == 0 {
                continue;
            }
            let start = (offset / self.piece_length) as usize;
            let end = ((offset + length - 1) / self.piece_length) as usize;
            let end = end.min(self.piece_count - 1);
            for slot in &mut self.piece_priority[start..=end] {
                if prio > *slot {
                    *slot = prio;
                }
            }
            self.edge_pieces.insert(start);
            self.edge_pieces.insert((start + 1).min(end));
            self.edge_pieces.insert(end);
            self.edge_pieces.insert(end.saturating_sub(1).max(start));
        }
        // Evict active pieces belonging solely to newly skipped files so remaining files never starve.
        self.active.retain(|&pid, _| {
            self.piece_priority
                .get(pid as usize)
                .copied()
                .unwrap_or(FilePriority::Skip)
                != FilePriority::Skip
        });
    }

    pub fn active_bytes(&self) -> usize {
        self.active
            .values()
            .filter(|ap| ap.parole_owner.is_none())
            .map(|ap| ap.piece_size as usize)
            .sum()
    }

    fn normal_active_count(&self) -> usize {
        self.active.values().filter(|ap| ap.parole_owner.is_none()).count()
    }

    fn parole_active_count(&self) -> usize {
        self.active.values().filter(|ap| ap.parole_owner.is_some()).count()
    }

    fn can_open_active(&self, next_piece_size: usize) -> bool {
        self.normal_active_count() == 0
            || (self.normal_active_count() < self.max_active_pieces
                && self.active_bytes().saturating_add(next_piece_size) <= self.max_active_bytes)
    }

    fn evict_out_of_window_for(&mut self, needed_bytes: usize, win_start: usize, win_end: usize) {
        while self.normal_active_count() >= self.max_active_pieces
            || self.active_bytes().saturating_add(needed_bytes) > self.max_active_bytes
        {
            let candidate = self
                .active
                .iter()
                .filter(|(_, ap)| ap.parole_owner.is_none())
                .map(|(&pid, _)| pid)
                .filter(|&pid| {
                    let p = pid as usize;
                    p < win_start || p >= win_end
                })
                .max_by_key(|&pid| {
                    let p = pid as usize;
                    if p < win_start {
                        win_start - p
                    } else {
                        p.saturating_sub(win_end)
                    }
                });
            if let Some(evict_id) = candidate {
                self.active.remove(&evict_id);
            } else {
                break;
            }
        }
    }

    pub fn parole_contributors(&mut self, contributors: &HashSet<std::net::IpAddr>) {
        if contributors.len() > 1 {
            for &ip in contributors {
                if self.parole_strikes.contains_key(&ip) || self.parole_strikes.len() < 1024 {
                    self.parole_strikes.insert(ip, 2);
                }
            }
        }
    }

    pub fn clear_parole(&mut self, ip: std::net::IpAddr) {
        let mut cleared = false;
        if let Some(strikes) = self.parole_strikes.get_mut(&ip) {
            if *strikes <= 1 {
                self.parole_strikes.remove(&ip);
                cleared = true;
            } else {
                *strikes -= 1;
            }
        }
        if cleared {
            for ap in self.active.values_mut() {
                if ap.parole_owner == Some(ip) {
                    ap.parole_owner = None;
                }
            }
        }
    }

    pub fn remove_parole(&mut self, ip: std::net::IpAddr) {
        self.parole_strikes.remove(&ip);
        for ap in self.active.values_mut() {
            if ap.parole_owner == Some(ip) {
                ap.parole_owner = None;
            }
        }
    }

    pub fn is_paroled(&self, ip: std::net::IpAddr) -> bool {
        self.parole_strikes.contains_key(&ip)
    }

    fn parole_active_bytes(&self) -> usize {
        self.active
            .values()
            .filter(|ap| ap.parole_owner.is_some())
            .map(|ap| ap.data.len())
            .sum()
    }

    /// Discard any active parole piece owned by `ip` so honest peers can pick it again.
    pub fn release_parole_owner(&mut self, ip: std::net::IpAddr) {
        self.active.retain(|_, ap| ap.parole_owner != Some(ip));
    }

    /// Discard a single parole piece owned by `ip` if it has no remaining inflight requests.
    pub fn release_parole_piece_if_idle(&mut self, piece: u32, ip: std::net::IpAddr) {
        let should_remove = self.active.get(&piece).is_some_and(|ap| {
            ap.parole_owner == Some(ip)
                && (0..ap.block_count).all(|i| ap.received[i] || ap.requested[i].is_none())
        });
        if should_remove {
            self.active.remove(&piece);
        }
    }

    /// Discard all parole pieces owned by `ip` that currently have no pending block requests.
    pub fn release_idle_parole_pieces_for_ip(&mut self, ip: std::net::IpAddr) {
        self.active.retain(|_, ap| {
            if ap.parole_owner != Some(ip) {
                return true;
            }
            (0..ap.block_count).any(|i| !ap.received[i] && ap.requested[i].is_some())
        });
    }

    pub fn set_stream_window(&mut self, start_piece: usize, window_len: usize) {
        let clamped_start = start_piece.min(self.piece_count);
        let end = clamped_start.saturating_add(window_len).min(self.piece_count);
        self.stream_floor = clamped_start;
        self.stream_window = Some((clamped_start, end));
        if self.active.len() >= self.max_active_pieces || self.active_bytes() > self.max_active_bytes
        {
            self.evict_out_of_window_for(0, clamped_start, end);
        }
    }

    pub fn clear_stream_window(&mut self) {
        self.stream_window = None;
    }

    fn active_ram_range(&self) -> Option<(usize, usize)> {
        let max_ram = self.ram_window_pieces?;
        let start = self
            .stream_window
            .map(|(s, _)| s)
            .unwrap_or(self.stream_floor)
            .min(self.piece_count);
        let cap = max_ram.saturating_sub(2).max(1);
        let end = start.saturating_add(cap).min(self.piece_count);
        Some((start, end))
    }

    pub fn set_super_seed(&mut self, enabled: bool) {
        self.super_seed = enabled;
        if !enabled {
            self.super_seed_offered.clear();
            self.super_seed_counts.clear();
        }
    }

    /// BEP 16: pick the least-distributed piece we have that `peer` lacks.
    /// Wait until a *different* peer advertises the previously offered piece (or 30s timeout)
    /// before offering another piece to `peer`.
    pub fn pick_super_seed_piece(
        &mut self,
        peer: SocketAddr,
        peer_bits: &[bool],
        other_peer_has_fn: impl Fn(usize) -> bool,
    ) -> Option<u32> {
        if !self.super_seed {
            return None;
        }
        let prev_piece = self.super_seed_offered.get(&peer).map(|&(p, _)| p);
        if let Some(&(prev, offered_at)) = self.super_seed_offered.get(&peer) {
            if !other_peer_has_fn(prev as usize) && offered_at.elapsed() < std::time::Duration::from_secs(30) {
                return None;
            }
        }
        let mut best: Option<(u32, u32, usize)> = None;
        for &p in &self.tie_order {
            if !self.have[p]
                || peer_bits.get(p).copied().unwrap_or(false)
                || prev_piece == Some(p as u32)
            {
                continue;
            }
            let offered = self.super_seed_counts.get(&(p as u32)).copied().unwrap_or(0);
            let avail = self.availability[p];
            let cand = (offered, avail, p);
            if best.map(|b| (cand.0, cand.1) < (b.0, b.1)).unwrap_or(true) {
                best = Some(cand);
            }
        }
        if let Some((_, _, p)) = best {
            let pid = p as u32;
            self.super_seed_offered.insert(peer, (pid, Instant::now()));
            *self.super_seed_counts.entry(pid).or_insert(0) += 1;
            Some(pid)
        } else {
            None
        }
    }

    pub fn super_seed_offered_piece(&self, peer: &SocketAddr) -> Option<u32> {
        self.super_seed_offered.get(peer).map(|&(p, _)| p)
    }

    pub fn on_super_seed_peer_left(&mut self, peer: &SocketAddr) {
        self.super_seed_offered.remove(peer);
    }

    pub fn piece_size(&self, index: usize) -> u32 {
        if let Some(ref sizes) = self.per_piece_sizes {
            if let Some(&sz) = sizes.get(index) {
                return sz;
            }
        }
        if index + 1 < self.piece_count {
            self.piece_length as u32
        } else {
            let rem = self.total_length % self.piece_length;
            if rem == 0 && self.total_length > 0 {
                self.piece_length as u32
            } else {
                rem as u32
            }
        }
    }

    pub fn have_slice(&self) -> &[bool] {
        &self.have
    }

    pub fn has_piece(&self, index: usize) -> bool {
        self.have.get(index).copied().unwrap_or(false)
    }

    pub fn mark_verified(&mut self, index: usize) {
        if let Some(slot) = self.have.get_mut(index) {
            *slot = true;
        }
        self.active.remove(&(index as u32));
        self.verifying.remove(&index);
    }

    pub fn clear_piece(&mut self, index: usize) {
        if let Some(slot) = self.have.get_mut(index) {
            *slot = false;
        }
        self.active.remove(&(index as u32));
        self.verifying.remove(&index);
    }

    pub fn mark_corrupt(&mut self, index: usize) {
        self.active.remove(&(index as u32));
        self.verifying.remove(&index);
    }

    pub fn add_peer_bitfield(&mut self, bits: &[bool]) {
        for (i, &b) in bits.iter().enumerate() {
            if b {
                if let Some(cnt) = self.availability.get_mut(i) {
                    *cnt = cnt.saturating_add(1);
                }
            }
        }
    }

    pub fn add_peer_have(&mut self, index: usize) {
        if let Some(cnt) = self.availability.get_mut(index) {
            *cnt = cnt.saturating_add(1);
        }
    }

    pub fn remove_peer_bitfield(&mut self, bits: &[bool]) {
        for (i, &b) in bits.iter().enumerate() {
            if b {
                if let Some(cnt) = self.availability.get_mut(i) {
                    *cnt = cnt.saturating_sub(1);
                }
            }
        }
    }

    pub fn remaining_selected_bytes(&self) -> u64 {
        let mut left = 0u64;
        for i in 0..self.piece_count {
            if !self.have[i] && self.piece_priority[i] != FilePriority::Skip {
                left += self.piece_size(i) as u64;
            }
        }
        left
    }

    pub fn is_selected_complete(&self) -> bool {
        for i in 0..self.piece_count {
            if !self.have[i] && self.piece_priority[i] != FilePriority::Skip {
                return false;
            }
        }
        true
    }

    pub fn remaining_all_bytes(&self) -> u64 {
        let mut left = 0u64;
        for i in 0..self.piece_count {
            if !self.have[i] {
                left += self.piece_size(i) as u64;
            }
        }
        left
    }

    pub fn is_all_complete(&self) -> bool {
        self.piece_count > 0 && self.have.iter().all(|&h| h)
    }

    pub fn completed_selected_bytes(&self) -> u64 {
        let mut done = 0u64;
        for i in 0..self.piece_count {
            if self.have[i] && self.piece_priority[i] != FilePriority::Skip {
                done += self.piece_size(i) as u64;
            }
        }
        done
    }

    pub fn selected_total_bytes(&self) -> u64 {
        let mut total = 0u64;
        for i in 0..self.piece_count {
            if self.piece_priority[i] != FilePriority::Skip {
                total += self.piece_size(i) as u64;
            }
        }
        total
    }

    pub fn downloading_piece_indices(&self) -> Vec<usize> {
        self.active.keys().map(|&k| k as usize).collect()
    }

    pub fn has_needed_from_peer(&self, peer_bits: &[bool]) -> bool {
        for i in 0..self.piece_count {
            if !self.have[i]
                && self.piece_priority[i] != FilePriority::Skip
                && peer_bits.get(i).copied().unwrap_or(false)
            {
                return true;
            }
        }
        false
    }

    pub fn in_endgame(&self) -> bool {
        let mut missing = 0usize;
        for i in 0..self.piece_count {
            if !self.have[i] && self.piece_priority[i] != FilePriority::Skip {
                missing += 1;
                if missing > 4 {
                    return false;
                }
            }
        }
        missing > 0
            && self
                .active
                .values()
                .filter(|a| a.parole_owner.is_none())
                .all(|a| !a.has_missing_unrequested())
    }

    pub fn expire_stale_requests(&mut self, max_age_secs: u64) {
        let now = Instant::now();
        let mut abandoned_parole = Vec::new();
        for (&pid, piece) in self.active.iter_mut() {
            for i in 0..piece.block_count {
                if !piece.received[i] {
                    if let Some(ts) = piece.requested[i] {
                        if now.duration_since(ts).as_secs() >= max_age_secs {
                            piece.requested[i] = None;
                        }
                    }
                }
            }
            if piece.parole_owner.is_some() {
                let hard_cap_secs = max_age_secs
                    .saturating_mul(4)
                    .max(((piece.piece_size as u64) / (16 * 1024)).saturating_mul(2))
                    .min(600);
                if now.duration_since(piece.last_progress).as_secs() >= max_age_secs
                    || now.duration_since(piece.opened_at).as_secs() >= hard_cap_secs
                {
                    abandoned_parole.push(pid);
                }
            }
        }
        for pid in abandoned_parole {
            self.active.remove(&pid);
        }
    }

    pub fn next_requests(
        &mut self,
        peer_bits: &[bool],
        max_requests: usize,
        already_requested: &HashSet<BlockReq>,
    ) -> Vec<BlockReq> {
        self.next_requests_for_peer(peer_bits, max_requests, already_requested, None)
    }

    pub fn next_requests_for_peer(
        &mut self,
        peer_bits: &[bool],
        max_requests: usize,
        already_requested: &HashSet<BlockReq>,
        peer_ip: Option<std::net::IpAddr>,
    ) -> Vec<BlockReq> {
        let mut out = Vec::new();
        let now = Instant::now();
        let is_paroled = peer_ip
            .map(|ip| self.parole_strikes.contains_key(&ip))
            .unwrap_or(false);

        // Paroled peer: strictly 1 solo piece exclusively owned by this IP
        // so poisoners are isolated onto solo pieces and banned cleanly.
        if is_paroled {
            let ip = peer_ip.unwrap();
            if let Some(&pid) = self
                .active
                .iter()
                .find(|&(_, ap)| ap.parole_owner == Some(ip))
                .map(|(pid, _)| pid)
            {
                if self.can_pick(pid as usize, peer_bits) {
                    self.pick_from_piece(pid, max_requests, now, &mut out, Some(ip));
                }
                return out;
            }
            // Do not open new parole pieces during active endgame.
            if self.in_endgame() && !self.active.is_empty() {
                return out;
            }
            // Keep at most 2 concurrent parole pieces and cap total parole RAM at 32 MiB (allow 1 piece if empty).
            let parole_count = self.parole_active_count();
            if parole_count >= 2 {
                return out;
            }
            let cur_parole_bytes = self.parole_active_bytes();
            let parole_fits = |sz: usize, count: usize| {
                count == 0 || cur_parole_bytes.saturating_add(sz) <= MAX_PAROLE_ACTIVE_BYTES
            };
            let in_stream_window = |p: usize| {
                self.stream_window
                    .is_some_and(|(sw_s, sw_e)| p >= sw_s && p < sw_e.min(self.piece_count))
            };
            let ram_range = self.active_ram_range();
            let mut next_pid = if let Some((rs, re)) = ram_range {
                (rs..re).rev().find(|&p| {
                    self.can_pick(p, peer_bits)
                        && !self.active.contains_key(&(p as u32))
                        && parole_fits(self.piece_size(p) as usize, parole_count)
                })
            } else {
                (0..self.piece_count)
                    .filter(|&p| {
                        !in_stream_window(p)
                            && self.can_pick(p, peer_bits)
                            && !self.active.contains_key(&(p as u32))
                            && parole_fits(self.piece_size(p) as usize, parole_count)
                    })
                    .min_by_key(|&p| match self.piece_priority[p] {
                        FilePriority::High => 0u8,
                        FilePriority::Normal => 1,
                        FilePriority::Low => 2,
                        FilePriority::Skip => 3,
                    })
                    .or_else(|| {
                        let (sw_s, sw_e) = self.stream_window?;
                        let end = sw_e.min(self.piece_count);
                        if sw_s >= end {
                            return None;
                        }
                        (sw_s..end)
                            .filter(|&p| {
                                self.can_pick(p, peer_bits)
                                    && !self.active.contains_key(&(p as u32))
                                    && parole_fits(self.piece_size(p) as usize, parole_count)
                            })
                            .min_by_key(|&p| {
                                let rank = match self.piece_priority[p] {
                                    FilePriority::High => 0u8,
                                    FilePriority::Normal => 1,
                                    FilePriority::Low => 2,
                                    FilePriority::Skip => 3,
                                };
                                (rank, std::cmp::Reverse(p))
                            })
                    })
            };
            // Recycle an idle normal partial piece (discarding mixed untrusted bytes) when no fresh piece exists.
            if next_pid.is_none() {
                let is_recyclable = |pid: u32, ap: &ActivePiece, allow_in_window: bool| {
                    ap.parole_owner.is_none()
                        && (allow_in_window || !in_stream_window(pid as usize))
                        && (0..ap.block_count).all(|i| ap.received[i] || ap.requested[i].is_none())
                        && now.duration_since(ap.last_progress) >= std::time::Duration::from_secs(15)
                        && self.can_pick(pid as usize, peer_bits)
                        && parole_fits(self.piece_size(pid as usize) as usize, parole_count)
                };
                let recyclable = self
                    .active
                    .iter()
                    .find(|&(&pid, ap)| is_recyclable(pid, ap, false))
                    .or_else(|| {
                        self.active
                            .iter()
                            .find(|&(&pid, ap)| is_recyclable(pid, ap, true))
                    })
                    .map(|(&pid, _)| pid);
                if let Some(pid) = recyclable {
                    self.active.remove(&pid);
                    next_pid = Some(pid as usize);
                }
            }
            if let Some(p) = next_pid {
                self.pick_from_piece(p as u32, max_requests, now, &mut out, Some(ip));
            }
            return out;
        }

        // 1. Prioritize streaming cursor pieces while enforcing total active byte budget.
        if let Some((sw_start, sw_end)) = self.stream_window {
            for p in sw_start..sw_end {
                if out.len() >= max_requests {
                    return out;
                }
                if self.can_pick(p, peer_bits) {
                    if let Some(ap) = self.active.get(&(p as u32)) {
                        if ap.parole_owner.is_some() {
                            continue;
                        }
                    } else {
                        let sz = self.piece_size(p) as usize;
                        if !self.can_open_active(sz) {
                            self.evict_out_of_window_for(sz, sw_start, sw_end);
                        }
                        if !self.can_open_active(sz) {
                            break;
                        }
                    }
                    self.pick_from_piece(p as u32, max_requests - out.len(), now, &mut out, None);
                }
            }
        }

        // 2. Continue already active pieces first (skipping pieces owned by a paroled peer).
        let mut active_ids: Vec<u32> = self
            .active
            .iter()
            .filter(|(_, ap)| ap.parole_owner.is_none())
            .map(|(&pid, _)| pid)
            .collect();
        active_ids.sort_unstable();
        for pid in active_ids {
            if out.len() >= max_requests {
                return out;
            }
            if self.can_pick(pid as usize, peer_bits) {
                self.pick_from_piece(pid, max_requests - out.len(), now, &mut out, None);
            }
        }

        // 3. Open new pieces only up to max_active_pieces AND max_active_bytes to cap RAM on mobile.
        if self.normal_active_count() < self.max_active_pieces
            && self.active_bytes() < self.max_active_bytes
        {
            let ram_range = self.active_ram_range();
            let mut candidates: Vec<usize> = if let Some((rs, re)) = ram_range {
                (rs..re)
                    .filter(|&p| self.can_pick(p, peer_bits) && !self.active.contains_key(&(p as u32)))
                    .collect()
            } else if self.sequential {
                (0..self.piece_count)
                    .filter(|&p| self.can_pick(p, peer_bits) && !self.active.contains_key(&(p as u32)))
                    .collect()
            } else {
                // Iterate in pre-shuffled order so equal availability/priority stays truly random.
                self.tie_order
                    .iter()
                    .copied()
                    .filter(|&p| self.can_pick(p, peer_bits) && !self.active.contains_key(&(p as u32)))
                    .collect()
            };

            // Stable sort preserves `tie_order` random permutation on ties!
            candidates.sort_by_key(|&p| {
                let prio_rank = match self.piece_priority[p] {
                    FilePriority::High => 0u8,
                    FilePriority::Normal => 1,
                    FilePriority::Low => 2,
                    FilePriority::Skip => 3,
                };
                let stream_rank = match self.stream_window {
                    Some((s, e)) if p >= s && p < e => 0u8,
                    _ => 1,
                };
                let edge_rank = if ram_range.is_none()
                    && self.first_last_priority
                    && self.edge_pieces.contains(&p)
                {
                    0u8
                } else {
                    1
                };
                let order_rank = if self.sequential || ram_range.is_some() {
                    p as u32
                } else {
                    self.availability[p]
                };
                (stream_rank, prio_rank, edge_rank, order_rank)
            });

            for p in candidates {
                if out.len() >= max_requests {
                    break;
                }
                let sz = self.piece_size(p) as usize;
                if !self.can_open_active(sz) {
                    break;
                }
                self.pick_from_piece(p as u32, max_requests - out.len(), now, &mut out, None);
            }
        }

        // 4. Endgame mode: allow duplicate requests and record them so Cancel frames are sent.
        if out.is_empty() && self.in_endgame() {
            for (&pid, ap) in &mut self.active {
                if ap.parole_owner.is_some() || !peer_bits.get(pid as usize).copied().unwrap_or(false)
                {
                    continue;
                }
                for bi in 0..ap.block_count {
                    if !ap.received[bi] {
                        let (begin, length) = ap.block_bounds(bi);
                        let req = BlockReq {
                            piece: pid,
                            begin,
                            length,
                        };
                        if !already_requested.contains(&req) {
                            ap.dup_requested.insert(bi);
                            out.push(req);
                            if out.len() >= max_requests {
                                return out;
                            }
                        }
                    }
                }
            }
        }

        out
    }

    fn can_pick(&self, p: usize, peer_bits: &[bool]) -> bool {
        p < self.piece_count
            && !self.have[p]
            && !self.verifying.contains(&p)
            && self.piece_priority[p] != FilePriority::Skip
            && peer_bits.get(p).copied().unwrap_or(false)
    }

    fn pick_from_piece(
        &mut self,
        pid: u32,
        limit: usize,
        now: Instant,
        out: &mut Vec<BlockReq>,
        parole_owner: Option<std::net::IpAddr>,
    ) {
        let size = self.piece_size(pid as usize);
        let ap = self
            .active
            .entry(pid)
            .or_insert_with(|| ActivePiece::new(size, parole_owner));
        let mut added = 0usize;
        for bi in 0..ap.block_count {
            if added >= limit {
                break;
            }
            if !ap.received[bi] && ap.requested[bi].is_none() {
                let (begin, length) = ap.block_bounds(bi);
                ap.requested[bi] = Some(now);
                out.push(BlockReq {
                    piece: pid,
                    begin,
                    length,
                });
                added += 1;
            }
        }
    }

    pub fn release_request(&mut self, req: &BlockReq) {
        if let Some(ap) = self.active.get_mut(&req.piece) {
            let bi = (req.begin / BLOCK_SIZE) as usize;
            if bi < ap.block_count && !ap.received[bi] {
                ap.requested[bi] = None;
            }
        }
    }

    pub fn next_wanted_piece(&self) -> Option<usize> {
        if let Some((rs, re)) = self.active_ram_range() {
            return (rs..re).find(|&i| {
                !self.have[i]
                    && !self.verifying.contains(&i)
                    && self.piece_priority[i] != FilePriority::Skip
            });
        }
        if let Some((s, e)) = self.stream_window {
            if let Some(p) = (s..e.min(self.piece_count)).find(|&i| {
                !self.have[i]
                    && !self.verifying.contains(&i)
                    && self.piece_priority[i] != FilePriority::Skip
            }) {
                return Some(p);
            }
        }
        (0..self.piece_count).find(|&i| {
            !self.have[i]
                && !self.verifying.contains(&i)
                && self.piece_priority[i] != FilePriority::Skip
        })
    }

    /// Record an incoming block with optional peer attribution, returning
    /// `(accepted, Some((completed_piece_bytes, contributors)), endgame_cancel_list)`.
    pub fn record_block_from_peer(
        &mut self,
        piece: u32,
        begin: u32,
        block: &[u8],
        peer_ip: Option<std::net::IpAddr>,
    ) -> RecordBlockOutcome {
        if self.has_piece(piece as usize) || self.verifying.contains(&(piece as usize)) {
            return (false, None, Vec::new());
        }
        let Some(ap) = self.active.get_mut(&piece) else {
            return (false, None, Vec::new());
        };
        if let Some(owner) = ap.parole_owner {
            if peer_ip != Some(owner) {
                return (false, None, Vec::new());
            }
        }
        let bi = (begin / BLOCK_SIZE) as usize;
        if bi >= ap.block_count || ap.received[bi] {
            return (false, None, Vec::new());
        }
        // Per-peer solicitation is enforced via `inflight.remove(&req)` in session.rs so an
        // unvalidated RejectRequest or slow-peer timeout cannot discard an honest peer's reply.
        let (expected_begin, expected_len) = ap.block_bounds(bi);
        if begin != expected_begin || block.len() != expected_len as usize {
            return (false, None, Vec::new());
        }
        let start = begin as usize;
        ap.data[start..start + block.len()].copy_from_slice(block);
        ap.received[bi] = true;
        ap.last_progress = Instant::now();
        if let Some(ip) = peer_ip {
            ap.contributors.insert(ip);
        }
        let cancels = if ap.dup_requested.remove(&bi) {
            vec![BlockReq {
                piece,
                begin,
                length: expected_len,
            }]
        } else {
            Vec::new()
        };
        if ap.is_complete() {
            if let Some(completed) = self.active.remove(&piece) {
                self.verifying.insert(piece as usize);
                return (true, Some((completed.data, completed.contributors)), cancels);
            }
        }
        (true, None, cancels)
    }

    /// Record an incoming block, returning `(accepted, completed_piece_bytes, endgame_cancel_list)`.
    pub fn record_block_with_cancels(
        &mut self,
        piece: u32,
        begin: u32,
        block: &[u8],
    ) -> (bool, Option<Vec<u8>>, Vec<BlockReq>) {
        let (acc, done, cancels) = self.record_block_from_peer(piece, begin, block, None);
        (acc, done.map(|(data, _)| data), cancels)
    }

    pub fn record_block(&mut self, piece: u32, begin: u32, block: &[u8]) -> Option<Vec<u8>> {
        self.record_block_with_cancels(piece, begin, block).1
    }
}

/// GCRA-paced rate limiter (bytes per second; `0` = unlimited).
/// Preserves exact spacing across concurrent callers without discarding debt.
pub struct RateLimiter {
    limit_bps: u64,
    next_free_at: Instant,
}

impl RateLimiter {
    pub fn new(limit_bps: u64) -> Self {
        Self {
            limit_bps,
            next_free_at: Instant::now(),
        }
    }

    pub fn set_limit(&mut self, limit_bps: u64) {
        if limit_bps != self.limit_bps {
            self.limit_bps = limit_bps;
            self.next_free_at = self.next_free_at.min(Instant::now());
        }
    }

    pub fn limit(&self) -> u64 {
        self.limit_bps
    }

    /// Attempt to reserve a GCRA slot for `bytes`.
    /// Returns `(sleep_duration, reserved)`. If the wait exceeds 10s, defers advancing
    /// `next_free_at` so callers sleep briefly and re-check without accumulating stale debt.
    pub fn reserve_step(&mut self, bytes: u64) -> (std::time::Duration, bool) {
        if self.limit_bps == 0 || bytes == 0 {
            return (std::time::Duration::ZERO, true);
        }
        let now = Instant::now();
        let burst_bytes = self.limit_bps.max(16_384);
        let burst_dur =
            std::time::Duration::from_secs_f64((burst_bytes as f64 / self.limit_bps as f64).min(1.0));
        let earliest = now.checked_sub(burst_dur).unwrap_or(now);
        let base = self.next_free_at.max(earliest);
        let wait = base.saturating_duration_since(now);
        if wait > std::time::Duration::from_secs(10) {
            return (std::time::Duration::from_secs(2), false);
        }
        let cost = std::time::Duration::from_secs_f64(bytes as f64 / self.limit_bps as f64);
        self.next_free_at = base + cost;
        (wait, true)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::metainfo::{create_torrent, CreateTorrentOptions, TorrentVersion};

    #[test]
    fn picker_caps_active_pieces_and_supports_super_seed_and_cancels() {
        let tmp = tempfile::tempdir().unwrap();
        let fp = tmp.path().join("data.bin");
        std::fs::write(&fp, vec![0x42u8; 16_384 * 12]).unwrap();
        let (_, meta, _) = create_torrent(
            &fp,
            CreateTorrentOptions {
                piece_length: 16_384,
                version: TorrentVersion::V1,
                ..Default::default()
            },
            |_| {},
        )
        .unwrap();

        let mut pk = PiecePicker::new(&meta, vec![false; 12], &[FilePriority::Normal]);
        pk.max_active_pieces = 2;
        pk.first_last_priority = false;
        let bits = vec![true; 12];
        let reqs = pk.next_requests(&bits, 8, &HashSet::new());
        assert_eq!(reqs.len(), 2);
        assert_eq!(pk.downloading_piece_indices().len(), 2);

        // Verify clear_piece & super-seed
        pk.mark_verified(0);
        assert!(pk.has_piece(0));
        pk.clear_piece(0);
        assert!(!pk.has_piece(0));
        pk.mark_verified(0);
        pk.set_super_seed(true);
        let p1: SocketAddr = "127.0.0.1:1001".parse().unwrap();
        assert_eq!(pk.pick_super_seed_piece(p1, &[false; 12], |_| false), Some(0));
        assert_eq!(pk.pick_super_seed_piece(p1, &[false; 12], |_| false), None);
        assert_eq!(pk.pick_super_seed_piece(p1, &[false; 12], |_| true), None); // no other unoffered piece
    }

    #[test]
    fn ephemeral_ram_window_prevents_piece_zero_thrash() {
        let tmp = tempfile::tempdir().unwrap();
        let fp = tmp.path().join("movie.bin");
        std::fs::write(&fp, vec![0x55u8; 16_384 * 30]).unwrap();
        let (_, meta, _) = create_torrent(
            &fp,
            CreateTorrentOptions {
                piece_length: 16_384,
                version: TorrentVersion::V1,
                ..Default::default()
            },
            |_| {},
        )
        .unwrap();

        let mut pk = PiecePicker::new(&meta, vec![false; 30], &[FilePriority::Normal]);
        pk.sequential = true;
        pk.ram_window_pieces = Some(8);
        pk.set_stream_window(10, 4);
        pk.clear_piece(0);

        let reqs = pk.next_requests(&[true; 30], 10, &HashSet::new());
        assert!(!reqs.is_empty());
        assert!(reqs.iter().all(|r| r.piece >= 10 && r.piece < 16));
        assert_eq!(pk.next_wanted_piece(), Some(10));

        // Seeking backward to 0 re-allows piece 0.
        pk.set_stream_window(0, 4);
        let reqs_back = pk.next_requests(&[true; 30], 4, &HashSet::new());
        assert!(reqs_back.iter().any(|r| r.piece == 0));
    }

    #[test]
    fn evicts_skipped_active_pieces_rejects_unsolicited_and_isolates_parole() {
        let tmp = tempfile::tempdir().unwrap();
        let d = tmp.path().join("multi");
        std::fs::create_dir_all(&d).unwrap();
        std::fs::write(d.join("a.bin"), vec![1u8; 32_768]).unwrap();
        std::fs::write(d.join("b.bin"), vec![2u8; 32_768]).unwrap();
        let (_, meta, _) = create_torrent(
            &d,
            CreateTorrentOptions {
                piece_length: 32_768,
                version: TorrentVersion::V1,
                ..Default::default()
            },
            |_| {},
        )
        .unwrap();

        let mut pk = PiecePicker::new(&meta, vec![false; 2], &[FilePriority::Normal, FilePriority::Normal]);
        pk.max_active_pieces = 1;
        pk.sequential = true;
        pk.first_last_priority = false;
        let ip1: std::net::IpAddr = "203.0.113.1".parse().unwrap();
        let ip2: std::net::IpAddr = "203.0.113.2".parse().unwrap();

        // Request only block 0 of piece 0.
        let r0 = pk.next_requests_for_peer(&[true, true], 1, &HashSet::new(), Some(ip1));
        assert_eq!(r0.len(), 1);
        assert_eq!(r0[0].piece, 0);
        // Unsolicited block on an inactive piece must be rejected.
        let (acc_inactive, _, _) = pk.record_block_from_peer(1, 0, &[0u8; 16_384], Some(ip2));
        assert!(!acc_inactive);
        // Skipping file 0 must evict piece 0 from active so file 1 (piece 1) can start immediately.
        pk.recompute_priorities(&[FilePriority::Skip, FilePriority::Normal]);
        let r1 = pk.next_requests_for_peer(&[true, true], 1, &HashSet::new(), Some(ip1));
        assert_eq!(r1.len(), 1);
        assert_eq!(r1[0].piece, 1);

        // Parole isolation: ip1 owns its own solo piece exclusively, ip2 cannot receive blocks from it.
        let mut c = HashSet::new();
        c.insert(ip1);
        c.insert(ip2);
        pk.parole_contributors(&c);
        pk.max_active_pieces = 2;
        pk.recompute_priorities(&[FilePriority::Normal, FilePriority::Normal]);
        let r_par1 = pk.next_requests_for_peer(&[true, true], 2, &HashSet::new(), Some(ip1));
        assert!(!r_par1.is_empty());
        let owned = r_par1[0].piece;
        let r_par2 = pk.next_requests_for_peer(&[true, true], 2, &HashSet::new(), Some(ip2));
        assert!(r_par2.iter().all(|r| r.piece != owned));
        // Wrong peer cannot deliver blocks to a parole-owned piece.
        let (acc_wrong_owner, _, _) =
            pk.record_block_from_peer(owned, 0, &[0u8; 16_384], Some(ip2));
        assert!(!acc_wrong_owner);
        // Disconnecting parole owner releases the piece so honest peers can immediately pick it.
        pk.release_parole_owner(ip1);
        pk.remove_parole(ip2);
        let r_after_release = pk.next_requests_for_peer(&[true, true], 2, &HashSet::new(), Some(ip2));
        assert!(r_after_release.iter().any(|r| r.piece == owned));
        // Decaying strikes: 2 solo good pieces required to clear parole.
        assert!(pk.is_paroled(ip1));
        pk.clear_parole(ip1);
        assert!(pk.is_paroled(ip1));
        pk.clear_parole(ip1);
        assert!(!pk.is_paroled(ip1));

        // Active byte cap prevents opening a second 32 KiB piece when budget is 32 KiB.
        let mut pk2 = PiecePicker::new(&meta, vec![false; 2], &[FilePriority::Normal, FilePriority::Normal]);
        pk2.max_active_pieces = 8;
        pk2.max_active_bytes = 32_768;
        pk2.set_stream_window(0, 2);
        let capped = pk2.next_requests(&[true, true], 8, &HashSet::new());
        assert!(capped.iter().all(|r| r.piece == 0));

        // RejectRequest / release_request must not cause honest peer replies to be discarded.
        pk2.release_request(&capped[0]);
        let (acc_honest, _, _) =
            pk2.record_block_from_peer(capped[0].piece, capped[0].begin, &[0u8; 16_384], Some(ip1));
        assert!(acc_honest);
    }

    #[test]
    fn rate_limiter_gcra_paces_concurrent_callers_accurately() {
        // 16 KiB/s cap: burst allows ~16 KiB immediately; each subsequent 16 KiB advances slot by ~1s.
        let mut rl = RateLimiter::new(16_384);
        let (w0, ok0) = rl.reserve_step(16_384);
        let (w1, ok1) = rl.reserve_step(16_384);
        let (w2, ok2) = rl.reserve_step(16_384);
        assert!(ok0 && ok1 && ok2);
        assert_eq!(w0, std::time::Duration::ZERO);
        assert!(w1.as_secs_f64() >= 0.9 && w1.as_secs_f64() <= 1.2);
        assert!(w2.as_secs_f64() >= 1.9 && w2.as_secs_f64() <= 2.2);
    }

    #[test]
    fn parole_idle_expiry_and_rate_limiter_debt_reset() {
        let dir = tempfile::tempdir().unwrap();
        let p = dir.path().join("f.bin");
        std::fs::write(&p, vec![0u8; 6 * 32_768]).unwrap();
        let (bytes, _, _) = create_torrent(
            &p,
            CreateTorrentOptions {
                piece_length: 32_768,
                version: TorrentVersion::V1,
                ..Default::default()
            },
            |_| {},
        )
        .unwrap();
        let meta = TorrentMeta::from_bencode(&bytes).unwrap();
        let mut pk = PiecePicker::new(&meta, vec![false; 6], &[FilePriority::Normal]);
        let ip1: std::net::IpAddr = "198.51.100.1".parse().unwrap();
        let ip2: std::net::IpAddr = "198.51.100.2".parse().unwrap();
        let mut c = HashSet::new();
        c.insert(ip1);
        c.insert(ip2);
        pk.parole_contributors(&c);
        let bits = vec![true; 6];
        let reqs = pk.next_requests_for_peer(&bits, 2, &HashSet::new(), Some(ip1));
        assert!(!reqs.is_empty());
        let pid = reqs[0].piece;
        for r in &reqs {
            pk.release_request(r);
        }
        // Release idle parole piece directly (simulates RejectRequest draining all inflight blocks).
        pk.release_parole_piece_if_idle(pid, ip1);
        assert!(pk.active.is_empty());

        // Aged last_progress abandons parole piece even with zero pending requests.
        let reqs2 = pk.next_requests_for_peer(&bits, 1, &HashSet::new(), Some(ip1));
        let pid2 = reqs2[0].piece;
        pk.release_request(&reqs2[0]);
        pk.active.get_mut(&pid2).unwrap().last_progress =
            Instant::now() - std::time::Duration::from_secs(35);
        pk.expire_stale_requests(30);
        assert!(!pk.active.contains_key(&pid2));

        // RateLimiter: raising limit clears stale debt immediately.
        let mut rl = RateLimiter::new(1024);
        let _ = rl.reserve_step(4096);
        let (wait_big, reserved) = rl.reserve_step(16_384);
        assert!(reserved);
        assert!(wait_big > std::time::Duration::from_secs(1));
        rl.set_limit(10_000_000);
        assert_eq!(rl.reserve_step(16_384).0, std::time::Duration::ZERO);
    }

    #[test]
    fn parole_recycles_partially_received_idle_piece() {
        let tmp = tempfile::tempdir().unwrap();
        let d = tmp.path().join("parole");
        std::fs::create_dir_all(&d).unwrap();
        std::fs::write(d.join("a.bin"), vec![1u8; 65_536]).unwrap();
        let (_, meta, _) = create_torrent(
            &d,
            CreateTorrentOptions {
                piece_length: 32_768,
                version: TorrentVersion::V1,
                ..Default::default()
            },
            |_| {},
        )
        .unwrap();
        let mut pk = PiecePicker::new(&meta, vec![false, true], &[FilePriority::Normal]);
        let bits = vec![true, true];
        let ip_good: std::net::IpAddr = "198.51.100.10".parse().unwrap();
        let ip_bad: std::net::IpAddr = "198.51.100.11".parse().unwrap();

        // Peer 1 receives block 0 of piece 0 (leaving requested[0] set alongside received[0] == true).
        let reqs = pk.next_requests_for_peer(&bits, 1, &HashSet::new(), Some(ip_good));
        assert_eq!(reqs.len(), 1);
        assert_eq!(reqs[0].piece, 0);
        assert!(
            pk.record_block_from_peer(
                reqs[0].piece,
                reqs[0].begin,
                &vec![0xAA; 16_384],
                Some(ip_good)
            )
            .0
        );
        assert!(pk.active.get(&0).unwrap().received[0]);

        // Age piece 0 past 15s and parole both peers (parole_contributors requires > 1 IP).
        pk.active.get_mut(&0).unwrap().last_progress =
            Instant::now() - std::time::Duration::from_secs(20);
        let mut contribs = HashSet::new();
        contribs.insert(ip_good);
        contribs.insert(ip_bad);
        pk.parole_contributors(&contribs);

        let recycled = pk.next_requests_for_peer(&bits, 1, &HashSet::new(), Some(ip_bad));
        assert!(!recycled.is_empty(), "paroled peer must recycle idle partial piece");
        assert_eq!(recycled[0].piece, 0);
        assert_eq!(recycled[0].begin, 0);
        assert_eq!(pk.active.get(&0).unwrap().parole_owner, Some(ip_bad));
    }

    #[test]
    fn parole_in_window_fallback_picks_tail_and_gates_on_window() {
        let tmp = tempfile::tempdir().unwrap();
        let d = tmp.path().join("parole_win");
        std::fs::create_dir_all(&d).unwrap();
        std::fs::write(d.join("v.mp4"), vec![7u8; 4 * 16_384]).unwrap();
        let (_, meta, _) = create_torrent(
            &d,
            CreateTorrentOptions {
                piece_length: 16_384,
                version: TorrentVersion::V1,
                ..Default::default()
            },
            |_| {},
        )
        .unwrap();
        let mut pk = PiecePicker::new(&meta, vec![false, false, false, false], &[FilePriority::Normal]);
        let ip_bad: std::net::IpAddr = "198.51.100.22".parse().unwrap();
        let ip_other: std::net::IpAddr = "198.51.100.23".parse().unwrap();
        let mut contribs = HashSet::new();
        contribs.insert(ip_bad);
        contribs.insert(ip_other);
        pk.parole_contributors(&contribs);
        pk.set_stream_window(0, 4);

        let bits = vec![true, true, true, true];
        let reqs = pk.next_requests_for_peer(&bits, 1, &HashSet::new(), Some(ip_bad));
        assert_eq!(reqs.len(), 1);
        assert_eq!(reqs[0].piece, 3, "in-window parole fallback must pick window tail, not playback head");
    }
}
