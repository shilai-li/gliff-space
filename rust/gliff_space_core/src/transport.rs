//! Transports for gliff-space:
//! - Production SSH exec (`russh`) running `gliff-server --stdio --headless`
//! - Development TCP `--connect` mode for `gliff-server --listen`

use std::borrow::Cow;
use std::io::{self, IoSlice};
use std::pin::Pin;
use std::sync::{Arc, Mutex};
use std::task::{Context as TaskContext, Poll};
use std::time::Duration;

use anyhow::{bail, Context, Result};
use bytes::Bytes;
use russh::cipher;
use russh::client::{self, AuthResult, Config as SshConfig, Handle, Handler};
use russh::keys::{decode_secret_key, HashAlg, PrivateKeyWithHashAlg, PublicKeyOrCertificate};
use russh::{ChannelId, ChannelReadHalf, ChannelWriteHalf, Limits, Preferred};
use tokio::io::{AsyncRead, AsyncWrite, AsyncWriteExt, BufReader, ReadBuf};
use tokio::net::tcp::{OwnedReadHalf, OwnedWriteHalf};
use tokio::net::TcpStream;

/// Read-side userspace buffer wrapped around the SSH `TcpStream` so `russh`'s 4-byte packet-length
/// `read_exact` calls do not execute a separate kernel `recv()` syscall for every SSH packet.
/// Tokio `BufReader` returns immediately once >= 1 byte is ready (zero added latency).
const SSH_TCP_READ_BUF_BYTES: usize = 256 * 1024;
/// Match OpenSSH's 4 GiB AES-GCM rekey default (far below NIST SP 800-38D's 64 GiB block limit)
/// instead of `russh`'s 1 GiB default, cutting KEX rekey pauses by 4x on high-bitrate streams.
const SSH_REKEY_BYTES: usize = 4 * 1024 * 1024 * 1024;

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

/// Side where a headless monitor should be aligned relative to its Hyprland anchor monitor.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum MonitorSide {
    Left,
    Right,
    Above,
}

impl MonitorSide {
    pub fn parse(raw: &str) -> Option<Self> {
        match raw.trim().to_ascii_uppercase().as_str() {
            "LEFT" => Some(Self::Left),
            "RIGHT" => Some(Self::Right),
            "ABOVE" => Some(Self::Above),
            _ => None,
        }
    }
}

/// Safe, fixed remote Omarchy / Hyprland action invoked over the active SSH session.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum HyprAction {
    Workspace(u8),
    LaunchTerminal,
    LaunchMenu,
    ToggleLaptopDisplay,
    LockScreen,
}

impl HyprAction {
    pub fn parse(raw: &str) -> Option<Self> {
        let trimmed = raw.trim();
        if let Some(rest) = trimmed.strip_prefix("workspace:") {
            let n: u8 = rest.parse().ok()?;
            if (1..=10).contains(&n) {
                return Some(Self::Workspace(n));
            }
            return None;
        }
        match trimmed {
            "terminal" => Some(Self::LaunchTerminal),
            "menu" => Some(Self::LaunchMenu),
            "toggle_laptop_display" => Some(Self::ToggleLaptopDisplay),
            "lock" => Some(Self::LockScreen),
            _ => None,
        }
    }

    pub fn label(&self) -> String {
        match self {
            Self::Workspace(n) => format!("Workspace {n}"),
            Self::LaunchTerminal => "Opened Terminal".into(),
            Self::LaunchMenu => "Opened Launcher".into(),
            Self::ToggleLaptopDisplay => "Toggled Laptop Display".into(),
            Self::LockScreen => "Locked Screen".into(),
        }
    }
}

/// Requested Hyprland virtual monitor alignment relative to an anchor output (e.g. `eDP-1`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MonitorPlacement {
    pub side: MonitorSide,
    pub anchor_output: Option<String>,
}

/// Parsed Hyprland monitor entry from `hyprctl monitors`.
#[derive(Debug, Clone, PartialEq)]
pub struct HyprMonitorInfo {
    pub name: String,
    pub width: u32,
    pub height: u32,
    pub x: i32,
    pub y: i32,
    pub scale: f32,
    pub focused: bool,
    pub headless: bool,
}

/// Primary physical monitor mode detected on a remote Hyprland host over SSH.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct HostMonitorMode {
    pub width: u32,
    pub height: u32,
    pub scale: f32,
}

/// Keeps Hyprland's software-composited cursor active (`cursor:no_hardware_cursors = 1`) for the
/// lifetime of a Mirror SSH session so `eDP-1` bakes the authentic native cursor theme directly
/// into the captured H.264 video stream. Closing the SSH channel (gracefully or on disconnect)
/// triggers the remote shell `trap` to restore the original setting.
pub struct SoftwareCursorGuard {
    stream: Box<dyn AsyncWrite + Unpin + Send>,
}

impl SoftwareCursorGuard {
    pub async fn close(mut self) {
        use tokio::io::AsyncWriteExt;
        let _ = tokio::time::timeout(Duration::from_millis(200), self.stream.shutdown()).await;
        tokio::time::sleep(Duration::from_millis(120)).await;
    }
}

/// Handle for opening auxiliary channels (audio capture, Hyprland monitor alignment, and
/// Mirror-mode software cursor guards) on an active SSH session.
#[derive(Clone)]
pub struct SshAudioSpawner {
    session: Arc<Handle<SshClientHandler>>,
}

