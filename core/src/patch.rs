//! Car->phone message patching.
//! SPDX-License-Identifier: GPL-2.0-only
//! Logic ported from aa-proxy-rs (src/mitm.rs) by Mariusz Białończyk and contributors.

use crate::protos::ControlMessageType::MESSAGE_SERVICE_DISCOVERY_RESPONSE;
use crate::protos::SensorMessageId::SENSOR_MESSAGE_BATCH;
use crate::protos::SensorType::*;
use crate::protos::*;
use log::{info, warn};
use protobuf::Message;

pub const FLAG_NO_TAP_RESTRICTION: i32 = 1;
pub const FLAG_VIDEO_IN_MOTION: i32 = 2;
pub const FLAG_DEVELOPER_MODE: i32 = 4;
pub const FLAG_NAV_HUD: i32 = 8;
/// With developer mode: present as "Google/Emulator" instead of "Google/Desktop Head Unit" (avoids AA's crashy DHU paths).
pub const FLAG_DEV_EMULATOR: i32 = 16;
/// Tell the phone the head unit speaks protocol 1.7, so Google Maps sends the rich nav data (ETA, lanes, next turn).
pub const FLAG_PROTO_17: i32 = 32;

const DHU_MAKE: &str = "Google";
const DHU_MODEL: &str = "Desktop Head Unit";
const EMU_MODEL: &str = "Emulator";
const RAW_GPS_ONLY: u32 = 256;

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Opts {
    pub dpi: u16,
    pub no_tap_restriction: bool,
    pub video_in_motion: bool,
    pub developer_mode: bool,
    /// With developer mode: use model "Emulator" instead of "Desktop Head Unit".
    pub dev_emulator: bool,
    /// Rewrite the car's VersionRequest to 1.7 towards the phone (experimental).
    pub proto_17: bool,
    /// Declare a navigation status channel to the phone for the HUD (`nav`).
    pub nav_hud: bool,
}

impl Opts {
    /// dpi <= 0 or > u16::MAX: no DPI override.
    pub fn from_flags(dpi: i32, flags: i32) -> Self {
        Self {
            dpi: u16::try_from(dpi).unwrap_or(0),
            no_tap_restriction: flags & FLAG_NO_TAP_RESTRICTION != 0,
            video_in_motion: flags & FLAG_VIDEO_IN_MOTION != 0,
            developer_mode: flags & FLAG_DEVELOPER_MODE != 0,
            dev_emulator: flags & FLAG_DEV_EMULATOR != 0,
            proto_17: flags & FLAG_PROTO_17 != 0,
            nav_hud: flags & FLAG_NAV_HUD != 0,
        }
    }
}

pub struct Patcher {
    opts: Opts,
    sensor: Option<u8>,
    /// The HUD navigation channel declared to the phone.
    nav: Option<u8>,
    /// The car's last night mode report (`SENSOR_NIGHT_MODE`), for the HUD's colors.
    night: Option<bool>,
    /// The car's last speed (speed_e3 = m/s * 1000); kept for the log and possible future use.
    speed: Option<i32>,
    /// Last speed written to the log, to avoid spamming on every batch.
    speed_logged: i32,
    diag: bool,
    /// The car's guidance audio channels (where the phone streams voice prompts); for the guidance detector.
    guidance: Vec<u8>,
}

impl Patcher {
    pub fn new(opts: Opts) -> Self {
        Self {
            opts,
            sensor: None,
            nav: None,
            night: None,
            speed: None,
            speed_logged: i32::MIN,
            diag: false,
            guidance: Vec::new(),
        }
    }

    pub fn set_diag(&mut self, diag: bool) {
        self.diag = diag;
    }

    /// The car's last known speed in m/s, if it reports SENSOR_SPEED.
    pub fn speed(&self) -> Option<f32> {
        self.speed.map(|e3| e3 as f32 / 1000.0)
    }

    /// The car's guidance audio channels, known after its service discovery.
    pub fn guidance(&self) -> &[u8] {
        &self.guidance
    }

    /// Whether to tell the phone the head unit is protocol 1.7.
    pub fn proto_17(&self) -> bool {
        self.opts.proto_17
    }

