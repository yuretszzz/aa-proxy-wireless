//! Navigation HUD: a navigation status channel the proxy declares to the phone on the car's behalf
//! (the car has none), so Android Auto streams turn-by-turn data the app draws over the car's video.
//! The channel is the proxy's own: nothing on it reaches the car.
//! SPDX-License-Identifier: GPL-2.0-only

use crate::frame::{Header, FIRST, LAST, MASK};
use crate::protos::navigation_status::NavigationStatusEnum;
use crate::protos::navigation_status_service::InstrumentClusterType;
use crate::protos::ControlMessageType::*;
use crate::protos::NavigationStatusMessageId::*;
use crate::protos::*;
use log::{info, warn};
use protobuf::{Enum, Message};
use std::time::{Duration, Instant};

/// Square turn image the phone renders for the HUD.
const MIN_INTERVAL_MS: i32 = 500;
const MAX_MSG: usize = 1 << 20;
/// Diagnostics: how often the message counts are logged, and how many raw NavigationState dumps per session.
const SUMMARY: Duration = Duration::from_secs(10);
const MAX_DUMPS: u32 = 100;
/// While the phone keeps sending, the state goes to the app at least this often even if unchanged: a stopped car's state
/// does not change, and the app tells a live route from a stalled one by these deliveries.
const HEARTBEAT: Duration = Duration::from_secs(5);

/// What the HUD shows; the app gets the whole state on every change.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct NavState {
    /// Navigation is active (a route is being followed).
    pub active: bool,
    /// Next maneuver as `NavigationManeuver.NavigationType`; 0 if unknown.
    pub maneuver: i32,
    /// Roundabout exit number; 0 if none.
    pub exit: i32,
    /// Roundabout exit angle in degrees, in the direction of travel (the *_WITH_ANGLE maneuvers); 0 if none.
    pub angle: i32,
    pub road: String,
    /// The phone's cue for the maneuver ("Toward DN2 E60 Șoseaua ..."), often the road plus where it leads; empty if none
    /// (only the newer API sends it).
    pub cue: String,
    /// The route is being recalculated (the phone's NavigationStatus REROUTING).
    pub rerouting: bool,
    /// Distance to the maneuver in meters; -1 if unknown.
    pub meters: i32,
    /// Seconds to the maneuver; -1 if unknown.
    pub seconds: i32,
    /// Distance as the phone displays it, without the unit ("300", "1.2"); empty if unknown.
    pub value: String,
    /// Unit of `value` as `NavigationDistance.DistanceUnits`.
    pub unit: i32,
    /// Turn image (PNG) rendered by the phone; empty if none.
    pub image: Vec<u8>,
    /// Seconds to the destination; -1 if unknown (only the newer API sends it).
    pub arrival_seconds: i32,
    /// Arrival time as the phone formats it ("20:56"); empty if unknown.
    pub eta: String,
    /// The maneuver after the next one ("then"), as `maneuver`; 0 if none (only the newer API sends it).
    pub then: i32,
    pub then_exit: i32,
    /// Lanes of the next maneuver, left to right: `NavigationLane.LaneDirection.Shape` bits (1 << shape)
    /// in the low 16 bits, the highlighted (recommended) ones shifted by 16; empty if none.
    pub lanes: Vec<i32>,
    /// The car reports night mode (darker HUD colors).
    pub night: bool,
}

impl Default for NavState {
    /// Nothing known: no route, the -1 "unknown" values.
    fn default() -> Self {
        Self {
            active: false,
            maneuver: 0,
            exit: 0,
            angle: 0,
            road: String::new(),
            cue: String::new(),
            rerouting: false,
            meters: -1,
            seconds: -1,
            value: String::new(),
            unit: 0,
            image: Vec::new(),
            arrival_seconds: -1,
            eta: String::new(),
            then: 0,
            then_exit: 0,
            lanes: Vec::new(),
            night: false,
        }
    }
}

impl NavState {
    /// One log line, without the image bytes and the street name.
    pub fn summary(&self) -> String {
        format!(
            "active={} maneuver={} exit={} angle={} meters={} seconds={} value={:?} unit={} image={}B arrival={}s eta={:?} then={} then_exit={} lanes={:x?} night={} rerouting={} road={}ch cue={}ch",
            self.active,
            self.maneuver,
            self.exit,
            self.angle,
            self.meters,
            self.seconds,
            self.value,
            self.unit,
            self.image.len(),
            self.arrival_seconds,
            self.eta,
            self.then,
            self.then_exit,
            self.lanes,
            self.night,
            self.rerouting,
            self.road.chars().count(),
            self.cue.chars().count()
        )
    }
}

