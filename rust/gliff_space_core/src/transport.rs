//! Transports for gliff-space:
//! - Production SSH exec (`russh`) running `gliff-server --stdio --headless`
//! - Development TCP `--connect` mode for `gliff-server --listen`

use std::sync::{Arc, Mutex};
use std::time::Duration;

use anyhow::{bail, Context, Result};
use russh::client::{self, AuthResult, Config as SshConfig, Handle, Handler};
use russh::keys::{decode_secret_key, HashAlg, PrivateKeyWithHashAlg, PublicKeyOrCertificate};
use russh::ChannelId;
use tokio::io::{AsyncRead, AsyncWrite};
use tokio::net::TcpStream;

/// Where and how to connect to `gliff-server`.
#[derive(Debug, Clone)]
pub enum TransportConfig {
    /// Direct unauthenticated TCP connection (for `gliff-server --listen`).
    Tcp { addr: String },
    /// Authenticated SSH connection executing `remote_command` over stdio.
    Ssh {
        host: String,
        port: u16,
        username: String,
        private_key_pem: Option<String>,
        passphrase: Option<String>,
        password: Option<String>,
        /// Command executed on the remote host, e.g. `gliff-server --stdio --headless`.
        remote_command: String,
        /// Previously trusted SHA-256 host key fingerprint (TOFU). Empty/None accepts and reports it.
        expected_fingerprint: Option<String>,
    },
}

/// Primary physical monitor mode detected on a remote Hyprland host over SSH.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct HostMonitorMode {
    pub width: u32,
    pub height: u32,
    pub scale: f32,
}

/// Handle for opening on-demand desktop audio capture channels on an active SSH session.
#[derive(Clone)]
pub struct SshAudioSpawner {
    session: Arc<Handle<SshClientHandler>>,
}

impl SshAudioSpawner {
    /// Open a new SSH exec channel that creates a dedicated PipeWire/PulseAudio virtual
    /// output device (`PICO-Headset`), routes default audio to it, and streams 48 kHz
    /// 16-bit little-endian stereo PCM from its monitor. Restores the previous default
    /// sink and unloads the virtual sink automatically when the channel closes.
    pub async fn open_pcm_stream(&self) -> Result<Box<dyn AsyncRead + Unpin + Send>> {
        const AUDIO_CMD: &str = "sh -c '\
            export XDG_RUNTIME_DIR=\"${XDG_RUNTIME_DIR:-/run/user/$(id -u)}\"; \
            if command -v pactl >/dev/null 2>&1 && command -v parec >/dev/null 2>&1; then \
                for m in $(pactl list short modules 2>/dev/null | awk \"/sink_name=gliff_space_audio/{print \\$1}\"); do \
                    pactl unload-module \"$m\" 2>/dev/null || true; \
                done; \
                PREV=$(pactl get-default-sink 2>/dev/null || true); \
                MOD=$(pactl load-module module-null-sink sink_name=gliff_space_audio sink_properties=device.description=PICO-Headset rate=48000 channels=2 2>/dev/null || true); \
                if [ -n \"$MOD\" ]; then \
                    PID=\"\"; \
                    cleanup() { \
                        [ -n \"$PID\" ] && kill \"$PID\" 2>/dev/null || true; \
                        if [ -n \"$PREV\" ] && [ \"$PREV\" != \"gliff_space_audio\" ]; then \
                            pactl set-default-sink \"$PREV\" 2>/dev/null || true; \
                            for si in $(pactl list short sink-inputs 2>/dev/null | cut -f1); do \
                                pactl move-sink-input \"$si\" \"$PREV\" 2>/dev/null || true; \
                            done; \
                        fi; \
                        pactl unload-module \"$MOD\" 2>/dev/null || true; \
                    }; \
                    trap cleanup EXIT INT TERM HUP; \
                    pactl set-sink-mute gliff_space_audio 0 2>/dev/null || true; \
                    pactl set-sink-volume gliff_space_audio 100% 2>/dev/null || true; \
                    pactl set-default-sink gliff_space_audio 2>/dev/null || true; \
                    for si in $(pactl list short sink-inputs 2>/dev/null | cut -f1); do \
                        pactl move-sink-input \"$si\" gliff_space_audio 2>/dev/null || true; \
                    done; \
                    parec --client-name=gliff-space-audio --stream-name=gliff-space-audio --device=gliff_space_audio.monitor --format=s16le --rate=48000 --channels=2 --latency-msec=20 & \
                    PID=$!; \
                    ( \
                        i=0; \
                        while [ \"$i\" -lt 15 ]; do \
                            SO=$(pactl list source-outputs 2>/dev/null | awk -v pid=\"\\\"$PID\\\"\" \"/^Source Output #/{id=substr(\\$3,2)} /application.process.id = /{if (\\$3 == pid) {print id; exit}}\"); \
                            if [ -n \"$SO\" ]; then \
                                pactl move-source-output \"$SO\" gliff_space_audio.monitor 2>/dev/null || true; \
                                break; \
                            fi; \
                            sleep 0.1; \
                            i=$((i + 1)); \
                        done; \
                    ) & \
                    wait \"$PID\"; \
                else \
                    exec parec --device=@DEFAULT_MONITOR@ --format=s16le --rate=48000 --channels=2 --latency-msec=20; \
                fi; \
            elif command -v pw-cat >/dev/null 2>&1; then \
                exec pw-cat --record --raw --format=s16 --rate=48000 --channels=2 -P stream.capture.sink=true --latency=20ms -; \
            else \
                exit 127; \
            fi'";

        let channel = tokio::time::timeout(Duration::from_secs(5), self.session.channel_open_session())
            .await
            .context("timed out opening SSH audio channel")?
            .context("failed to open SSH audio channel")?;
        tokio::time::timeout(Duration::from_secs(5), channel.exec(true, AUDIO_CMD))
            .await
            .context("timed out starting remote audio capture")?
            .context("failed to exec remote audio capture")?;
        Ok(Box::new(channel.into_stream()))
    }
}