    pub fn nav(&self) -> Option<u8> {
        self.nav
    }

    pub fn night(&self) -> Option<bool> {
        self.night
    }

    /// True if car->phone messages on `channel` may be patched, so the relay must deliver them reassembled.
    pub fn wants(&self, channel: u8) -> bool {
        let o = self.opts;
        match channel {
            0 => {
                o.dpi > 0
                    || o.no_tap_restriction
                    || o.video_in_motion
                    || o.developer_mode
                    || o.nav_hud
            }
            ch => self.sensor == Some(ch),
        }
    }

    /// `msg`: one complete decrypted car->phone message `[msg_id u16 BE][protobuf]`. Patches in place; Ok(true) if modified.
    pub fn car_to_phone(&mut self, channel: u8, msg: &mut Vec<u8>) -> crate::Result<bool> {
        let Some(&id) = msg.first_chunk::<2>() else {
            return Ok(false);
        };
        if !self.wants(channel) {
            return Ok(false);
        }
        let id = u16::from_be_bytes(id);
        match channel {
            0 if id == MESSAGE_SERVICE_DISCOVERY_RESPONSE as u16 => {
                let (opts, sensor, nav, guidance, diag) = (
                    self.opts,
                    &mut self.sensor,
                    &mut self.nav,
                    &mut self.guidance,
                    self.diag,
                );
                apply(msg, |sdr: &mut ServiceDiscoveryResponse| {
                    let changed = patch_sdr(opts, sensor, sdr);
                    if opts.nav_hud || diag {
                        // Guidance audio channels: the phone streams Google Maps' voice prompts here
                        *guidance = sdr
                            .services
                            .iter()
                            .filter(|s| {
                                s.media_sink_service.as_ref().is_some_and(|m| {
                                    m.audio_type() == AudioStreamType::AUDIO_STREAM_GUIDANCE
                                })
                            })
                            .filter_map(|s| u8::try_from(s.id()).ok())
                            .collect();
                    }
                    if opts.nav_hud {
                        *nav = crate::nav::declare(sdr);
                        // The HUD follows the car's night mode: sensor batches must be seen
                        if sensor.is_none() {
                            *sensor = sdr
                                .services
                                .iter()
                                .find(|s| s.sensor_source_service.is_some())
                                .and_then(|s| u8::try_from(s.id()).ok());
                        }
                    }
                    changed | nav.is_some()
                })
            }
            ch if ch != 0 && id == SENSOR_MESSAGE_BATCH as u16 => {
                if self.opts.nav_hud || self.diag {
                    if let Ok(b) = SensorBatch::parse_from_bytes(&msg[2..]) {
                        if let Some(n) = b.night_mode_data.last() {
                            self.night = Some(n.night_mode());
                        }
                        if let Some(sp) = b.speed_data.last() {
                            self.speed = Some(sp.speed_e3());
                            // Log only on a real change (>= ~1.8 km/h) so it does not flood
                            if self.diag && (sp.speed_e3() - self.speed_logged).abs() >= 500 {
                                self.speed_logged = sp.speed_e3();
                                info!(
                                    "car: speed {:.0} km/h{}",
                                    sp.speed_e3() as f32 * 0.0036,
                                    if sp.cruise_engaged() {
                                        format!(
                                            " (cruise {:.0})",
                                            sp.cruise_set_speed() as f32 * 0.0036
                                        )
                                    } else {
                                        String::new()
                                    }
                                );
                            }
                        }
                    }
                }
                if self.opts.no_tap_restriction || self.opts.video_in_motion {
                    let full = self.opts.video_in_motion;
                    apply(msg, |b: &mut SensorBatch| patch_batch(b, full))
                } else {
                    Ok(false)
                }
            }
            _ => Ok(false),
        }
    }
}

/// Parses `msg` body as `M`, re-serializes only if `patch` changed it. Parse failure forwards unchanged.
fn apply<M: Message>(msg: &mut Vec<u8>, patch: impl FnOnce(&mut M) -> bool) -> crate::Result<bool> {
    let mut m = match M::parse_from_bytes(&msg[2..]) {
        Ok(m) => m,
        Err(e) => {
            warn!("patch: {} parse failed, forwarding unchanged: {e}", M::NAME);
            return Ok(false);
        }
    };
    if !patch(&mut m) {
        return Ok(false);
    }
    msg.truncate(2);
    m.write_to_vec(msg)?;
    Ok(true)
}

