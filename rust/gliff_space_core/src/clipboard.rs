//! Two-way text, image (`image/png`), and chunked file (up to 4 GiB) clipboard bridge
//! built directly on `gliff_proto::clipboard`.
//!
//! - Remote text and PNG image offers are eagerly fetched (capped at 1 MiB / 16 MiB) so
//!   Android's `ClipboardManager` always stays up to date.
//! - Remote file offers (`ClipboardFile`) are announced to the UI and streamed directly to
//!   disk on demand in 256 KiB chunks with zero RAM bloat.
//! - Local files chosen on PICO are advertised as `ClipboardFile` offers and streamed directly
//!   from disk in 256 KiB chunks when Omarchy pastes (`Ctrl+V`).

use std::collections::HashMap;
use std::fs::File;
use std::io::{Read, Write};
use std::path::PathBuf;

use bytes::Bytes;
use gliff_proto::clipboard::{
    is_text_mime, resolve_mime, safe_relative_path, validate_files, Assembler, ClipboardFile,
    ClipboardItem, ClipboardMsg, SendWindow, CHUNK, MAX_FILES_TOTAL, TEXT_MIMES,
};

/// Cap remote text clipboard fetches at 1 MiB to keep Android Binder transactions safe.
pub const MAX_TEXT_BYTES: u64 = 1024 * 1024;
/// Cap remote image clipboard fetches at 16 MiB (well within gliff's 32 MiB MAX_ITEM).
pub const MAX_IMAGE_BYTES: u64 = 16 * 1024 * 1024;
pub const IMAGE_PNG_MIME: &str = "image/png";

const SUPPORTED_IMAGE_MIMES: &[&str] = &["image/png", "image/jpeg", "image/webp"];

/// Completed clipboard event received from the remote host.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ClipboardPayload {
    Text(String),
    Image {
        mime: String,
        data: Bytes,
    },
    FilesOffered {
        serial: u32,
        files: Vec<(String, u64)>,
    },
    FileSaved {
        name: String,
        dest_path: String,
        size: u64,
    },
}

#[derive(Debug, Clone, PartialEq, Eq)]
enum LocalContent {
    Text(String),
    Image { mime: String, data: Bytes },
    File { name: String, path: PathBuf, size: u64 },
}

enum OutboundSource {
    Memory(Bytes),
    File { file: File, size: u64 },
}

struct OutboundTransfer {
    source: OutboundSource,
    window: SendWindow,
    done_sent: bool,
}

enum InboundSink {
    Text(Vec<u8>),
    Image {
        mime: String,
        buf: Vec<u8>,
    },
    File {
        name: String,
        dest_path: PathBuf,
        file: File,
    },
}

struct InboundTransfer {
    id: u32,
    sink: InboundSink,
    assembler: Assembler,
}

/// Pure state machine producing `(ClipboardMsg, Bytes)` wire packets and
/// emitting decoded UTF-8 strings, images, or saved files received from the server.
pub struct TextClipboardEngine {
    local_serial: u32,
    local_content: Option<LocalContent>,
    local_mimes: Vec<String>,
    local_files: Vec<ClipboardFile>,
    last_server_serial: Option<u32>,
    remote_files_serial: Option<u32>,
    remote_files: Vec<ClipboardFile>,
    next_client_transfer_id: u32,
    inbound: Option<InboundTransfer>,
    outbound: HashMap<u32, OutboundTransfer>,
}

impl Default for TextClipboardEngine {
    fn default() -> Self {
        Self {
            local_serial: 0,
            local_content: None,
            local_mimes: Vec::new(),
            local_files: Vec::new(),
            last_server_serial: None,
            remote_files_serial: None,
            remote_files: Vec::new(),
            // Client allocates odd transfer IDs per gliff protocol.
            next_client_transfer_id: 1,
            inbound: None,
            outbound: HashMap::new(),
        }
    }
}

