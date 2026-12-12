//! Diagnostic: the phone's non-media audio towards the car (navigation guidance, system sounds). Logs each channel's
//! format and, for PCM, every sound loud enough to stand out of the silence the phone keeps streaming, and saves those
//! sounds (with a short lead-in) as raw PCM next to the logs. The aim: see when Google Maps speaks or chimes, and get
//! its short maneuver sound. Only with Detailed logging; nothing is changed on the wire.
//! SPDX-License-Identifier: GPL-2.0-only

use crate::frame::{Header, FIRST, LAST};
use crate::protos::AudioStreamType::*;
use crate::protos::MediaMessageId::*;
use crate::protos::*;
use log::{info, warn};
use protobuf::Message;
use std::collections::{HashMap, VecDeque};
use std::fs::File;
use std::io::Write;
use std::path::{Path, PathBuf};
use std::time::Instant;

/// RMS window, ms.
const WINDOW_MS: u32 = 50;
/// A window above this RMS (16-bit samples, ~-36 dBFS) is sound.
const LOUD: f64 = 500.0;
/// A sound ends after this much quiet.
const QUIET_MS: u32 = 600;
/// Audio kept before a sound starts, so its onset is in the file.
const LEAD_MS: u32 = 300;
/// Per session: no more than this in files, and no more files than this.
const MAX_BYTES: usize = 8 << 20;
const MAX_FILES: u32 = 200;
const MAX_MSG: usize = 1 << 20;

struct Chan {
    kind: &'static str,
    rate: u32,
    bits: u32,
    channels: u32,
    /// PCM per the phone's MEDIA_MESSAGE_SETUP (the car's declared default until then).
    pcm: bool,
    asm: Option<Vec<u8>>,
    /// Current window: sum of squares and samples in it.
    sq: f64,
    n: u32,
    /// Bytes of the lead-in buffer.
    lead: VecDeque<u8>,
    /// The sound in progress: start, quiet so far (ms), peak RMS, file.
    sound: Option<(Instant, u32, f64, Option<File>)>,
}

impl Chan {
    fn bytes_per_ms(&self) -> usize {
        (self.rate * self.channels * self.bits / 8 / 1000) as usize
    }
}

pub struct Audio {
    dir: Option<PathBuf>,
    chans: HashMap<u8, Chan>,
    bytes: usize,
    files: u32,
}

fn kind(t: AudioStreamType) -> &'static str {
    match t {
        AUDIO_STREAM_GUIDANCE => "guidance",
        AUDIO_STREAM_SYSTEM_AUDIO => "system",
        AUDIO_STREAM_MEDIA => "media",
        AUDIO_STREAM_TELEPHONY => "telephony",
    }
}

impl Audio {
    /// `dir`: where sounds are saved; None only logs.
    pub fn new(dir: Option<PathBuf>) -> Self {
        Self {
            dir,
            chans: HashMap::new(),
            bytes: 0,
            files: 0,
        }
    }

    /// The car's ServiceDiscoveryResponse body: watch its guidance and system audio sinks (never media or calls).
    pub fn declare(&mut self, sdr: &ServiceDiscoveryResponse) {
        for s in &sdr.services {
            let Some(m) = s.media_sink_service.as_ref() else {
                continue;
            };
            if !m.video_configs.is_empty() || !m.has_audio_type() {
                continue;
            }
            let t = m.audio_type();
            let configs: Vec<String> = m
                .audio_configs
                .iter()
                .map(|c| {
                    format!(
                        "{}Hz/{}bit/{}ch",
                        c.sampling_rate(),
                        c.number_of_bits(),
                        c.number_of_channels()
                    )
                })
                .collect();
            info!(
                "audio: ch{} {} {:?} {}",
                s.id(),
                kind(t),
                m.available_type(),
                configs.join(" ")
            );
            if t != AUDIO_STREAM_GUIDANCE && t != AUDIO_STREAM_SYSTEM_AUDIO {
                continue;
            }
            let (Ok(ch), Some(c)) = (u8::try_from(s.id()), m.audio_configs.first()) else {
                continue;
            };
            self.chans.insert(
                ch,
                Chan {
                    kind: kind(t),
                    rate: c.sampling_rate(),
                    bits: c.number_of_bits(),
                    channels: c.number_of_channels().max(1),
                    pcm: m.available_type() == MediaCodecType::MEDIA_CODEC_AUDIO_PCM,
                    asm: None,
                    sq: 0.0,
                    n: 0,
                    lead: VecDeque::new(),
                    sound: None,
                },
            );
        }
    }