/// Sets `f` to `v`; true if the value changed.
fn put<T: PartialEq>(f: &mut Option<T>, v: T) -> bool {
    let changed = f.as_ref() != Some(&v);
    *f = Some(v);
    changed
}

/// Logs the services the car declares, if `msg` (`[msg_id u16 BE][protobuf]`, ch0) is its ServiceDiscoveryResponse.
/// Only service kinds: no make/model/vehicle id.
pub fn log_services(msg: &[u8]) {
    let Some(&id) = msg.first_chunk::<2>() else {
        return;
    };
    if u16::from_be_bytes(id) != MESSAGE_SERVICE_DISCOVERY_RESPONSE as u16 {
        return;
    }
    match ServiceDiscoveryResponse::parse_from_bytes(&msg[2..]) {
        Ok(sdr) => {
            info!("car: identity {}", identity(&sdr));
            info!("car: services {}", services(&sdr));
        }
        Err(e) => warn!("car: ServiceDiscoveryResponse parse failed: {e}"),
    }
}

/// Who the car says it is (before the developer-mode patch renames the head unit); the vehicle id only as present or not.
fn identity(sdr: &ServiceDiscoveryResponse) -> String {
    let mut out = Vec::new();
    let mut add = |k: &str, v: Option<&str>| {
        if let Some(v) = v.filter(|v| !v.is_empty()) {
            out.push(format!("{k}={v:?}"));
        }
    };
    add("display_name", sdr.display_name.as_deref());
    add("make", sdr.make.as_deref());
    add("model", sdr.model.as_deref());
    add("year", sdr.year.as_deref());
    add("hu_make", sdr.head_unit_make.as_deref());
    add("hu_model", sdr.head_unit_model.as_deref());
    add("hu_build", sdr.head_unit_software_build.as_deref());
    add("hu_version", sdr.head_unit_software_version.as_deref());
    if let Some(i) = sdr.headunit_info.as_ref() {
        add("info.make", i.make.as_deref());
        add("info.model", i.model.as_deref());
        add("info.year", i.year.as_deref());
        add("info.hu_make", i.head_unit_make.as_deref());
        add("info.hu_model", i.head_unit_model.as_deref());
        add("info.hu_build", i.head_unit_software_build.as_deref());
        add("info.hu_version", i.head_unit_software_version.as_deref());
    }
    let id = sdr.vehicle_id.is_some()
        || sdr
            .headunit_info
            .as_ref()
            .is_some_and(|i| i.vehicle_id.is_some());
    if let Some(p) = sdr.driver_position {
        out.push(format!("driver={:?}", p.enum_value_or_default()));
    }
    out.push(format!("vehicle_id={}", if id { "set" } else { "none" }));
    out.join(" ")
}

fn services(sdr: &ServiceDiscoveryResponse) -> String {
    sdr.services
        .iter()
        .map(|s| format!("{}:{}", s.id(), service_kind(s)))
        .collect::<Vec<_>>()
        .join(", ")
}