impl TextClipboardEngine {
    /// Update the local Android clipboard text and return outbound messages to
    /// announce it to `gliff-server`.
    pub fn set_local_text(&mut self, text: String) -> Vec<(ClipboardMsg, Bytes)> {
        if matches!(&self.local_content, Some(LocalContent::Text(cur)) if cur == &text) {
            return Vec::new();
        }
        let mut out = self.bump_local_serial_and_abort_outbound();
        self.local_files.clear();
        if text.is_empty() {
            self.local_content = None;
            self.local_mimes.clear();
        } else {
            self.local_content = Some(LocalContent::Text(text));
            self.local_mimes = TEXT_MIMES.iter().map(|s| (*s).to_string()).collect();
        }
        out.push(self.build_offer());
        out
    }

    /// Update the local Android clipboard image (typically `image/png`) and return
    /// outbound messages to announce it to `gliff-server`.
    pub fn set_local_image(&mut self, mime: String, data: Bytes) -> Vec<(ClipboardMsg, Bytes)> {
        if data.is_empty() || data.len() as u64 > MAX_IMAGE_BYTES {
            return Vec::new();
        }
        if matches!(
            &self.local_content,
            Some(LocalContent::Image { mime: cur_m, data: cur_d })
                if cur_m == &mime && cur_d == &data
        ) {
            return Vec::new();
        }
        let mut out = self.bump_local_serial_and_abort_outbound();
        self.local_files.clear();
        self.local_mimes = vec![mime.clone()];
        self.local_content = Some(LocalContent::Image { mime, data });
        out.push(self.build_offer());
        out
    }

    /// Offer a local file on disk (up to 4 GiB) to `gliff-server` so the user can paste
    /// (`Ctrl+V`) it directly into Omarchy apps.
    pub fn set_local_file(
        &mut self,
        display_name: String,
        local_path: PathBuf,
    ) -> Vec<(ClipboardMsg, Bytes)> {
        let clean_name = sanitize_file_name(&display_name);
        if safe_relative_path(&clean_name).is_none() {
            return Vec::new();
        }
        let Ok(meta) = std::fs::metadata(&local_path) else {
            return Vec::new();
        };
        if !meta.is_file() || meta.len() > MAX_FILES_TOTAL {
            return Vec::new();
        }
        let size = meta.len();
        let mut out = self.bump_local_serial_and_abort_outbound();
        self.local_mimes.clear();
        self.local_files = vec![ClipboardFile {
            path: clean_name.clone(),
            size,
            dir: false,
        }];
        self.local_content = Some(LocalContent::File {
            name: clean_name,
            path: local_path,
            size,
        });
        out.push(self.build_offer());
        out
    }

    /// Begin streaming a remote file from the latest server file offer directly to `dest_path`.
    pub fn request_remote_file(
        &mut self,
        serial: u32,
        index: u32,
        dest_path: PathBuf,
    ) -> Vec<(ClipboardMsg, Bytes)> {
        let mut out = Vec::new();
        if self.remote_files_serial != Some(serial) {
            return out;
        }
        let Some(entry) = self.remote_files.get(index as usize) else {
            return out;
        };
        if entry.dir || entry.size > MAX_FILES_TOTAL {
            return out;
        }
        let entry_name = entry.path.clone();
        let entry_size = entry.size;
        if let Some(parent) = dest_path.parent() {
            let _ = std::fs::create_dir_all(parent);
        }
        let Ok(file) = File::create(&dest_path) else {
            return out;
        };
        if let Some(prev) = self.inbound.take() {
            cleanup_partial_file(&prev.sink);
            out.push((ClipboardMsg::Abort { id: prev.id }, Bytes::new()));
        }
        let id = self.alloc_transfer_id();
        self.inbound = Some(InboundTransfer {
            id,
            sink: InboundSink::File {
                name: entry_name,
                dest_path,
                file,
            },
            assembler: Assembler::new(Some(entry_size)),
        });
        out.push((
            ClipboardMsg::Request {
                id,
                serial,
                item: ClipboardItem::File(index),
            },
            Bytes::new(),
        ));
        out
    }