/// Adds the HUD's navigation status service to `sdr` unless the car declares one; returns its channel.
pub fn declare(sdr: &mut ServiceDiscoveryResponse) -> Option<u8> {
    if sdr
        .services
        .iter()
        .any(|s| s.navigation_status_service.is_some())
    {
        info!("nav: the car has its own navigation status service; HUD off");
        return None;
    }
    // After the car's highest id, in case it uses ids it did not declare (by fixed slots); else the first free one
    let used: Vec<i32> = sdr.services.iter().map(|s| s.id()).collect();
    let after = used.iter().copied().max().map_or(1, |m| m + 1);
    let ch = u8::try_from(after)
        .ok()
        .or_else(|| (1..=u8::MAX).find(|c| !used.contains(&i32::from(*c))))?;

    let mut s = Service::new();
    s.set_id(ch.into());
    let n = s.navigation_status_service.mut_or_insert_default();
    n.set_minimum_interval_ms(MIN_INTERVAL_MS);
    // ENUM, not IMAGE: ask Maps for structured turn-by-turn (maneuver type, lanes, the next step) instead of a rendered
    // image. We draw the icons ourselves from the maneuver type, and IMAGE gave only one step without lanes.
    n.set_type(InstrumentClusterType::ENUM);
    sdr.services.push(s);
    info!("nav: HUD navigation channel {ch} declared to the phone");
    Some(ch)
}

/// Names the instrument-cluster nav message ids we care about (diagnostic).
fn nav_message_name(id: u16) -> &'static str {
    match id {
        x if x == MESSAGE_CHANNEL_OPEN_REQUEST as u16 => "CHANNEL_OPEN_REQUEST",
        x if x == INSTRUMENT_CLUSTER_NAVIGATION_STATUS as u16 => "NAVIGATION_STATUS",
        x if x == INSTRUMENT_CLUSTER_NAVIGATION_TURN_EVENT as u16 => {
            "TURN_EVENT (legacy, no lanes/then)"
        }
        x if x == INSTRUMENT_CLUSTER_NAVIGATION_DISTANCE_EVENT as u16 => "DISTANCE_EVENT (legacy)",
        x if x == INSTRUMENT_CLUSTER_NAVIGATION_STATE as u16 => "NAVIGATION_STATE (has lanes/then)",
        x if x == INSTRUMENT_CLUSTER_NAVIGATION_CURRENT_POSITION as u16 => "CURRENT_POSITION (ETA)",
        x if x == INSTRUMENT_CLUSTER_START as u16 => "START",
        x if x == INSTRUMENT_CLUSTER_STOP as u16 => "STOP",
        _ => "other",
    }
}

/// `M` from a message body; a failure is logged once per message id.
fn parse<M: Message>(
    id: u16,
    body: &[u8],
    failed: &mut std::collections::HashSet<u16>,
) -> Option<M> {
    match M::parse_from_bytes(body) {
        Ok(m) => Some(m),
        Err(e) => {
            if failed.insert(id) {
                warn!("nav: message {id:#06x} not parsed: {e}");
            }
            None
        }
    }
}