fn service_kind(s: &Service) -> String {
    if let Some(m) = s.media_sink_service.as_ref() {
        return if m.video_configs.is_empty() {
            format!("audio_sink({:?})", m.audio_type())
        } else {
            // Every configuration the car offers: resolution, fps, margins, dpi, codec
            let configs: Vec<String> = m
                .video_configs
                .iter()
                .map(|c| {
                    let res = format!("{:?}", c.codec_resolution());
                    let fps = if c.frame_rate == Some(VideoFrameRateType::VIDEO_FPS_60.into()) {
                        60
                    } else {
                        30
                    };
                    let codec = if c.video_codec_type.is_some() {
                        format!(" {:?}", c.video_codec_type())
                    } else {
                        String::new()
                    };
                    format!(
                        "{}@{fps} margins {}x{} dpi {}{codec}",
                        res.trim_start_matches("VIDEO_"),
                        c.width_margin(),
                        c.height_margin(),
                        c.density()
                    )
                })
                .collect();
            format!("video_sink({:?}: {})", m.display_type(), configs.join("; "))
        };
    }
    if let Some(n) = s.navigation_status_service.as_ref() {
        let image = n
            .image_options
            .as_ref()
            .map(|i| format!(" {}x{}x{}bit", i.width(), i.height(), i.colour_depth_bits()))
            .unwrap_or_default();
        return format!(
            "NAVIGATION_STATUS({:?} every {}ms{image})",
            n.type_(),
            n.minimum_interval_ms()
        );
    }
    if let Some(v) = s.vendor_extension_service.as_ref() {
        let data = v.data();
        let hex: String = data.iter().take(64).map(|b| format!("{b:02x}")).collect();
        return format!(
            "vendor_extension(name={:?} apps=[{}] data={}B{})",
            v.service_name(),
            v.package_white_list.join(" "),
            data.len(),
            if hex.is_empty() {
                String::new()
            } else {
                format!(" {hex}")
            }
        );
    }
    if let Some(src) = s.sensor_source_service.as_ref() {
        let list: Vec<String> = src
            .sensors
            .iter()
            .map(|x| format!("{:?}", x.sensor_type()))
            .collect();
        return format!("sensors({})", list.join(" "));
    }
    let kind = if s.input_source_service.is_some() {
        "input"
    } else if s.media_source_service.is_some() {
        "mic"
    } else if s.bluetooth_service.is_some() {
        "bluetooth"
    } else if s.radio_service.is_some() {
        "radio"
    } else if s.media_playback_service.is_some() {
        "media_status"
    } else if s.phone_status_service.is_some() {
        "phone_status"
    } else if s.media_browser_service.is_some() {
        "media_browser"
    } else if s.generic_notification_service.is_some() {
        "notifications"
    } else if s.wifi_projection_service.is_some() {
        "wifi_projection"
    } else {
        "unknown"
    };
    kind.into()
}

/// The car's main video sink.
pub fn main_video(m: &MediaSinkService) -> bool {
    m.display_type() == DisplayType::DISPLAY_TYPE_MAIN && !m.video_configs.is_empty()
}

fn patch_sdr(o: Opts, sensor: &mut Option<u8>, sdr: &mut ServiceDiscoveryResponse) -> bool {
    let mut changed = false;

    if o.dpi > 0 {
        let dpi = u32::from(o.dpi);
        if let Some(sink) = sdr
            .services
            .iter_mut()
            .filter_map(|s| s.media_sink_service.as_mut())
            .find(|m| main_video(m))
        {
            for c in &mut sink.video_configs {
                let prev = (c.density(), c.real_density());
                if put(&mut c.density, dpi) | put(&mut c.real_density, dpi) {
                    info!("patch: MAIN DPI density/real_density {prev:?} -> {dpi}");
                    changed = true;
                }
            }
        }
    }

    if let Some(svc) = sdr
        .services
        .iter_mut()
        .find(|s| !s.sensor_source_service.sensors.is_empty())
    {
        let id = u8::try_from(svc.id()).ok();
        let src = svc
            .sensor_source_service
            .as_mut()
            .expect("non-empty sensors");
        if o.no_tap_restriction || o.video_in_motion {
            // SENSOR_SPEED stays declared so the car keeps sending it (we read the real value); its value is zeroed
            // in the batch, so Android Auto still sees the car parked and applies no tap restriction.
            *sensor = id;
            info!("patch: sensor channel {id:?} (speed zeroed in batches, not stripped)");
        }
        if o.video_in_motion {
            let len = src.sensors.len();
            // Other motion sensors are stripped from the declaration; speed is kept (zeroed in the batch).
            let motion = [
                SENSOR_ACCELEROMETER_DATA,
                SENSOR_GYROSCOPE_DATA,
                SENSOR_DEAD_RECKONING_DATA,
            ];
            src.sensors.retain(|s| !motion.contains(&s.sensor_type()));
            if (src.sensors.len() != len) | put(&mut src.location_characterization, RAW_GPS_ONLY) {
                info!("patch: video in motion: motion sensors stripped, location_characterization=RAW_GPS_ONLY");
                changed = true;
            }
        }
    }

    if o.developer_mode {
        let model = if o.dev_emulator { EMU_MODEL } else { DHU_MODEL };
        let mut dev = put(&mut sdr.make, DHU_MAKE.into())
            | put(&mut sdr.model, model.into())
            | put(&mut sdr.head_unit_make, DHU_MAKE.into())
            | put(&mut sdr.head_unit_model, model.into());
        if let Some(i) = sdr.headunit_info.as_mut() {
            dev |= put(&mut i.make, DHU_MAKE.into())
                | put(&mut i.model, model.into())
                | put(&mut i.head_unit_make, DHU_MAKE.into())
                | put(&mut i.head_unit_model, model.into());
        }
        if dev {
            info!("patch: developer mode (make/model = {DHU_MAKE}/{model})");
            changed = true;
        }
    }

    changed
}

