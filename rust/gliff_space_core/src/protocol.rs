//! Gliff client protocol session loop reusing `gliff_proto` and `gliff_transport::Framed`.

use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use anyhow::{bail, Result};
use bytes::Bytes;
use gliff_proto::{
    is_incompatible, version_mismatch, Axis, ChromaMode, ClientCaps, ClientMsg, ClipboardMsg,
    Codec, ServerMsg, VideoPipeline, ERROR_ENDED_BY_HOST, FEATURE_LOCK_STATE, PROTOCOL_VERSION,
};
use gliff_transport::Framed;
use tokio::io::{AsyncRead, AsyncWrite};
use tokio::sync::mpsc::{unbounded_channel, Sender, UnboundedReceiver, UnboundedSender};

use crate::clipboard::TextClipboardEngine;
use crate::transport::{self, MonitorPlacement, SshAudioSpawner, TransportConfig};

const MAX_DECODE_SIDE: u32 = 4096;
const MAX_CURSOR_SIDE: u32 = 1024;
const MAX_CLIPBOARD_CHUNK: usize = gliff_proto::clipboard::CHUNK;
/// 48 kHz * 2 channels * 2 bytes/sample = 192,000 B/s; 20 ms = 3,840 bytes (4-byte stereo frame aligned).
const AUDIO_FRAME_BYTES: usize = 4;
const AUDIO_READ_BUF_BYTES: usize = 3840;
/// Cap in-flight video frames queued between Tokio and JNI so brief Surface throttling never
/// builds up hidden multi-frame latency; stale non-keyframes are dropped with immediate FrameAck.
const MAX_QUEUED_VIDEO_FRAMES: usize = 3;
const BACKPRESSURE_KEYFRAME_COOLDOWN: Duration = Duration::from_millis(400);

/// Configuration for a single client session.
#[derive(Debug, Clone)]
pub struct SessionConfig {
    pub transport: TransportConfig,
    /// Initial window width/height in physical pixels (sent via Resize after connect).
    /// `0x0` requests matching the remote host's native monitor.
    pub initial_width: u32,
    pub initial_height: u32,
    /// Initial logical scale (e.g. 1.0 - 2.0).
    pub initial_scale: f32,
    /// Maximum stream dimensions advertised in `ClientCaps`.
    pub max_width: u32,
    pub max_height: u32,
    /// When true, `run_protocol` sends `FrameAck` immediately upon receiving a frame.
    /// Android JNI sets this to false and sends `SessionCommand::FrameAck` right after
    /// submitting the frame to `MediaCodec` so the server paces to actual decode throughput.
    pub auto_ack_frames: bool,
    /// Optional Hyprland side alignment (Left/Right relative to anchor monitor) applied over SSH
    /// once a headless virtual output (`gliff-*`) reports its `StreamConfig`.
    pub monitor_placement: Option<MonitorPlacement>,
}

/// Commands pushed from Kotlin/UI into the running Rust session.
#[derive(Debug, Clone)]
pub enum SessionCommand {
    Resize {
        width: u32,
        height: u32,
        scale: f32,
    },
    Key {
        keycode: u32,
        pressed: bool,
    },
    Locks {
        caps: bool,
        num: bool,
    },
    PointerMotion {
        x: f64,
        y: f64,
    },
    PointerButton {
        button: u32,
        pressed: bool,
    },
    PointerAxis {
        axis: Axis,
        value: f64,
        discrete: Option<i32>,
        stop: bool,
    },
    RequestKeyframe,
    FrameAck {
        frame_id: u64,
        decoded_at_ms: u64,
    },
    ClipboardText(String),
    SetAudioEnabled(bool),
    Disconnect,
}

/// Events emitted by the Rust session to Kotlin/UI (or CLI harness).
#[derive(Debug, Clone)]
pub enum SessionEvent {
    Connecting,
    HostKeyFingerprint(String),
    Connected {
        output_name: String,
        headless: bool,
        server_pipeline: String,
    },
    StreamConfig {
        codec: Codec,
        width: u32,
        height: u32,
        view_width: u32,
        view_height: u32,
        scale_milli: u32,
        fps_cap: u32,
        extradata: Vec<u8>,
    },
    VideoFrame {
        frame_id: u64,
        pts_us: u64,
        keyframe: bool,
        data: Bytes,
    },
    CursorShape {
        id: u32,
        width: u32,
        height: u32,
        hot_x: i32,
        hot_y: i32,
        bgra: Vec<u8>,
    },
    CursorPos {
        x: f64,
        y: f64,
        shape_id: u32,
        visible: bool,
    },
    ClipboardText(String),
    /// 48 kHz 16-bit little-endian stereo PCM chunk (length is always a multiple of 4 bytes).
    AudioPcm(Bytes),
    Stats {
        fps: f32,
        mbit: f32,
    },
    Error {
        code: u16,
        message: String,
        fatal: bool,
    },
    Closed,
}

