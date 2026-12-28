//! Gliff client protocol session loop reusing `gliff_proto` and `gliff_transport::Framed`.

use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use anyhow::{bail, Result};
use bytes::{Bytes, BytesMut};
use gliff_proto::frame::{HEADER_LEN, MAX_FRAME_BODY, MAX_PAYLOAD};
use gliff_proto::{
    is_incompatible, version_mismatch, Axis, ChromaMode, ClientCaps, ClientMsg, ClipboardMsg,
    Codec, ServerMsg, VideoPipeline, ERROR_ENDED_BY_HOST, FEATURE_LOCK_STATE, PROTOCOL_VERSION,
};
use gliff_transport::Framed;
use tokio::io::{AsyncRead, AsyncWrite};
use tokio::sync::mpsc::{unbounded_channel, Sender, UnboundedReceiver, UnboundedSender};

use crate::clipboard::{ClipboardPayload, TextClipboardEngine};
use crate::transport::{
    self, HyprAction, MonitorPlacement, MonitorSide, SshAudioSpawner, TransportConfig,
    TransportReader, TransportWriter,
};

const MAX_DECODE_SIDE: u32 = 4096;
const MAX_CURSOR_SIDE: u32 = 1024;
const MAX_CLIPBOARD_CHUNK: usize = gliff_proto::clipboard::CHUNK;
/// 48 kHz * 2 channels * 2 bytes/sample = 192,000 B/s; 20 ms = 3,840 bytes (4-byte stereo frame aligned).
const AUDIO_FRAME_BYTES: usize = 4;
const AUDIO_READ_BUF_BYTES: usize = 3840;
/// Stop forwarding silent PCM chunks to JNI after 300 ms (57,600 B at 48 kHz stereo s16le)
/// of silence so `AudioTrack` drains cleanly with zero pop and drops to 0 Hz wakeups while quiet.
const AUDIO_SILENCE_HANGOVER_BYTES: usize = AUDIO_READ_BUF_BYTES * 15;
/// Samples with |pcm| <= 2 (~-84 dBFS) are treated as silence to ignore PipeWire dither noise.
const AUDIO_SILENCE_THRESHOLD: i16 = 2;
/// Flush outbound framed writes once a coalesced batch reaches 16 KiB or 32 queued messages so a
/// clipboard burst never delays an upcoming `FrameAck`.
const WRITER_BATCH_MAX_BYTES: usize = 16 * 1024;
const WRITER_BATCH_MAX_MSGS: usize = 32;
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
    /// When true, advertise `ChromaMode::Dual420` (AVC444 full-chroma text clarity) ahead of
    /// `Single420` so `gliff-server` can send main + auxiliary 4:2:0 streams for GPU 4:4:4 decode.
    pub prefer_444: bool,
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
    ClipboardImage {
        mime: String,
        data: Bytes,
    },
    ClipboardFile {
        name: String,
        local_path: String,
    },
    FetchRemoteClipboardFile {
        serial: u32,
        index: u32,
        dest_path: String,
    },
    SetAudioEnabled(bool),
    SetMicEnabled(bool),
    MicPcm(Bytes),
    RunHyprAction(HyprAction),
    Disconnect,
}