/// Video in motion: reports a parked, stationary car.
fn patch_batch(b: &mut SensorBatch, full: bool) -> bool {
    // A batch may carry several samples per sensor; each must look parked.
    let mut changed = false;
    // Always: zero SENSOR_SPEED so Android Auto sees the car parked (removes the tap restriction) while it stays declared.
    for d in &mut b.speed_data {
        changed |= put(&mut d.speed_e3, 0) | put(&mut d.cruise_engaged, false);
    }
    if !full {
        return changed;
    }
    for d in &mut b.driving_status_data {
        changed |= put(&mut d.status, 0);
    }
    for d in &mut b.gear_data {
        changed |= put(&mut d.gear, Gear::GEAR_PARK.into());
    }
    for d in &mut b.parking_brake_data {
        changed |= put(&mut d.parking_brake, true);
    }
    for d in &mut b.location_data {
        changed |= put(&mut d.speed_e3, 0) | put(&mut d.bearing_e6, 0);
    }
    for d in &mut b.accelerometer_data {
        // Parked car feels gravity only.
        changed |= put(&mut d.acceleration_x_e3, 0)
            | put(&mut d.acceleration_y_e3, 0)
            | put(&mut d.acceleration_z_e3, 9810);
    }
    for d in &mut b.gyroscope_data {
        changed |= put(&mut d.rotation_speed_x_e3, 0)
            | put(&mut d.rotation_speed_y_e3, 0)
            | put(&mut d.rotation_speed_z_e3, 0);
    }
    for d in &mut b.dead_reckoning_data {
        changed |= put(&mut d.steering_angle_e1, 0);
        // Keeps the car's wheel count.
        if d.wheel_speed_e3.iter().any(|&w| w != 0) {
            d.wheel_speed_e3.fill(0);
            changed = true;
        }
    }
    for d in &mut b.compass_data {
        changed |= put(&mut d.pitch_e6, 0) | put(&mut d.roll_e6, 0);
    }
    for d in &mut b.rpm_data {
        // Idle engine.
        changed |= put(&mut d.rpm_e3, 700_000);
    }
    changed
}

#[cfg(test)]
mod tests {
    use super::*;

    const SENSOR_CH: u8 = 2;

    trait Add<T> {
        fn add(&mut self) -> &mut T;
    }

    impl<T: Default> Add<T> for Vec<T> {
        fn add(&mut self) -> &mut T {
            self.push(T::default());
            self.last_mut().unwrap()
        }
    }

    fn frame(id: u16, m: &impl Message) -> Vec<u8> {
        let mut v = id.to_be_bytes().to_vec();
        m.write_to_vec(&mut v).unwrap();
        v
    }

    fn sdr() -> Vec<u8> {
        let mut r = ServiceDiscoveryResponse::new();
        let mut video = Service::new();
        video.set_id(1);
        let sink = video.media_sink_service.mut_or_insert_default();
        sink.set_display_type(DisplayType::DISPLAY_TYPE_MAIN);
        for d in [140, 160] {
            let mut c = VideoConfiguration::new();
            c.set_density(d);
            c.set_real_density(d);
            sink.video_configs.push(c);
        }
        let mut sensors = Service::new();
        sensors.set_id(SENSOR_CH.into());
        let src = sensors.sensor_source_service.mut_or_insert_default();
        for t in [SENSOR_SPEED, SENSOR_GEAR, SENSOR_GYROSCOPE_DATA] {
            let mut s = sensor_source_service::Sensor::new();
            s.set_sensor_type(t);
            src.sensors.push(s);
        }
        r.services = vec![video, sensors];
        r.set_make("Car".into());
        r.set_model("X".into());
        r.headunit_info
            .mut_or_insert_default()
            .set_make("Car".into());
        frame(MESSAGE_SERVICE_DISCOVERY_RESPONSE as u16, &r)
    }