/// Turn event (deprecated API) -> `NavigationType`.
fn legacy_maneuver(e: &NavigationNextTurnEvent) -> i32 {
    use navigation_maneuver::NavigationType as T;
    use navigation_next_turn_event::NextTurnEnum as E;
    use navigation_next_turn_event::TurnSide as S;
    let left = e.turn_side() == S::LEFT;
    let right = e.turn_side() == S::RIGHT;
    let side = |l: T, r: T, none: T| {
        if left {
            l
        } else if right {
            r
        } else {
            none
        }
    };
    let t = match e.event() {
        E::UNKNOWN => T::UNKNOWN,
        E::DEPART => T::DEPART,
        E::NAME_CHANGE => T::NAME_CHANGE,
        E::SLIGHT_TURN => side(T::TURN_SLIGHT_LEFT, T::TURN_SLIGHT_RIGHT, T::STRAIGHT),
        E::TURN => side(T::TURN_NORMAL_LEFT, T::TURN_NORMAL_RIGHT, T::STRAIGHT),
        E::SHARP_TURN => side(T::TURN_SHARP_LEFT, T::TURN_SHARP_RIGHT, T::STRAIGHT),
        E::U_TURN => side(T::U_TURN_LEFT, T::U_TURN_RIGHT, T::U_TURN_LEFT),
        E::ON_RAMP => side(T::ON_RAMP_NORMAL_LEFT, T::ON_RAMP_NORMAL_RIGHT, T::STRAIGHT),
        E::OFF_RAMP => side(
            T::OFF_RAMP_NORMAL_LEFT,
            T::OFF_RAMP_NORMAL_RIGHT,
            T::STRAIGHT,
        ),
        E::FORK => side(T::FORK_LEFT, T::FORK_RIGHT, T::STRAIGHT),
        E::MERGE => side(T::MERGE_LEFT, T::MERGE_RIGHT, T::MERGE_SIDE_UNSPECIFIED),
        E::ROUNDABOUT_ENTER => T::ROUNDABOUT_ENTER,
        E::ROUNDABOUT_EXIT => T::ROUNDABOUT_EXIT,
        // Turn side is the traffic side here: RIGHT for right-hand traffic (counterclockwise), whatever the exit,
        // as Google Maps sent it on a drive in right-hand traffic; LEFT for left-hand traffic (clockwise).
        E::ROUNDABOUT_ENTER_AND_EXIT => side(
            T::ROUNDABOUT_ENTER_AND_EXIT_CW,
            T::ROUNDABOUT_ENTER_AND_EXIT_CCW,
            T::ROUNDABOUT_ENTER_AND_EXIT_CCW,
        ),
        E::STRAIGHT => T::STRAIGHT,
        E::FERRY_BOAT => T::FERRY_BOAT,
        E::FERRY_TRAIN => T::FERRY_TRAIN,
        E::DESTINATION => side(T::DESTINATION_LEFT, T::DESTINATION_RIGHT, T::DESTINATION),
    };
    t.value()
}

/// Legacy distance units share values with `NavigationDistance.DistanceUnits`.
fn legacy_value(e3: i32, unit: i32) -> String {
    use navigation_distance::DistanceUnits as U;
    let v = f64::from(e3) / 1000.0;
    match U::from_i32(unit) {
        Some(U::KILOMETERS_P1 | U::MILES_P1) => format!("{v:.1}"),
        _ => format!("{v:.0}"),
    }
}

/// The phone side of the HUD channel.
#[derive(Default)]
pub struct Nav {
    ch: Option<u8>,
    asm: Option<Vec<u8>>,
    state: NavState,
    changed: bool,
    /// Message ids already logged once, to report which nav messages the car actually sends (diagnostic).
    seen: std::collections::HashSet<u16>,
    /// Message ids that failed to parse, logged once.
    failed: std::collections::HashSet<u16>,
    diag: bool,
    /// Diagnostics: messages per id since the last summary, the last message, the last summary.
    counts: std::collections::BTreeMap<u16, u32>,
    last: Option<Instant>,
    summary_at: Option<Instant>,
    /// Diagnostics: raw NavigationState dumps so far, and the step they were for (maneuver, road).
    dumps: u32,
    dumped: Option<(i32, String)>,
    /// When the state last went to the app, for the [`HEARTBEAT`].
    delivered_at: Option<Instant>,
}

impl Nav {
    pub fn channel(&self) -> Option<u8> {
        self.ch
    }

    pub fn set_channel(&mut self, ch: Option<u8>) {
        self.ch = ch;
    }

    pub fn set_diag(&mut self, diag: bool) {
        self.diag = diag;
    }

    /// Diagnostics, once a second: every [`SUMMARY`] logs how many messages of each kind the phone sent and how long
    /// ago the last one was, to tell a live route from a stalled one (e.g. while standing still).
    pub fn tick(&mut self, now: Instant) {
        if self.ch.is_none() {
            return;
        }
        let at = *self.summary_at.get_or_insert(now);
        if now.saturating_duration_since(at) < SUMMARY {
            return;
        }
        self.summary_at = Some(now);
        let counts: Vec<String> = std::mem::take(&mut self.counts)
            .into_iter()
            .map(|(id, n)| format!("{}x{n}", short_name(id)))
            .collect();
        let ago = self.last.map_or("never".to_owned(), |l| {
            format!("{:.1}s ago", now.saturating_duration_since(l).as_secs_f32())
        });
        info!(
            "nav: last {}s: [{}], last message {ago}",
            SUMMARY.as_secs(),
            counts.join(" ")
        );
    }