    fn bump_local_serial_and_abort_outbound(&mut self) -> Vec<(ClipboardMsg, Bytes)> {
        self.local_serial = self.local_serial.wrapping_add(1);
        let mut out = Vec::new();
        for id in self.outbound.keys().copied().collect::<Vec<_>>() {
            self.outbound.remove(&id);
            out.push((ClipboardMsg::Abort { id }, Bytes::new()));
        }
        out
    }

    fn build_offer(&self) -> (ClipboardMsg, Bytes) {
        (
            ClipboardMsg::Offer {
                serial: self.local_serial,
                seen_server: self.last_server_serial,
                mime_types: self.local_mimes.clone(),
                files: self.local_files.clone(),
            },
            Bytes::new(),
        )
    }

    /// Process a `ClipboardMsg` received from the server.
    /// Returns `(outbound_messages, optional_completed_payload)`.
    pub fn on_server_msg(
        &mut self,
        msg: ClipboardMsg,
        payload: Bytes,
    ) -> (Vec<(ClipboardMsg, Bytes)>, Option<ClipboardPayload>) {
        let mut out = Vec::new();
        let mut received = None;

        match msg {
            ClipboardMsg::Offer {
                serial,
                mime_types,
                files,
                ..
            } => {
                self.last_server_serial = Some(serial);
                // Cancel any older inbound fetch.
                if let Some(prev) = self.inbound.take() {
                    cleanup_partial_file(&prev.sink);
                    out.push((ClipboardMsg::Abort { id: prev.id }, Bytes::new()));
                }
                if !files.is_empty() && validate_files(&files).is_ok() {
                    let non_dir: Vec<(String, u64)> = files
                        .iter()
                        .filter(|f| !f.dir)
                        .map(|f| (f.path.clone(), f.size))
                        .collect();
                    self.remote_files_serial = Some(serial);
                    self.remote_files = files;
                    if !non_dir.is_empty() {
                        received = Some(ClipboardPayload::FilesOffered {
                            serial,
                            files: non_dir,
                        });
                    }
                } else {
                    self.remote_files_serial = None;
                    self.remote_files.clear();
                    // Prefer UTF-8 text when offered; otherwise fetch PNG/JPEG/WebP images.
                    if let Some(mime) = mime_types.iter().find(|m| is_text_mime(m)) {
                        let id = self.alloc_transfer_id();
                        self.inbound = Some(InboundTransfer {
                            id,
                            sink: InboundSink::Text(Vec::new()),
                            assembler: Assembler::new(Some(MAX_TEXT_BYTES)),
                        });
                        out.push((
                            ClipboardMsg::Request {
                                id,
                                serial,
                                item: ClipboardItem::Mime(mime.clone()),
                            },
                            Bytes::new(),
                        ));
                    } else if let Some(mime) = SUPPORTED_IMAGE_MIMES
                        .iter()
                        .find_map(|wanted| {
                            mime_types.iter().find(|m| m.eq_ignore_ascii_case(wanted))
                        })
                    {
                        let id = self.alloc_transfer_id();
                        self.inbound = Some(InboundTransfer {
                            id,
                            sink: InboundSink::Image {
                                mime: mime.clone(),
                                buf: Vec::new(),
                            },
                            assembler: Assembler::new(Some(MAX_IMAGE_BYTES)),
                        });
                        out.push((
                            ClipboardMsg::Request {
                                id,
                                serial,
                                item: ClipboardItem::Mime(mime.clone()),
                            },
                            Bytes::new(),
                        ));
                    }
                }
            }
            ClipboardMsg::Request { id, serial, item } => {
                if serial != self.local_serial {
                    out.push((ClipboardMsg::Abort { id }, Bytes::new()));
                    return (out, None);
                }
                match (&item, &self.local_content) {
                    (ClipboardItem::Mime(m), Some(LocalContent::Text(t)))
                        if resolve_mime(m, &self.local_mimes).is_some() =>
                    {
                        self.outbound.insert(
                            id,
                            OutboundTransfer {
                                source: OutboundSource::Memory(Bytes::copy_from_slice(
                                    t.as_bytes(),
                                )),
                                window: SendWindow::default(),
                                done_sent: false,
                            },
                        );
                        self.pump_outbound(id, &mut out);
                    }
                    (ClipboardItem::Mime(m), Some(LocalContent::Image { data, .. }))
                        if resolve_mime(m, &self.local_mimes).is_some() =>
                    {
                        self.outbound.insert(
                            id,
                            OutboundTransfer {
                                source: OutboundSource::Memory(data.clone()),
                                window: SendWindow::default(),
                                done_sent: false,
                            },
                        );
                        self.pump_outbound(id, &mut out);
                    }
                    (ClipboardItem::File(0), Some(LocalContent::File { path, size, .. })) => {
                        match File::open(path) {
                            Ok(file) => {
                                self.outbound.insert(
                                    id,
                                    OutboundTransfer {
                                        source: OutboundSource::File { file, size: *size },
                                        window: SendWindow::default(),
                                        done_sent: false,
                                    },
                                );
                                self.pump_outbound(id, &mut out);
                            }
                            Err(_) => {
                                out.push((ClipboardMsg::Abort { id }, Bytes::new()));
                            }
                        }
                    }
                    _ => {
                        out.push((ClipboardMsg::Abort { id }, Bytes::new()));
                    }
                }
            }
            ClipboardMsg::Data {
                id,
                offset,
                data_len,
                done,
            } => {
                let matches = self.inbound.as_ref().is_some_and(|t| t.id == id);
                if !matches {
                    out.push((ClipboardMsg::Abort { id }, Bytes::new()));
                    return (out, None);
                }
                let transfer = self.inbound.as_mut().expect("checked");
                if payload.len() != data_len as usize
                    || transfer.assembler.accept(offset, data_len, done).is_err()
                {
                    if let Some(bad) = self.inbound.take() {
                        cleanup_partial_file(&bad.sink);
                    }
                    out.push((ClipboardMsg::Abort { id }, Bytes::new()));
                    return (out, None);
                }
                let write_ok = match &mut transfer.sink {
                    InboundSink::Text(buf) | InboundSink::Image { buf, .. } => {
                        buf.extend_from_slice(&payload);
                        true
                    }
                    InboundSink::File { file, .. } => file.write_all(&payload).is_ok(),
                };
                if !write_ok {
                    if let Some(bad) = self.inbound.take() {
                        cleanup_partial_file(&bad.sink);
                    }
                    out.push((ClipboardMsg::Abort { id }, Bytes::new()));
                    return (out, None);
                }
                let received_bytes = transfer.assembler.received;
                out.push((
                    ClipboardMsg::Ack {
                        id,
                        received: received_bytes,
                    },
                    Bytes::new(),
                ));
                if done {
                    let finished = self.inbound.take().expect("checked");
                    match finished.sink {
                        InboundSink::Text(buf) => {
                            if let Ok(text) = String::from_utf8(buf) {
                                self.local_content = Some(LocalContent::Text(text.clone()));
                                received = Some(ClipboardPayload::Text(text));
                            }
                        }
                        InboundSink::Image { mime, buf } => {
                            if !buf.is_empty() {
                                let data = Bytes::from(buf);
                                self.local_content = Some(LocalContent::Image {
                                    mime: mime.clone(),
                                    data: data.clone(),
                                });
                                received = Some(ClipboardPayload::Image { mime, data });
                            }
                        }
                        InboundSink::File {
                            name,
                            dest_path,
                            mut file,
                        } => {
                            let _ = file.flush();
                            received = Some(ClipboardPayload::FileSaved {
                                name,
                                dest_path: dest_path.to_string_lossy().into_owned(),
                                size: received_bytes,
                            });
                        }
                    }
                }
            }
            ClipboardMsg::Ack { id, received: rcv } => {
                let abort = if let Some(t) = self.outbound.get_mut(&id) {
                    t.window.on_ack(rcv).is_err()
                } else {
                    false
                };
                if abort {
                    self.outbound.remove(&id);
                    out.push((ClipboardMsg::Abort { id }, Bytes::new()));
                } else {
                    self.pump_outbound(id, &mut out);
                }
            }
            ClipboardMsg::Abort { id } => {
                self.outbound.remove(&id);
                if self.inbound.as_ref().is_some_and(|t| t.id == id) {
                    if let Some(aborted) = self.inbound.take() {
                        cleanup_partial_file(&aborted.sink);
                    }
                }
            }
        }

        (out, received)
    }