    fn batch() -> Vec<u8> {
        let mut b = SensorBatch::new();
        b.driving_status_data.add().set_status(31);
        b.gear_data.add().set_gear(Gear::GEAR_DRIVE);
        b.parking_brake_data.add().set_parking_brake(false);
        let s = b.speed_data.add();
        s.set_speed_e3(20_000);
        s.set_cruise_engaged(true);
        b.speed_data.add().set_speed_e3(21_000);
        let l = b.location_data.add();
        l.set_latitude_e7(1);
        l.set_longitude_e7(2);
        l.set_speed_e3(20_000);
        l.set_bearing_e6(90);
        b.accelerometer_data.add().set_acceleration_x_e3(5);
        b.gyroscope_data.add().set_rotation_speed_z_e3(5);
        let d = b.dead_reckoning_data.add();
        d.set_steering_angle_e1(30);
        d.wheel_speed_e3 = vec![1, 2];
        let c = b.compass_data.add();
        c.set_bearing_e6(90);
        c.set_pitch_e6(3);
        b.rpm_data.add().set_rpm_e3(2_500_000);
        frame(SENSOR_MESSAGE_BATCH as u16, &b)
    }

    fn parse<M: Message>(v: &[u8]) -> M {
        M::parse_from_bytes(&v[2..]).unwrap()
    }

    #[test]
    fn services_listed() {
        let mut r: ServiceDiscoveryResponse = parse(&sdr());
        assert_eq!(
            services(&r),
            "1:video_sink(DISPLAY_TYPE_MAIN: 800x480@30 margins 0x0 dpi 140; 800x480@30 margins 0x0 dpi 160), 2:sensors(SENSOR_SPEED SENSOR_GEAR SENSOR_GYROSCOPE_DATA)"
        );
        let mut ext = Service::new();
        ext.set_id(10);
        let v = ext.vendor_extension_service.mut_or_insert_default();
        v.set_service_name("com.example.ext".into());
        v.package_white_list = vec!["a.b".into(), "c.d".into()];
        v.set_data(vec![0xab, 0x01]);
        r.services.push(ext);
        assert!(services(&r).ends_with(
            ", 10:vendor_extension(name=\"com.example.ext\" apps=[a.b c.d] data=2B ab01)"
        ));
        let mut nav = Service::new();
        nav.set_id(8);
        let n = nav.navigation_status_service.mut_or_insert_default();
        n.set_minimum_interval_ms(500);
        n.set_type(navigation_status_service::InstrumentClusterType::IMAGE);
        let i = n.image_options.mut_or_insert_default();
        i.set_width(256);
        i.set_height(256);
        i.set_colour_depth_bits(16);
        r.services.push(nav);
        assert!(services(&r).ends_with(", 8:NAVIGATION_STATUS(IMAGE every 500ms 256x256x16bit)"));
        r.set_head_unit_make("Maker".into());
        r.set_vehicle_id("secret-vin".into());
        r.headunit_info
            .mut_or_insert_default()
            .set_head_unit_model("HU-1".into());
        let id = identity(&r);
        assert!(id.contains("hu_make=\"Maker\""), "{id}");
        assert!(id.contains("info.hu_model=\"HU-1\""), "{id}");
        assert!(
            id.ends_with("vehicle_id=set") && !id.contains("secret"),
            "{id}"
        );
        // Not a ServiceDiscoveryResponse, too short: ignored
        log_services(&frame(SENSOR_MESSAGE_BATCH as u16, &SensorBatch::new()));
        log_services(&[0]);
    }

    fn run(opts: Opts) -> (Patcher, ServiceDiscoveryResponse) {
        let mut p = Patcher::new(opts);
        let mut v = sdr();
        assert!(p.car_to_phone(0, &mut v).unwrap());
        (p, parse(&v))
    }