/// Events emitted by the Rust session to Kotlin/UI (or CLI harness).
#[derive(Debug, Clone)]
pub enum SessionEvent {
    Connecting,
    HostKeyFingerprint(String),
    HostMacAddress(String),
    Connected {
        output_name: String,
        headless: bool,
        server_pipeline: String,
    },
    StreamConfig {
        codec: Codec,
        chroma: ChromaMode,
        width: u32,
        height: u32,
        view_width: u32,
        view_height: u32,
        scale_milli: u32,
        fps_cap: u32,
        extradata: Vec<u8>,
        aux_extradata: Vec<u8>,
    },
    VideoFrame {
        frame_id: u64,
        pts_us: u64,
        keyframe: bool,
        data: Bytes,
        aux_data: Bytes,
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
    ClipboardImage {
        mime: String,
        data: Bytes,
    },
    ClipboardFilesOffered {
        serial: u32,
        names: Vec<String>,
        sizes: Vec<u64>,
    },
    ClipboardFileSaved {
        name: String,
        dest_path: String,
        size: u64,
    },
    /// 48 kHz 16-bit little-endian stereo PCM chunk (length is always a multiple of 4 bytes).
    AudioPcm(Bytes),
    Stats {
        fps: f32,
        mbit: f32,
        rtt_ms: f32,
    },
    ActionFeedback {
        message: String,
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
    run_session_with_audio(cfg, cmd_rx, None, None, None, event_tx, None).await;
}

fn should_probe_host_monitor(cfg: &SessionConfig) -> bool {
    if cfg.initial_width != 0 || cfg.initial_height != 0 {
        return false;
    }
    // Mirror mode (`--output auto`) already reports the host's native physical mode in
    // `StreamConfig`, so only probe `hyprctl monitors` when launching a `--headless` session
    // with an unspecified (`0x0`) initial resolution.
    match &cfg.transport {
        TransportConfig::Ssh { remote_command, .. } => {
            remote_command.split_whitespace().any(|tok| tok == "--headless")
        }
        TransportConfig::Tcp { .. } => false,
    }
}

pub async fn run_session_with_audio(
    cfg: SessionConfig,
    cmd_rx: UnboundedReceiver<SessionCommand>,
    fast_ack_rx: Option<UnboundedReceiver<(u64, u64)>>,
    fast_ack_tx: Option<UnboundedSender<(u64, u64)>>,
    pending_video: Option<Arc<AtomicUsize>>,
    event_tx: UnboundedSender<SessionEvent>,
    audio_tx: Option<Sender<Bytes>>,
) {
    let _ = event_tx.send(SessionEvent::Connecting);
    let probe_monitor = should_probe_host_monitor(&cfg);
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
    let native_monitor = connected.host_monitor;
    if probe_monitor && cfg.initial_width == 0 && cfg.initial_height == 0 {
        if let Some(host_mode) = native_monitor {
            cfg.initial_width = host_mode.width;
            cfg.initial_height = host_mode.height;
            cfg.initial_scale = host_mode.scale;
        }
    }

    let proto_res = match connected.reader {
        TransportReader::Ssh(mut read_half) => {
            run_protocol_with_audio_and_native(
                read_half.make_reader(),
                connected.writer,
                cfg,
                cmd_rx,
                fast_ack_rx,
                fast_ack_tx,
                pending_video,
                &event_tx,
                connected.audio_spawner,
                audio_tx,
                native_monitor,
            )
            .await
        }
        TransportReader::Stream(rd) => {
            run_protocol_with_audio_and_native(
                rd,
                connected.writer,
                cfg,
                cmd_rx,
                fast_ack_rx,
                fast_ack_tx,
                pending_video,
                &event_tx,
                connected.audio_spawner,
                audio_tx,
                native_monitor,
            )
            .await
        }
    };

    if let Err(e) = proto_res {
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
    run_protocol_with_audio(
        rd,
        TransportWriter::Stream(Box::new(wr)),
        cfg,
        cmd_rx,
        None,
        None,
        None,
        event_tx,
        None,
        None,
    )
    .await
}

/// Encode a single gliff wire frame (`[body_len: u32le][payload_len: u32le][cbor][payload]`)
/// directly into a contiguous `BytesMut` so SSH/TCP sends it in one packet with zero vectored split.
fn encode_client_frame(
    batch: &mut BytesMut,
    body_scratch: &mut Vec<u8>,
    msg: &ClientMsg,
    payload: &[u8],
) -> Result<()> {
    body_scratch.clear();
    minicbor::encode(msg, &mut *body_scratch)?;
    anyhow::ensure!(
        body_scratch.len() <= MAX_FRAME_BODY,
        "client frame body {} exceeds limit",
        body_scratch.len()
    );
    anyhow::ensure!(
        payload.len() <= MAX_PAYLOAD as usize,
        "client frame payload {} exceeds limit",
        payload.len()
    );
    let body_len = body_scratch.len() as u32;
    let payload_len = payload.len() as u32;
    batch.reserve(HEADER_LEN + body_scratch.len() + payload.len());
    batch.extend_from_slice(&body_len.to_le_bytes());
    batch.extend_from_slice(&payload_len.to_le_bytes());
    batch.extend_from_slice(body_scratch);
    if !payload.is_empty() {
        batch.extend_from_slice(payload);
    }
    Ok(())
}

/// Coalesced outbound writer loop. Encodes each `FrameAck` and control/input message into a single
/// contiguous `Bytes` batch (draining immediately-ready items, keeping only the latest cumulative
/// `FrameAck` when backlogged, and coalescing consecutive `PointerMotion` without reordering clicks)
/// so `russh` emits one AES-GCM `SSH_MSG_CHANNEL_DATA` packet instead of splitting header + body.
async fn run_writer_loop(
    mut writer: TransportWriter,
    mut fast_ack_rx: Option<UnboundedReceiver<(u64, u64)>>,
    mut out_rx: UnboundedReceiver<(ClientMsg, Bytes)>,
) -> Result<()> {
    let mut batch = BytesMut::with_capacity(4096);
    let mut body_scratch = Vec::with_capacity(128);
    let mut pending_out: Option<(ClientMsg, Bytes)> = None;

    loop {
        let mut latest_ack: Option<(u64, u64)> = None;
        let mut first_out: Option<(ClientMsg, Bytes)> = None;

        // If a prior batch paused on a non-motion message or size cap, service any ready ack first
        // and continue immediately without blocking.
        if let Some(ref mut ack_rx) = fast_ack_rx {
            while let Ok(ack) = ack_rx.try_recv() {
                latest_ack = Some(ack);
            }
        }
        if let Some(stashed) = pending_out.take() {
            first_out = Some(stashed);
        }

        if latest_ack.is_none() && first_out.is_none() {
            if let Some(ref mut ack_rx) = fast_ack_rx {
                tokio::select! {
                    biased;
                    ack = ack_rx.recv() => {
                        match ack {
                            Some(a) => latest_ack = Some(a),
                            None => fast_ack_rx = None,
                        }
                    }
                    item = out_rx.recv() => {
                        match item {
                            Some(it) => first_out = Some(it),
                            None => break,
                        }
                    }
                }
            } else {
                match out_rx.recv().await {
                    Some(it) => first_out = Some(it),
                    None => break,
                }
            }
            if let Some(ref mut ack_rx) = fast_ack_rx {
                while let Ok(ack) = ack_rx.try_recv() {
                    latest_ack = Some(ack);
                }
            }
        }

        batch.clear();
        let mut encoded_count = 0usize;

        if let Some((frame_id, decoded_at_ms)) = latest_ack {
            encode_client_frame(
                &mut batch,
                &mut body_scratch,
                &ClientMsg::FrameAck {
                    frame_id,
                    decoded_at_ms,
                },
                &[],
            )?;
            encoded_count += 1;
        }

        let mut next_out = first_out.or_else(|| out_rx.try_recv().ok());
        while let Some((msg, payload)) = next_out.take() {
            let msg = if let ClientMsg::PointerMotion { mut x, mut y } = msg {
                loop {
                    match out_rx.try_recv() {
                        Ok((ClientMsg::PointerMotion { x: nx, y: ny }, _)) => {
                            x = nx;
                            y = ny;
                        }
                        Ok(other) => {
                            pending_out = Some(other);
                            break;
                        }
                        Err(_) => break,
                    }
                }
                ClientMsg::PointerMotion { x, y }
            } else {
                msg
            };

            let frame_est = HEADER_LEN + 64 + payload.len();
            if encoded_count > 0
                && (encoded_count >= WRITER_BATCH_MAX_MSGS
                    || batch.len() + frame_est > WRITER_BATCH_MAX_BYTES)
            {
                if pending_out.is_some() {
                    // `msg` is a tiny coalesced PointerMotion preceding `pending_out`; encode it
                    // now so the stashed non-motion item preserves exact ordering on next flush.
                    encode_client_frame(&mut batch, &mut body_scratch, &msg, &payload)?;
                } else {
                    pending_out = Some((msg, payload));
                }
                break;
            }

            encode_client_frame(&mut batch, &mut body_scratch, &msg, &payload)?;
            encoded_count += 1;

            if encoded_count >= WRITER_BATCH_MAX_MSGS || batch.len() >= WRITER_BATCH_MAX_BYTES {
                break;
            }
            next_out = pending_out.take().or_else(|| out_rx.try_recv().ok());
        }

        if !batch.is_empty() {
            writer.write_bytes(batch.split().freeze()).await?;
        }
    }
    Ok(())
}

/// When `gliff-server` downscales a stream and echoes `view == stream` (which happens on
/// initial `StreamConfig` before a ladder reconfig), recover the real physical monitor size so
/// the client UI accurately shows e.g. `3072×1728 (80%)` instead of hiding the downscale.
fn effective_view_dims(
    stream_w: u32,
    stream_h: u32,
    view_w: u32,
    view_h: u32,
    native_monitor: Option<transport::HostMonitorMode>,
    headless: bool,
) -> (u32, u32) {
    if view_w > stream_w || view_h > stream_h {
        return (view_w, view_h);
    }
    if !headless {
        if let Some(m) = native_monitor {
            if m.width > stream_w && m.height > stream_h && stream_h > 0 && m.height > 0 {
                let s_aspect = stream_w as f64 / stream_h as f64;
                let m_aspect = m.width as f64 / m.height as f64;
                if (s_aspect - m_aspect).abs() / m_aspect < 0.02 {
                    return (m.width, m.height);
                }
            }
        }
    }
    (view_w, view_h)
}

#[allow(clippy::too_many_arguments)]
async fn run_protocol_with_audio<R>(
    rd: R,
    writer: TransportWriter,
    cfg: SessionConfig,
    cmd_rx: UnboundedReceiver<SessionCommand>,
    fast_ack_rx: Option<UnboundedReceiver<(u64, u64)>>,
    fast_ack_tx: Option<UnboundedSender<(u64, u64)>>,
    pending_video: Option<Arc<AtomicUsize>>,
    event_tx: &UnboundedSender<SessionEvent>,
    audio_spawner: Option<SshAudioSpawner>,
    audio_tx: Option<Sender<Bytes>>,
) -> Result<()>
where
    R: AsyncRead + Unpin + Send,
{
    run_protocol_with_audio_and_native(
        rd,
        writer,
        cfg,
        cmd_rx,
        fast_ack_rx,
        fast_ack_tx,
        pending_video,
        event_tx,
        audio_spawner,
        audio_tx,
        None,
    )
    .await
}

#[allow(clippy::too_many_arguments)]
async fn run_protocol_with_audio_and_native<R>(
    rd: R,
    mut writer: TransportWriter,
    cfg: SessionConfig,
    mut cmd_rx: UnboundedReceiver<SessionCommand>,
    fast_ack_rx: Option<UnboundedReceiver<(u64, u64)>>,
    fast_ack_tx: Option<UnboundedSender<(u64, u64)>>,
    pending_video: Option<Arc<AtomicUsize>>,
    event_tx: &UnboundedSender<SessionEvent>,
    audio_spawner: Option<SshAudioSpawner>,
    audio_tx: Option<Sender<Bytes>>,
    native_monitor: Option<transport::HostMonitorMode>,
) -> Result<()>
where
    R: AsyncRead + Unpin + Send,
{
    let mut reader = Framed::new(rd);
    let mut hs_buf = BytesMut::with_capacity(256);
    let mut hs_scratch = Vec::with_capacity(128);

    // Advertise AV1, H.265, and H.264. When `prefer_444` is enabled (GPU supports
    // `GL_EXT_YUV_target`), prefer `Dual420` (AVC444) for razor-sharp text with `Single420` fallback.
    let chroma_caps = if cfg.prefer_444 {
        vec![ChromaMode::Dual420, ChromaMode::Single420]
    } else {
        vec![ChromaMode::Single420]
    };
    let caps = ClientCaps {
        codecs: vec![Codec::Av1, Codec::H265, Codec::H264],
        max_width: cfg.max_width.clamp(64, MAX_DECODE_SIDE),
        max_height: cfg.max_height.clamp(64, MAX_DECODE_SIDE),
        chroma: chroma_caps,
        features: vec![FEATURE_LOCK_STATE.to_string()],
    };

    encode_client_frame(
        &mut hs_buf,
        &mut hs_scratch,
        &ClientMsg::Hello {
            version: PROTOCOL_VERSION,
            // Empty keymap instructs gliff-server to use its default US XKB keymap.
            keymap: String::new(),
            caps,
        },
        &[],
    )?;
    writer.write_bytes(hs_buf.split().freeze()).await?;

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
                encode_client_frame(&mut hs_buf, &mut hs_scratch, &ClientMsg::Pong { t }, &[])?;
                writer.write_bytes(hs_buf.split().freeze()).await?;
            }
            ServerMsg::StreamConfig {
                codec,
                chroma,
                pipeline,
                width,
                height,
                scale_milli,
                extradata,
                aux_extradata,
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
                let (eff_view_w, eff_view_h) =
                    effective_view_dims(width, height, view_width, view_height, native_monitor, headless);
                let _ = event_tx.send(SessionEvent::StreamConfig {
                    codec,
                    chroma,
                    width,
                    height,
                    view_width: eff_view_w,
                    view_height: eff_view_h,
                    scale_milli,
                    fps_cap,
                    extradata,
                    aux_extradata: aux_extradata.unwrap_or_default(),
                });
                tracing::info!(
                    ?codec,
                    width,
                    height,
                    view_width = eff_view_w,
                    view_height = eff_view_h,
                    scale_milli,
                    fps_cap,
                    ?chroma,
                    headless,
                    "gliff session connected"
                );
                break (eff_view_w, eff_view_h, scale_milli, fps_cap);
            }
            ServerMsg::Error { code, message, .. } => {
                return Err(server_error(code, message));
            }
            other => {
                tracing::debug!(?other, "ignoring message before StreamConfig");
            }
        }
    };