impl SshAudioSpawner {
    /// Open a new SSH exec channel that creates a dedicated PipeWire/PulseAudio virtual
    /// output device (`Gliff Space Speaker`), routes default audio to it, and streams 48 kHz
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
                MOD=$(pactl load-module module-null-sink sink_name=gliff_space_audio \"sink_properties=device.description=\\\"Gliff\\ Space\\ Speaker\\\"\" rate=48000 channels=2 2>/dev/null || true); \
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

    /// Position a headless Hyprland output (e.g. `gliff-1`) flush to the left or right of the
    /// anchor output (`eDP-1` or another `gliff-*` output) at the same vertical center so cursor
    /// transitions match PICO OS 6.3's Left/Right spatial window placement 1:1.
    pub async fn align_hyprland_monitor(
        &self,
        output_name: &str,
        placement: &MonitorPlacement,
        view_width: u32,
        view_height: u32,
        scale_milli: u32,
        fps_cap: u32,
    ) {
        if output_name.is_empty()
            || !output_name
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_' || c == '.')
        {
            return;
        }
        let monitors_text = match run_hyprctl_over_ssh(&self.session, "hyprctl monitors").await {
            Some(text) => text,
            None => return,
        };
        let monitors = parse_hyprctl_monitors_full(&monitors_text);
        let scale = (scale_milli.max(500) as f32 / 1000.0).clamp(0.5, 4.0);
        let Some((target_x, target_y)) = compute_aligned_monitor_pos(
            &monitors,
            placement.anchor_output.as_deref(),
            output_name,
            placement.side,
            view_width,
            view_height,
            scale,
        ) else {
            tracing::debug!(
                output_name,
                ?placement,
                "could not resolve anchor monitor for Hyprland alignment"
            );
            return;
        };

        if monitors
            .iter()
            .any(|m| m.name == output_name && m.x == target_x && m.y == target_y)
        {
            return;
        }

        let fps = fps_cap.clamp(30, 240);
        let scale_str = format_hypr_scale(scale);
        // Hyprland 0.57+ (Lua config) uses `hyprctl eval "hl.monitor({ ... })"`;
        // fall back to legacy `hyprctl keyword monitor` on older Hyprland releases.
        let cmd = format!(
            "RES=$(hyprctl eval \"hl.monitor({{ output = \\\"{output_name}\\\", mode = \\\"{view_width}x{view_height}@{fps}\\\", position = \\\"{target_x}x{target_y}\\\", scale = {scale_str} }})\" 2>/dev/null); \
             case \"$RES\" in ok*) ;; *) hyprctl keyword monitor \"{output_name},{view_width}x{view_height}@{fps},{target_x}x{target_y},{scale_str}\" >/dev/null 2>&1 || true ;; esac"
        );
        tracing::info!(
            output_name,
            side = ?placement.side,
            target_x,
            target_y,
            view_width,
            view_height,
            scale = %scale_str,
            "aligning Hyprland headless monitor to match PICO wing placement"
        );
        let _ = run_hyprctl_over_ssh(&self.session, &cmd).await;
    }

    /// Enable Hyprland software-composited cursors (`cursor:no_hardware_cursors = 1`) for Mirror
    /// mode so the native Hyprland cursor theme is baked directly into `eDP-1`'s captured H.264
    /// stream, and restore the previous value automatically when the returned guard closes.
    pub async fn enable_software_cursor_for_mirror(&self) -> Option<SoftwareCursorGuard> {
        use tokio::io::{AsyncBufReadExt, BufReader};

        const CMD: &str = "sh -c '\
            if [ -z \"$HYPRLAND_INSTANCE_SIGNATURE\" ]; then \
                d=\"${XDG_RUNTIME_DIR:-/run/user/$(id -u)}/hypr\"; \
                for p in $(ls -1t \"$d\" 2>/dev/null); do \
                    if [ -S \"$d/$p/.socket.sock\" ]; then \
                        export HYPRLAND_INSTANCE_SIGNATURE=\"$p\"; break; \
                    fi; \
                done; \
            fi; \
            PREV=$(hyprctl getoption cursor:no_hardware_cursors 2>/dev/null | awk \"/^int:/{print \\$2; exit}\"); \
            PREV=\"${PREV:-2}\"; \
            set_val() { \
                R=$(hyprctl eval \"hl.config({ cursor = { no_hardware_cursors = $1 } })\" 2>/dev/null); \
                case \"$R\" in ok*) return 0 ;; *) hyprctl keyword cursor:no_hardware_cursors \"$1\" >/dev/null 2>&1 ;; esac; \
            }; \
            cleanup() { set_val \"$PREV\"; }; \
            trap cleanup EXIT INT TERM HUP; \
            if set_val 1; then echo \"OK\"; cat >/dev/null; fi'";

        let channel = tokio::time::timeout(Duration::from_secs(2), self.session.channel_open_session())
            .await
            .ok()?
            .ok()?;
        tokio::time::timeout(Duration::from_secs(2), channel.exec(true, CMD))
            .await
            .ok()?
            .ok()?;

        let (rd, wr) = tokio::io::split(channel.into_stream());
        let mut line = String::new();
        let mut reader = BufReader::new(rd);
        let read_ok = tokio::time::timeout(Duration::from_secs(2), reader.read_line(&mut line))
            .await
            .ok()
            .and_then(Result::ok)
            .is_some();
        if read_ok && line.trim() == "OK" {
            tracing::info!("enabled Hyprland software-composited cursor for Mirror session");
            Some(SoftwareCursorGuard {
                stream: Box::new(wr),
            })
        } else {
            None
        }
    }

    /// Turn off the remote laptop's internal screen (`eDP-*`/`LVDS-*`/`DSI-*`) via Hyprland DPMS
    /// while a headless session is active and the lid is closed, automatically restoring DPMS on
    /// when the SSH channel closes (gracefully or on disconnect).
    pub async fn suppress_internal_display_when_lid_closed(&self) -> Option<SoftwareCursorGuard> {
        use tokio::io::{AsyncBufReadExt, BufReader};

        let monitors_text = run_hyprctl_over_ssh(&self.session, "hyprctl monitors").await?;
        let internal = parse_hyprctl_monitors_full(&monitors_text)
            .into_iter()
            .find(|m| !m.headless && is_internal_monitor(&m.name))?;
        let out_name = internal.name;
        if out_name.is_empty()
            || !out_name
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_' || c == '.')
        {
            return None;
        }

        let cmd = format!(
            "sh -c '\
            LID_CLOSED=0; \
            for f in /proc/acpi/button/lid/*/state; do \
                if [ -r \"$f\" ] && grep -qi closed \"$f\" 2>/dev/null; then \
                    LID_CLOSED=1; break; \
                fi; \
            done; \
            if [ \"$LID_CLOSED\" != \"1\" ]; then exit 0; fi; \
            if [ -z \"$HYPRLAND_INSTANCE_SIGNATURE\" ]; then \
                d=\"${{XDG_RUNTIME_DIR:-/run/user/$(id -u)}}/hypr\"; \
                for p in $(ls -1t \"$d\" 2>/dev/null); do \
                    if [ -S \"$d/$p/.socket.sock\" ]; then \
                        export HYPRLAND_INSTANCE_SIGNATURE=\"$p\"; break; \
                    fi; \
                done; \
            fi; \
            cleanup() {{ \
                R=$(hyprctl eval \"hl.monitor({{ output = \\\"{out_name}\\\", disabled = false }})\" 2>/dev/null); \
                case \"$R\" in ok*) ;; *) hyprctl dispatch dpms on \"{out_name}\" >/dev/null 2>&1 || true ;; esac; \
            }}; \
            trap cleanup EXIT INT TERM HUP; \
            disable_internal() {{ \
                R=$(hyprctl eval \"hl.monitor({{ output = \\\"{out_name}\\\", disabled = true }})\" 2>/dev/null); \
                case \"$R\" in ok*) return 0 ;; *) hyprctl dispatch dpms off \"{out_name}\" >/dev/null 2>&1 ;; esac; \
            }}; \
            if disable_internal; then \
                echo \"OK\"; cat >/dev/null; \
            fi'"
        );

        let channel = tokio::time::timeout(Duration::from_secs(2), self.session.channel_open_session())
            .await
            .ok()?
            .ok()?;
        tokio::time::timeout(Duration::from_secs(2), channel.exec(true, cmd))
            .await
            .ok()?
            .ok()?;

        let (rd, wr) = tokio::io::split(channel.into_stream());
        let mut line = String::new();
        let mut reader = BufReader::new(rd);
        let read_ok = tokio::time::timeout(Duration::from_secs(2), reader.read_line(&mut line))
            .await
            .ok()
            .and_then(Result::ok)
            .is_some();
        if read_ok && line.trim() == "OK" {
            tracing::info!(
                output = %out_name,
                "turned off internal screen DPMS because laptop lid is closed (auto-restores on disconnect)"
            );
            Some(SoftwareCursorGuard {
                stream: Box::new(wr),
            })
        } else {
            None
        }
    }

    /// Open a new SSH exec channel that creates a pure virtual PipeWire/PulseAudio microphone
    /// (`Gliff Space Mic`) via `module-pipe-source`.
    ///
    /// Using `module-pipe-source` creates ONLY an Input source with zero playback `Sink Input`
    /// and zero Output bus sink, making speaker-loopback echo (e.g. via WirePlumber or
    /// `Superwhisper Muffle`) physically impossible. When `python3` is present on the host, the
    /// FIFO is shrunk to 4 KiB (`F_SETPIPE_SZ`) and written non-blockingly so stale audio never
    /// queues up while no application is actively recording.
    pub async fn open_mic_stream(&self) -> Result<Box<dyn AsyncWrite + Unpin + Send>> {
        const MIC_CMD: &str = "sh -c '\
            export XDG_RUNTIME_DIR=\"${XDG_RUNTIME_DIR:-/run/user/$(id -u)}\"; \
            if ! command -v pactl >/dev/null 2>&1; then exit 127; fi; \
            for m in $(pactl list short modules 2>/dev/null | awk \"/gliff_space_mic/{print \\$1}\"); do \
                pactl unload-module \"$m\" 2>/dev/null || true; \
            done; \
            PREV=$(pactl get-default-source 2>/dev/null || true); \
            FIFO=$(mktemp -u \"${XDG_RUNTIME_DIR:-/tmp}/gliff-space-mic.XXXXXX\"); \
            MOD=$(pactl load-module module-pipe-source source_name=gliff_space_mic file=\"$FIFO\" format=s16le rate=48000 channels=1 \"source_properties=device.description=\\\"Gliff\\ Space\\ Mic\\\"\" 2>/dev/null || true); \
            if [ -z \"$MOD\" ]; then rm -f \"$FIFO\"; exit 1; fi; \
            cleanup() { \
                if [ -n \"$PREV\" ] && [ \"$PREV\" != \"gliff_space_mic\" ]; then \
                    pactl set-default-source \"$PREV\" 2>/dev/null || true; \
                fi; \
                pactl unload-module \"$MOD\" 2>/dev/null || true; \
                rm -f \"$FIFO\" 2>/dev/null || true; \
            }; \
            trap cleanup EXIT INT TERM HUP; \
            pactl set-source-mute gliff_space_mic 0 2>/dev/null || true; \
            pactl set-source-volume gliff_space_mic 100% 2>/dev/null || true; \
            pactl set-default-source gliff_space_mic 2>/dev/null || true; \
            if command -v python3 >/dev/null 2>&1; then \
                python3 -c \"
import fcntl, os, sys
fd = os.open(sys.argv[1], os.O_WRONLY | os.O_NONBLOCK)
try:
    fcntl.fcntl(fd, 1031, 4096)
except OSError:
    pass
while True:
    d = os.read(0, 1920)
    if not d:
        break
    try:
        os.write(fd, d)
    except BlockingIOError:
        pass
\" \"$FIFO\"; \
            else \
                cat > \"$FIFO\"; \
            fi'";

        let channel = tokio::time::timeout(Duration::from_secs(5), self.session.channel_open_session())
            .await
            .context("timed out opening SSH mic channel")?
            .context("failed to open SSH mic channel")?;
        tokio::time::timeout(Duration::from_secs(5), channel.exec(true, MIC_CMD))
            .await
            .context("timed out starting remote mic sink")?
            .context("failed to exec remote mic sink")?;
        Ok(Box::new(channel.into_stream()))
    }

    /// Execute a safe, predefined Omarchy / Hyprland action over SSH.
    pub async fn run_hypr_action(&self, action: &HyprAction) -> Result<String> {
        let cmd = match action {
            HyprAction::Workspace(n) => format!("hyprctl dispatch workspace {n}"),
            HyprAction::LaunchTerminal => {
                "hyprctl dispatch exec 'sh -c \"if command -v xdg-terminal-exec >/dev/null 2>&1; then exec xdg-terminal-exec; elif command -v ghostty >/dev/null 2>&1; then exec ghostty; elif command -v alacritty >/dev/null 2>&1; then exec alacritty; else exec kitty; fi\"'".to_string()
            }
            HyprAction::LaunchMenu => {
                "hyprctl dispatch exec 'sh -c \"if command -v omarchy-launch-walker >/dev/null 2>&1; then exec omarchy-launch-walker; elif command -v walker >/dev/null 2>&1; then exec walker; elif command -v omarchy-menu >/dev/null 2>&1; then exec omarchy-menu; fi\"'".to_string()
            }
            HyprAction::ToggleLaptopDisplay => {
                let monitors_text = run_hyprctl_over_ssh(&self.session, "hyprctl monitors")
                    .await
                    .unwrap_or_default();
                let monitors = parse_hyprctl_monitors_full(&monitors_text);
                let target = monitors
                    .iter()
                    .find(|m| !m.headless && m.name.starts_with("eDP"))
                    .or_else(|| monitors.iter().find(|m| !m.headless))
                    .map(|m| m.name.clone())
                    .context("no physical laptop display found")?;
                if !target
                    .chars()
                    .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_' || c == '.')
                {
                    bail!("unexpected display name");
                }
                format!(
                    "R=$(hyprctl eval \"hl.dispatch(hl.dsp.dpms(\\\"toggle {target}\\\"))\" 2>/dev/null); \
                     case \"$R\" in ok*) ;; *) hyprctl dispatch dpms toggle \"{target}\" >/dev/null 2>&1 || true ;; esac"
                )
            }
            HyprAction::LockScreen => {
                "hyprctl dispatch exec 'sh -c \"if command -v omarchy-lock-screen >/dev/null 2>&1; then exec omarchy-lock-screen; elif command -v hyprlock >/dev/null 2>&1; then exec hyprlock; else exec loginctl lock-session; fi\"'".to_string()
            }
        };
        run_hyprctl_over_ssh(&self.session, &cmd)
            .await
            .context("failed to execute Hyprland action over SSH")?;
        Ok(action.label())
    }

    /// Probe the remote host's primary active network interface MAC address over SSH so the
    /// client can automatically enable Wake-on-LAN (WoL) without manual MAC entry.
    pub async fn probe_host_mac_address(&self) -> Option<String> {
        use tokio::io::AsyncReadExt;

        const CMD: &str = "sh -c '\
            DEV=$(ip route show default 2>/dev/null | awk \"{for(i=1;i<=NF;i++) if(\\$i==\\\"dev\\\"){print \\$(i+1); exit}}\"); \
            if [ -n \"$DEV\" ] && [ -r \"/sys/class/net/$DEV/address\" ]; then \
                cat \"/sys/class/net/$DEV/address\"; \
            else \
                for f in /sys/class/net/*/address; do \
                    d=$(basename \"$(dirname \"$f\")\"); \
                    case \"$d\" in lo|docker*|br-*|veth*|virbr*|tailscale*|wg*) continue ;; esac; \
                    if [ \"$(cat \"/sys/class/net/$d/operstate\" 2>/dev/null)\" = \"up\" ]; then \
                        cat \"$f\"; break; \
                    fi; \
                done; \
            fi'";

        let channel = tokio::time::timeout(Duration::from_secs(2), self.session.channel_open_session())
            .await
            .ok()?
            .ok()?;
        tokio::time::timeout(Duration::from_secs(2), channel.exec(true, CMD))
            .await
            .ok()?
            .ok()?;
        let mut stream = channel.into_stream();
        let mut out = Vec::new();
        let _ = tokio::time::timeout(Duration::from_secs(2), stream.read_to_end(&mut out)).await;
        let raw = String::from_utf8_lossy(&out).trim().to_ascii_uppercase();
        if is_valid_mac_address(&raw) {
            Some(raw)
        } else {
            None
        }
    }
}

pub fn is_valid_mac_address(mac: &str) -> bool {
    let parts: Vec<&str> = mac.split(':').collect();
    if parts.len() != 6 {
        return false;
    }
    let valid_hex = parts
        .iter()
        .all(|p| p.len() == 2 && p.bytes().all(|b| b.is_ascii_hexdigit()));
    valid_hex && mac != "00:00:00:00:00:00"
}

/// Buffers only the TCP read half passed to `russh::client::connect_stream` while keeping writes
/// direct with `TCP_NODELAY`.
struct BufferedReadStream {
    rd: BufReader<OwnedReadHalf>,
    wr: OwnedWriteHalf,
}

impl BufferedReadStream {
    fn new(socket: TcpStream, read_cap: usize) -> Self {
        let (rd, wr) = socket.into_split();
        Self {
            rd: BufReader::with_capacity(read_cap, rd),
            wr,
        }
    }
}

impl AsyncRead for BufferedReadStream {
    fn poll_read(
        mut self: Pin<&mut Self>,
        cx: &mut TaskContext<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        Pin::new(&mut self.rd).poll_read(cx, buf)
    }
}

impl AsyncWrite for BufferedReadStream {
    fn poll_write(
        mut self: Pin<&mut Self>,
        cx: &mut TaskContext<'_>,
        buf: &[u8],
    ) -> Poll<io::Result<usize>> {
        Pin::new(&mut self.wr).poll_write(cx, buf)
    }