    fn sensor_types(r: &ServiceDiscoveryResponse) -> Vec<SensorType> {
        r.services[1]
            .sensor_source_service
            .sensors
            .iter()
            .map(|s| s.sensor_type())
            .collect()
    }

    #[test]
    fn from_flags() {
        assert_eq!(Opts::from_flags(0, 0), Opts::default());
        assert_eq!(Opts::from_flags(-1, 0).dpi, 0);
        assert_eq!(Opts::from_flags(65_536, 0).dpi, 0);
        assert_eq!(
            Opts::from_flags(160, 15),
            Opts {
                dpi: 160,
                no_tap_restriction: true,
                video_in_motion: true,
                developer_mode: true,
                nav_hud: true,
                ..Default::default()
            }
        );
        assert!(Opts::from_flags(0, FLAG_DEV_EMULATOR).dev_emulator);
        assert!(Opts::from_flags(0, FLAG_PROTO_17).proto_17);
    }

    #[test]
    fn off_is_noop() {
        let mut p = Patcher::new(Opts::default());
        assert!(!p.wants(0));
        for (ch, orig) in [(0, sdr()), (SENSOR_CH, batch())] {
            let mut v = orig.clone();
            assert!(!p.car_to_phone(ch, &mut v).unwrap());
            assert_eq!(v, orig);
        }
        assert!(!p.wants(SENSOR_CH));
    }

    #[test]
    fn garbage_forwarded() {
        let mut p = Patcher::new(Opts::from_flags(160, 7));
        for orig in [
            vec![],
            vec![0],
            vec![0, 6, 0xff, 0xff, 0xff],
            vec![0, 6, 0x0a, 0x05, 1],
        ] {
            let mut v = orig.clone();
            assert!(!p.car_to_phone(0, &mut v).unwrap());
            assert_eq!(v, orig);
        }
        // Other control messages are not parsed.
        let mut v = vec![0, 5, 0xff];
        assert!(!p.car_to_phone(0, &mut v).unwrap());
    }

    #[test]
    fn dpi() {
        let (p, r) = run(Opts {
            dpi: 200,
            ..Default::default()
        });
        assert!(!p.wants(SENSOR_CH));
        for c in &r.services[0].media_sink_service.video_configs {
            assert_eq!((c.density(), c.real_density()), (200, 200));
        }
        assert_eq!(sensor_types(&r).len(), 3);
        assert_eq!(r.make(), "Car");
    }

    #[test]
    fn night_mode_tracked_for_the_hud() {
        let mut p = Patcher::new(Opts {
            nav_hud: true,
            ..Opts::default()
        });
        let mut m = sdr();
        p.car_to_phone(0, &mut m).unwrap();
        assert!(p.wants(SENSOR_CH));
        let mut b = SensorBatch::new();
        let mut n = NightModeData::new();
        n.set_night_mode(true);
        b.night_mode_data.push(n);
        let mut m = frame(SENSOR_MESSAGE_BATCH as u16, &b);
        let orig = m.clone();
        // Seen, not patched: video in motion is off
        assert!(!p.car_to_phone(SENSOR_CH, &mut m).unwrap());
        assert_eq!(m, orig);
        assert_eq!(p.night(), Some(true));
    }

    #[test]
    fn tap_restriction() {
        let mut p = Patcher::new(Opts {
            no_tap_restriction: true,
            ..Default::default()
        });
        // The declaration is no longer modified (SENSOR_SPEED stays), so passing the SDR may report no change.
        let mut sv = sdr();
        p.car_to_phone(0, &mut sv).unwrap();
        let r: ServiceDiscoveryResponse = parse(&sv);
        // SENSOR_SPEED stays declared (so the car keeps sending it); only its value is zeroed in the batch
        assert_eq!(
            sensor_types(&r),
            [SENSOR_SPEED, SENSOR_GEAR, SENSOR_GYROSCOPE_DATA]
        );
        assert!(p.wants(SENSOR_CH));
        let mut v = batch();
        assert!(p.car_to_phone(SENSOR_CH, &mut v).unwrap());
        let b: SensorBatch = parse(&v);
        assert!(b.speed_data.iter().all(|s| s.speed_e3() == 0));
        // Not the full parked treatment: gear is left as the car sent it
        assert_eq!(b.gear_data[0].gear(), Gear::GEAR_DRIVE);
        assert_eq!(
            r.services[0].media_sink_service.video_configs[0].density(),
            140
        );
    }