pub async fn run_session(
    cfg: SessionConfig,
    cmd_rx: UnboundedReceiver<SessionCommand>,
    event_tx: UnboundedSender<SessionEvent>,
) {
    run_session_with_audio(cfg, cmd_rx, None, None, event_tx, None).await;
}

pub async fn run_session_with_audio(
    cfg: SessionConfig,
    cmd_rx: UnboundedReceiver<SessionCommand>,
    fast_ack_rx: Option<UnboundedReceiver<(u64, u64)>>,
    pending_video: Option<Arc<AtomicUsize>>,
    event_tx: UnboundedSender<SessionEvent>,
    audio_tx: Option<Sender<Bytes>>,
) {
    let _ = event_tx.send(SessionEvent::Connecting);
    let probe_monitor = cfg.initial_width == 0 && cfg.initial_height == 0;
    let connected = match transport::connect(&cfg.transport, probe_monitor).await {
        Ok(c) => c,
        Err(e) => {
            let _ = event_tx.send(SessionEvent::Error {
                code: 0,
                message: format!("{e:#}"),
                fatal: false,
            });
            let _ = event_tx.send(SessionEvent::Closed);
            return;
        }
    };

    if let Some(fp) = connected.host_fingerprint {
        let _ = event_tx.send(SessionEvent::HostKeyFingerprint(fp));
    }

    let mut cfg = cfg;
    if cfg.initial_width == 0 && cfg.initial_height == 0 {
        if let Some(host_mode) = connected.host_monitor {
            cfg.initial_width = host_mode.width;
            cfg.initial_height = host_mode.height;
            cfg.initial_scale = host_mode.scale;
        }
    }

    if let Err(e) = run_protocol_with_audio(
        connected.reader,
        connected.writer,
        cfg,
        cmd_rx,
        fast_ack_rx,
        pending_video,
        &event_tx,
        connected.audio_spawner,
        audio_tx,
    )
    .await
    {
        if let Some(proto_err) = e.downcast_ref::<ProtocolError>() {
            let _ = event_tx.send(SessionEvent::Error {
                code: proto_err.code,
                message: proto_err.message.clone(),
                fatal: proto_err.fatal,
            });
        } else {
            let _ = event_tx.send(SessionEvent::Error {
                code: 0,
                message: format!("{e:#}"),
                fatal: false,
            });
        }
    }
    let _ = event_tx.send(SessionEvent::Closed);
}

#[derive(Debug, thiserror::Error)]
#[error("{message}")]
struct ProtocolError {
    code: u16,
    message: String,
    fatal: bool,
}

pub async fn run_protocol<R, W>(
    rd: R,
    wr: W,
    cfg: SessionConfig,
    cmd_rx: UnboundedReceiver<SessionCommand>,
    event_tx: &UnboundedSender<SessionEvent>,
) -> Result<()>
where
    R: AsyncRead + Unpin + Send + 'static,
    W: AsyncWrite + Unpin + Send + 'static,
{
    run_protocol_with_audio(rd, wr, cfg, cmd_rx, None, None, event_tx, None, None).await
}

