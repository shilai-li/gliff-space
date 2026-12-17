//! Core Rust library for `gliff-space`: gliff protocol client, SSH/TCP
//! transports, clipboard bridge, and Android JNI exports.

pub mod clipboard;
pub mod protocol;
pub mod transport;

#[cfg(target_os = "android")]
mod jni_bridge;

use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, OnceLock};

use bytes::Bytes;
use tokio::runtime::{Builder, Runtime};
use tokio::sync::mpsc::{
    channel, unbounded_channel, Receiver, UnboundedReceiver, UnboundedSender,
};
use tokio::task::JoinHandle;

use crate::protocol::{
    run_session, run_session_with_audio, SessionCommand, SessionConfig, SessionEvent,
};

static RUNTIME: OnceLock<Runtime> = OnceLock::new();

fn runtime() -> &'static Runtime {
    RUNTIME.get_or_init(|| {
        let workers = std::thread::available_parallelism()
            .map(|n| n.get())
            .unwrap_or(2)
            .clamp(2, 4);
        Builder::new_multi_thread()
            .worker_threads(workers)
            .thread_name("gliff-space-rt")
            .enable_all()
            .build()
            .expect("failed to start tokio runtime")
    })
}

/// Handle to a running gliff-space session. Multiple handles can coexist across
/// tabs and Android spatial windows while sharing one Tokio runtime.
pub struct SessionHandle {
    cmd_tx: UnboundedSender<SessionCommand>,
    fast_ack_tx: Option<UnboundedSender<(u64, u64)>>,
    pending_video: Option<Arc<AtomicUsize>>,
    video_active: Arc<AtomicBool>,
    task: JoinHandle<()>,
}

impl SessionHandle {
    pub fn cmd_sender(&self) -> UnboundedSender<SessionCommand> {
        self.cmd_tx.clone()
    }

    pub fn fast_ack_sender(&self) -> Option<UnboundedSender<(u64, u64)>> {
        self.fast_ack_tx.clone()
    }

    pub fn pending_video_counter(&self) -> Option<Arc<AtomicUsize>> {
        self.pending_video.clone()
    }

    pub fn set_video_active(&self, active: bool) {
        self.video_active.store(active, Ordering::Release);
    }

    pub fn video_active_flag(&self) -> Arc<AtomicBool> {
        Arc::clone(&self.video_active)
    }

    pub fn send(&self, cmd: SessionCommand) {
        let _ = self.cmd_tx.send(cmd);
    }

    pub fn disconnect(&self) {
        let _ = self.cmd_tx.send(SessionCommand::Disconnect);
    }
}

impl Drop for SessionHandle {
    fn drop(&mut self) {
        let _ = self.cmd_tx.send(SessionCommand::Disconnect);
        self.task.abort();
    }
}

/// Spawn a new session on the shared Tokio runtime and return its command handle
/// plus an event receiver.
pub fn spawn_session(cfg: SessionConfig) -> (SessionHandle, UnboundedReceiver<SessionEvent>) {
    let (cmd_tx, cmd_rx) = unbounded_channel();
    let (event_tx, event_rx) = unbounded_channel();
    let task = runtime().spawn(async move {
        run_session(cfg, cmd_rx, event_tx).await;
    });
    (
        SessionHandle {
            cmd_tx,
            fast_ack_tx: None,
            pending_video: None,
            video_active: Arc::new(AtomicBool::new(true)),
            task,
        },
        event_rx,
    )
}

/// Spawn a new session with a dedicated bounded audio PCM receiver, bounded video backpressure
/// counter, and a direct high-priority `FrameAck` lane so audio chunks and pointer bursts never
/// delay `FrameAck`.
pub fn spawn_session_with_audio(
    cfg: SessionConfig,
) -> (
    SessionHandle,
    UnboundedReceiver<SessionEvent>,
    Receiver<Bytes>,
) {
    let (cmd_tx, cmd_rx) = unbounded_channel();
    let (fast_ack_tx, fast_ack_rx) = unbounded_channel();
    let (event_tx, event_rx) = unbounded_channel();
    let (audio_tx, audio_rx) = channel(3);
    let pending_video = Arc::new(AtomicUsize::new(0));
    let pending_for_task = Arc::clone(&pending_video);
    let fast_ack_for_drop = fast_ack_tx.clone();
    let task = runtime().spawn(async move {
        run_session_with_audio(
            cfg,
            cmd_rx,
            Some(fast_ack_rx),
            Some(fast_ack_for_drop),
            Some(pending_for_task),
            event_tx,
            Some(audio_tx),
        )
        .await;
    });
    (
        SessionHandle {
            cmd_tx,
            fast_ack_tx: Some(fast_ack_tx),
            pending_video: Some(pending_video),
            video_active: Arc::new(AtomicBool::new(true)),
            task,
        },
        event_rx,
        audio_rx,
    )
}