    /// The car's night mode, from its sensor batches.
    pub fn set_night(&mut self, night: Option<bool>) {
        let n = night.unwrap_or(false);
        if self.state.night != n {
            self.state.night = n;
            // Handed on only during a route
            self.changed |= self.state.active;
        }
    }

    /// The state to hand to the app, once per change.
    pub fn take_change(&mut self) -> Option<&NavState> {
        if !std::mem::take(&mut self.changed) {
            return None;
        }
        self.delivered_at = Some(Instant::now());
        Some(&self.state)
    }

    /// One phone->car frame on the HUD channel (never relayed). Returns a reply message for the phone.
    pub fn phone(&mut self, h: Header, plain: &[u8]) -> crate::Result<Option<Vec<u8>>> {
        if h.flags & FIRST != 0 {
            self.asm = Some(Vec::new());
        }
        let Some(msg) = self.asm.as_mut() else {
            // A continuation without its first frame: nothing to assemble.
            return Ok(None);
        };
        msg.extend_from_slice(plain);
        if msg.len() > MAX_MSG {
            // Not worth the session: dropped, up to the next message
            warn!("nav: a message over {MAX_MSG} bytes dropped");
            self.asm = None;
            return Ok(None);
        }
        if h.flags & LAST == 0 {
            return Ok(None);
        }
        let msg = self.asm.take().unwrap_or_default();
        Ok(self.message(&msg))
    }