    fn poll_write_vectored(
        mut self: Pin<&mut Self>,
        cx: &mut TaskContext<'_>,
        bufs: &[IoSlice<'_>],
    ) -> Poll<io::Result<usize>> {
        Pin::new(&mut self.wr).poll_write_vectored(cx, bufs)
    }

    fn is_write_vectored(&self) -> bool {
        self.wr.is_write_vectored()
    }

    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut TaskContext<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.wr).poll_flush(cx)
    }

    fn poll_shutdown(mut self: Pin<&mut Self>, cx: &mut TaskContext<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.wr).poll_shutdown(cx)
    }
}

/// Lock-free SSH channel writer backed directly by `ChannelWriteHalf::data_bytes`, avoiding
/// `tokio::io::split`'s shared `BiLock` mutex and `ChannelTx`'s per-write `Box::pin` / copy.
pub struct SshChannelWriter(Option<ChannelWriteHalf<client::Msg>>);

impl SshChannelWriter {
    pub async fn write_bytes(&self, data: Bytes) -> Result<()> {
        if data.is_empty() {
            return Ok(());
        }
        if let Some(ref wh) = self.0 {
            wh.data_bytes(data).await.context("SSH channel write failed")?;
        }
        Ok(())
    }
}

impl Drop for SshChannelWriter {
    fn drop(&mut self) {
        if let Some(wh) = self.0.take() {
            if let Ok(handle) = tokio::runtime::Handle::try_current() {
                handle.spawn(async move {
                    let _ = wh.close().await;
                });
            }
        }
    }
}