#[allow(clippy::too_many_arguments)]
async fn run_protocol_with_audio<R, W>(
    rd: R,
    wr: W,
    cfg: SessionConfig,
    mut cmd_rx: UnboundedReceiver<SessionCommand>,
    fast_ack_rx: Option<UnboundedReceiver<(u64, u64)>>,
    pending_video: Option<Arc<AtomicUsize>>,
    event_tx: &UnboundedSender<SessionEvent>,
    audio_spawner: Option<SshAudioSpawner>,
    audio_tx: Option<Sender<Bytes>>,
) -> Result<()>
where
    R: AsyncRead + Unpin + Send + 'static,
    W: AsyncWrite + Unpin + Send + 'static,
{
    let mut reader = Framed::new(rd);
    let mut writer = Framed::new(wr);

    // Advertise AV1, H.265, and H.264 with Single420 so Qualcomm's dedicated `.low_latency`
    // MediaCodec decoders handle whichever codec the host gliff-server negotiates.
    let caps = ClientCaps {
        codecs: vec![Codec::Av1, Codec::H265, Codec::H264],
        max_width: cfg.max_width.clamp(64, MAX_DECODE_SIDE),
        max_height: cfg.max_height.clamp(64, MAX_DECODE_SIDE),
        chroma: vec![ChromaMode::Single420],
        features: vec![FEATURE_LOCK_STATE.to_string()],
    };

    writer
        .write_msg(&ClientMsg::Hello {
            version: PROTOCOL_VERSION,
            // Empty keymap instructs gliff-server to use its default US XKB keymap.
            keymap: String::new(),
            caps,
        })
        .await?;

    // Wait for HelloAck + initial StreamConfig, answering any early Ping immediately.
    let mut got_ack = false;
    let mut server_locks = false;
    let mut output_name = String::new();
    let mut headless = false;

    let initial_stream = loop {
        match reader.read_msg::<ServerMsg>().await? {
            ServerMsg::HelloAck {
                version,
                session,
                features,
                ..
            } => {
                if version != PROTOCOL_VERSION {
                    return Err(ProtocolError {
                        code: gliff_proto::ERROR_VERSION,
                        message: version_mismatch(PROTOCOL_VERSION, version).to_string(),
                        fatal: true,
                    }
                    .into());
                }
                output_name = session.output;
                headless = session.headless;
                server_locks = features.iter().any(|f| f == FEATURE_LOCK_STATE);
                got_ack = true;
            }
            ServerMsg::Ping { t } => {
                writer.write_msg(&ClientMsg::Pong { t }).await?;
            }
            ServerMsg::StreamConfig {
                codec,
                chroma,
                pipeline,
                width,
                height,
                scale_milli,
                extradata,
                view_width,
                view_height,
                fps_cap,
                ..
            } if got_ack => {
                if !matches!(codec, Codec::H264 | Codec::H265 | Codec::Av1) {
                    bail!("unsupported server codec {codec:?}");
                }
                validate_dimensions(width, height)?;
                let pipeline_label = pipeline.map_or("unknown", VideoPipeline::label).to_string();
                let _ = event_tx.send(SessionEvent::Connected {
                    output_name: output_name.clone(),
                    headless,
                    server_pipeline: pipeline_label,
                });
                let _ = event_tx.send(SessionEvent::StreamConfig {
                    codec,
                    width,
                    height,
                    view_width,
                    view_height,
                    scale_milli,
                    fps_cap,
                    extradata,
                });
                tracing::info!(
                    ?codec,
                    width,
                    height,
                    view_width,
                    view_height,
                    scale_milli,
                    fps_cap,
                    ?chroma,
                    headless,
                    "gliff session connected"
                );
                break (view_width, view_height, scale_milli, fps_cap);
            }
            ServerMsg::Error { code, message, .. } => {
                return Err(server_error(code, message));
            }
            other => {
                tracing::debug!(?other, "ignoring message before StreamConfig");
            }
        }
    };

    // Dedicated writer task with a biased fast lane for `FrameAck` so frame acknowledgments
    // leave over SSH immediately without waiting behind pointer motion or clipboard bursts.
    let (out_tx, mut out_rx) = unbounded_channel::<(ClientMsg, Bytes)>();
    let mut writer_task = tokio::spawn(async move {
        let mut fast_ack_rx = fast_ack_rx;
        loop {
            if let Some(ref mut ack_rx) = fast_ack_rx {
                tokio::select! {
                    biased;
                    ack = ack_rx.recv() => {
                        match ack {
                            Some((frame_id, decoded_at_ms)) => {
                                writer.write_msg(&ClientMsg::FrameAck { frame_id, decoded_at_ms }).await?;
                            }
                            None => {
                                fast_ack_rx = None;
                            }
                        }
                    }
                    item = out_rx.recv() => {
                        match item {
                            Some((msg, payload)) => {
                                if payload.is_empty() {
                                    writer.write_msg(&msg).await?;
                                } else {
                                    writer.write_msg_with_payloads(&msg, &[&payload]).await?;
                                }
                            }
                            None => break,
                        }
                    }
                }
            } else {
                match out_rx.recv().await {
                    Some((msg, payload)) => {
                        if payload.is_empty() {
                            writer.write_msg(&msg).await?;
                        } else {
                            writer.write_msg_with_payloads(&msg, &[&payload]).await?;
                        }
                    }
                    None => break,
                }
            }
        }
        Ok::<(), gliff_transport::Error>(())
    });

    // If the client requested an explicit size differing from the server's initial
    // stream, send Resize right away (in mirror mode with 0x0, keep the host's native output).
    let (init_view_w, init_view_h, init_scale_milli, init_fps_cap) = initial_stream;
    let init_w = cfg.initial_width & !1;
    let init_h = cfg.initial_height & !1;
    let will_initial_resize =
        init_w >= 64 && init_h >= 64 && (init_w, init_h) != (init_view_w, init_view_h);
    if will_initial_resize {
        let _ = out_tx.send((
            ClientMsg::Resize {
                width: init_w,
                height: init_h,
                scale: cfg.initial_scale.clamp(0.5, 4.0),
            },
            Bytes::new(),
        ));
    } else if headless {
        if let (Some(placement), Some(spawner)) =
            (cfg.monitor_placement.clone(), audio_spawner.clone())
        {
            let out_name = output_name.clone();
            tokio::spawn(async move {
                spawner
                    .align_hyprland_monitor(
                        &out_name,
                        &placement,
                        init_view_w,
                        init_view_h,
                        init_scale_milli,
                        init_fps_cap,
                    )
                    .await;
            });
        }
    }

    let mut clipboard = TextClipboardEngine::default();
    let mut audio_task: Option<tokio::task::JoinHandle<()>> = None;
    // Enable Hyprland software-composited cursor concurrently for Mirror mode so video frames
    // begin rendering immediately without blocking time-to-first-frame on an extra SSH round-trip.
    let mut software_cursor_guard: Option<transport::SoftwareCursorGuard> = None;
    let mut pending_cursor_guard_rx: Option<
        tokio::sync::oneshot::Receiver<Option<transport::SoftwareCursorGuard>>,
    > = if !headless {
        audio_spawner.clone().map(|spawner| {
            let (tx, rx) = tokio::sync::oneshot::channel();
            tokio::spawn(async move {
                let guard = spawner.enable_software_cursor_for_mirror().await;
                if let Err(Some(g)) = tx.send(guard) {
                    // Session already ended before the guard arrived; restore Hyprland immediately.
                    g.close().await;
                }
            });
            rx
        })
    } else {
        None
    };
    let mut frames_since = 0u32;
    let mut bytes_since = 0u64;
    let mut last_stats = Instant::now();
    let mut last_backpressure_kf: Option<Instant> = None;
    let mut pending_cmd: Option<SessionCommand> = None;

    loop {
        if let Some(ref mut rx) = pending_cursor_guard_rx {
            if let Ok(maybe_guard) = rx.try_recv() {
                if let Some(guard) = maybe_guard {
                    software_cursor_guard = Some(guard);
                    // Immediately hide any synthetic overlay cursor now that Hyprland is baking
                    // the real native cursor directly into the Mirror H.264 frames.
                    let _ = event_tx.send(SessionEvent::CursorPos {
                        x: 0.0,
                        y: 0.0,
                        shape_id: 0,
                        visible: false,
                    });
                }
                pending_cursor_guard_rx = None;
            }
        }

        let next_cmd = if let Some(cmd) = pending_cmd.take() {
            Some(cmd)
        } else {
            None
        };

        if let Some(cmd) = next_cmd {
            if handle_session_command(
                cmd,
                &mut cmd_rx,
                &mut pending_cmd,
                server_locks,
                &out_tx,
                &mut clipboard,
                &mut audio_task,
                &audio_spawner,
                event_tx,
                &audio_tx,
            ) {
                break;
            }
            continue;
        }

        tokio::select! {
            read = reader.read_msg::<ServerMsg>() => {
                let msg = match read {
                    Ok(m) => m,
                    Err(gliff_transport::Error::Closed) => break,
                    Err(e) => return Err(e.into()),
                };
                match msg {
                    ServerMsg::VideoFrame {
                        frame_id,
                        pts_us,
                        keyframe,
                        data_len,
                        aux_len,
                        ..
                    } => {
                        let main = reader.read_payload(data_len).await?;
                        if aux_len > 0 {
                            let _ = reader.read_payload(aux_len).await?;
                        }
                        bytes_since += u64::from(data_len) + u64::from(aux_len);
                        frames_since += 1;

                        let drop_stale = !keyframe
                            && pending_video
                                .as_ref()
                                .is_some_and(|c| c.load(Ordering::Acquire) >= MAX_QUEUED_VIDEO_FRAMES);
                        if drop_stale {
                            // Keep latency bounded and gliff-server's credit window moving.
                            let _ = out_tx.send((
                                ClientMsg::FrameAck {
                                    frame_id,
                                    decoded_at_ms: now_ms(),
                                },
                                Bytes::new(),
                            ));
                            let should_req = last_backpressure_kf
                                .is_none_or(|t| t.elapsed() >= BACKPRESSURE_KEYFRAME_COOLDOWN);
                            if should_req {
                                last_backpressure_kf = Some(Instant::now());
                                let _ = out_tx.send((ClientMsg::RequestKeyframe, Bytes::new()));
                            }
                        } else {
                            if let Some(ref c) = pending_video {
                                c.fetch_add(1, Ordering::AcqRel);
                            }
                            if event_tx
                                .send(SessionEvent::VideoFrame {
                                    frame_id,
                                    pts_us,
                                    keyframe,
                                    data: main,
                                })
                                .is_err()
                            {
                                if let Some(ref c) = pending_video {
                                    c.fetch_sub(1, Ordering::AcqRel);
                                }
                            }
                            if cfg.auto_ack_frames {
                                let _ = out_tx.send((
                                    ClientMsg::FrameAck {
                                        frame_id,
                                        decoded_at_ms: now_ms(),
                                    },
                                    Bytes::new(),
                                ));
                            }
                        }
                    }
                    ServerMsg::StreamConfig {
                        codec,
                        width,
                        height,
                        scale_milli,
                        extradata,
                        view_width,
                        view_height,
                        fps_cap,
                        ..
                    } => {
                        if !matches!(codec, Codec::H264 | Codec::H265 | Codec::Av1) {
                            bail!("server switched to unsupported codec {codec:?}");
                        }
                        validate_dimensions(width, height)?;
                        let _ = event_tx.send(SessionEvent::StreamConfig {
                            codec,
                            width,
                            height,
                            view_width,
                            view_height,
                            scale_milli,
                            fps_cap,
                            extradata,
                        });
                        if headless {
                            if let (Some(placement), Some(spawner)) =
                                (cfg.monitor_placement.clone(), audio_spawner.clone())
                            {
                                let out_name = output_name.clone();
                                tokio::spawn(async move {
                                    spawner
                                        .align_hyprland_monitor(
                                            &out_name,
                                            &placement,
                                            view_width,
                                            view_height,
                                            scale_milli,
                                            fps_cap,
                                        )
                                        .await;
                                });
                            }
                        }
                    }
                    ServerMsg::CursorShape {
                        id,
                        width,
                        height,
                        hot_x,
                        hot_y,
                        argb_len,
                    } => {
                        let fits = (1..=MAX_CURSOR_SIDE).contains(&width)
                            && (1..=MAX_CURSOR_SIDE).contains(&height)
                            && u64::from(argb_len) == u64::from(width) * u64::from(height) * 4;
                        let bgra = if fits {
                            reader.read_payload(argb_len).await?.to_vec()
                        } else {
                            Vec::new()
                        };
                        let _ = event_tx.send(SessionEvent::CursorShape {
                            id,
                            width,
                            height,
                            hot_x,
                            hot_y,
                            bgra,
                        });
                    }
                    ServerMsg::CursorPos {
                        x,
                        y,
                        shape_id,
                        visible,
                    } => {
                        // When Hyprland is compositing the real native cursor directly into the
                        // Mirror video frames, suppress synthetic CursorOverlayView updates so we
                        // never draw a duplicate fallback arrow on top.
                        if software_cursor_guard.is_none() {
                            let _ = event_tx.send(SessionEvent::CursorPos {
                                x,
                                y,
                                shape_id,
                                visible,
                            });
                        }
                    }
                    ServerMsg::Ping { t } => {
                        let _ = out_tx.send((ClientMsg::Pong { t }, Bytes::new()));
                    }
                    ServerMsg::Pong { .. } | ServerMsg::HelloAck { .. } => {}
                    ServerMsg::Error { code, message, .. } => {
                        return Err(server_error(code, message));
                    }
                    other => {
                        if let Ok(clip_msg) = other.into_clipboard() {
                            let payload = match &clip_msg {
                                ClipboardMsg::Data { data_len, .. } => {
                                    if *data_len as usize > MAX_CLIPBOARD_CHUNK {
                                        bail!("clipboard chunk {data_len} exceeds limit");
                                    }
                                    reader.read_payload(*data_len).await?
                                }
                                _ => Bytes::new(),
                            };
                            let (replies, maybe_text) = clipboard.on_server_msg(clip_msg, payload);
                            for (reply, bytes) in replies {
                                let _ = out_tx.send((ClientMsg::from(reply), bytes));
                            }
                            if let Some(text) = maybe_text {
                                let _ = event_tx.send(SessionEvent::ClipboardText(text));
                            }
                        }
                    }
                }
            }
            cmd = cmd_rx.recv() => {
                match cmd {
                    Some(cmd) => {
                        if handle_session_command(
                            cmd,
                            &mut cmd_rx,
                            &mut pending_cmd,
                            server_locks,
                            &out_tx,
                            &mut clipboard,
                            &mut audio_task,
                            &audio_spawner,
                            event_tx,
                            &audio_tx,
                        ) {
                            break;
                        }
                    }
                    None => break,
                }
            }
            written = &mut writer_task => {
                match written {
                    Ok(Ok(())) => break,
                    Ok(Err(e)) => return Err(e.into()),
                    Err(e) => return Err(e.into()),
                }
            }
        }

        let elapsed = last_stats.elapsed().as_secs_f32();
        if elapsed >= 1.0 {
            let _ = event_tx.send(SessionEvent::Stats {
                fps: frames_since as f32 / elapsed,
                mbit: (bytes_since as f32 * 8.0) / 1_000_000.0 / elapsed,
            });
            frames_since = 0;
            bytes_since = 0;
            last_stats = Instant::now();
        }
    }

    if let Some(task) = audio_task.take() {
        task.abort();
    }
    if let Some(guard) = software_cursor_guard.take() {
        guard.close().await;
    } else if let Some(mut rx) = pending_cursor_guard_rx.take() {
        if let Ok(Some(guard)) = rx.try_recv() {
            guard.close().await;
        }
    }
    let _ = out_tx.send((ClientMsg::Bye, Bytes::new()));
    drop(out_tx);
    let _ = tokio::time::timeout(Duration::from_millis(250), writer_task).await;
    Ok(())
}