    fn alloc_transfer_id(&mut self) -> u32 {
        let id = self.next_client_transfer_id;
        self.next_client_transfer_id = self.next_client_transfer_id.wrapping_add(2);
        if self.next_client_transfer_id == 0 {
            self.next_client_transfer_id = 1;
        }
        id
    }

    fn pump_outbound(&mut self, id: u32, out: &mut Vec<(ClipboardMsg, Bytes)>) {
        let mut finished = false;
        let mut failed = false;
        if let Some(t) = self.outbound.get_mut(&id) {
            while t.window.may_send() && !t.done_sent {
                let offset = t.window.offset;
                match &mut t.source {
                    OutboundSource::Memory(data) => {
                        let off = offset as usize;
                        let remaining = data.len().saturating_sub(off);
                        let chunk_len = remaining.min(CHUNK);
                        let chunk = data.slice(off..off + chunk_len);
                        let done = off + chunk_len >= data.len();
                        t.window.on_sent(chunk_len);
                        t.done_sent = done;
                        out.push((
                            ClipboardMsg::Data {
                                id,
                                offset,
                                data_len: chunk_len as u32,
                                done,
                            },
                            chunk,
                        ));
                    }
                    OutboundSource::File { file, size } => {
                        let remaining = size.saturating_sub(offset);
                        let to_read = (remaining.min(CHUNK as u64)) as usize;
                        let mut buf = vec![0u8; to_read];
                        let mut read_total = 0usize;
                        while read_total < to_read {
                            match file.read(&mut buf[read_total..]) {
                                Ok(0) => break,
                                Ok(n) => read_total += n,
                                Err(_) => {
                                    failed = true;
                                    break;
                                }
                            }
                        }
                        if failed {
                            break;
                        }
                        buf.truncate(read_total);
                        let done = offset + read_total as u64 >= *size || read_total == 0;
                        t.window.on_sent(read_total);
                        t.done_sent = done;
                        out.push((
                            ClipboardMsg::Data {
                                id,
                                offset,
                                data_len: read_total as u32,
                                done,
                            },
                            Bytes::from(buf),
                        ));
                    }
                }
            }
            let total_size = match &t.source {
                OutboundSource::Memory(d) => d.len() as u64,
                OutboundSource::File { size, .. } => *size,
            };
            if t.done_sent && t.window.offset >= total_size {
                finished = true;
            }
        }
        if failed {
            self.outbound.remove(&id);
            out.push((ClipboardMsg::Abort { id }, Bytes::new()));
        } else if finished {
            self.outbound.remove(&id);
        }
    }
}

