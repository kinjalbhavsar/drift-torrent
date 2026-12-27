use crate::metainfo::{FilePriority, TorrentMeta};
use crate::wire::BLOCK_SIZE;
use rand::seq::SliceRandom;
use std::collections::{HashMap, HashSet};
use std::time::Instant;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct BlockReq {
    pub piece: u32,
    pub begin: u32,
    pub length: u32,
}

#[derive(Debug)]
struct ActivePiece {
    data: Vec<u8>,
    received: Vec<bool>,
    requested: Vec<Option<Instant>>,
    block_count: usize,
    piece_size: u32,
}

impl ActivePiece {
    fn new(piece_size: u32) -> Self {
        let block_count = ((piece_size as usize) + BLOCK_SIZE as usize - 1) / BLOCK_SIZE as usize;
        Self {
            data: vec![0u8; piece_size as usize],
            received: vec![false; block_count],
            requested: vec![None; block_count],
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

/// Piece & 16 KiB block picker with rarest-first, sequential, first/last piece priority,
/// dynamic streaming seek cursor, endgame mode, and per-file priorities.
pub struct PiecePicker {
    pub piece_count: usize,
    pub piece_length: u64,
    pub total_length: u64,
    have: Vec<bool>,
    /// Derived maximum priority across all files touching each piece.
    piece_priority: Vec<FilePriority>,
    /// Pieces at start/end of selected files for instant media metadata/header probing.
    edge_pieces: HashSet<usize>,
    /// Active partially downloaded pieces.
    active: HashMap<u32, ActivePiece>,
    /// Peer availability counts across connected swarm.
    availability: Vec<u32>,
    pub sequential: bool,
    pub first_last_priority: bool,
    /// Dynamic streaming cursor `(start_piece, end_piece_exclusive)`.
    stream_window: Option<(usize, usize)>,
    meta_files: Vec<(u64, u64)>, // (offset, length)
}

impl PiecePicker {
    pub fn new(meta: &TorrentMeta, have: Vec<bool>, priorities: &[FilePriority]) -> Self {
        let piece_count = meta.piece_count();
        let mut h = have;
        if h.len() != piece_count {
            h = vec![false; piece_count];
        }
        let meta_files = meta.files.iter().map(|f| (f.offset, f.length)).collect();
        let mut picker = Self {
            piece_count,
            piece_length: meta.piece_length,
            total_length: meta.total_length,
            have: h,
            piece_priority: vec![FilePriority::Normal; piece_count],
            edge_pieces: HashSet::new(),
            active: HashMap::new(),
            availability: vec![0; piece_count],
            sequential: false,
            first_last_priority: true,
            stream_window: None,
            meta_files,
        };
        picker.recompute_priorities(priorities);
        picker
    }

    pub fn recompute_priorities(&mut self, file_priorities: &[FilePriority]) {
        self.piece_priority.fill(FilePriority::Skip);
        self.edge_pieces.clear();
        if self.piece_count == 0 {
            return;
        }
        for (idx, &(offset, length)) in self.meta_files.iter().enumerate() {
            let prio = file_priorities.get(idx).copied().unwrap_or(FilePriority::Normal);
            if prio == FilePriority::Skip || length == 0 {
                continue;
            }
            let start = (offset / self.piece_length) as usize;
            let end = ((offset + length - 1) / self.piece_length) as usize;
            let end = end.min(self.piece_count - 1);
            for p in start..=end {
                if prio > self.piece_priority[p] {
                    self.piece_priority[p] = prio;
                }
            }
            // Mark first 2 and last 2 pieces for fast container header/moov/index reads.
            self.edge_pieces.insert(start);
            self.edge_pieces.insert((start + 1).min(end));
            self.edge_pieces.insert(end);
            self.edge_pieces.insert(end.saturating_sub(1).max(start));
        }
    }

    pub fn set_stream_window(&mut self, start_piece: usize, window_len: usize) {
        let end = (start_piece + window_len).min(self.piece_count);
        self.stream_window = Some((start_piece.min(self.piece_count), end));
    }

    pub fn clear_stream_window(&mut self) {
        self.stream_window = None;
    }

    pub fn piece_size(&self, index: usize) -> u32 {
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
    }

    pub fn mark_corrupt(&mut self, index: usize) {
        self.active.remove(&(index as u32));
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
        missing > 0 && self.active.values().all(|a| !a.has_missing_unrequested())
    }

    /// Expire timed-out block requests so slow/dead peers never stall completion.
    pub fn expire_stale_requests(&mut self, max_age_secs: u64) {
        let now = Instant::now();
        for piece in self.active.values_mut() {
            for i in 0..piece.block_count {
                if !piece.received[i] {
                    if let Some(ts) = piece.requested[i] {
                        if now.duration_since(ts).as_secs() >= max_age_secs {
                            piece.requested[i] = None;
                        }
                    }
                }
            }
        }
    }

    /// Pick up to `max_requests` next block requests available on `peer_bits`.
    pub fn next_requests(
        &mut self,
        peer_bits: &[bool],
        max_requests: usize,
        already_requested: &HashSet<BlockReq>,
    ) -> Vec<BlockReq> {
        let mut out = Vec::new();
        let now = Instant::now();

        // 1. Prioritize streaming cursor pieces first so seeks respond instantly.
        if let Some((sw_start, sw_end)) = self.stream_window {
            for p in sw_start..sw_end {
                if out.len() >= max_requests {
                    return out;
                }
                if self.can_pick(p, peer_bits) {
                    self.pick_from_piece(p as u32, max_requests - out.len(), now, &mut out);
                }
            }
        }

        // 2. Continue already active pieces to finish them rapidly.
        let mut active_ids: Vec<u32> = self.active.keys().copied().collect();
        active_ids.sort_unstable();
        for pid in active_ids {
            if out.len() >= max_requests {
                return out;
            }
            if self.can_pick(pid as usize, peer_bits) {
                self.pick_from_piece(pid, max_requests - out.len(), now, &mut out);
            }
        }

        // 3. Choose new candidate pieces ordered by priority tier -> edge -> sequential/rarest-first.
        let mut candidates: Vec<usize> = (0..self.piece_count)
            .filter(|&p| self.can_pick(p, peer_bits) && !self.active.contains_key(&(p as u32)))
            .collect();

        if !self.sequential {
            let mut rng = rand::thread_rng();
            candidates.shuffle(&mut rng);
        }

        candidates.sort_by_key(|&p| {
            let prio_rank = match self.piece_priority[p] {
                FilePriority::High => 0,
                FilePriority::Normal => 1,
                FilePriority::Low => 2,
                FilePriority::Skip => 3,
            };
            let stream_rank = match self.stream_window {
                Some((s, e)) if p >= s && p < e => 0,
                _ => 1,
            };
            let edge_rank = if self.first_last_priority && self.edge_pieces.contains(&p) {
                0
            } else {
                1
            };
            let order_rank = if self.sequential {
                p as u32
            } else {
                self.availability[p]
            };
            (stream_rank, prio_rank, edge_rank, order_rank, p)
        });

        for p in candidates {
            if out.len() >= max_requests {
                break;
            }
            self.pick_from_piece(p as u32, max_requests - out.len(), now, &mut out);
        }

        // 4. Endgame mode: allow duplicate requests on remaining in-flight blocks.
        if out.is_empty() && self.in_endgame() {
            for (&pid, ap) in &self.active {
                if !peer_bits.get(pid as usize).copied().unwrap_or(false) {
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
            && self.piece_priority[p] != FilePriority::Skip
            && peer_bits.get(p).copied().unwrap_or(false)
    }

    fn pick_from_piece(
        &mut self,
        pid: u32,
        limit: usize,
        now: Instant,
        out: &mut Vec<BlockReq>,
    ) {
        let size = self.piece_size(pid as usize);
        let ap = self
            .active
            .entry(pid)
            .or_insert_with(|| ActivePiece::new(size));
        for bi in 0..ap.block_count {
            if out.len() >= limit {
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

    /// Record an incoming block. Returns `Some(full_piece_bytes)` when the piece completes.
    pub fn record_block(&mut self, piece: u32, begin: u32, block: &[u8]) -> Option<Vec<u8>> {
        if self.has_piece(piece as usize) {
            return None;
        }
        let ap = self.active.get_mut(&piece)?;
        let bi = (begin / BLOCK_SIZE) as usize;
        if bi >= ap.block_count || ap.received[bi] {
            return None;
        }
        let (expected_begin, expected_len) = ap.block_bounds(bi);
        if begin != expected_begin || block.len() != expected_len as usize {
            return None;
        }
        let start = begin as usize;
        ap.data[start..start + block.len()].copy_from_slice(block);
        ap.received[bi] = true;
        if ap.is_complete() {
            let completed = self.active.remove(&piece)?;
            return Some(completed.data);
        }
        None
    }
}

/// Simple token-bucket rate limiter (bytes per second; `0` = unlimited).
pub struct RateLimiter {
    limit_bps: u64,
    tokens: f64,
    last_refill: Instant,
}

impl RateLimiter {
    pub fn new(limit_bps: u64) -> Self {
        Self {
            limit_bps,
            tokens: limit_bps as f64,
            last_refill: Instant::now(),
        }
    }

    pub fn set_limit(&mut self, limit_bps: u64) {
        self.limit_bps = limit_bps;
        self.tokens = (limit_bps as f64).min(self.tokens.max(limit_bps as f64));
    }

    pub fn limit(&self) -> u64 {
        self.limit_bps
    }

    /// Returns wait duration before `bytes` may pass (0 if allowed immediately).
    pub fn consume(&mut self, bytes: u64) -> std::time::Duration {
        if self.limit_bps == 0 {
            return std::time::Duration::ZERO;
        }
        let now = Instant::now();
        let elapsed = now.duration_since(self.last_refill).as_secs_f64();
        self.last_refill = now;
        let max_burst = (self.limit_bps as f64).max(32_768.0);
        self.tokens = (self.tokens + elapsed * self.limit_bps as f64).min(max_burst);
        let need = bytes as f64;
        if self.tokens >= need {
            self.tokens -= need;
            std::time::Duration::ZERO
        } else {
            let deficit = need - self.tokens;
            self.tokens -= need;
            std::time::Duration::from_secs_f64((deficit / self.limit_bps as f64).min(2.0))
        }
    }
}