/// Read side of an active transport (lock-free `ChannelReadHalf` for SSH or raw `AsyncRead`).
pub enum TransportReader {
    Ssh(ChannelReadHalf),
    Stream(Box<dyn AsyncRead + Unpin + Send>),
}

/// Write side of an active transport (zero-copy `data_bytes` for SSH or `AsyncWrite` for TCP/tests).
pub enum TransportWriter {
    Ssh(SshChannelWriter),
    Stream(Box<dyn AsyncWrite + Unpin + Send>),
}

impl TransportWriter {
    /// Write a complete contiguous frame batch in a single SSH packet / stream write.
    pub async fn write_bytes(&mut self, data: Bytes) -> Result<()> {
        if data.is_empty() {
            return Ok(());
        }
        match self {
            Self::Ssh(w) => w.write_bytes(data).await,
            Self::Stream(w) => {
                w.write_all(&data).await?;
                w.flush().await?;
                Ok(())
            }
        }
    }
}

/// Active transport stream split into lock-free reader/writer halves plus an optional SSH audio
/// channel spawner (which also keeps the underlying SSH session alive).
pub struct ConnectedTransport {
    pub reader: TransportReader,
    pub writer: TransportWriter,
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

pub async fn connect(cfg: &TransportConfig, probe_monitor: bool) -> Result<ConnectedTransport> {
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
                probe_monitor,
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
    let (rd, wr) = stream.into_split();
    Ok(ConnectedTransport {
        reader: TransportReader::Stream(Box::new(rd)),
        writer: TransportWriter::Stream(Box::new(wr)),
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
    probe_monitor: bool,
) -> Result<ConnectedTransport> {
    let addr = format!("{host}:{port}");
    tracing::info!(%addr, %username, command = %remote_command, "connecting via SSH (russh)");

    // Prefer hardware-accelerated AES-GCM (ARMv8 Crypto on Snapdragon XR2+ & AES-NI/VAES on host)
    // ahead of software ChaCha20-Poly1305 to cut SSH encryption CPU & latency on high-bitrate video.
    const FAST_CIPHERS: &[cipher::Name] = &[
        cipher::AES_128_GCM,
        cipher::AES_256_GCM,
        cipher::CHACHA20_POLY1305,
        cipher::AES_256_CTR,
        cipher::AES_128_CTR,
    ];
    let preferred = Preferred {
        cipher: Cow::Borrowed(FAST_CIPHERS),
        ..Preferred::DEFAULT
    };

    let ssh_config = SshConfig {
        // Large channel window & buffer keep H.264/AV1 bursts from stalling when audio shares SSH.
        window_size: 16 * 1024 * 1024,
        maximum_packet_size: 32 * 1024,
        channel_buffer_size: 256,
        limits: Limits {
            rekey_read_limit: SSH_REKEY_BYTES,
            rekey_write_limit: SSH_REKEY_BYTES,
            rekey_time_limit: Duration::from_secs(3600),
        },
        nodelay: true,
        preferred,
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

    let socket = tokio::time::timeout(Duration::from_secs(20), TcpStream::connect((&*host, port)))
        .await
        .with_context(|| format!("SSH TCP connect timed out for {addr}"))?
        .with_context(|| format!("SSH TCP connect failed for {addr}"))?;
    socket.set_nodelay(true)?;
    let buffered_stream = BufferedReadStream::new(socket, SSH_TCP_READ_BUF_BYTES);

    let mut session = tokio::time::timeout(
        Duration::from_secs(20),
        client::connect_stream(Arc::new(ssh_config), buffered_stream, handler),
    )
    .await
    .with_context(|| format!("SSH handshake timed out for {addr}"))?
    .with_context(|| format!("SSH handshake failed for {addr}"))?;

    let mut authenticated = false;

    if let Some(pem) = private_key_pem.filter(|s| !s.trim().is_empty()) {
        let pem_owned = pem.to_string();
        let pass_owned = passphrase.filter(|s| !s.is_empty()).map(str::to_string);
        // Decode off Tokio's async worker pool so bcrypt KDF on encrypted keys never stalls
        // other active streaming windows.
        let key = tokio::task::spawn_blocking(move || {
            decode_secret_key(&pem_owned, pass_owned.as_deref())
        })
        .await
        .context("SSH private key decode task failed")?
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

    let raw_cmd = if remote_command.trim().is_empty() {
        "gliff-server --stdio --output auto"
    } else {
        remote_command.trim()
    };
    let uses_output_auto = command_uses_output_auto(raw_cmd);
    let uses_headless = command_uses_headless(raw_cmd);

    // Probe the remote host's physical Hyprland monitors when the caller asked to match native
    // resolution (0x0 headless), mirror `--output auto`, or start `--headless` (so we can
    // automatically switch to Mirror mode on an attached external monitor, avoiding Quickshell
    // crashes caused by adding/moving a headless output alongside an external display).
    let (host_monitor, cmd_owned) = if probe_monitor || uses_output_auto || uses_headless {
        let monitors_text = run_hyprctl_over_ssh(&session, "hyprctl monitors").await;
        let monitors = monitors_text
            .as_deref()
            .map(parse_hyprctl_monitors_full)
            .unwrap_or_default();
        let preferred = select_preferred_monitor(&monitors);
        let external = preferred.filter(|m| !m.headless && !is_internal_monitor(&m.name));
        let probed = preferred.map(|m| HostMonitorMode {
            width: m.width,
            height: m.height,
            scale: m.scale,
        });
        if let Some(m) = probed {
            tracing::info!(
                width = m.width,
                height = m.height,
                scale = m.scale,
                "detected remote Hyprland preferred monitor"
            );
        }
        let rewritten = if uses_headless {
            if let Some(ext) = external {
                tracing::info!(
                    output = %ext.name,
                    width = ext.width,
                    height = ext.height,
                    "external monitor connected; switching --headless to mirror mode on external screen"
                );
                rewrite_headless_to_output_command(raw_cmd, &ext.name)
            } else {
                raw_cmd.to_string()
            }
        } else if uses_output_auto {
            if let Some(ext) = external {
                tracing::info!(
                    output = %ext.name,
                    width = ext.width,
                    height = ext.height,
                    "pinning mirror --output auto to external screen"
                );
                rewrite_output_auto_command(raw_cmd, &ext.name)
            } else if probe_remote_lid_closed(&session).await {
                tracing::info!(
                    "laptop lid is closed with no external monitor; falling back mirror --output auto to --headless"
                );
                rewrite_output_auto_to_headless_command(raw_cmd)
            } else if let Some(chosen) = preferred {
                tracing::info!(
                    output = %chosen.name,
                    width = chosen.width,
                    height = chosen.height,
                    "pinning mirror --output auto to internal screen"
                );
                rewrite_output_auto_command(raw_cmd, &chosen.name)
            } else {
                raw_cmd.to_string()
            }
        } else {
            raw_cmd.to_string()
        };
        (probed, rewritten)
    } else {
        (None, raw_cmd.to_string())
    };

    let channel = session
        .channel_open_session()
        .await
        .context("failed to open SSH session channel")?;

    channel
        .exec(true, cmd_owned.as_str())
        .await
        .with_context(|| format!("failed to exec `{cmd_owned}` on {host}"))?;

    let (read_half, write_half) = channel.split();
    let fingerprint = observed_fingerprint.lock().ok().and_then(|g| g.clone());

    Ok(ConnectedTransport {
        reader: TransportReader::Ssh(read_half),
        writer: TransportWriter::Ssh(SshChannelWriter(Some(write_half))),
        host_fingerprint: fingerprint,
        host_monitor,
        audio_spawner: Some(SshAudioSpawner {
            session: Arc::new(session),
        }),
    })
}

async fn run_hyprctl_over_ssh(
    session: &Handle<SshClientHandler>,
    hyprctl_cmd: &str,
) -> Option<String> {
    use tokio::io::AsyncReadExt;

    let channel = tokio::time::timeout(Duration::from_secs(2), session.channel_open_session())
        .await
        .ok()?
        .ok()?;
    let wrapped = format!(
        "sh -c 'if [ -z \"$HYPRLAND_INSTANCE_SIGNATURE\" ]; then \
            d=\"${{XDG_RUNTIME_DIR:-/run/user/$(id -u)}}/hypr\"; \
            for p in $(ls -1t \"$d\" 2>/dev/null); do \
                if [ -S \"$d/$p/.socket.sock\" ]; then \
                    export HYPRLAND_INSTANCE_SIGNATURE=\"$p\"; break; \
                fi; \
            done; \
        fi; {hyprctl_cmd}'"
    );

    tokio::time::timeout(Duration::from_secs(2), channel.exec(true, wrapped))
        .await
        .ok()?
        .ok()?;

    let mut stream = channel.into_stream();
    let mut out = String::new();
    let _ = tokio::time::timeout(Duration::from_secs(2), stream.read_to_string(&mut out)).await;
    Some(out)
}

fn is_internal_monitor(name: &str) -> bool {
    let lower = name.to_ascii_lowercase();
    lower.starts_with("edp-")
        || lower.starts_with("lvds-")
        || lower.starts_with("dsi-")
        || lower == "edp"
        || lower == "lvds"
        || lower == "dsi"
}

fn select_preferred_monitor(monitors: &[HyprMonitorInfo]) -> Option<&HyprMonitorInfo> {
    // Prefer an attached external monitor first (focused external, then any external);
    // otherwise fall back to the internal panel (focused, then any non-headless).
    monitors
        .iter()
        .find(|m| !m.headless && !is_internal_monitor(&m.name) && m.focused)
        .or_else(|| {
            monitors
                .iter()
                .find(|m| !m.headless && !is_internal_monitor(&m.name))
        })
        .or_else(|| monitors.iter().find(|m| !m.headless && m.focused))
        .or_else(|| monitors.iter().find(|m| !m.headless))
}

fn command_uses_output_auto(cmd: &str) -> bool {
    let mut tokens = cmd.split_whitespace();
    while let Some(tok) = tokens.next() {
        if tok == "--output" {
            if tokens.next() == Some("auto") {
                return true;
            }
        } else if tok == "--output=auto" {
            return true;
        }
    }
    false
}

fn command_uses_headless(cmd: &str) -> bool {
    cmd.split_whitespace().any(|tok| tok == "--headless")
}

async fn probe_remote_lid_closed(session: &Handle<SshClientHandler>) -> bool {
    use tokio::io::AsyncReadExt;

    const CMD: &str = "sh -c 'for f in /proc/acpi/button/lid/*/state; do if [ -r \"$f\" ] && grep -qi closed \"$f\" 2>/dev/null; then echo CLOSED; exit 0; fi; done; echo OPEN'";
    let Ok(Ok(channel)) =
        tokio::time::timeout(Duration::from_secs(2), session.channel_open_session()).await
    else {
        return false;
    };
    if tokio::time::timeout(Duration::from_secs(2), channel.exec(true, CMD))
        .await
        .ok()
        .and_then(Result::ok)
        .is_none()
    {
        return false;
    }
    let mut stream = channel.into_stream();
    let mut out = String::new();
    let _ = tokio::time::timeout(Duration::from_secs(2), stream.read_to_string(&mut out)).await;
    out.trim() == "CLOSED"
}

fn rewrite_output_auto_to_headless_command(cmd: &str) -> String {
    let tokens: Vec<&str> = cmd.split_whitespace().collect();
    let mut out = Vec::with_capacity(tokens.len());
    let mut i = 0;
    let mut replaced = false;
    while i < tokens.len() {
        if tokens[i] == "--output" && tokens.get(i + 1) == Some(&"auto") && !replaced {
            out.push("--headless".to_string());
            i += 2;
            replaced = true;
        } else if tokens[i] == "--output=auto" && !replaced {
            out.push("--headless".to_string());
            i += 1;
            replaced = true;
        } else {
            out.push(tokens[i].to_string());
            i += 1;
        }
    }
    out.join(" ")
}

fn rewrite_headless_to_output_command(cmd: &str, output_name: &str) -> String {
    if output_name.is_empty()
        || !output_name
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_' || c == '.')
    {
        return cmd.to_string();
    }
    let tokens: Vec<&str> = cmd.split_whitespace().collect();
    let mut out = Vec::with_capacity(tokens.len() + 1);
    let mut replaced = false;
    for tok in tokens {
        if tok == "--headless" && !replaced {
            out.push("--output".to_string());
            out.push(output_name.to_string());
            replaced = true;
        } else {
            out.push(tok.to_string());
        }
    }
    out.join(" ")
}

fn rewrite_output_auto_command(cmd: &str, output_name: &str) -> String {
    if output_name.is_empty()
        || !output_name
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_' || c == '.')
    {
        return cmd.to_string();
    }
    let tokens: Vec<&str> = cmd.split_whitespace().collect();
    let mut out = Vec::with_capacity(tokens.len());
    let mut i = 0;
    while i < tokens.len() {
        if tokens[i] == "--output" && tokens.get(i + 1) == Some(&"auto") {
            out.push("--output".to_string());
            out.push(output_name.to_string());
            i += 2;
        } else if tokens[i] == "--output=auto" {
            out.push(format!("--output={output_name}"));
            i += 1;
        } else {
            out.push(tokens[i].to_string());
            i += 1;
        }
    }
    out.join(" ")
}

#[allow(dead_code)]
async fn probe_remote_hyprland_monitor(
    session: &Handle<SshClientHandler>,
) -> Option<HostMonitorMode> {
    let out = run_hyprctl_over_ssh(session, "hyprctl monitors").await?;
    parse_hyprctl_monitors(&out)
}

fn format_hypr_scale(scale: f32) -> String {
    let s = format!("{scale:.3}");
    let s = s.trim_end_matches('0').trim_end_matches('.');
    if s.is_empty() {
        "1".to_string()
    } else {
        s.to_string()
    }
}

/// Parse plain `hyprctl monitors` output into full monitor geometry records (including `(x, y)`).
pub fn parse_hyprctl_monitors_full(text: &str) -> Vec<HyprMonitorInfo> {
    let mut result = Vec::new();
    for block in text.split("Monitor ") {
        let block = block.trim();
        if block.is_empty() {
            continue;
        }
        let header = block.lines().next().unwrap_or("");
        let name = header.split_whitespace().next().unwrap_or("").trim();
        if name.is_empty() {
            continue;
        }
        let headless = block.contains("backend: headless") || name.starts_with("gliff-");

        let mut width: Option<u32> = None;
        let mut height: Option<u32> = None;
        let mut pos_x: i32 = 0;
        let mut pos_y: i32 = 0;
        let mut scale: f32 = 1.0;
        let mut transform: u32 = 0;
        let mut focused = false;

        for line in block.lines().skip(1) {
            let trimmed = line.trim();
            if width.is_none() {
                if let Some((mode_part, rest)) = trimmed.split_once('@') {
                    if let Some((w_str, h_str)) = mode_part.split_once('x') {
                        if let (Ok(w), Ok(h)) =
                            (w_str.trim().parse::<u32>(), h_str.trim().parse::<u32>())
                        {
                            width = Some(w);
                            height = Some(h);
                            if let Some((_, at_part)) = rest.split_once(" at ") {
                                let coord = at_part.split_whitespace().next().unwrap_or("");
                                if let Some((x_s, y_s)) = coord.split_once('x') {
                                    if let (Ok(x), Ok(y)) = (x_s.parse::<i32>(), y_s.parse::<i32>())
                                    {
                                        pos_x = x;
                                        pos_y = y;
                                    }
                                }
                            }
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
            result.push(HyprMonitorInfo {
                name: name.to_string(),
                width: eff_w & !1,
                height: eff_h & !1,
                x: pos_x,
                y: pos_y,
                scale,
                focused,
                headless,
            });
        }
    }
    result
}

/// Compute exact Hyprland `(x, y)` logical coordinates so `target_output` sits flush to the left,
/// right, or centered directly above `anchor_output` (defaulting to the preferred external monitor,
/// or internal panel when no external screen is attached).
pub fn compute_aligned_monitor_pos(
    monitors: &[HyprMonitorInfo],
    anchor_output: Option<&str>,
    target_output: &str,
    side: MonitorSide,
    wing_width: u32,
    wing_height: u32,
    wing_scale: f32,
) -> Option<(i32, i32)> {
    let candidates: Vec<HyprMonitorInfo> = monitors
        .iter()
        .filter(|m| m.name != target_output)
        .cloned()
        .collect();
    let anchor = anchor_output
        .filter(|name| !name.is_empty() && *name != target_output)
        .and_then(|name| candidates.iter().find(|m| m.name == name))
        .or_else(|| select_preferred_monitor(&candidates))
        .or_else(|| candidates.first())?;

    let anchor_scale = anchor.scale.clamp(0.5, 4.0);
    let anchor_lw = (anchor.width as f32 / anchor_scale).round() as i32;
    let anchor_lh = (anchor.height as f32 / anchor_scale).round() as i32;

    let eff_wing_scale = wing_scale.clamp(0.5, 4.0);
    let wing_lw = (wing_width as f32 / eff_wing_scale).round() as i32;
    let wing_lh = (wing_height as f32 / eff_wing_scale).round() as i32;

    let (target_x, target_y) = match side {
        MonitorSide::Left => (anchor.x - wing_lw, anchor.y + (anchor_lh - wing_lh) / 2),
        MonitorSide::Right => (anchor.x + anchor_lw, anchor.y + (anchor_lh - wing_lh) / 2),
        MonitorSide::Above => (anchor.x + (anchor_lw - wing_lw) / 2, anchor.y - wing_lh),
    };
    Some((target_x, target_y))
}

/// Parse plain `hyprctl monitors` output and return the preferred monitor's
/// `(width, height, scale)`, prioritizing external monitors over the internal screen when both
/// are connected.
pub fn parse_hyprctl_monitors(text: &str) -> Option<HostMonitorMode> {
    let monitors = parse_hyprctl_monitors_full(text);
    let chosen = select_preferred_monitor(&monitors)?;
    Some(HostMonitorMode {
        width: chosen.width,
        height: chosen.height,
        scale: chosen.scale,
    })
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

    #[test]
    fn computes_flush_left_and_right_hyprland_positions_matching_anchor_y() {
        let sample = "\
Monitor eDP-1 (ID 0):
\t3072x1920@165.00101 at 192x720
\tscale: 2
\ttransform: 0
\tfocused: yes
\t\tbackend: drm

Monitor gliff-1 (ID 1):
\t3072x1920@60.00000 at 1728x0
\tscale: 2
\ttransform: 0
\tfocused: no
\t\tbackend: headless
";
        let monitors = parse_hyprctl_monitors_full(sample);
        assert_eq!(monitors[0].x, 192);
        assert_eq!(monitors[0].y, 720);

        // Same-size 3072x1920 @ 2x (1536x960 logical) flush left/right at y = 720
        assert_eq!(
            compute_aligned_monitor_pos(
                &monitors,
                Some("eDP-1"),
                "gliff-1",
                MonitorSide::Left,
                3072,
                1920,
                2.0,
            ),
            Some((-1344, 720))
        );
        assert_eq!(
            compute_aligned_monitor_pos(
                &monitors,
                Some("eDP-1"),
                "gliff-1",
                MonitorSide::Right,
                3072,
                1920,
                2.0,
            ),
            Some((1728, 720))
        );

        // 4K Ultrawide 3840x1600 @ 2x (1920x800 logical) centered vertically beside eDP-1 (960h)
        assert_eq!(
            compute_aligned_monitor_pos(
                &monitors,
                Some("eDP-1"),
                "gliff-1",
                MonitorSide::Left,
                3840,
                1600,
                2.0,
            ),
            Some((-1728, 800))
        );
        assert_eq!(
            compute_aligned_monitor_pos(
                &monitors,
                Some("eDP-1"),
                "gliff-1",
                MonitorSide::Right,
                3840,
                1600,
                2.0,
            ),
            Some((1728, 800))
        );
        // Same-size 3072x1920 @ 2x (1536x960 logical) centered directly above eDP-1 (192, 720)
        assert_eq!(
            compute_aligned_monitor_pos(
                &monitors,
                Some("eDP-1"),
                "gliff-1",
                MonitorSide::Above,
                3072,
                1920,
                2.0,
            ),
            Some((192, -240))
        );
        // 3072x1920 @ 2x (1536x960) centered directly above HDMI-A-1 3840x2160 @ 2x (1920x1080 at 4992,0)
        // even when eDP-1 is focused.
        let with_hdmi = parse_hyprctl_monitors_full(
            "\
Monitor eDP-1 (ID 0):
\t3072x1920@165.00101 at 192x720
\tscale: 2
\ttransform: 0
\tfocused: yes
\t\tbackend: drm

Monitor HDMI-A-1 (ID 1):
\t3840x2160@60.00000 at 4992x0
\tscale: 2
\ttransform: 0
\tfocused: no
\t\tbackend: drm
",
        );
        assert_eq!(
            compute_aligned_monitor_pos(
                &with_hdmi,
                None,
                "gliff-1",
                MonitorSide::Above,
                3072,
                1920,
                2.0,
            ),
            Some((5184, -960))
        );
        assert_eq!(format_hypr_scale(2.0), "2");
        assert_eq!(format_hypr_scale(1.5), "1.5");
    }

    #[test]
    fn prefers_external_screen_over_internal_monitor() {
        let sample = "\
Monitor eDP-1 (ID 0):
\t3072x1920@165.00101 at 1920x0
\tscale: 2
\ttransform: 0
\tfocused: yes
\t\tbackend: drm

Monitor DP-1 (ID 1):
\t3840x2160@60.00000 at 0x0
\tscale: 2
\ttransform: 0
\tfocused: no
\t\tbackend: drm
";
        assert_eq!(
            parse_hyprctl_monitors(sample),
            Some(HostMonitorMode {
                width: 3840,
                height: 2160,
                scale: 2.0,
            })
        );
    }

    #[test]
    fn rewrites_output_auto_to_preferred_screen() {
        assert!(command_uses_output_auto("gliff-server --stdio --output auto"));
        assert!(command_uses_output_auto("gliff-server --stdio --output=auto"));
        assert!(!command_uses_output_auto("gliff-server --stdio --headless"));
        assert!(!command_uses_output_auto("gliff-server --stdio --output DP-1"));

        assert_eq!(
            rewrite_output_auto_command("gliff-server --stdio --output auto", "DP-1"),
            "gliff-server --stdio --output DP-1"
        );
        assert_eq!(
            rewrite_output_auto_command("gliff-server --stdio --output=auto", "eDP-1"),
            "gliff-server --stdio --output=eDP-1"
        );
        assert_eq!(
            rewrite_output_auto_command("gliff-server --stdio --headless", "DP-1"),
            "gliff-server --stdio --headless"
        );

        assert!(command_uses_headless("gliff-server --stdio --headless"));
        assert!(!command_uses_headless("gliff-server --stdio --output auto"));
        assert_eq!(
            rewrite_headless_to_output_command("gliff-server --stdio --headless", "HDMI-A-1"),
            "gliff-server --stdio --output HDMI-A-1"
        );
        assert_eq!(
            rewrite_headless_to_output_command("gliff-server --stdio --output auto", "HDMI-A-1"),
            "gliff-server --stdio --output auto"
        );
        assert_eq!(
            rewrite_output_auto_to_headless_command("gliff-server --stdio --output auto"),
            "gliff-server --stdio --headless"
        );
        assert_eq!(
            rewrite_output_auto_to_headless_command("gliff-server --stdio --output=auto"),
            "gliff-server --stdio --headless"
        );
        assert_eq!(
            rewrite_output_auto_to_headless_command("gliff-server --stdio --output DP-1"),
            "gliff-server --stdio --output DP-1"
        );
    }
}
