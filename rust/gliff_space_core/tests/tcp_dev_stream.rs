use std::time::Duration;

use gliff_proto::clipboard::{ClipboardItem, ClipboardMsg, TEXT_MIME};
use gliff_proto::{
    Axis, ChromaMode, ClientMsg, Codec, OutputInfo, ServerMsg, SessionInfo, VideoPipeline,
    FEATURE_LOCK_STATE, PROTOCOL_VERSION,
};
use gliff_space_core::protocol::{SessionCommand, SessionConfig, SessionEvent};
use gliff_space_core::spawn_session;
use gliff_space_core::transport::TransportConfig;
use gliff_transport::Framed;
use tokio::net::TcpListener;

#[tokio::test]
async fn tcp_connect_dev_stream_round_trip() {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();

    let server_task = tokio::spawn(async move {
        let (stream, _) = listener.accept().await.unwrap();
        stream.set_nodelay(true).unwrap();
        let (rd, wr) = tokio::io::split(stream);
        let mut rd = Framed::new(rd);
        let mut wr = Framed::new(wr);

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
                output: "HEADLESS-9".into(),
            },
            outputs: vec![OutputInfo {
                name: "HEADLESS-9".into(),
                width: 1280,
                height: 800,
                scale_milli: 1000,
            }],
            features: vec![FEATURE_LOCK_STATE.into()],
        })
        .await
        .unwrap();

        wr.write_msg(&ServerMsg::StreamConfig {
            codec: Codec::H264,
            chroma: ChromaMode::Single420,
            pipeline: Some(VideoPipeline::Gpu),
            width: 1280,
            height: 800,
            scale_milli: 1000,
            extradata: vec![],
            aux_extradata: None,
            view_width: 1280,
            view_height: 800,
            fps_cap: 60,
        })
        .await
        .unwrap();

        // Stream an Annex-B IDR frame
        let idr = vec![0x00, 0x00, 0x00, 0x01, 0x65, 0x88, 0x84, 0x00];
        wr.write_msg_with_payloads(
            &ServerMsg::VideoFrame {
                frame_id: 1,
                pts_us: 16_666,
                keyframe: true,
                damage: vec![],
                data_len: idr.len() as u32,
                aux_len: 0,
            },
            &[&idr],
        )
        .await
        .unwrap();

        // Offer remote clipboard text
        wr.write_msg(&ServerMsg::from(ClipboardMsg::Offer {
            serial: 1,
            seen_server: None,
            mime_types: vec![TEXT_MIME.into()],
            files: vec![],
        }))
        .await
        .unwrap();

        // Expect FrameAck, Key, PointerMotion, PointerButton, PointerAxis, ClipboardRequest, Bye
        let mut saw_ack = false;
        let mut saw_key = false;
        let mut saw_motion = false;
        let mut saw_button = false;
        let mut saw_axis = false;
        let mut saw_clip_ack = false;

        loop {
            let msg: ClientMsg = rd.read_msg().await.unwrap();
            match msg {
                ClientMsg::FrameAck { frame_id: 1, .. } => saw_ack = true,
                ClientMsg::Key {
                    keycode: 30,
                    pressed: true,
                } => saw_key = true,
                ClientMsg::PointerMotion { x, y } if (x - 640.0).abs() < 0.01 && (y - 400.0).abs() < 0.01 => {
                    saw_motion = true
                }
                ClientMsg::PointerButton {
                    button: 0x110,
                    pressed: true,
                } => saw_button = true,
                ClientMsg::PointerAxis {
                    axis: Axis::Vertical,
                    ..
                } => saw_axis = true,
                ClientMsg::ClipboardRequest {
                    id,
                    serial: 1,
                    item: ClipboardItem::Mime(_),
                } => {
                    let text = b"from-hyprland";
                    wr.write_msg_with_payloads(
                        &ServerMsg::from(ClipboardMsg::Data {
                            id,
                            offset: 0,
                            data_len: text.len() as u32,
                            done: true,
                        }),
                        &[text],
                    )
                    .await
                    .unwrap();
                }
                ClientMsg::ClipboardAck { received: 13, .. } => saw_clip_ack = true,
                ClientMsg::Bye => break,
                _ => {}
            }
        }

        assert!(saw_ack, "missing FrameAck");
        assert!(saw_key, "missing Key");
        assert!(saw_motion, "missing PointerMotion");
        assert!(saw_button, "missing PointerButton");
        assert!(saw_axis, "missing PointerAxis");
        assert!(saw_clip_ack, "missing ClipboardAck");
    });

    let cfg = SessionConfig {
        transport: TransportConfig::Tcp {
            addr: addr.to_string(),
        },
        initial_width: 1280,
        initial_height: 800,
        initial_scale: 1.0,
        max_width: 3840,
        max_height: 2160,
        auto_ack_frames: true,
        monitor_placement: None,
        prefer_444: false,
    };

    let (handle, mut events) = spawn_session(cfg);

    let mut got_frame = false;
    let mut got_clip = false;

    let deadline = tokio::time::Instant::now() + Duration::from_secs(5);
    while !(got_frame && got_clip) {
        let ev = tokio::time::timeout_at(deadline, events.recv())
            .await
            .expect("timed out waiting for events")
            .expect("event channel closed");
        match ev {
            SessionEvent::VideoFrame {
                frame_id: 1,
                keyframe: true,
                data,
                ..
            } => {
                assert_eq!(&data[..], &[0x00, 0x00, 0x00, 0x01, 0x65, 0x88, 0x84, 0x00]);
                got_frame = true;
                handle.send(SessionCommand::Key {
                    keycode: 30,
                    pressed: true,
                });
                handle.send(SessionCommand::PointerMotion { x: 640.0, y: 400.0 });
                handle.send(SessionCommand::PointerButton {
                    button: 0x110,
                    pressed: true,
                });
                handle.send(SessionCommand::PointerAxis {
                    axis: Axis::Vertical,
                    value: 15.0,
                    discrete: Some(1),
                    stop: false,
                });
            }
            SessionEvent::ClipboardText(text) => {
                assert_eq!(text, "from-hyprland");
                got_clip = true;
            }
            _ => {}
        }
    }

    handle.disconnect();
    server_task.await.unwrap();
}
