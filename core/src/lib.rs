// aaproxy: Android Auto Wireless same-phone MITM proxy core.
// Ported from aa-proxy-rs (Copyright (C) Mariusz Białończyk and aa-proxy-rs contributors), GPL-2.0-only.

include!(concat!(env!("OUT_DIR"), "/protos/mod.rs"));

mod audio;
mod diag;
mod frame;
mod h264;
#[cfg(target_os = "android")]
mod jni;
pub mod nav;
pub mod overlay;
pub mod patch;
mod proxy;
mod resume;
mod tls;

pub use patch::Opts;

pub type Result<T> = std::result::Result<T, Box<dyn std::error::Error + Send + Sync>>;

/// Runs one MITM session on a current_thread tokio runtime until a peer disconnects or fails, or [`quit`] ends it.
/// `phone`: Android Auto side (we are the head unit). `car`: head unit side (we are the phone).
/// Certs in `cert_dir`: hu_cert.pem, hu_key.pem, md_cert.pem, md_key.pem.
/// Ok(()) when a peer closes after the handshake completed or the session was stopped; Err with readable text otherwise.
/// `diag`: verbose diagnostic logging (metadata only).
/// `codec`: transcoder for the on-demand video overlay; None disables it.
/// `nav`: the app's receiver of navigation messages ([`patch::FLAG_NAV_HUD`]); None: no navigation channel is declared.
pub fn run(
    phone: std::net::TcpStream,
    car: std::net::TcpStream,
    cert_dir: &std::path::Path,
    opts: Opts,
    diag: bool,
    codec: Option<Box<dyn overlay::Codec>>,
    nav: Option<Box<dyn nav::NavSink>>,
) -> Result<()> {
    let quit = std::sync::Arc::new(proxy::Quit::default());
    proxy::register(&quit);
    run_with(phone, car, cert_dir, opts, diag, codec, nav, quit)
}

/// [`run`] with its own stop handle instead of the one [`quit`] reaches.
pub(crate) fn run_with(
    phone: std::net::TcpStream,
    car: std::net::TcpStream,
    cert_dir: &std::path::Path,
    opts: Opts,
    diag: bool,
    codec: Option<Box<dyn overlay::Codec>>,
    nav: Option<Box<dyn nav::NavSink>>,
    quit: std::sync::Arc<proxy::Quit>,
) -> Result<()> {
    tokio::runtime::Builder::new_current_thread()
        .enable_io()
        .enable_time()
        .build()?
        .block_on(proxy::run(
            phone, car, cert_dir, opts, diag, codec, nav, quit,
        ))
}

/// Asks the running session to end as the user's Stop: Navigation and goodbye for the phone first. False if none runs.
pub fn quit() -> bool {
    proxy::quit()
}