    // Dedicated writer task with a biased fast lane for `FrameAck` and single-packet frame
    // batching so acknowledgments and input leave without header/body splitting or pointer lag.
    let (out_tx, out_rx) = unbounded_channel::<(ClientMsg, Bytes)>();
    let mut writer_task = tokio::spawn(run_writer_loop(writer, fast_ack_rx, out_rx));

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
        if let Some(spawner) = audio_spawner.clone() {
            let placement = cfg.monitor_placement.clone().unwrap_or(MonitorPlacement {
                side: MonitorSide::Above,
                anchor_output: None,
            });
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
    let mut mic_tx: Option<Sender<Bytes>> = None;
    let mut mic_task: Option<tokio::task::JoinHandle<()>> = None;
    if let Some(spawner) = audio_spawner.clone() {
        let ev = event_tx.clone();
        tokio::spawn(async move {
            if let Some(mac) = spawner.probe_host_mac_address().await {
                let _ = ev.send(SessionEvent::HostMacAddress(mac));
            }
        });
    }
    let mut ping_interval = tokio::time::interval(Duration::from_secs(2));
    ping_interval.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    // Consume immediate first tick so first ping fires after 2s.
    ping_interval.tick().await;
    let mut next_ping_id: u64 = 1;
    let mut inflight_ping: Option<(u64, Instant)> = None;
    let mut last_rtt_ms: f32 = 0.0;
    // Enable Hyprland software-composited cursor concurrently for Mirror mode, or turn off the
    // internal laptop screen DPMS when the lid is closed during a Headless session.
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
    let mut internal_dpms_guard: Option<transport::SoftwareCursorGuard> = None;
    let mut pending_dpms_guard_rx: Option<
        tokio::sync::oneshot::Receiver<Option<transport::SoftwareCursorGuard>>,
    > = if headless {
        audio_spawner.clone().map(|spawner| {
            let (tx, rx) = tokio::sync::oneshot::channel();
            tokio::spawn(async move {
                let guard = spawner.suppress_internal_display_when_lid_closed().await;
                if let Err(Some(g)) = tx.send(guard) {
                    // Session already ended before the guard arrived; restore DPMS immediately.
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
        if let Some(ref mut rx) = pending_dpms_guard_rx {
            if let Ok(maybe_guard) = rx.try_recv() {
                if let Some(guard) = maybe_guard {
                    internal_dpms_guard = Some(guard);
                }
                pending_dpms_guard_rx = None;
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
                &mut mic_tx,
                &mut mic_task,
                &audio_spawner,
                event_tx,
                &audio_tx,
            ) {
                break;
            }
            continue;
        }

        tokio::select! {
            _ = ping_interval.tick() => {
                let id = next_ping_id;
                next_ping_id = next_ping_id.wrapping_add(1);
                inflight_ping = Some((id, Instant::now()));
                let _ = out_tx.send((ClientMsg::Ping { t: id }, Bytes::new()));
            }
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
                        let aux_data = if aux_len > 0 {
                            reader.read_payload(aux_len).await?
                        } else {
                            Bytes::new()
                        };
                        bytes_since += u64::from(data_len) + u64::from(aux_len);
                        frames_since += 1;

                        let drop_stale = !keyframe
                            && pending_video
                                .as_ref()
                                .is_some_and(|c| c.load(Ordering::Acquire) >= MAX_QUEUED_VIDEO_FRAMES);
                        if drop_stale {
                            // Keep latency bounded and gliff-server's credit window moving via the
                            // fast ack lane so dropped-frame acks don't queue behind clipboard/input.
                            let ts = now_ms();
                            if let Some(ref tx) = fast_ack_tx {
                                let _ = tx.send((frame_id, ts));
                            } else {
                                let _ = out_tx.send((
                                    ClientMsg::FrameAck {
                                        frame_id,
                                        decoded_at_ms: ts,
                                    },
                                    Bytes::new(),
                                ));
                            }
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
                                    aux_data,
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
                        chroma,
                        width,
                        height,
                        scale_milli,
                        extradata,
                        aux_extradata,
                        view_width,
                        view_height,
                        fps_cap,
                        ..
                    } => {
                        if !matches!(codec, Codec::H264 | Codec::H265 | Codec::Av1) {
                            bail!("server switched to unsupported codec {codec:?}");
                        }
                        validate_dimensions(width, height)?;
                        let (eff_view_w, eff_view_h) = effective_view_dims(
                            width,
                            height,
                            view_width,
                            view_height,
                            native_monitor,
                            headless,
                        );
                        let _ = event_tx.send(SessionEvent::StreamConfig {
                            codec,
                            chroma,
                            width,
                            height,
                            view_width: eff_view_w,
                            view_height: eff_view_h,
                            scale_milli,
                            fps_cap,
                            extradata,
                            aux_extradata: aux_extradata.unwrap_or_default(),
                        });
                        if headless {
                            if let Some(spawner) = audio_spawner.clone() {
                                let placement =
                                    cfg.monitor_placement.clone().unwrap_or(MonitorPlacement {
                                        side: MonitorSide::Above,
                                        anchor_output: None,
                                    });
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
                    ServerMsg::Pong { t, .. } => {
                        if let Some((sent_t, sent_at)) = inflight_ping {
                            if sent_t == t {
                                last_rtt_ms = sent_at.elapsed().as_secs_f32() * 1000.0;
                                inflight_ping = None;
                            }
                        }
                    }
                    ServerMsg::HelloAck { .. } => {}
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
                            let (replies, maybe_payload) = clipboard.on_server_msg(clip_msg, payload);
                            for (reply, bytes) in replies {
                                let _ = out_tx.send((ClientMsg::from(reply), bytes));
                            }
                            match maybe_payload {
                                Some(ClipboardPayload::Text(text)) => {
                                    let _ = event_tx.send(SessionEvent::ClipboardText(text));
                                }
                                Some(ClipboardPayload::Image { mime, data }) => {
                                    let _ = event_tx.send(SessionEvent::ClipboardImage { mime, data });
                                }
                                Some(ClipboardPayload::FilesOffered { serial, files }) => {
                                    let (names, sizes): (Vec<String>, Vec<u64>) = files.into_iter().unzip();
                                    let _ = event_tx.send(SessionEvent::ClipboardFilesOffered {
                                        serial,
                                        names,
                                        sizes,
                                    });
                                }
                                Some(ClipboardPayload::FileSaved {
                                    name,
                                    dest_path,
                                    size,
                                }) => {
                                    let _ = event_tx.send(SessionEvent::ClipboardFileSaved {
                                        name,
                                        dest_path,
                                        size,
                                    });
                                }
                                None => {}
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
                            &mut mic_tx,
                            &mut mic_task,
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
                    Ok(Err(e)) => return Err(e),
                    Err(e) => return Err(e.into()),
                }
            }
        }

        let elapsed = last_stats.elapsed().as_secs_f32();
        if elapsed >= 1.0 {
            let _ = event_tx.send(SessionEvent::Stats {
                fps: frames_since as f32 / elapsed,
                mbit: (bytes_since as f32 * 8.0) / 1_000_000.0 / elapsed,
                rtt_ms: last_rtt_ms,
            });
            frames_since = 0;
            bytes_since = 0;
            last_stats = Instant::now();
        }
    }

    if let Some(task) = audio_task.take() {
        task.abort();
    }
    mic_tx.take();
    if let Some(task) = mic_task.take() {
        let _ = tokio::time::timeout(Duration::from_millis(250), task).await;
    }
    if let Some(guard) = software_cursor_guard.take() {
        guard.close().await;
    } else if let Some(mut rx) = pending_cursor_guard_rx.take() {
        if let Ok(Some(guard)) = rx.try_recv() {
            guard.close().await;
        }
    }
    if let Some(guard) = internal_dpms_guard.take() {
        guard.close().await;
    } else if let Some(mut rx) = pending_dpms_guard_rx.take() {
        if let Ok(Some(guard)) = rx.try_recv() {
            guard.close().await;
        }
    }
    let _ = out_tx.send((ClientMsg::Bye, Bytes::new()));
    drop(fast_ack_tx);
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
    mic_tx: &mut Option<Sender<Bytes>>,
    mic_task: &mut Option<tokio::task::JoinHandle<()>>,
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
        SessionCommand::ClipboardImage { mime, data } => {
            for (msg, bytes) in clipboard.set_local_image(mime, data) {
                let _ = out_tx.send((ClientMsg::from(msg), bytes));
            }
            false
        }
        SessionCommand::ClipboardFile { name, local_path } => {
            for (msg, bytes) in clipboard.set_local_file(name, std::path::PathBuf::from(local_path)) {
                let _ = out_tx.send((ClientMsg::from(msg), bytes));
            }
            false
        }
        SessionCommand::FetchRemoteClipboardFile {
            serial,
            index,
            dest_path,
        } => {
            for (msg, bytes) in
                clipboard.request_remote_file(serial, index, std::path::PathBuf::from(dest_path))
            {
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
        SessionCommand::SetMicEnabled(enabled) => {
            mic_tx.take();
            if let Some(task) = mic_task.take() {
                task.abort();
            }
            if enabled {
                if let Some(spawner) = audio_spawner.clone() {
                    let (tx, rx) = tokio::sync::mpsc::channel(8);
                    *mic_tx = Some(tx);
                    let ev = event_tx.clone();
                    *mic_task = Some(tokio::spawn(async move {
                        run_mic_stream(spawner, rx, ev).await;
                    }));
                }
            }
            false
        }
        SessionCommand::MicPcm(pcm) => {
            if let Some(ref tx) = mic_tx {
                let _ = tx.try_send(pcm);
            }
            false
        }
        SessionCommand::RunHyprAction(action) => {
            if let Some(spawner) = audio_spawner.clone() {
                let ev = event_tx.clone();
                tokio::spawn(async move {
                    match spawner.run_hypr_action(&action).await {
                        Ok(msg) => {
                            let _ = ev.send(SessionEvent::ActionFeedback { message: msg });
                        }
                        Err(err) => {
                            let _ = ev.send(SessionEvent::ActionFeedback {
                                message: format!("Action failed: {err:#}"),
                            });
                        }
                    }
                });
            }
            false
        }
        SessionCommand::Disconnect => true,
    }
}

/// Keeps arbitrary byte chunks aligned to 4-byte stereo s16le PCM frames so channel
/// order and sample byte boundaries are never corrupted across SSH read splits.
/// Reuses a single `BytesMut` staging buffer to avoid per-chunk `Vec` allocations when the
/// consumer drains ahead of the next chunk.
pub struct PcmFrameAligner {
    rem: [u8; AUDIO_FRAME_BYTES],
    rem_len: usize,
    buf: BytesMut,
}

impl Default for PcmFrameAligner {
    fn default() -> Self {
        Self {
            rem: [0u8; AUDIO_FRAME_BYTES],
            rem_len: 0,
            buf: BytesMut::with_capacity(AUDIO_READ_BUF_BYTES * 2),
        }
    }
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

        self.buf.reserve(emit_len);
        if self.rem_len > 0 {
            self.buf.extend_from_slice(&self.rem[..self.rem_len]);
        }
        let take_from_input = emit_len - self.rem_len;
        self.buf.extend_from_slice(&input[..take_from_input]);

        let leftover = input.len() - take_from_input;
        if leftover > 0 {
            self.rem[..leftover].copy_from_slice(&input[take_from_input..]);
        }
        self.rem_len = leftover;
        Some(self.buf.split_to(emit_len).freeze())
    }
}

/// Fast silence detector for 16-bit little-endian stereo PCM (|sample| <= 2, ~-84 dBFS).
pub fn is_silent_pcm_s16le(pcm: &[u8]) -> bool {
    let mut words = pcm.chunks_exact(8);
    if words.all(|w| u64::from_ne_bytes(w.try_into().unwrap()) == 0) {
        let rem = words.remainder();
        if rem.iter().all(|&b| b == 0) {
            return true;
        }
    }
    pcm.chunks_exact(2)
        .all(|pair| i16::from_le_bytes([pair[0], pair[1]]).unsigned_abs() <= AUDIO_SILENCE_THRESHOLD as u16)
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
    let mut silent_bytes: usize = 0;
    loop {
        match stream.read(&mut buf).await {
            Ok(0) => {
                tracing::info!("SSH desktop audio capture ended");
                break;
            }
            Ok(n) => {
                if let Some(chunk) = aligner.push(&buf[..n]) {
                    if is_silent_pcm_s16le(&chunk) {
                        silent_bytes = silent_bytes.saturating_add(chunk.len());
                        if silent_bytes > AUDIO_SILENCE_HANGOVER_BYTES {
                            // Suppress sustained silence after 300 ms hangover so JNI & AudioTrack sleep.
                            continue;
                        }
                    } else {
                        silent_bytes = 0;
                    }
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

async fn run_mic_stream(
    spawner: SshAudioSpawner,
    mut rx: tokio::sync::mpsc::Receiver<Bytes>,
    event_tx: UnboundedSender<SessionEvent>,
) {
    use tokio::io::AsyncWriteExt;

    let mut stream = match spawner.open_mic_stream().await {
        Ok(s) => {
            tracing::info!("SSH headset mic uplink started (48kHz s16le mono -> Gliff Space Mic)");
            let _ = event_tx.send(SessionEvent::ActionFeedback {
                message: "Mic active (Gliff Space Mic)".into(),
            });
            s
        }
        Err(e) => {
            tracing::warn!(error = %format!("{e:#}"), "SSH mic uplink unavailable");
            let _ = event_tx.send(SessionEvent::ActionFeedback {
                message: "Remote Gliff Space Mic unavailable".into(),
            });
            return;
        }
    };

    while let Some(pcm) = rx.recv().await {
        if pcm.is_empty() {
            continue;
        }
        if let Err(e) = stream.write_all(&pcm).await {
            tracing::warn!(error = %e, "SSH mic write error");
            break;
        }
    }
    let _ = tokio::time::timeout(Duration::from_millis(200), stream.shutdown()).await;
    tracing::info!("SSH headset mic uplink ended");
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
            prefer_444: false,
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
        let mut mic_tx = None;
        let mut mic_task = None;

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
            &mut mic_tx,
            &mut mic_task,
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
            &mut mic_tx,
            &mut mic_task,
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

    #[tokio::test]
    async fn writer_batches_header_body_and_coalesces_acks_and_motion_in_single_write() {
        use std::io;
        use std::pin::Pin;
        use std::sync::{Arc, Mutex};
        use std::task::{Context, Poll};

        struct RecordingWriter {
            writes: Arc<Mutex<Vec<Vec<u8>>>>,
        }
        impl AsyncWrite for RecordingWriter {
            fn poll_write(
                self: Pin<&mut Self>,
                _cx: &mut Context<'_>,
                buf: &[u8],
            ) -> Poll<io::Result<usize>> {
                self.writes.lock().unwrap().push(buf.to_vec());
                Poll::Ready(Ok(buf.len()))
            }
            fn poll_flush(self: Pin<&mut Self>, _cx: &mut Context<'_>) -> Poll<io::Result<()>> {
                Poll::Ready(Ok(()))
            }
            fn poll_shutdown(self: Pin<&mut Self>, _cx: &mut Context<'_>) -> Poll<io::Result<()>> {
                Poll::Ready(Ok(()))
            }
        }

        let writes = Arc::new(Mutex::new(Vec::new()));
        let rec = RecordingWriter {
            writes: Arc::clone(&writes),
        };
        let (ack_tx, ack_rx) = unbounded_channel();
        let (out_tx, out_rx) = unbounded_channel();

        // Queue 3 cumulative acks, 3 pointer moves, then a click before polling the writer.
        ack_tx.send((1, 100)).unwrap();
        ack_tx.send((2, 101)).unwrap();
        ack_tx.send((3, 102)).unwrap();
        out_tx.send((ClientMsg::PointerMotion { x: 1.0, y: 2.0 }, Bytes::new())).unwrap();
        out_tx.send((ClientMsg::PointerMotion { x: 3.0, y: 4.0 }, Bytes::new())).unwrap();
        out_tx.send((ClientMsg::PointerMotion { x: 5.0, y: 6.0 }, Bytes::new())).unwrap();
        out_tx
            .send((
                ClientMsg::PointerButton {
                    button: 0x110,
                    pressed: true,
                },
                Bytes::new(),
            ))
            .unwrap();
        drop(ack_tx);
        drop(out_tx);

        run_writer_loop(TransportWriter::Stream(Box::new(rec)), Some(ack_rx), out_rx)
            .await
            .unwrap();

        let captured = writes.lock().unwrap();
        assert_eq!(
            captured.len(),
            1,
            "expected a single coalesced write, got {} writes",
            captured.len()
        );
        let mut rd = Framed::new(&captured[0][..]);
        assert_eq!(
            rd.read_msg::<ClientMsg>().await.unwrap(),
            ClientMsg::FrameAck {
                frame_id: 3,
                decoded_at_ms: 102,
            }
        );
        assert_eq!(
            rd.read_msg::<ClientMsg>().await.unwrap(),
            ClientMsg::PointerMotion { x: 5.0, y: 6.0 }
        );
        assert_eq!(
            rd.read_msg::<ClientMsg>().await.unwrap(),
            ClientMsg::PointerButton {
                button: 0x110,
                pressed: true,
            }
        );
    }

    #[test]
    fn silence_detector_handles_zeros_dither_and_signal() {
        assert!(is_silent_pcm_s16le(&[]));
        assert!(is_silent_pcm_s16le(&[0u8; 3840]));
        let dither: Vec<u8> = [0i16, 1, -1, 2, -2, 0]
            .into_iter()
            .flat_map(i16::to_le_bytes)
            .collect();
        assert!(is_silent_pcm_s16le(&dither));
        let mut loud = vec![0u8; 64];
        loud[30..32].copy_from_slice(&12i16.to_le_bytes());
        assert!(!is_silent_pcm_s16le(&loud));
        let mut neg_loud = vec![0u8; 64];
        neg_loud[0..2].copy_from_slice(&(-50i16).to_le_bytes());
        assert!(!is_silent_pcm_s16le(&neg_loud));
    }

    #[test]
    fn should_probe_host_monitor_skips_mirror_and_explicit_sizes() {
        let base = |cmd: &str, w: u32, h: u32| SessionConfig {
            transport: TransportConfig::Ssh {
                host: "127.0.0.1".into(),
                port: 22,
                username: "u".into(),
                private_key_pem: None,
                passphrase: None,
                password: None,
                remote_command: cmd.into(),
                expected_fingerprint: None,
            },
            initial_width: w,
            initial_height: h,
            initial_scale: 2.0,
            max_width: 3840,
            max_height: 2160,
            auto_ack_frames: false,
            monitor_placement: None,
            prefer_444: false,
        };
        assert!(!should_probe_host_monitor(&base("gliff-server --stdio --output auto", 0, 0)));
        assert!(!should_probe_host_monitor(&base("", 0, 0)));
        assert!(should_probe_host_monitor(&base("gliff-server --stdio --headless", 0, 0)));
        assert!(!should_probe_host_monitor(&base("gliff-server --stdio --headless", 3840, 1600)));
    }

    #[tokio::test]
    async fn handshake_dual420_forwards_aux_extradata_and_aux_frame() {
        let (client_io, server_io) = tokio::io::duplex(64 * 1024);
        let (c_rd, c_wr) = tokio::io::split(client_io);
        let (s_rd, s_wr) = tokio::io::split(server_io);

        let (cmd_tx, cmd_rx) = unbounded_channel();
        let (ev_tx, mut ev_rx) = unbounded_channel();

        let cfg = SessionConfig {
            transport: TransportConfig::Tcp {
                addr: "127.0.0.1:0".into(),
            },
            initial_width: 1920,
            initial_height: 1080,
            initial_scale: 1.0,
            max_width: 3840,
            max_height: 2160,
            auto_ack_frames: true,
            monitor_placement: None,
            prefer_444: true,
        };

        let server = tokio::spawn(async move {
            let mut rd = Framed::new(s_rd);
            let mut wr = Framed::new(s_wr);

            let hello: ClientMsg = rd.read_msg().await.unwrap();
            match hello {
                ClientMsg::Hello { caps, .. } => {
                    assert_eq!(caps.chroma, vec![ChromaMode::Dual420, ChromaMode::Single420]);
                }
                other => panic!("expected Hello, got {other:?}"),
            }

            wr.write_msg(&ServerMsg::HelloAck {
                version: PROTOCOL_VERSION,
                session: SessionInfo {
                    headless: true,
                    output: "HEADLESS-1".into(),
                },
                outputs: vec![],
                features: vec![],
            })
            .await
            .unwrap();

            wr.write_msg(&ServerMsg::StreamConfig {
                codec: Codec::H264,
                chroma: ChromaMode::Dual420,
                pipeline: Some(VideoPipeline::Gpu),
                width: 1920,
                height: 1080,
                scale_milli: 1000,
                extradata: vec![1, 2, 3],
                aux_extradata: Some(vec![4, 5, 6]),
                view_width: 1920,
                view_height: 1080,
                fps_cap: 60,
            })
            .await
            .unwrap();

            let main_nal = vec![0x00, 0x00, 0x00, 0x01, 0x65, 0xAA];
            let aux_nal = vec![0x00, 0x00, 0x00, 0x01, 0x65, 0xBB];
            wr.write_msg_with_payloads(
                &ServerMsg::VideoFrame {
                    frame_id: 1,
                    pts_us: 42_000,
                    keyframe: true,
                    damage: vec![],
                    data_len: main_nal.len() as u32,
                    aux_len: aux_nal.len() as u32,
                },
                &[&main_nal, &aux_nal],
            )
            .await
            .unwrap();

            let _ack: ClientMsg = rd.read_msg().await.unwrap();
            let _bye: ClientMsg = rd.read_msg().await.unwrap();
        });

        let client = tokio::spawn(async move {
            run_protocol(c_rd, c_wr, cfg, cmd_rx, &ev_tx).await.unwrap();
        });

        assert!(matches!(ev_rx.recv().await.unwrap(), SessionEvent::Connected { .. }));
        match ev_rx.recv().await.unwrap() {
            SessionEvent::StreamConfig {
                chroma,
                extradata,
                aux_extradata,
                ..
            } => {
                assert_eq!(chroma, ChromaMode::Dual420);
                assert_eq!(extradata, vec![1, 2, 3]);
                assert_eq!(aux_extradata, vec![4, 5, 6]);
            }
            other => panic!("expected StreamConfig, got {other:?}"),
        }
        match ev_rx.recv().await.unwrap() {
            SessionEvent::VideoFrame {
                data, aux_data, ..
            } => {
                assert_eq!(&data[..], &[0x00, 0x00, 0x00, 0x01, 0x65, 0xAA]);
                assert_eq!(&aux_data[..], &[0x00, 0x00, 0x00, 0x01, 0x65, 0xBB]);
            }
            other => panic!("expected VideoFrame, got {other:?}"),
        }

        cmd_tx.send(SessionCommand::Disconnect).unwrap();
        client.await.unwrap();
        server.await.unwrap();
    }

    #[test]
    fn hypr_action_parse_validates_inputs() {
        assert_eq!(HyprAction::parse("workspace:1"), Some(HyprAction::Workspace(1)));
        assert_eq!(HyprAction::parse("workspace:10"), Some(HyprAction::Workspace(10)));
        assert_eq!(HyprAction::parse("workspace:0"), None);
        assert_eq!(HyprAction::parse("workspace:11"), None);
        assert_eq!(HyprAction::parse("terminal"), Some(HyprAction::LaunchTerminal));
        assert_eq!(HyprAction::parse("menu"), Some(HyprAction::LaunchMenu));
        assert_eq!(
            HyprAction::parse("toggle_laptop_display"),
            Some(HyprAction::ToggleLaptopDisplay)
        );
        assert_eq!(HyprAction::parse("lock"), Some(HyprAction::LockScreen));
        assert_eq!(HyprAction::parse("rm -rf /"), None);
    }

    #[test]
    fn effective_view_dims_recovers_native_size_when_server_echoes_downscaled_stream() {
        let hdmi_4k = Some(transport::HostMonitorMode {
            width: 3840,
            height: 2160,
            scale: 2.0,
        });
        assert_eq!(
            effective_view_dims(3072, 1728, 3072, 1728, hdmi_4k, false),
            (3840, 2160)
        );
        // Full resolution stays untouched
        assert_eq!(
            effective_view_dims(3840, 2160, 3840, 2160, hdmi_4k, false),
            (3840, 2160)
        );
        // Explicit server view_width > stream_width wins
        assert_eq!(
            effective_view_dims(3072, 1728, 3840, 2160, hdmi_4k, false),
            (3840, 2160)
        );
        // Headless virtual output is not overridden by physical monitor size
        assert_eq!(
            effective_view_dims(3072, 1920, 3072, 1920, hdmi_4k, true),
            (3072, 1920)
        );
    }
}