/// Active transport stream split into reader/writer halves plus an optional SSH audio
/// channel spawner (which also keeps the underlying SSH session alive).
pub struct ConnectedTransport {
    pub reader: Box<dyn AsyncRead + Unpin + Send>,
    pub writer: Box<dyn AsyncWrite + Unpin + Send>,
    pub host_fingerprint: Option<String>,
    pub host_monitor: Option<HostMonitorMode>,
    pub audio_spawner: Option<SshAudioSpawner>,
}

struct SshClientHandler {
    expected_fingerprint: Option<String>,
    observed_fingerprint: Arc<Mutex<Option<String>>>,
}

impl Handler for SshClientHandler {
    type Error = russh::Error;

    async fn check_server_key(
        &mut self,
        server_public_key: &PublicKeyOrCertificate,
    ) -> Result<bool, Self::Error> {
        let fp = server_public_key
            .public_key()
            .fingerprint(HashAlg::Sha256)
            .to_string();
        if let Ok(mut slot) = self.observed_fingerprint.lock() {
            *slot = Some(fp.clone());
        }
        match self
            .expected_fingerprint
            .as_deref()
            .filter(|s| !s.is_empty())
        {
            Some(expected) => {
                if expected == fp {
                    tracing::info!(fingerprint = %fp, "SSH host key matched pinned fingerprint");
                    Ok(true)
                } else {
                    tracing::error!(
                        expected = %expected,
                        actual = %fp,
                        "SSH host key mismatch; refusing connection"
                    );
                    Ok(false)
                }
            }
            None => {
                tracing::info!(fingerprint = %fp, "SSH host key accepted on first use (TOFU)");
                Ok(true)
            }
        }
    }

    async fn extended_data(
        &mut self,
        _channel: ChannelId,
        ext: u32,
        data: &[u8],
        _session: &mut client::Session,
    ) -> Result<(), Self::Error> {
        // ext == 1 is SSH_EXTENDED_DATA_STDERR; log remote gliff-server stderr lines.
        if ext == 1 {
            let text = String::from_utf8_lossy(data);
            for line in text.lines() {
                if !line.trim().is_empty() {
                    tracing::info!(target: "gliff_server_stderr", "{line}");
                }
            }
        }
        Ok(())
    }
}

pub async fn connect(cfg: &TransportConfig) -> Result<ConnectedTransport> {
    match cfg {
        TransportConfig::Tcp { addr } => connect_tcp(addr).await,
        TransportConfig::Ssh {
            host,
            port,
            username,
            private_key_pem,
            passphrase,
            password,
            remote_command,
            expected_fingerprint,
        } => {
            connect_ssh(
                host,
                *port,
                username,
                private_key_pem.as_deref(),
                passphrase.as_deref(),
                password.as_deref(),
                remote_command,
                expected_fingerprint.as_deref(),
            )
            .await
        }
    }
}