/// Process a single `SessionCommand`, coalescing consecutive queued `PointerMotion` events
/// without reordering non-motion commands. Returns `true` when the session should disconnect.
#[allow(clippy::too_many_arguments)]
fn handle_session_command(
    cmd: SessionCommand,
    cmd_rx: &mut UnboundedReceiver<SessionCommand>,
    pending_cmd: &mut Option<SessionCommand>,
    server_locks: bool,
    out_tx: &UnboundedSender<(ClientMsg, Bytes)>,
    clipboard: &mut TextClipboardEngine,
    audio_task: &mut Option<tokio::task::JoinHandle<()>>,
    audio_spawner: &Option<SshAudioSpawner>,
    event_tx: &UnboundedSender<SessionEvent>,
    audio_tx: &Option<Sender<Bytes>>,
) -> bool {
    match cmd {
        SessionCommand::Resize { width, height, scale } => {
            let w = (width & !1).clamp(64, MAX_DECODE_SIDE);
            let h = (height & !1).clamp(64, MAX_DECODE_SIDE);
            let _ = out_tx.send((
                ClientMsg::Resize {
                    width: w,
                    height: h,
                    scale: scale.clamp(0.5, 4.0),
                },
                Bytes::new(),
            ));
            false
        }
        SessionCommand::Key { keycode, pressed } => {
            let _ = out_tx.send((ClientMsg::Key { keycode, pressed }, Bytes::new()));
            false
        }
        SessionCommand::Locks { caps, num } => {
            if server_locks {
                let _ = out_tx.send((ClientMsg::Locks { caps, num }, Bytes::new()));
            }
            false
        }
        SessionCommand::PointerMotion { mut x, mut y } => {
            // Coalesce any immediately queued PointerMotion updates into the latest (x, y)
            // while preserving exact ordering before the next button/key/scroll command.
            while let Ok(next) = cmd_rx.try_recv() {
                match next {
                    SessionCommand::PointerMotion { x: nx, y: ny } => {
                        x = nx;
                        y = ny;
                    }
                    other => {
                        *pending_cmd = Some(other);
                        break;
                    }
                }
            }
            let _ = out_tx.send((ClientMsg::PointerMotion { x, y }, Bytes::new()));
            false
        }
        SessionCommand::PointerButton { button, pressed } => {
            let _ = out_tx.send((ClientMsg::PointerButton { button, pressed }, Bytes::new()));
            false
        }
        SessionCommand::PointerAxis { axis, value, discrete, stop } => {
            let _ = out_tx.send((
                ClientMsg::PointerAxis { axis, value, discrete, stop },
                Bytes::new(),
            ));
            false
        }
        SessionCommand::RequestKeyframe => {
            let _ = out_tx.send((ClientMsg::RequestKeyframe, Bytes::new()));
            false
        }
        SessionCommand::FrameAck { frame_id, decoded_at_ms } => {
            let _ = out_tx.send((
                ClientMsg::FrameAck { frame_id, decoded_at_ms },
                Bytes::new(),
            ));
            false
        }
        SessionCommand::ClipboardText(text) => {
            for (msg, bytes) in clipboard.set_local_text(text) {
                let _ = out_tx.send((ClientMsg::from(msg), bytes));
            }
            false
        }
        SessionCommand::SetAudioEnabled(enabled) => {
            if let Some(task) = audio_task.take() {
                task.abort();
            }
            if enabled {
                if let Some(spawner) = audio_spawner.clone() {
                    let tx = event_tx.clone();
                    let dedicated_audio = audio_tx.clone();
                    *audio_task = Some(tokio::spawn(async move {
                        run_audio_capture(spawner, tx, dedicated_audio).await;
                    }));
                }
            }
            false
        }
        SessionCommand::Disconnect => true,
    }
}