    fn message(&mut self, msg: &[u8]) -> Option<Vec<u8>> {
        let id = u16::from_be_bytes(*msg.first_chunk()?);
        *self.counts.entry(id).or_default() += 1;
        self.last = Some(Instant::now());
        let first = self.seen.insert(id);
        if first {
            info!("nav: phone sends message {id} ({})", nav_message_name(id));
        }
        let body = &msg[2..];
        let s = &mut self.state;
        let before = s.clone();
        match id {
            x if x == MESSAGE_CHANNEL_OPEN_REQUEST as u16 => {
                info!("nav: phone opened the HUD channel");
                let mut r = ChannelOpenResponse::new();
                r.set_status(MessageStatus::STATUS_SUCCESS);
                let mut out = (MESSAGE_CHANNEL_OPEN_RESPONSE as u16)
                    .to_be_bytes()
                    .to_vec();
                r.write_to_vec(&mut out).ok()?;
                return Some(out);
            }
            x if x == INSTRUMENT_CLUSTER_START as u16 => info!("nav: HUD start"),
            x if x == INSTRUMENT_CLUSTER_STOP as u16 => {
                info!("nav: HUD stop");
                *s = NavState {
                    night: s.night,
                    ..NavState::default()
                };
            }
            x if x == INSTRUMENT_CLUSTER_NAVIGATION_STATUS as u16 => {
                if let Some(m) = parse::<NavigationStatus>(id, body, &mut self.failed) {
                    s.rerouting = m.status() == NavigationStatusEnum::REROUTING;
                    s.active = m.status() == NavigationStatusEnum::ACTIVE || s.rerouting;
                    if !s.active {
                        *s = NavState {
                            night: s.night,
                            ..NavState::default()
                        };
                    }
                }
            }
            x if x == INSTRUMENT_CLUSTER_NAVIGATION_TURN_EVENT as u16 => {
                if let Some(m) = parse::<NavigationNextTurnEvent>(id, body, &mut self.failed) {
                    s.active = true;
                    s.maneuver = legacy_maneuver(&m);
                    s.exit = m.turn_number();
                    s.road = m.road().to_owned();
                    s.image = m.image().to_vec();
                }
            }
            x if x == INSTRUMENT_CLUSTER_NAVIGATION_DISTANCE_EVENT as u16 => {
                if let Some(m) =
                    parse::<NavigationNextTurnDistanceEvent>(id, body, &mut self.failed)
                {
                    s.active = true;
                    s.meters = m.distance_meters();
                    s.seconds = m.time_to_turn_seconds();
                    s.unit = m.display_distance_unit().value();
                    s.value = if m.has_display_distance_e3() {
                        legacy_value(m.display_distance_e3(), s.unit)
                    } else {
                        String::new()
                    };
                }
            }
            x if x == INSTRUMENT_CLUSTER_NAVIGATION_STATE as u16 => {
                if let Some(m) = parse::<NavigationState>(id, body, &mut self.failed) {
                    // Diagnostics: the raw message once per step, to find lanes in fields we may not parse
                    if self.diag && self.dumps < MAX_DUMPS {
                        let key = m
                            .steps
                            .first()
                            .map(|st| (st.maneuver.type_().value(), st.road.name().to_owned()));
                        if key != self.dumped {
                            self.dumps += 1;
                            self.dumped = key;
                            info!("nav: state raw {}", crate::diag::hex(body));
                        }
                    }
                    if let Some(step) = m.steps.first() {
                        s.active = true;
                        s.maneuver = step.maneuver.type_().value();
                        s.exit = step.maneuver.roundabout_exit_number();
                        s.angle = step.maneuver.roundabout_exit_angle();
                        s.road = step.road.name().to_owned();
                        s.cue = step.cue.alternate_text.first().cloned().unwrap_or_default();
                        if s.road.is_empty() {
                            s.road = s.cue.clone();
                        }
                        s.lanes = step
                            .lanes
                            .iter()
                            .map(|l| {
                                l.lane_directions.iter().fold(0, |acc, d| {
                                    let bit = 1 << (d.shape().value() & 15);
                                    acc | bit | if d.is_highlighted() { bit << 16 } else { 0 }
                                })
                            })
                            .collect();
                        let next = m.steps.get(1);
                        s.then = next.map_or(0, |n| n.maneuver.type_().value());
                        s.then_exit = next.map_or(0, |n| n.maneuver.roundabout_exit_number());
                    }
                }
            }
            x if x == INSTRUMENT_CLUSTER_NAVIGATION_CURRENT_POSITION as u16 => {
                if let Some(m) = parse::<NavigationCurrentPosition>(id, body, &mut self.failed) {
                    if let Some(d) = m.step_distance.as_ref() {
                        s.active = true;
                        s.meters = if d.distance.has_meters() {
                            d.distance.meters()
                        } else {
                            -1
                        };
                        s.seconds = if d.has_time_to_step_seconds() {
                            d.time_to_step_seconds().try_into().unwrap_or(-1)
                        } else {
                            -1
                        };

                        s.value = d.distance.display_value().to_owned();
                        s.unit = d.distance.display_units().value();
                    }
                    if let Some(d) = m.destination_distances.first() {
                        s.arrival_seconds = if d.has_time_to_arrival_seconds() {
                            d.time_to_arrival_seconds().try_into().unwrap_or(-1)
                        } else {
                            -1
                        };
                        s.eta = d.estimated_time_at_arrival().to_owned();
                    }
                }
            }
            x if first => warn!("nav: unhandled message {x:#06x}, {} bytes", body.len()),
            _ => {}
        }
        if *s != before || self.delivered_at.is_some_and(|t| t.elapsed() >= HEARTBEAT) {
            self.changed = true;
        }
        None
    }
}

/// Short message names for the diagnostic summary.
fn short_name(id: u16) -> String {
    match id {
        x if x == INSTRUMENT_CLUSTER_NAVIGATION_STATE as u16 => "state".into(),
        x if x == INSTRUMENT_CLUSTER_NAVIGATION_CURRENT_POSITION as u16 => "position".into(),
        x if x == INSTRUMENT_CLUSTER_NAVIGATION_STATUS as u16 => "status".into(),
        x if x == INSTRUMENT_CLUSTER_NAVIGATION_TURN_EVENT as u16 => "turn".into(),
        x if x == INSTRUMENT_CLUSTER_NAVIGATION_DISTANCE_EVENT as u16 => "distance".into(),
        x => format!("{x:#06x}"),
    }
}

