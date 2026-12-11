//! Two-way UTF-8 text clipboard bridge built directly on `gliff_proto::clipboard`.
//!
//! Remote offers containing a text MIME type are eagerly requested (up to
//! `MAX_TEXT_BYTES`) so Android's `ClipboardManager` always has the latest text
//! ready to paste. Local Android text changes are advertised lazily with
//! `ClipboardMsg::Offer` and streamed chunk-by-chunk when the server requests
//! them.

use std::collections::HashMap;

use bytes::Bytes;
use gliff_proto::clipboard::{
    is_text_mime, resolve_mime, Assembler, ClipboardItem, ClipboardMsg, SendWindow, CHUNK,
    TEXT_MIMES,
};

/// Cap remote text clipboard fetches at 1 MiB to keep Android Binder transactions safe.
pub const MAX_TEXT_BYTES: u64 = 1024 * 1024;

struct OutboundTransfer {
    data: Bytes,
    window: SendWindow,
    done_sent: bool,
}

struct InboundTransfer {
    id: u32,
    assembler: Assembler,
    buf: Vec<u8>,
}

/// Pure state machine producing `(ClipboardMsg, Bytes)` wire packets and
/// emitting decoded UTF-8 strings received from the server.
pub struct TextClipboardEngine {
    local_serial: u32,
    local_text: Option<String>,
    local_mimes: Vec<String>,
    last_server_serial: Option<u32>,
    next_client_transfer_id: u32,
    inbound: Option<InboundTransfer>,
    outbound: HashMap<u32, OutboundTransfer>,
}

impl Default for TextClipboardEngine {
    fn default() -> Self {
        Self {
            local_serial: 0,
            local_text: None,
            local_mimes: Vec::new(),
            last_server_serial: None,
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
        if self.local_text.as_deref() == Some(text.as_str()) {
            return Vec::new();
        }
        self.local_serial = self.local_serial.wrapping_add(1);
        let mut out = Vec::new();
        // Abort any in-flight outbound transfers from the previous selection.
        for id in self.outbound.keys().copied().collect::<Vec<_>>() {
            self.outbound.remove(&id);
            out.push((ClipboardMsg::Abort { id }, Bytes::new()));
        }
        if text.is_empty() {
            self.local_text = None;
            self.local_mimes.clear();
        } else {
            self.local_text = Some(text);
            self.local_mimes = TEXT_MIMES.iter().map(|s| (*s).to_string()).collect();
        }
        out.push((
            ClipboardMsg::Offer {
                serial: self.local_serial,
                seen_server: self.last_server_serial,
                mime_types: self.local_mimes.clone(),
                files: Vec::new(),
            },
            Bytes::new(),
        ));
        out
    }

    /// Process a `ClipboardMsg` received from the server.
    /// Returns `(outbound_messages, optional_completed_remote_text)`.
    pub fn on_server_msg(
        &mut self,
        msg: ClipboardMsg,
        payload: Bytes,
    ) -> (Vec<(ClipboardMsg, Bytes)>, Option<String>) {
        let mut out = Vec::new();
        let mut received_text = None;

        match msg {
            ClipboardMsg::Offer {
                serial,
                mime_types,
                ..
            } => {
                self.last_server_serial = Some(serial);
                // Cancel any older inbound fetch.
                if let Some(prev) = self.inbound.take() {
                    out.push((ClipboardMsg::Abort { id: prev.id }, Bytes::new()));
                }
                if let Some(mime) = mime_types.iter().find(|m| is_text_mime(m)) {
                    let id = self.alloc_transfer_id();
                    self.inbound = Some(InboundTransfer {
                        id,
                        assembler: Assembler::new(Some(MAX_TEXT_BYTES)),
                        buf: Vec::new(),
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
            ClipboardMsg::Request { id, serial, item } => {
                let valid = serial == self.local_serial
                    && matches!(&item, ClipboardItem::Mime(m) if resolve_mime(m, &self.local_mimes).is_some());
                if !valid {
                    out.push((ClipboardMsg::Abort { id }, Bytes::new()));
                } else if let Some(ref text) = self.local_text {
                    let transfer = OutboundTransfer {
                        data: Bytes::copy_from_slice(text.as_bytes()),
                        window: SendWindow::default(),
                        done_sent: false,
                    };
                    self.outbound.insert(id, transfer);
                    self.pump_outbound(id, &mut out);
                } else {
                    out.push((ClipboardMsg::Abort { id }, Bytes::new()));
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
                    self.inbound = None;
                    out.push((ClipboardMsg::Abort { id }, Bytes::new()));
                    return (out, None);
                }
                transfer.buf.extend_from_slice(&payload);
                let received = transfer.assembler.received;
                out.push((ClipboardMsg::Ack { id, received }, Bytes::new()));
                if done {
                    let finished = self.inbound.take().expect("checked");
                    if let Ok(text) = String::from_utf8(finished.buf) {
                        // Remember remote text to avoid echoing it right back.
                        self.local_text = Some(text.clone());
                        received_text = Some(text);
                    }
                }
            }
            ClipboardMsg::Ack { id, received } => {
                let abort = if let Some(t) = self.outbound.get_mut(&id) {
                    t.window.on_ack(received).is_err()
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
                    self.inbound = None;
                }
            }
        }

        (out, received_text)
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
        if let Some(t) = self.outbound.get_mut(&id) {
            while t.window.may_send() && !t.done_sent {
                let offset = t.window.offset as usize;
                let remaining = t.data.len().saturating_sub(offset);
                let chunk_len = remaining.min(CHUNK);
                let chunk = t.data.slice(offset..offset + chunk_len);
                let done = offset + chunk_len >= t.data.len();
                t.window.on_sent(chunk_len);
                t.done_sent = done;
                out.push((
                    ClipboardMsg::Data {
                        id,
                        offset: offset as u64,
                        data_len: chunk_len as u32,
                        done,
                    },
                    chunk,
                ));
            }
            if t.done_sent && t.window.offset as usize >= t.data.len() {
                finished = true;
            }
        }
        if finished {
            self.outbound.remove(&id);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use gliff_proto::clipboard::TEXT_MIME;

    #[test]
    fn fetches_remote_text_offer_and_reassembles_chunks() {
        let mut engine = TextClipboardEngine::default();
        let (out, text) = engine.on_server_msg(
            ClipboardMsg::Offer {
                serial: 5,
                seen_server: None,
                mime_types: vec![TEXT_MIME.into()],
                files: vec![],
            },
            Bytes::new(),
        );
        assert!(text.is_none());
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
        assert_eq!(t2.as_deref(), Some("hello world"));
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
}