/// Keeps arbitrary byte chunks aligned to 4-byte stereo s16le PCM frames so channel
/// order and sample byte boundaries are never corrupted across SSH read splits.
#[derive(Default)]
pub struct PcmFrameAligner {
    rem: [u8; AUDIO_FRAME_BYTES],
    rem_len: usize,
}

impl PcmFrameAligner {
    pub fn push(&mut self, input: &[u8]) -> Option<Bytes> {
        if input.is_empty() {
            return None;
        }
        let total = self.rem_len + input.len();
        let emit_len = total - (total % AUDIO_FRAME_BYTES);
        if emit_len == 0 {
            self.rem[self.rem_len..total].copy_from_slice(input);
            self.rem_len = total;
            return None;
        }

        let mut out = Vec::with_capacity(emit_len);
        if self.rem_len > 0 {
            out.extend_from_slice(&self.rem[..self.rem_len]);
        }
        let take_from_input = emit_len - self.rem_len;
        out.extend_from_slice(&input[..take_from_input]);

        let leftover = input.len() - take_from_input;
        if leftover > 0 {
            self.rem[..leftover].copy_from_slice(&input[take_from_input..]);
        }
        self.rem_len = leftover;
        Some(Bytes::from(out))
    }
}

async fn run_audio_capture(
    spawner: SshAudioSpawner,
    event_tx: UnboundedSender<SessionEvent>,
    dedicated_audio: Option<Sender<Bytes>>,
) {
    use tokio::io::AsyncReadExt;

    let mut stream = match spawner.open_pcm_stream().await {
        Ok(s) => {
            tracing::info!("SSH desktop audio capture started (48kHz s16le stereo)");
            s
        }
        Err(e) => {
            tracing::warn!(error = %format!("{e:#}"), "SSH audio capture unavailable");
            return;
        }
    };

    let mut buf = [0u8; AUDIO_READ_BUF_BYTES];
    let mut aligner = PcmFrameAligner::default();
    loop {
        match stream.read(&mut buf).await {
            Ok(0) => {
                tracing::info!("SSH desktop audio capture ended");
                break;
            }
            Ok(n) => {
                if let Some(chunk) = aligner.push(&buf[..n]) {
                    if let Some(ref atx) = dedicated_audio {
                        match atx.try_send(chunk) {
                            Ok(()) => {}
                            Err(tokio::sync::mpsc::error::TrySendError::Full(_)) => {
                                // Drop stale chunk instead of stalling capture/video
                            }
                            Err(tokio::sync::mpsc::error::TrySendError::Closed(_)) => break,
                        }
                    } else if event_tx.send(SessionEvent::AudioPcm(chunk)).is_err() {
                        break;
                    }
                }
            }
            Err(e) => {
                tracing::warn!(error = %e, "SSH audio read error");
                break;
            }
        }
    }
}

