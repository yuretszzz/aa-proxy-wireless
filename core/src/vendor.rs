//! Experimental: the proxy opens the car's vendor extension channel on its own and logs what the car sends there.
//! The car declares the service for whitelisted OEM phone apps (RAV4: `com.toyota.oemapp`), but nothing on the phone
//! opens it; the proxy only listens and never writes to it. Nothing on the channel reaches the phone.
//! SPDX-License-Identifier: GPL-2.0-only

use crate::diag;
use crate::frame::{Header, ENCRYPTED, FIRST, LAST};
use crate::protos::ControlMessageType::*;
use crate::protos::*;
use log::info;
use protobuf::Message;
use std::time::{Duration, Instant};

/// Frame flag of channel control messages (channel open/close) on a service channel.
pub const CONTROL: u8 = 1 << 2;
/// After the car's service discovery: lets the phone's own session start settle first.
const DELAY: Duration = if cfg!(test) {
    Duration::ZERO
} else {
    Duration::from_secs(10)
};
/// Messages logged one by one; later ones only in periodic totals.
const LOGGED: u64 = 200;
const HEAD: usize = 64;
const TOTALS: Duration = Duration::from_secs(10);

#[derive(Default)]
pub struct Probe {
    /// The vendor extension's channel, once the car declared one.
    channel: Option<u8>,
    due: Option<Instant>,
    open: bool,
    count: u64,
    bytes: u64,
    totals_at: Option<Instant>,
}

impl Probe {
    /// The car's service discovery passed: `ch` is its vendor extension, if probing is on and it has one.
    pub fn found(&mut self, ch: Option<u8>) {
        if self.channel.is_none() {
            if let Some(ch) = ch {
                self.channel = Some(ch);
                self.due = Some(Instant::now() + DELAY);
            }
        }
    }

    /// Once due: the frame flags and ChannelOpenRequest to send the car on the vendor channel.
    pub fn poll(&mut self, now: Instant) -> Option<(u8, u8, Vec<u8>)> {
        let ch = self.channel?;
        if self.open || self.due.map_or(true, |d| now < d) {
            return None;
        }
        self.open = true;
        info!("vendor: opening the car's vendor extension, channel {ch}; listening only");
        let mut req = ChannelOpenRequest::new();
        req.set_priority(0);
        req.set_service_id(i32::from(ch));
        let mut msg = (MESSAGE_CHANNEL_OPEN_REQUEST as u16).to_be_bytes().to_vec();
        req.write_to_vec(&mut msg).ok()?;
        Some((ch, ENCRYPTED | CONTROL | FIRST | LAST, msg))
    }

    /// The vendor channel, once the proxy opened it: the car's frames there are the proxy's, not the phone's.
    pub fn channel(&self) -> Option<u8> {
        self.channel.filter(|_| self.open)
    }

    /// One decrypted car frame on the vendor channel.
    pub fn car(&mut self, h: Header, plain: &[u8]) {
        self.count += 1;
        self.bytes += plain.len() as u64;
        let id = plain.first_chunk().map(|b| u16::from_be_bytes(*b));
        if h.flags & CONTROL != 0 && id == Some(MESSAGE_CHANNEL_OPEN_RESPONSE as u16) {
            match ChannelOpenResponse::parse_from_bytes(&plain[2..]) {
                Ok(r) => info!("vendor: car answered the open: {:?}", r.status()),
                Err(e) => info!("vendor: car answered the open, unreadable: {e}"),
            }
            return;
        }
        if self.count <= LOGGED {
            info!(
                "vendor: car #{} flags={:#04x} len={} {}{}",
                self.count,
                h.flags,
                plain.len(),
                diag::hex(&plain[..plain.len().min(HEAD)]),
                if plain.len() > HEAD { "…" } else { "" }
            );
            return;
        }
        let now = Instant::now();
        if self.totals_at.map_or(true, |t| now - t >= TOTALS) {
            self.totals_at = Some(now);
            self.summary();
        }
    }

    pub fn summary(&self) {
        if self.open {
            info!(
                "vendor: the car sent {} frames, {} bytes",
                self.count, self.bytes
            );
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn opens_once_when_due() {
        let mut p = Probe::default();
        assert!(p.poll(Instant::now()).is_none());
        p.found(Some(10));
        let due = p.due.unwrap();
        if let Some(before) = due.checked_sub(Duration::from_millis(1)) {
            assert!(p.poll(before).is_none(), "not before the delay");
        }
        assert_eq!(p.channel(), None);
        let (ch, flags, msg) = p.poll(due).unwrap();
        assert_eq!((ch, flags), (10, ENCRYPTED | CONTROL | FIRST | LAST));
        assert_eq!(
            u16::from_be_bytes([msg[0], msg[1]]),
            MESSAGE_CHANNEL_OPEN_REQUEST as u16
        );
        let req = ChannelOpenRequest::parse_from_bytes(&msg[2..]).unwrap();
        assert_eq!(req.service_id(), 10);
        assert_eq!(p.channel(), Some(10));
        assert!(p.poll(Instant::now() + 2 * DELAY).is_none(), "only once");
    }

    #[test]
    fn nothing_without_a_vendor_extension() {
        let mut p = Probe::default();
        p.found(None);
        assert!(p.poll(Instant::now() + DELAY).is_none());
        assert_eq!(p.channel(), None);
    }
}