    pub fn wants(&self, ch: u8) -> bool {
        self.chans.contains_key(&ch)
    }

    /// One phone->car frame on a watched channel (it is relayed unchanged by the caller).
    pub fn phone(&mut self, h: Header, plain: &[u8], now: Instant) {
        let Some(c) = self.chans.get_mut(&h.ch) else {
            return;
        };
        if h.flags & FIRST != 0 {
            c.asm = Some(Vec::new());
        }
        let Some(msg) = c.asm.as_mut() else {
            return;
        };
        msg.extend_from_slice(plain);
        if msg.len() > MAX_MSG {
            c.asm = None;
            return;
        }
        if h.flags & LAST == 0 {
            return;
        }
        let msg = c.asm.take().unwrap_or_default();
        let Some(id) = msg.first_chunk().map(|b| u16::from_be_bytes(*b)) else {
            return;
        };
        let body = &msg[2..];
        match id {
            x if x == MEDIA_MESSAGE_SETUP as u16 => {
                if let Ok(s) = Setup::parse_from_bytes(body) {
                    c.pcm = s.type_() == MediaCodecType::MEDIA_CODEC_AUDIO_PCM;
                    info!("audio: ch{} {} setup {:?}", h.ch, c.kind, s.type_());
                }
            }
            x if x == MEDIA_MESSAGE_START as u16 => info!("audio: ch{} {} start", h.ch, c.kind),
            x if x == MEDIA_MESSAGE_STOP as u16 => info!("audio: ch{} {} stop", h.ch, c.kind),
            x if x == MEDIA_MESSAGE_DATA as u16 && body.len() > 8 => {
                if c.pcm && c.bits == 16 {
                    let (dir, bytes, files) =
                        (self.dir.as_deref(), &mut self.bytes, &mut self.files);
                    pcm(h.ch, c, &body[8..], now, dir, bytes, files);
                }
            }
            _ => {}
        }
    }
}

