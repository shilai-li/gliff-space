//! Core Rust library for `gliff-space`: gliff protocol client, SSH/TCP
//! transports, clipboard bridge, and Android JNI exports.

pub mod clipboard;
pub mod protocol;
pub mod transport;

#[cfg(target_os = "android")]
mod jni_bridge;

use std::sync::OnceLock;

use tokio::runtime::{Builder, Runtime};
use tokio::sync::mpsc::{unbounded_channel, UnboundedReceiver, UnboundedSender};
use tokio::task::JoinHandle;

use crate::protocol::{run_session, SessionCommand, SessionConfig, SessionEvent};

static RUNTIME: OnceLock<Runtime> = OnceLock::new();

fn runtime() -> &'static Runtime {
    RUNTIME.get_or_init(|| {
        Builder::new_multi_thread()
            .worker_threads(2)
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
    task: JoinHandle<()>,
}

impl SessionHandle {
    pub fn cmd_sender(&self) -> UnboundedSender<SessionCommand> {
        self.cmd_tx.clone()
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
    (SessionHandle { cmd_tx, task }, event_rx)
}