    #[test]
    fn developer_mode() {
        let (_, r) = run(Opts {
            developer_mode: true,
            ..Default::default()
        });
        assert_eq!((r.make(), r.model()), (DHU_MAKE, DHU_MODEL));
        assert_eq!(
            (r.head_unit_make(), r.head_unit_model()),
            (DHU_MAKE, DHU_MODEL)
        );
        let i = &r.headunit_info;
        assert_eq!(
            (i.make(), i.model(), i.head_unit_make(), i.head_unit_model()),
            (DHU_MAKE, DHU_MODEL, DHU_MAKE, DHU_MODEL)
        );
        assert_eq!(sensor_types(&r).len(), 3);
    }

    #[test]
    fn developer_mode_emulator() {
        let (_, r) = run(Opts {
            developer_mode: true,
            dev_emulator: true,
            ..Default::default()
        });
        assert_eq!((r.make(), r.model()), (DHU_MAKE, EMU_MODEL));
        assert_eq!(r.headunit_info.model(), EMU_MODEL);
    }

    #[test]
    fn video_in_motion() {
        let opts = Opts {
            video_in_motion: true,
            ..Default::default()
        };
        let mut p = Patcher::new(opts);
        assert!(p.wants(0) && !p.wants(SENSOR_CH));
        let mut v = batch();
        assert!(!p.car_to_phone(SENSOR_CH, &mut v).unwrap());
        let (mut p, r) = run(opts);
        assert!(p.wants(SENSOR_CH) && !p.wants(1));
        assert_eq!(sensor_types(&r), [SENSOR_SPEED, SENSOR_GEAR]);
        assert_eq!(
            r.services[1]
                .sensor_source_service
                .location_characterization(),
            RAW_GPS_ONLY
        );

        let mut v = batch();
        assert!(p.car_to_phone(SENSOR_CH, &mut v).unwrap());
        let b: SensorBatch = parse(&v);
        assert_eq!(b.driving_status_data[0].status(), 0);
        assert_eq!(b.gear_data[0].gear(), Gear::GEAR_PARK);
        assert!(b.parking_brake_data[0].parking_brake());
        assert!(b
            .speed_data
            .iter()
            .all(|s| (s.speed_e3(), s.cruise_engaged()) == (0, false)));
        let l = &b.location_data[0];
        assert_eq!((l.latitude_e7(), l.speed_e3(), l.bearing_e6()), (1, 0, 0));
        let a = &b.accelerometer_data[0];
        assert_eq!(
            (
                a.acceleration_x_e3(),
                a.acceleration_y_e3(),
                a.acceleration_z_e3()
            ),
            (0, 0, 9810)
        );
        assert_eq!(b.gyroscope_data[0].rotation_speed_z_e3(), 0);
        assert_eq!(
            (
                b.dead_reckoning_data[0].steering_angle_e1(),
                &b.dead_reckoning_data[0].wheel_speed_e3[..]
            ),
            (0, &[0; 2][..])
        );
        let c = &b.compass_data[0];
        assert_eq!((c.bearing_e6(), c.pitch_e6(), c.roll_e6()), (90, 0, 0));
        assert_eq!(b.rpm_data[0].rpm_e3(), 700_000);

        // Already patched: no re-serialize.
        let orig = v.clone();
        assert!(!p.car_to_phone(SENSOR_CH, &mut v).unwrap());
        assert_eq!(v, orig);
    }

    #[test]
    fn all() {
        let (p, r) = run(Opts::from_flags(240, 7));
        assert!(p.wants(SENSOR_CH));
        assert_eq!(
            r.services[0].media_sink_service.video_configs[1].real_density(),
            240
        );
        assert_eq!(sensor_types(&r), [SENSOR_SPEED, SENSOR_GEAR]);
        assert_eq!(r.model(), DHU_MODEL);
    }
}