/// Frame flags for a single-frame reply to a frame with `flags`.
pub fn reply_flags(flags: u8) -> u8 {
    (flags & !MASK) | FIRST | LAST
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::frame::ENCRYPTED;
    const CONTROL: u8 = 1 << 2;

    fn frame(msg: &[u8]) -> (Header, Vec<u8>) {
        let h = Header {
            ch: 9,
            flags: ENCRYPTED | FIRST | LAST,
            total: 0,
            hlen: 4,
            len: msg.len(),
        };
        (h, msg.to_vec())
    }

    fn msg(id: u16, m: &impl Message) -> Vec<u8> {
        let mut v = id.to_be_bytes().to_vec();
        m.write_to_vec(&mut v).unwrap();
        v
    }

    /// After the car's highest service id (it may use ids it does not declare), else on the first free one.
    #[test]
    fn declared_once_on_a_free_channel() {
        let mut full = ServiceDiscoveryResponse::new();
        for id in [1, 255] {
            let mut s = Service::new();
            s.set_id(id);
            full.services.push(s);
        }
        assert_eq!(declare(&mut full), Some(2));
        let mut sdr = ServiceDiscoveryResponse::new();
        for id in [1, 2, 4] {
            let mut s = Service::new();
            s.set_id(id);
            sdr.services.push(s);
        }
        assert_eq!(declare(&mut sdr), Some(5));
        let n = sdr
            .services
            .last()
            .unwrap()
            .navigation_status_service
            .as_ref()
            .unwrap();
        assert_eq!(n.type_(), InstrumentClusterType::ENUM);
        // The car's own (or an already added) service: left alone
        assert_eq!(declare(&mut sdr), None);
        assert_eq!(sdr.services.len(), 4);
    }

    #[test]
    fn channel_open_is_answered() {
        let mut nav = Nav::default();
        let mut req = ChannelOpenRequest::new();
        req.set_priority(0);
        req.set_service_id(9);
        // In two frames, as a control message
        let m = msg(MESSAGE_CHANNEL_OPEN_REQUEST as u16, &req);
        let (mut h, _) = frame(&m);
        h.flags = ENCRYPTED | CONTROL | FIRST;
        assert!(nav.phone(h, &m[..3]).unwrap().is_none());
        h.flags = ENCRYPTED | CONTROL | LAST;
        let r = nav.phone(h, &m[3..]).unwrap().unwrap();
        assert_eq!(
            u16::from_be_bytes([r[0], r[1]]),
            MESSAGE_CHANNEL_OPEN_RESPONSE as u16
        );
        let resp = ChannelOpenResponse::parse_from_bytes(&r[2..]).unwrap();
        assert_eq!(resp.status(), MessageStatus::STATUS_SUCCESS);
        assert_eq!(reply_flags(h.flags), ENCRYPTED | CONTROL | FIRST | LAST);
        assert!(nav.take_change().is_none());
    }

    /// An oversized message is dropped up to the next one, and unknown or garbled ones are skipped: none ends the session.
    #[test]
    fn bad_messages_are_dropped() {
        let mut nav = Nav::default();
        let (mut h, _) = frame(&[]);
        h.flags = ENCRYPTED | FIRST;
        assert!(nav.phone(h, &vec![0; MAX_MSG]).unwrap().is_none());
        h.flags = ENCRYPTED;
        assert!(nav.phone(h, &[0; 16]).unwrap().is_none());
        h.flags = ENCRYPTED | LAST;
        assert!(nav.phone(h, &[0; 16]).unwrap().is_none());
        for m in [&b"\x80\x08"[..], b"\x80\x03\xff\xff", b"\x80"] {
            let (h, p) = frame(m);
            assert!(nav.phone(h, &p).unwrap().is_none());
        }
        assert!(nav.take_change().is_none());
        // Then a good one
        let mut st = NavigationStatus::new();
        st.set_status(NavigationStatusEnum::ACTIVE);
        let (h, p) = frame(&msg(INSTRUMENT_CLUSTER_NAVIGATION_STATUS as u16, &st));
        nav.phone(h, &p).unwrap();
        let s = nav.take_change().unwrap();
        assert!(s.active);
        // Unknown until the phone says
        assert_eq!((s.meters, s.seconds, s.arrival_seconds), (-1, -1, -1));
    }

    /// Roundabout turn side is the traffic side: RIGHT (as sent in right-hand traffic) is counterclockwise.
    #[test]
    fn legacy_roundabout_direction() {
        use navigation_maneuver::NavigationType as T;
        use navigation_next_turn_event::{NextTurnEnum, TurnSide};
        let mut t = NavigationNextTurnEvent::new();
        t.set_event(NextTurnEnum::ROUNDABOUT_ENTER_AND_EXIT);
        for (side, want) in [
            (TurnSide::RIGHT, T::ROUNDABOUT_ENTER_AND_EXIT_CCW),
            (TurnSide::LEFT, T::ROUNDABOUT_ENTER_AND_EXIT_CW),
        ] {
            t.set_turn_side(side);
            assert_eq!(legacy_maneuver(&t), want.value());
        }
    }

    #[test]
    fn legacy_turn_and_distance() {
        let mut nav = Nav::default();
        let mut t = NavigationNextTurnEvent::new();
        t.set_road("Str. Valea Trandafirilor".into());
        t.set_turn_side(navigation_next_turn_event::TurnSide::LEFT);
        t.set_event(navigation_next_turn_event::NextTurnEnum::TURN);
        t.set_image(vec![0x89, b'P', b'N', b'G']);
        let (h, p) = frame(&msg(INSTRUMENT_CLUSTER_NAVIGATION_TURN_EVENT as u16, &t));
        assert!(nav.phone(h, &p).unwrap().is_none());
        let mut d = NavigationNextTurnDistanceEvent::new();
        d.set_distance_meters(1234);
        d.set_time_to_turn_seconds(60);
        d.set_display_distance_e3(1200);
        d.set_display_distance_unit(
            navigation_next_turn_distance_event::DistanceUnits::KILOMETERS_P1,
        );
        let (h, p) = frame(&msg(
            INSTRUMENT_CLUSTER_NAVIGATION_DISTANCE_EVENT as u16,
            &d,
        ));
        nav.phone(h, &p).unwrap();
        let s = nav.take_change().unwrap().clone();
        assert!(s.active);
        assert_eq!(
            s.maneuver,
            navigation_maneuver::NavigationType::TURN_NORMAL_LEFT.value()
        );
        assert_eq!((s.meters, s.seconds, s.value.as_str()), (1234, 60, "1.2"));
        assert_eq!(s.road, "Str. Valea Trandafirilor");
        assert_eq!(s.image.len(), 4);
        assert!(nav.take_change().is_none());
        // Navigation ends: the HUD clears
        let mut st = NavigationStatus::new();
        st.set_status(NavigationStatusEnum::INACTIVE);
        let (h, p) = frame(&msg(INSTRUMENT_CLUSTER_NAVIGATION_STATUS as u16, &st));
        nav.phone(h, &p).unwrap();
        assert_eq!(nav.take_change(), Some(&NavState::default()));
    }

    #[test]
    fn state_and_position() {
        let mut nav = Nav::default();
        let mut m = NavigationState::new();
        let mut step = NavigationStep::new();
        step.maneuver
            .mut_or_insert_default()
            .set_type(navigation_maneuver::NavigationType::ROUNDABOUT_ENTER_AND_EXIT_CCW);
        step.maneuver
            .mut_or_insert_default()
            .set_roundabout_exit_number(2);
        step.maneuver
            .mut_or_insert_default()
            .set_roundabout_exit_angle(90);
        step.cue
            .mut_or_insert_default()
            .alternate_text
            .push("Bd. Dacia".into());
        use navigation_lane::lane_direction::Shape;
        for dirs in [
            &[(Shape::NORMAL_LEFT, false)][..],
            &[(Shape::STRAIGHT, true), (Shape::SLIGHT_RIGHT, false)],
        ] {
            let mut lane = NavigationLane::new();
            for &(shape, hl) in dirs {
                let mut d = navigation_lane::LaneDirection::new();
                d.set_shape(shape);
                d.set_is_highlighted(hl);
                lane.lane_directions.push(d);
            }
            step.lanes.push(lane);
        }
        m.steps.push(step);
        let mut then = NavigationStep::new();
        then.maneuver
            .mut_or_insert_default()
            .set_type(navigation_maneuver::NavigationType::TURN_NORMAL_LEFT);
        m.steps.push(then);
        let (h, p) = frame(&msg(INSTRUMENT_CLUSTER_NAVIGATION_STATE as u16, &m));
        nav.phone(h, &p).unwrap();
        let mut pos = NavigationCurrentPosition::new();
        let d = pos.step_distance.mut_or_insert_default();
        d.set_time_to_step_seconds(16);
        let dist = d.distance.mut_or_insert_default();
        dist.set_meters(40);
        dist.set_display_value("40".into());
        dist.set_display_units(navigation_distance::DistanceUnits::METERS);
        let mut dest = NavigationDestinationDistance::new();
        dest.set_time_to_arrival_seconds(838);
        dest.set_estimated_time_at_arrival("20:57".into());
        pos.destination_distances.push(dest);
        let (h, p) = frame(&msg(
            INSTRUMENT_CLUSTER_NAVIGATION_CURRENT_POSITION as u16,
            &pos,
        ));
        nav.phone(h, &p).unwrap();
        let s = nav.take_change().unwrap();
        assert_eq!(
            (s.exit, s.road.as_str(), s.meters, s.seconds),
            (2, "Bd. Dacia", 40, 16)
        );
        // No road name: the cue stands in for it, and is kept as is
        assert_eq!(s.cue, "Bd. Dacia");
        assert_eq!(s.angle, 90);
        assert_eq!(
            (s.value.as_str(), s.unit),
            ("40", navigation_distance::DistanceUnits::METERS.value())
        );
        assert_eq!((s.arrival_seconds, s.eta.as_str()), (838, "20:57"));
        assert_eq!(
            s.then,
            navigation_maneuver::NavigationType::TURN_NORMAL_LEFT.value()
        );
        // NORMAL_LEFT=4; STRAIGHT=1 (recommended) + SLIGHT_RIGHT=3
        assert_eq!(s.lanes, [1 << 4, (1 << 1) | (1 << 3) | (1 << 17)]);
    }

    /// Maneuver types past 42 (androidx.car.app numbering) are read as such, not as UNKNOWN.
    #[test]
    fn newer_maneuver_types() {
        let mut nav = Nav::default();
        let mut m = NavigationState::new();
        let mut step = NavigationStep::new();
        step.maneuver
            .mut_or_insert_default()
            .set_type(navigation_maneuver::NavigationType::ROUNDABOUT_EXIT_CCW);
        m.steps.push(step);
        let (h, p) = frame(&msg(INSTRUMENT_CLUSTER_NAVIGATION_STATE as u16, &m));
        nav.phone(h, &p).unwrap();
        assert_eq!(nav.take_change().unwrap().maneuver, 46);
    }

    /// An unchanged state still reaches the app every HEARTBEAT while the phone sends; rerouting is reported.
    #[test]
    fn heartbeat_and_rerouting() {
        let mut nav = Nav::default();
        let mut st = NavigationStatus::new();
        st.set_status(NavigationStatusEnum::REROUTING);
        let (h, p) = frame(&msg(INSTRUMENT_CLUSTER_NAVIGATION_STATUS as u16, &st));
        nav.phone(h, &p).unwrap();
        let s = nav.take_change().unwrap();
        assert!(s.active && s.rerouting);
        // The same message again: no change, and too soon for a heartbeat
        nav.phone(h, &p).unwrap();
        assert!(nav.take_change().is_none());
        // Later the same message is delivered again
        nav.delivered_at = Some(Instant::now() - HEARTBEAT);
        nav.phone(h, &p).unwrap();
        assert!(nav.take_change().is_some());
        st.set_status(NavigationStatusEnum::ACTIVE);
        let (h, p) = frame(&msg(INSTRUMENT_CLUSTER_NAVIGATION_STATUS as u16, &st));
        nav.phone(h, &p).unwrap();
        let s = nav.take_change().unwrap();
        assert!(s.active && !s.rerouting);
    }

    #[test]
    fn multi_frame_message() {
        let mut nav = Nav::default();
        let mut t = NavigationNextTurnEvent::new();
        t.set_road("X".into());
        t.set_image(vec![7; 20_000]);
        let m = msg(INSTRUMENT_CLUSTER_NAVIGATION_TURN_EVENT as u16, &t);
        let (a, b) = m.split_at(10_000);
        let h = |flags| Header {
            ch: 9,
            flags,
            total: m.len() as u32,
            hlen: 8,
            len: 0,
        };
        assert!(nav.phone(h(ENCRYPTED | FIRST), a).unwrap().is_none());
        assert!(nav.take_change().is_none());
        nav.phone(h(ENCRYPTED | LAST), b).unwrap();
        assert_eq!(nav.take_change().unwrap().image.len(), 20_000);
    }
}