fn validate_dimensions(width: u32, height: u32) -> Result<()> {
    anyhow::ensure!(
        width > 0
            && height > 0
            && width <= MAX_DECODE_SIDE
            && height <= MAX_DECODE_SIDE
            && width % 2 == 0
            && height % 2 == 0,
        "invalid stream dimensions {width}x{height}"
    );
    Ok(())
}

fn server_error(code: u16, message: String) -> anyhow::Error {
    ProtocolError {
        code,
        message,
        fatal: is_incompatible(code) || code == ERROR_ENDED_BY_HOST,
    }
    .into()
}

pub fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as u64
}

#[cfg(test)]
mod tests {
    use super::*;
    use gliff_proto::{OutputInfo, SessionInfo};

    #[tokio::test]
    async fn handshake_single420_frame_ack_and_resize() {
        let (client_io, server_io) = tokio::io::duplex(64 * 1024);
        let (c_rd, c_wr) = tokio::io::split(client_io);
        let (s_rd, s_wr) = tokio::io::split(server_io);

        let (cmd_tx, cmd_rx) = unbounded_channel();
        let (ev_tx, mut ev_rx) = unbounded_channel();

        let cfg = SessionConfig {
            transport: TransportConfig::Tcp {
                addr: "127.0.0.1:0".into(),
            },
            initial_width: 1280,
            initial_height: 800,
            initial_scale: 1.5,
            max_width: 3840,
            max_height: 2160,
            auto_ack_frames: true,
            monitor_placement: None,
        };

        let server = tokio::spawn(async move {
            let mut rd = Framed::new(s_rd);
            let mut wr = Framed::new(s_wr);

            let hello: ClientMsg = rd.read_msg().await.unwrap();
            match hello {
                ClientMsg::Hello { version, caps, .. } => {
                    assert_eq!(version, PROTOCOL_VERSION);
                    assert_eq!(caps.codecs, vec![Codec::Av1, Codec::H265, Codec::H264]);
                    assert_eq!(caps.chroma, vec![ChromaMode::Single420]);
                }
                other => panic!("expected Hello, got {other:?}"),
            }

            wr.write_msg(&ServerMsg::HelloAck {
                version: PROTOCOL_VERSION,
                session: SessionInfo {
                    headless: true,
                    output: "HEADLESS-1".into(),
                },
                outputs: vec![OutputInfo {
                    name: "HEADLESS-1".into(),
                    width: 1920,
                    height: 1080,
                    scale_milli: 1000,
                }],
                features: vec![FEATURE_LOCK_STATE.into()],
            })
            .await
            .unwrap();
            wr.write_msg(&ServerMsg::Ping { t: 99 }).await.unwrap();
            let pong: ClientMsg = rd.read_msg().await.unwrap();
            assert_eq!(pong, ClientMsg::Pong { t: 99 });

            wr.write_msg(&ServerMsg::StreamConfig {
                codec: Codec::H264,
                chroma: ChromaMode::Single420,
                pipeline: Some(VideoPipeline::Gpu),
                width: 1920,
                height: 1080,
                scale_milli: 1000,
                extradata: vec![],
                aux_extradata: None,
                view_width: 1920,
                view_height: 1080,
                fps_cap: 60,
            })
            .await
            .unwrap();

            let resize: ClientMsg = rd.read_msg().await.unwrap();
            assert_eq!(
                resize,
                ClientMsg::Resize {
                    width: 1280,
                    height: 800,
                    scale: 1.5,
                }
            );

            let nal = vec![0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1e];
            wr.write_msg_with_payloads(
                &ServerMsg::VideoFrame {
                    frame_id: 7,
                    pts_us: 123_456,
                    keyframe: true,
                    damage: vec![],
                    data_len: nal.len() as u32,
                    aux_len: 0,
                },
                &[&nal],
            )
            .await
            .unwrap();

            let ack: ClientMsg = rd.read_msg().await.unwrap();
            assert!(matches!(ack, ClientMsg::FrameAck { frame_id: 7, .. }));

            let bye: ClientMsg = rd.read_msg().await.unwrap();
            assert_eq!(bye, ClientMsg::Bye);
        });

        let client = tokio::spawn(async move {
            run_protocol(c_rd, c_wr, cfg, cmd_rx, &ev_tx).await.unwrap();
        });

        assert!(matches!(
            ev_rx.recv().await.unwrap(),
            SessionEvent::Connected { headless: true, .. }
        ));
        assert!(matches!(
            ev_rx.recv().await.unwrap(),
            SessionEvent::StreamConfig {
                width: 1920,
                height: 1080,
                ..
            }
        ));
        match ev_rx.recv().await.unwrap() {
            SessionEvent::VideoFrame {
                frame_id: 7,
                keyframe: true,
                data,
                ..
            } => assert_eq!(&data[..], &[0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1e]),
            other => panic!("expected VideoFrame, got {other:?}"),
        }

        cmd_tx.send(SessionCommand::Disconnect).unwrap();
        client.await.unwrap();
        server.await.unwrap();
    }

