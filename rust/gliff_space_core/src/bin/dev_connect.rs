//! Development CLI harness to verify `gliff_space_core` against `gliff-server --listen`
//! or over SSH (`gliff-server --stdio --headless`) right from the host terminal.
//!
//! Examples:
//!   cargo run --bin dev_connect -- --connect 127.0.0.1:9000 --frames 30
//!   cargo run --bin dev_connect -- --ssh user@host --key ~/.ssh/id_ed25519 --frames 30

use std::env;
use std::fs;
use std::time::Duration;

use anyhow::{bail, Context, Result};
use gliff_space_core::protocol::{SessionCommand, SessionConfig, SessionEvent};
use gliff_space_core::spawn_session;
use gliff_space_core::transport::TransportConfig;

fn main() -> Result<()> {
    tracing_subscriber::fmt()
        .with_env_filter(
            tracing_subscriber::EnvFilter::try_from_default_env()
                .unwrap_or_else(|_| tracing_subscriber::EnvFilter::new("info")),
        )
        .init();

    let mut args = env::args().skip(1);
    let mut connect_addr: Option<String> = None;
    let mut ssh_target: Option<String> = None;
    let mut ssh_port: u16 = 22;
    let mut key_path: Option<String> = None;
    let mut remote_cmd = "gliff-server --stdio --headless".to_string();
    let mut max_frames: u64 = 10;
    let mut width: u32 = 1280;
    let mut height: u32 = 800;

    while let Some(arg) = args.next() {
        match arg.as_str() {
            "--connect" => connect_addr = args.next(),
            "--ssh" => ssh_target = args.next(),
            "--port" => {
                ssh_port = args
                    .next()
                    .context("missing --port value")?
                    .parse()
                    .context("invalid --port")?;
            }
            "--key" => key_path = args.next(),
            "--cmd" => remote_cmd = args.next().context("missing --cmd value")?,
            "--frames" => {
                max_frames = args
                    .next()
                    .context("missing --frames value")?
                    .parse()
                    .context("invalid --frames")?;
            }
            "--size" => {
                let s = args.next().context("missing --size WxH")?;
                let (w, h) = s.split_once('x').context("expected WxH")?;
                width = w.parse()?;
                height = h.parse()?;
            }
            other => bail!("unknown argument: {other}"),
        }
    }

    let transport = if let Some(addr) = connect_addr {
        TransportConfig::Tcp { addr }
    } else if let Some(target) = ssh_target {
        let (username, host) = target
            .split_once('@')
            .context("expected --ssh user@host")?;
        let private_key_pem = match key_path {
            Some(path) => Some(fs::read_to_string(&path).with_context(|| format!("read {path}"))?),
            None => None,
        };
        TransportConfig::Ssh {
            host: host.to_string(),
            port: ssh_port,
            username: username.to_string(),
            private_key_pem,
            passphrase: None,
            password: None,
            remote_command: remote_cmd,
            expected_fingerprint: None,
        }
    } else {
        bail!("usage: dev_connect --connect 127.0.0.1:9000 | --ssh user@host --key PATH");
    };

    let cfg = SessionConfig {
        transport,
        initial_width: width,
        initial_height: height,
        initial_scale: 1.0,
        max_width: 3840,
        max_height: 2160,
        auto_ack_frames: true,
        monitor_placement: None,
        prefer_444: false,
    };

    let (handle, mut events) = spawn_session(cfg);
    let mut frames_received = 0u64;

    while let Some(ev) = events.blocking_recv() {
        match ev {
            SessionEvent::Connecting => println!("[state] connecting..."),
            SessionEvent::HostKeyFingerprint(fp) => println!("[ssh] host key fingerprint: {fp}"),
            SessionEvent::HostMacAddress(mac) => println!("[ssh] host MAC: {mac}"),
            SessionEvent::Connected {
                output_name,
                headless,
                server_pipeline,
            } => {
                println!(
                    "[state] connected: output={output_name} headless={headless} server={server_pipeline}"
                );
            }
            SessionEvent::StreamConfig {
                width,
                height,
                view_width,
                view_height,
                scale_milli,
                fps_cap,
                ..
            } => {
                println!(
                    "[stream] {width}x{height} (view {view_width}x{view_height}, scale={}, fps_cap={fps_cap})",
                    scale_milli as f32 / 1000.0
                );
            }
            SessionEvent::VideoFrame {
                frame_id,
                pts_us,
                keyframe,
                data,
                aux_data,
            } => {
                frames_received += 1;
                let has_annexb = data.starts_with(&[0, 0, 0, 1]) || data.starts_with(&[0, 0, 1]);
                println!(
                    "[video] frame_id={frame_id} pts_us={pts_us} keyframe={keyframe} bytes={} aux={} annexb={has_annexb}",
                    data.len(),
                    aux_data.len()
                );
                if frames_received >= max_frames {
                    println!("[done] received {frames_received} frames; disconnecting cleanly");
                    handle.send(SessionCommand::Disconnect);
                    std::thread::sleep(Duration::from_millis(100));
                    break;
                }
            }
            SessionEvent::CursorShape {
                id, width, height, ..
            } => {
                println!("[cursor] shape id={id} {width}x{height}");
            }
            SessionEvent::CursorPos { .. } => {}
            SessionEvent::ClipboardText(text) => {
                println!("[clipboard] remote text ({} bytes)", text.len());
            }
            SessionEvent::ClipboardImage { mime, data } => {
                println!("[clipboard] remote image {mime} ({} bytes)", data.len());
            }
            SessionEvent::ClipboardFilesOffered { serial, names, .. } => {
                println!("[clipboard] remote files offered (serial={serial}): {names:?}");
            }
            SessionEvent::ClipboardFileSaved { name, dest_path, size } => {
                println!("[clipboard] saved {name} ({size} bytes) -> {dest_path}");
            }
            SessionEvent::AudioPcm(_) => {}
            SessionEvent::Stats { fps, mbit, rtt_ms } => {
                println!("[stats] {fps:.1} fps, {mbit:.2} Mbit/s, rtt={rtt_ms:.1} ms");
            }
            SessionEvent::ActionFeedback { message } => {
                println!("[action] {message}");
            }
            SessionEvent::Error {
                code,
                message,
                fatal,
            } => {
                eprintln!("[error] code={code} fatal={fatal}: {message}");
                bail!("{message}");
            }
            SessionEvent::Closed => {
                println!("[state] closed");
                break;
            }
        }
    }

    Ok(())
}
