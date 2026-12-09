//! Diagnostic: watches the car's guidance audio channels (where the phone streams Google Maps' voice prompts) and logs
//! when a prompt starts and stops. The idea is to drive the nav HUD from the real voice cue, which is timed to the
//! maneuver and the speed, instead of the unreliable `time_to_turn_seconds`. Log-only for now, to confirm it is reliable.
//! SPDX-License-Identifier: GPL-2.0-only

use log::info;
use std::time::{Duration, Instant};

/// A gap longer than this ends the current prompt.
const GAP: Duration = Duration::from_millis(800);
/// Shorter bursts are channel keep-alive/open, not speech; not reported as a prompt.
const MIN: Duration = Duration::from_millis(400);

#[derive(Default)]
pub struct Guidance {
    channels: Vec<u8>,
    speaking: bool,
    started: Option<Instant>,
    last: Option<Instant>,
    frames: u32,
    bytes: usize,
}

impl Guidance {
    /// The car's guidance audio channels, from its service discovery.
    pub fn set_channels(&mut self, channels: &[u8]) {
        if self.channels != channels {
            self.channels = channels.to_vec();
        }
    }

    pub fn is_channel(&self, ch: u8) -> bool {
        self.channels.contains(&ch)
    }

    /// One phone->car frame on a guidance channel (call only for guidance channels).
    pub fn frame(&mut self, now: Instant, len: usize) {
        self.last = Some(now);
        self.frames += 1;
        self.bytes += len;
        if !self.speaking {
            self.speaking = true;
            self.started = Some(now);
            self.frames = 1;
            self.bytes = len;
        }
    }

    /// Call on the periodic tick: ends a prompt after [`GAP`] of silence and logs it.
    pub fn poll(&mut self, now: Instant) {
        if !self.speaking {
            return;
        }
        let Some(last) = self.last else { return };
        if now - last < GAP {
            return;
        }
        self.speaking = false;
        let dur = self.started.map_or(Duration::ZERO, |s| last - s);
        if dur >= MIN {
            info!(
                "guidance: voice prompt {} ms, {} frames, {} bytes",
                dur.as_millis(),
                self.frames,
                self.bytes
            );
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reports_a_prompt_but_not_a_blip() {
        let mut g = Guidance::default();
        g.set_channels(&[2, 3]);
        assert!(g.is_channel(2) && g.is_channel(3) && !g.is_channel(11));
        let t = Instant::now();
        // A real prompt: frames over ~1s
        for i in 0..20 {
            g.frame(t + Duration::from_millis(i * 50), 200);
        }
        assert!(g.speaking);
        g.poll(t + Duration::from_millis(50 * 19) + GAP);
        assert!(!g.speaking, "silence ends the prompt");
    }

    #[test]
    fn a_single_frame_is_not_a_prompt() {
        let mut g = Guidance::default();
        g.set_channels(&[2]);
        let t = Instant::now();
        g.frame(t, 8); // channel keep-alive
        g.poll(t + GAP + Duration::from_millis(1));
        assert!(!g.speaking);
    }
}