async fn connect_tcp(addr: &str) -> Result<ConnectedTransport> {
    tracing::info!(%addr, "connecting via TCP dev transport");
    let stream = tokio::time::timeout(Duration::from_secs(15), TcpStream::connect(addr))
        .await
        .with_context(|| format!("timed out connecting to {addr}"))?
        .with_context(|| format!("TCP connect to {addr}"))?;
    stream.set_nodelay(true)?;
    let (rd, wr) = tokio::io::split(stream);
    Ok(ConnectedTransport {
        reader: Box::new(rd),
        writer: Box::new(wr),
        host_fingerprint: None,
        host_monitor: None,
        audio_spawner: None,
    })
}

#[allow(clippy::too_many_arguments)]
async fn connect_ssh(
    host: &str,
    port: u16,
    username: &str,
    private_key_pem: Option<&str>,
    passphrase: Option<&str>,
    password: Option<&str>,
    remote_command: &str,
    expected_fingerprint: Option<&str>,
) -> Result<ConnectedTransport> {
    let addr = format!("{host}:{port}");
    tracing::info!(%addr, %username, command = %remote_command, "connecting via SSH (russh)");

    let ssh_config = SshConfig {
        // Large channel window keeps H.264 bursts from stalling on SSH window updates.
        window_size: 8 * 1024 * 1024,
        maximum_packet_size: 32 * 1024,
        nodelay: true,
        keepalive_interval: Some(Duration::from_secs(15)),
        keepalive_max: 3,
        inactivity_timeout: Some(Duration::from_secs(60)),
        ..SshConfig::default()
    };

    let observed_fingerprint = Arc::new(Mutex::new(None));
    let handler = SshClientHandler {
        expected_fingerprint: expected_fingerprint.map(str::to_string),
        observed_fingerprint: observed_fingerprint.clone(),
    };

    let mut session = tokio::time::timeout(
        Duration::from_secs(20),
        client::connect(Arc::new(ssh_config), (&*host, port), handler),
    )
    .await
    .with_context(|| format!("SSH connect timed out for {addr}"))?
    .with_context(|| format!("SSH handshake failed for {addr}"))?;

    let mut authenticated = false;

    if let Some(pem) = private_key_pem.filter(|s| !s.trim().is_empty()) {
        let pass = passphrase.filter(|s| !s.is_empty());
        let key = decode_secret_key(pem, pass)
            .context("failed to decode SSH private key (check format and passphrase)")?;
        let hash_alg = if key.algorithm().is_rsa() {
            session
                .best_supported_rsa_hash()
                .await
                .ok()
                .flatten()
                .flatten()
                .or(Some(HashAlg::Sha512))
        } else {
            None
        };
        let key_with_alg = PrivateKeyWithHashAlg::new(Arc::new(key), hash_alg);
        let res = session
            .authenticate_publickey(username, key_with_alg)
            .await
            .context("SSH public-key authentication error")?;
        authenticated = matches!(res, AuthResult::Success);
        if !authenticated {
            tracing::warn!("SSH public-key authentication rejected by server");
        }
    }

    if !authenticated {
        if let Some(pw) = password.filter(|s| !s.is_empty()) {
            let res = session
                .authenticate_password(username, pw)
                .await
                .context("SSH password authentication error")?;
            authenticated = matches!(res, AuthResult::Success);
        }
    }

    if !authenticated {
        bail!("SSH authentication failed for {username}@{host}:{port}");
    }

    // Best-effort probe of the remote host's primary Hyprland physical monitor mode
    // so --headless sessions can match the computer's native resolution and scale.
    let host_monitor = probe_remote_hyprland_monitor(&session).await;
    if let Some(m) = host_monitor {
        tracing::info!(
            width = m.width,
            height = m.height,
            scale = m.scale,
            "detected remote Hyprland primary monitor"
        );
    }

    let channel = session
        .channel_open_session()
        .await
        .context("failed to open SSH session channel")?;

    let cmd = if remote_command.trim().is_empty() {
        "gliff-server --stdio --output auto"
    } else {
        remote_command.trim()
    };
    channel
        .exec(true, cmd)
        .await
        .with_context(|| format!("failed to exec `{cmd}` on {host}"))?;

    let stream = channel.into_stream();
    let (rd, wr) = tokio::io::split(stream);
    let fingerprint = observed_fingerprint.lock().ok().and_then(|g| g.clone());

    Ok(ConnectedTransport {
        reader: Box::new(rd),
        writer: Box::new(wr),
        host_fingerprint: fingerprint,
        host_monitor,
        audio_spawner: Some(SshAudioSpawner {
            session: Arc::new(session),
        }),
    })
}