/// Feeds 16-bit little-endian PCM: windows of RMS, sound start/end, files.
fn pcm(
    ch: u8,
    c: &mut Chan,
    data: &[u8],
    now: Instant,
    dir: Option<&Path>,
    bytes: &mut usize,
    files: &mut u32,
) {
    let per_window = (c.rate * c.channels * WINDOW_MS / 1000).max(1);
    for s in data.chunks_exact(2) {
        let v = f64::from(i16::from_le_bytes([s[0], s[1]]));
        c.sq += v * v;
        c.n += 1;
        if c.n < per_window {
            continue;
        }
        let rms = (c.sq / f64::from(c.n)).sqrt();
        c.sq = 0.0;
        c.n = 0;
        let loud = rms > LOUD;
        match c.sound.as_mut() {
            None if loud => {
                info!("audio: ch{ch} {} sound starts", c.kind);
                let file = dir.filter(|_| *files < MAX_FILES).and_then(|d| {
                    *files += 1;
                    let name = format!(
                        "sound-{:03}-ch{ch}-{}-{}Hz-{}ch.pcm",
                        files, c.kind, c.rate, c.channels
                    );
                    match File::create(d.join(&name)) {
                        Ok(mut f) => {
                            let (a, b) = c.lead.as_slices();
                            let _ = f.write_all(a).and_then(|_| f.write_all(b));
                            *bytes += c.lead.len();
                            Some(f)
                        }
                        Err(e) => {
                            warn!("audio: {name}: {e}");
                            None
                        }
                    }
                });
                c.sound = Some((now, 0, rms, file));
            }
            Some((_, quiet, peak, _)) => {
                *peak = peak.max(rms);
                *quiet = if loud { 0 } else { *quiet + WINDOW_MS };
                if *quiet >= QUIET_MS {
                    if let Some((start, _, peak, _)) = c.sound.take() {
                        info!(
                            "audio: ch{ch} {} sound {} ms, peak {:.0} dBFS",
                            c.kind,
                            now.saturating_duration_since(start).as_millis(),
                            20.0 * (peak / 32768.0).log10()
                        );
                    }
                }
            }
            None => {}
        }
    }
    // The file gets the whole message while a sound lasts; the lead-in keeps the latest LEAD_MS otherwise.
    match c.sound.as_mut() {
        Some((_, _, _, file)) => {
            if let Some(f) = file {
                if *bytes + data.len() <= MAX_BYTES && f.write_all(data).is_ok() {
                    *bytes += data.len();
                } else {
                    *file = None;
                }
            }
        }
        None => {
            c.lead.extend(data);
            let keep = c.bytes_per_ms() * LEAD_MS as usize;
            let excess = c.lead.len().saturating_sub(keep);
            c.lead.drain(..excess);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Duration;

    fn sdr() -> ServiceDiscoveryResponse {
        let mut r = ServiceDiscoveryResponse::new();
        for (id, t) in [(2, AUDIO_STREAM_GUIDANCE), (4, AUDIO_STREAM_MEDIA)] {
            let mut s = Service::new();
            s.set_id(id);
            let m = s.media_sink_service.mut_or_insert_default();
            m.set_audio_type(t);
            let mut c = AudioConfiguration::new();
            c.set_sampling_rate(16_000);
            c.set_number_of_bits(16);
            c.set_number_of_channels(1);
            m.audio_configs.push(c);
            r.services.push(s);
        }
        r
    }

    /// One DATA message of `ms` of a constant sample.
    fn data(ms: usize, v: i16) -> Vec<u8> {
        let mut m = (MEDIA_MESSAGE_DATA as u16).to_be_bytes().to_vec();
        m.extend_from_slice(&[0; 8]);
        for _ in 0..16 * ms {
            m.extend_from_slice(&v.to_le_bytes());
        }
        m
    }

    fn h(ch: u8) -> Header {
        Header {
            ch,
            flags: FIRST | LAST,
            total: 0,
            hlen: 0,
            len: 0,
        }
    }

    #[test]
    fn guidance_sound_is_saved_with_its_lead_in() {
        let dir = std::env::temp_dir().join(format!("aaproxy-audio-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let mut a = Audio::new(Some(dir.clone()));
        a.declare(&sdr());
        assert!(a.wants(2) && !a.wants(4));
        let mut t = Instant::now();
        let mut feed = |a: &mut Audio, ms: usize, v: i16| {
            a.phone(h(2), &data(ms, v), t);
            t += Duration::from_millis(ms as u64);
        };
        for _ in 0..10 {
            feed(&mut a, 100, 3);
        }
        assert_eq!(a.files, 0);
        for _ in 0..5 {
            feed(&mut a, 100, 8000);
        }
        for _ in 0..10 {
            feed(&mut a, 100, 3);
        }
        assert_eq!(a.files, 1);
        assert!(a.chans[&2].sound.is_none());
        let f: Vec<_> = std::fs::read_dir(&dir).unwrap().flatten().collect();
        assert_eq!(f.len(), 1);
        let name = f[0].file_name().into_string().unwrap();
        assert!(name.contains("ch2-guidance-16000Hz-1ch"), "{name}");
        let pcm = std::fs::read(f[0].path()).unwrap();
        // The lead-in (300 ms of quiet), the 500 ms sound and the quiet until it ended
        let lead = 32 * LEAD_MS as usize;
        assert_eq!(&pcm[lead - 2..lead], &3i16.to_le_bytes());
        assert!(pcm.len() >= lead + 32 * 500);
        let _ = std::fs::remove_dir_all(&dir);
    }
}