    #[test]
    fn pcm_frame_aligner_preserves_4byte_stereo_boundaries() {
        let mut aligner = PcmFrameAligner::default();
        assert_eq!(aligner.push(&[1, 2]), None);
        assert_eq!(aligner.push(&[3]), None);
        assert_eq!(
            aligner.push(&[4, 5, 6, 7, 8, 9]).as_deref(),
            Some(&[1u8, 2, 3, 4, 5, 6, 7, 8][..])
        );
        assert_eq!(
            aligner.push(&[10, 11, 12]).as_deref(),
            Some(&[9u8, 10, 11, 12][..])
        );
    }

    #[test]
    fn coalesces_queued_pointer_motion_without_reordering_click() {
        let (cmd_tx, mut cmd_rx) = unbounded_channel();
        let (out_tx, mut out_rx) = unbounded_channel();
        let (ev_tx, _ev_rx) = unbounded_channel();
        let mut pending_cmd = None;
        let mut clipboard = TextClipboardEngine::default();
        let mut audio_task = None;

        cmd_tx.send(SessionCommand::PointerMotion { x: 10.0, y: 20.0 }).unwrap();
        cmd_tx.send(SessionCommand::PointerMotion { x: 30.0, y: 40.0 }).unwrap();
        cmd_tx.send(SessionCommand::PointerMotion { x: 50.0, y: 60.0 }).unwrap();
        cmd_tx.send(SessionCommand::PointerButton { button: 0x110, pressed: true }).unwrap();

        let first = cmd_rx.try_recv().unwrap();
        assert!(!handle_session_command(
            first,
            &mut cmd_rx,
            &mut pending_cmd,
            false,
            &out_tx,
            &mut clipboard,
            &mut audio_task,
            &None,
            &ev_tx,
            &None,
        ));

        // Only the final motion (50, 60) was sent, and the click was stashed in pending_cmd.
        let (sent_msg, _) = out_rx.try_recv().unwrap();
        assert_eq!(sent_msg, ClientMsg::PointerMotion { x: 50.0, y: 60.0 });
        assert!(out_rx.try_recv().is_err());

        let click = pending_cmd.take().expect("click must be preserved in pending_cmd");
        assert!(!handle_session_command(
            click,
            &mut cmd_rx,
            &mut pending_cmd,
            false,
            &out_tx,
            &mut clipboard,
            &mut audio_task,
            &None,
            &ev_tx,
            &None,
        ));
        let (click_msg, _) = out_rx.try_recv().unwrap();
        assert_eq!(
            click_msg,
            ClientMsg::PointerButton {
                button: 0x110,
                pressed: true,
            }
        );
    }
}