fn cleanup_partial_file(sink: &InboundSink) {
    if let InboundSink::File { dest_path, .. } = sink {
        let _ = std::fs::remove_file(dest_path);
    }
}

fn sanitize_file_name(raw: &str) -> String {
    let base = raw
        .rsplit(['/', '\\'])
        .next()
        .unwrap_or(raw)
        .trim()
        .replace('\0', "");
    if base.is_empty() || base == "." || base == ".." {
        "shared_file".to_string()
    } else {
        base
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use gliff_proto::clipboard::TEXT_MIME;

    #[test]
    fn fetches_remote_text_offer_and_reassembles_chunks() {
        let mut engine = TextClipboardEngine::default();
        let (out, payload) = engine.on_server_msg(
            ClipboardMsg::Offer {
                serial: 5,
                seen_server: None,
                mime_types: vec![TEXT_MIME.into()],
                files: vec![],
            },
            Bytes::new(),
        );
        assert!(payload.is_none());
        assert_eq!(out.len(), 1);
        let req_id = match &out[0].0 {
            ClipboardMsg::Request { id, serial, .. } => {
                assert_eq!(*serial, 5);
                assert_eq!(*id % 2, 1);
                *id
            }
            other => panic!("expected Request, got {other:?}"),
        };

        let (out1, t1) = engine.on_server_msg(
            ClipboardMsg::Data {
                id: req_id,
                offset: 0,
                data_len: 5,
                done: false,
            },
            Bytes::from_static(b"hello"),
        );
        assert!(t1.is_none());
        assert_eq!(
            out1[0].0,
            ClipboardMsg::Ack {
                id: req_id,
                received: 5
            }
        );

        let (out2, t2) = engine.on_server_msg(
            ClipboardMsg::Data {
                id: req_id,
                offset: 5,
                data_len: 6,
                done: true,
            },
            Bytes::from_static(b" world"),
        );
        assert_eq!(t2, Some(ClipboardPayload::Text("hello world".into())));
        assert_eq!(
            out2[0].0,
            ClipboardMsg::Ack {
                id: req_id,
                received: 11
            }
        );

        // Echo guard: setting the same text locally does not re-offer it.
        assert!(engine.set_local_text("hello world".into()).is_empty());
    }

    #[test]
    fn offers_and_streams_local_text_to_server() {
        let mut engine = TextClipboardEngine::default();
        let offer = engine.set_local_text("copied from pico".into());
        assert_eq!(offer.len(), 1);
        let serial = match &offer[0].0 {
            ClipboardMsg::Offer {
                serial, mime_types, ..
            } => {
                assert!(mime_types.iter().any(|m| m == TEXT_MIME));
                *serial
            }
            other => panic!("expected Offer, got {other:?}"),
        };

        let (chunks, _) = engine.on_server_msg(
            ClipboardMsg::Request {
                id: 2,
                serial,
                item: ClipboardItem::Mime("text/plain".into()),
            },
            Bytes::new(),
        );
        assert_eq!(chunks.len(), 1);
        assert_eq!(
            chunks[0].0,
            ClipboardMsg::Data {
                id: 2,
                offset: 0,
                data_len: 16,
                done: true,
            }
        );
        assert_eq!(&chunks[0].1[..], b"copied from pico");
    }

    #[test]
    fn fetches_remote_png_image_and_suppresses_echo() {
        let mut engine = TextClipboardEngine::default();
        let png = Bytes::from_static(b"\x89PNG\r\n\x1a\nFAKEPNGDATA");
        let (out, payload) = engine.on_server_msg(
            ClipboardMsg::Offer {
                serial: 9,
                seen_server: None,
                mime_types: vec![IMAGE_PNG_MIME.into()],
                files: vec![],
            },
            Bytes::new(),
        );
        assert!(payload.is_none());
        let req_id = match &out[0].0 {
            ClipboardMsg::Request { id, item, .. } => {
                assert_eq!(*item, ClipboardItem::Mime(IMAGE_PNG_MIME.into()));
                *id
            }
            other => panic!("expected Request, got {other:?}"),
        };

        let (_, received) = engine.on_server_msg(
            ClipboardMsg::Data {
                id: req_id,
                offset: 0,
                data_len: png.len() as u32,
                done: true,
            },
            png.clone(),
        );
        assert_eq!(
            received,
            Some(ClipboardPayload::Image {
                mime: IMAGE_PNG_MIME.into(),
                data: png.clone(),
            })
        );
        assert!(engine.set_local_image(IMAGE_PNG_MIME.into(), png).is_empty());
    }

    #[test]
    fn offers_and_streams_local_png_image_to_server() {
        let mut engine = TextClipboardEngine::default();
        let png = Bytes::from_static(b"\x89PNG\r\n\x1a\nLOCALPNG");
        let offer = engine.set_local_image(IMAGE_PNG_MIME.into(), png.clone());
        assert_eq!(offer.len(), 1);
        let serial = match &offer[0].0 {
            ClipboardMsg::Offer {
                serial, mime_types, ..
            } => {
                assert_eq!(mime_types, &vec![IMAGE_PNG_MIME.to_string()]);
                *serial
            }
            other => panic!("expected Offer, got {other:?}"),
        };

        let (chunks, _) = engine.on_server_msg(
            ClipboardMsg::Request {
                id: 4,
                serial,
                item: ClipboardItem::Mime(IMAGE_PNG_MIME.into()),
            },
            Bytes::new(),
        );
        assert_eq!(chunks.len(), 1);
        assert_eq!(&chunks[0].1[..], &png[..]);
    }

    #[test]
    fn streams_file_outbound_and_inbound_directly_with_disk() {
        let dir = std::env::temp_dir().join(format!("gliff_clip_test_{}", std::process::id()));
        let _ = std::fs::create_dir_all(&dir);
        let src_path = dir.join("recording.bin");
        let dst_path = dir.join("saved.bin");
        let content: Vec<u8> = (0..(CHUNK + 1234)).map(|i| (i % 251) as u8).collect();
        std::fs::write(&src_path, &content).unwrap();

        // Outbound: offer local file and stream multi-chunk payload on Request
        let mut sender = TextClipboardEngine::default();
        let offer = sender.set_local_file("recording.bin".into(), src_path.clone());
        let serial = match &offer[0].0 {
            ClipboardMsg::Offer { serial, files, .. } => {
                assert_eq!(files.len(), 1);
                assert_eq!(files[0].path, "recording.bin");
                assert_eq!(files[0].size, content.len() as u64);
                *serial
            }
            other => panic!("expected Offer, got {other:?}"),
        };

        let (chunks, _) = sender.on_server_msg(
            ClipboardMsg::Request {
                id: 2,
                serial,
                item: ClipboardItem::File(0),
            },
            Bytes::new(),
        );
        assert_eq!(chunks.len(), 2);

        // Inbound: receive file offer, request file 0, write chunks directly to dst_path
        let mut receiver = TextClipboardEngine::default();
        let (offer_out, offered) = receiver.on_server_msg(
            ClipboardMsg::Offer {
                serial: 11,
                seen_server: None,
                mime_types: vec![],
                files: vec![ClipboardFile {
                    path: "recording.bin".into(),
                    size: content.len() as u64,
                    dir: false,
                }],
            },
            Bytes::new(),
        );
        assert!(offer_out.is_empty());
        assert_eq!(
            offered,
            Some(ClipboardPayload::FilesOffered {
                serial: 11,
                files: vec![("recording.bin".into(), content.len() as u64)],
            })
        );

        let req = receiver.request_remote_file(11, 0, dst_path.clone());
        let req_id = match &req[0].0 {
            ClipboardMsg::Request { id, item, .. } => {
                assert_eq!(*item, ClipboardItem::File(0));
                *id
            }
            other => panic!("expected Request, got {other:?}"),
        };

        let mut saved = None;
        for (msg, data) in chunks {
            if let ClipboardMsg::Data {
                offset,
                data_len,
                done,
                ..
            } = msg
            {
                let (_, res) = receiver.on_server_msg(
                    ClipboardMsg::Data {
                        id: req_id,
                        offset,
                        data_len,
                        done,
                    },
                    data,
                );
                if res.is_some() {
                    saved = res;
                }
            }
        }
        assert_eq!(
            saved,
            Some(ClipboardPayload::FileSaved {
                name: "recording.bin".into(),
                dest_path: dst_path.to_string_lossy().into_owned(),
                size: content.len() as u64,
            })
        );
        assert_eq!(std::fs::read(&dst_path).unwrap(), content);
        let _ = std::fs::remove_dir_all(&dir);
    }
}