async fn probe_remote_hyprland_monitor(
    session: &Handle<SshClientHandler>,
) -> Option<HostMonitorMode> {
    use tokio::io::AsyncReadExt;

    let channel = tokio::time::timeout(Duration::from_secs(2), session.channel_open_session())
        .await
        .ok()?
        .ok()?;
    const PROBE_CMD: &str = "sh -c 'if [ -z \"$HYPRLAND_INSTANCE_SIGNATURE\" ]; then \
        d=\"${XDG_RUNTIME_DIR:-/run/user/$(id -u)}/hypr\"; \
        for p in $(ls -1t \"$d\" 2>/dev/null); do \
            if [ -S \"$d/$p/.socket.sock\" ]; then \
                export HYPRLAND_INSTANCE_SIGNATURE=\"$p\"; break; \
            fi; \
        done; \
    fi; hyprctl monitors'";

    tokio::time::timeout(
        Duration::from_secs(2),
        channel.exec(true, PROBE_CMD),
    )
    .await
    .ok()?
    .ok()?;

    let mut stream = channel.into_stream();
    let mut out = String::new();
    let _ = tokio::time::timeout(Duration::from_secs(2), stream.read_to_string(&mut out)).await;
    parse_hyprctl_monitors(&out)
}

/// Parse plain `hyprctl monitors` output and return the first non-headless monitor's
/// `(width, height, scale)`, respecting focused monitor if present.
pub fn parse_hyprctl_monitors(text: &str) -> Option<HostMonitorMode> {
    let mut best: Option<(bool, HostMonitorMode)> = None;
    for block in text.split("Monitor ") {
        let block = block.trim();
        if block.is_empty() {
            continue;
        }
        // Skip headless / gliff virtual monitors
        if block.contains("backend: headless") || block.starts_with("gliff-") {
            continue;
        }
        let mut width: Option<u32> = None;
        let mut height: Option<u32> = None;
        let mut scale: f32 = 1.0;
        let mut transform: u32 = 0;
        let mut focused = false;

        for line in block.lines().skip(1) {
            let trimmed = line.trim();
            if width.is_none() {
                if let Some(res_part) = trimmed.split('@').next() {
                    if let Some((w_str, h_str)) = res_part.split_once('x') {
                        if let (Ok(w), Ok(h)) = (w_str.trim().parse::<u32>(), h_str.trim().parse::<u32>()) {
                            width = Some(w);
                            height = Some(h);
                            continue;
                        }
                    }
                }
            }
            if let Some(rest) = trimmed.strip_prefix("scale:") {
                if let Ok(s) = rest.trim().parse::<f32>() {
                    scale = s.clamp(0.5, 4.0);
                }
            } else if let Some(rest) = trimmed.strip_prefix("transform:") {
                if let Ok(t) = rest.trim().parse::<u32>() {
                    transform = t;
                }
            } else if let Some(rest) = trimmed.strip_prefix("focused:") {
                focused = rest.trim() == "yes";
            }
        }

        if let (Some(w), Some(h)) = (width, height) {
            let (eff_w, eff_h) = if transform & 1 != 0 { (h, w) } else { (w, h) };
            let mode = HostMonitorMode {
                width: eff_w & !1,
                height: eff_h & !1,
                scale,
            };
            if focused {
                return Some(mode);
            }
            if best.is_none() {
                best = Some((false, mode));
            }
        }
    }
    best.map(|(_, m)| m)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_primary_non_headless_hyprctl_monitor() {
        let sample = "\
Monitor gliff-1 (ID 1):
\t1920x966@60.00000 at 1728x0
\tscale: 2
\ttransform: 0
\tfocused: no
\t\tbackend: headless

Monitor eDP-1 (ID 0):
\t3072x1920@165.00101 at 192x720
\tscale: 2
\ttransform: 0
\tfocused: yes
\t\tbackend: drm
";
        assert_eq!(
            parse_hyprctl_monitors(sample),
            Some(HostMonitorMode {
                width: 3072,
                height: 1920,
                scale: 2.0,
            })
        );
    }
}
