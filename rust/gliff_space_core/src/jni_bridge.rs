//! Android JNI bridge exposing `gliff_space_core` to `com.gliff.space.core.NativeBridge`.

use std::ffi::c_void;
use std::sync::Once;
use std::thread;

use gliff_proto::Axis;
use jni::objects::{GlobalRef, JClass, JObject, JString, JValue};
use jni::sys::{jboolean, jdouble, jfloat, jint, jlong, JNI_VERSION_1_6};
use jni::{JNIEnv, JavaVM};

use crate::protocol::{SessionCommand, SessionConfig, SessionEvent};
use crate::transport::TransportConfig;
use crate::{spawn_session, SessionHandle};

static INIT_LOGGER: Once = Once::new();

fn init_android_logging() {
    INIT_LOGGER.call_once(|| {
        android_logger::init_once(
            android_logger::Config::default()
                .with_max_level(log::LevelFilter::Info)
                .with_tag("gliff_space_core"),
        );
    });
}

#[no_mangle]
pub extern "system" fn JNI_OnLoad(_vm: JavaVM, _reserved: *mut c_void) -> jint {
    init_android_logging();
    JNI_VERSION_1_6
}

fn get_string(env: &mut JNIEnv, s: JString) -> String {
    if s.is_null() {
        return String::new();
    }
    env.get_string(&s)
        .map(|js| js.into())
        .unwrap_or_default()
}

fn get_opt_string(env: &mut JNIEnv, s: JString) -> Option<String> {
    if s.is_null() {
        return None;
    }
    let val = get_string(env, s);
    if val.is_empty() {
        None
    } else {
        Some(val)
    }
}

fn start_with_config(env: &mut JNIEnv, cfg: SessionConfig, callback: JObject) -> jlong {
    init_android_logging();
    let Ok(vm) = env.get_java_vm() else {
        return 0;
    };
    let Ok(cb_ref) = env.new_global_ref(callback) else {
        return 0;
    };

    let (handle, mut event_rx) = spawn_session(cfg);
    let ack_tx = handle.cmd_sender();

    // Dedicated callback thread attaches to JVM once and dispatches SessionEvents cleanly.
    // Sending FrameAck AFTER `onVideoFrame` returns keeps gliff-server paced to MediaCodec.
    let _ = thread::Builder::new()
        .name("gliff-jni-cb".into())
        .spawn(move || {
            let Ok(mut env) = vm.attach_current_thread() else {
                return;
            };
            while let Some(ev) = event_rx.blocking_recv() {
                let frame_id_to_ack = match &ev {
                    SessionEvent::VideoFrame { frame_id, .. } => Some(*frame_id),
                    _ => None,
                };
                dispatch_event(&mut env, &cb_ref, ev);
                if env.exception_check().unwrap_or(false) {
                    let _ = env.exception_describe();
                    let _ = env.exception_clear();
                }
                if let Some(frame_id) = frame_id_to_ack {
                    let _ = ack_tx.send(SessionCommand::FrameAck {
                        frame_id,
                        decoded_at_ms: crate::protocol::now_ms(),
                    });
                }
            }
        });

    Box::into_raw(Box::new(handle)) as jlong
}

fn dispatch_event(env: &mut JNIEnv, cb: &GlobalRef, ev: SessionEvent) {
    let obj = cb.as_obj();
    match ev {
        SessionEvent::Connecting => {
            let _ = env.call_method(obj, "onConnecting", "()V", &[]);
        }
        SessionEvent::HostKeyFingerprint(fp) => {
            if let Ok(jfp) = env.new_string(fp) {
                let _ = env.call_method(
                    obj,
                    "onHostKeyFingerprint",
                    "(Ljava/lang/String;)V",
                    &[JValue::Object(&jfp)],
                );
            }
        }
        SessionEvent::Connected {
            output_name,
            headless,
            server_pipeline,
        } => {
            if let (Ok(jout), Ok(jpipe)) =
                (env.new_string(output_name), env.new_string(server_pipeline))
            {
                let _ = env.call_method(
                    obj,
                    "onConnected",
                    "(Ljava/lang/String;ZLjava/lang/String;)V",
                    &[
                        JValue::Object(&jout),
                        JValue::Bool(headless as u8),
                        JValue::Object(&jpipe),
                    ],
                );
            }
        }
        SessionEvent::StreamConfig {
            width,
            height,
            view_width,
            view_height,
            scale_milli,
            fps_cap,
            extradata,
        } => {
            if let Ok(jextra) = env.byte_array_from_slice(&extradata) {
                let _ = env.call_method(
                    obj,
                    "onStreamConfig",
                    "(IIIIII[B)V",
                    &[
                        JValue::Int(width as jint),
                        JValue::Int(height as jint),
                        JValue::Int(view_width as jint),
                        JValue::Int(view_height as jint),
                        JValue::Int(scale_milli as jint),
                        JValue::Int(fps_cap as jint),
                        JValue::Object(&jextra),
                    ],
                );
                let _ = env.delete_local_ref(jextra);
            }
        }
        SessionEvent::VideoFrame {
            frame_id,
            pts_us,
            keyframe,
            data,
        } => {
            if let Ok(jdata) = env.byte_array_from_slice(&data) {
                let _ = env.call_method(
                    obj,
                    "onVideoFrame",
                    "(JJZ[B)V",
                    &[
                        JValue::Long(frame_id as jlong),
                        JValue::Long(pts_us as jlong),
                        JValue::Bool(keyframe as u8),
                        JValue::Object(&jdata),
                    ],
                );
                let _ = env.delete_local_ref(jdata);
            }
        }
        SessionEvent::CursorShape {
            id,
            width,
            height,
            hot_x,
            hot_y,
            bgra,
        } => {
            if let Ok(jbgra) = env.byte_array_from_slice(&bgra) {
                let _ = env.call_method(
                    obj,
                    "onCursorShape",
                    "(IIIII[B)V",
                    &[
                        JValue::Int(id as jint),
                        JValue::Int(width as jint),
                        JValue::Int(height as jint),
                        JValue::Int(hot_x as jint),
                        JValue::Int(hot_y as jint),
                        JValue::Object(&jbgra),
                    ],
                );
                let _ = env.delete_local_ref(jbgra);
            }
        }
        SessionEvent::CursorPos {
            x,
            y,
            shape_id,
            visible,
        } => {
            let _ = env.call_method(
                obj,
                "onCursorPos",
                "(DDIZ)V",
                &[
                    JValue::Double(x),
                    JValue::Double(y),
                    JValue::Int(shape_id as jint),
                    JValue::Bool(visible as u8),
                ],
            );
        }
        SessionEvent::ClipboardText(text) => {
            if let Ok(jtext) = env.new_string(text) {
                let _ = env.call_method(
                    obj,
                    "onClipboardText",
                    "(Ljava/lang/String;)V",
                    &[JValue::Object(&jtext)],
                );
            }
        }
        SessionEvent::AudioPcm(pcm) => {
            if let Ok(jpcm) = env.byte_array_from_slice(&pcm) {
                let _ = env.call_method(
                    obj,
                    "onAudioPcm",
                    "([B)V",
                    &[JValue::Object(&jpcm)],
                );
                let _ = env.delete_local_ref(jpcm);
            }
        }
        SessionEvent::Stats { fps, mbit } => {
            let _ = env.call_method(
                obj,
                "onStats",
                "(FF)V",
                &[JValue::Float(fps), JValue::Float(mbit)],
            );
        }
        SessionEvent::Error {
            code,
            message,
            fatal,
        } => {
            if let Ok(jmsg) = env.new_string(message) {
                let _ = env.call_method(
                    obj,
                    "onError",
                    "(ILjava/lang/String;Z)V",
                    &[
                        JValue::Int(code as jint),
                        JValue::Object(&jmsg),
                        JValue::Bool(fatal as u8),
                    ],
                );
            }
        }
        SessionEvent::Closed => {
            let _ = env.call_method(obj, "onClosed", "()V", &[]);
        }
    }
}

unsafe fn with_handle(handle: jlong, f: impl FnOnce(&SessionHandle)) {
    if handle != 0 {
        let h = &*(handle as *const SessionHandle);
        f(h);
    }
}

#[no_mangle]
pub extern "system" fn Java_com_gliff_space_core_NativeBridge_nativeStartTcpSession(
    mut env: JNIEnv,
    _class: JClass,
    addr: JString,
    init_width: jint,
    init_height: jint,
    init_scale: jfloat,
    max_width: jint,
    max_height: jint,
    callback: JObject,
) -> jlong {
    let cfg = SessionConfig {
        transport: TransportConfig::Tcp {
            addr: get_string(&mut env, addr),
        },
        initial_width: init_width.max(0) as u32,
        initial_height: init_height.max(0) as u32,
        initial_scale: init_scale,
        max_width: max_width.max(64) as u32,
        max_height: max_height.max(64) as u32,
        auto_ack_frames: false,
    };
    start_with_config(&mut env, cfg, callback)
}

#[allow(clippy::too_many_arguments)]
#[no_mangle]
pub extern "system" fn Java_com_gliff_space_core_NativeBridge_nativeStartSshSession(
    mut env: JNIEnv,
    _class: JClass,
    host: JString,
    port: jint,
    username: JString,
    private_key_pem: JString,
    passphrase: JString,
    password: JString,
    remote_command: JString,
    expected_fingerprint: JString,
    init_width: jint,
    init_height: jint,
    init_scale: jfloat,
    max_width: jint,
    max_height: jint,
    callback: JObject,
) -> jlong {
    let cfg = SessionConfig {
        transport: TransportConfig::Ssh {
            host: get_string(&mut env, host),
            port: port.clamp(1, 65535) as u16,
            username: get_string(&mut env, username),
            private_key_pem: get_opt_string(&mut env, private_key_pem),
            passphrase: get_opt_string(&mut env, passphrase),
            password: get_opt_string(&mut env, password),
            remote_command: get_string(&mut env, remote_command),
            expected_fingerprint: get_opt_string(&mut env, expected_fingerprint),
        },
        initial_width: init_width.max(0) as u32,
        initial_height: init_height.max(0) as u32,
        initial_scale: init_scale,
        max_width: max_width.max(64) as u32,
        max_height: max_height.max(64) as u32,
        auto_ack_frames: false,
    };
    start_with_config(&mut env, cfg, callback)
}

#[no_mangle]
pub extern "system" fn Java_com_gliff_space_core_NativeBridge_nativeSendResize(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    width: jint,
    height: jint,
    scale: jfloat,
) {
    unsafe {
        with_handle(handle, |h| {
            h.send(SessionCommand::Resize {
                width: width.max(64) as u32,
                height: height.max(64) as u32,
                scale,
            });
        });
    }
}

#[no_mangle]
pub extern "system" fn Java_com_gliff_space_core_NativeBridge_nativeSendKey(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    keycode: jint,
    pressed: jboolean,
) {
    unsafe {
        with_handle(handle, |h| {
            h.send(SessionCommand::Key {
                keycode: keycode.max(0) as u32,
                pressed: pressed != 0,
            });
        });
    }
}

#[no_mangle]
pub extern "system" fn Java_com_gliff_space_core_NativeBridge_nativeSendLocks(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    caps: jboolean,
    num: jboolean,
) {
    unsafe {
        with_handle(handle, |h| {
            h.send(SessionCommand::Locks {
                caps: caps != 0,
                num: num != 0,
            });
        });
    }
}

#[no_mangle]
pub extern "system" fn Java_com_gliff_space_core_NativeBridge_nativeSendPointerMotion(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    x: jdouble,
    y: jdouble,
) {
    unsafe {
        with_handle(handle, |h| {
            h.send(SessionCommand::PointerMotion { x, y });
        });
    }
}

#[no_mangle]
pub extern "system" fn Java_com_gliff_space_core_NativeBridge_nativeSendPointerButton(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    button: jint,
    pressed: jboolean,
) {
    unsafe {
        with_handle(handle, |h| {
            h.send(SessionCommand::PointerButton {
                button: button.max(0) as u32,
                pressed: pressed != 0,
            });
        });
    }
}

#[no_mangle]
pub extern "system" fn Java_com_gliff_space_core_NativeBridge_nativeSendPointerAxis(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    axis: jint,
    value: jdouble,
    has_discrete: jboolean,
    discrete: jint,
    stop: jboolean,
) {
    let axis = if axis == 1 {
        Axis::Horizontal
    } else {
        Axis::Vertical
    };
    unsafe {
        with_handle(handle, |h| {
            h.send(SessionCommand::PointerAxis {
                axis,
                value,
                discrete: if has_discrete != 0 {
                    Some(discrete)
                } else {
                    None
                },
                stop: stop != 0,
            });
        });
    }
}

#[no_mangle]
pub extern "system" fn Java_com_gliff_space_core_NativeBridge_nativeSendRequestKeyframe(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    unsafe {
        with_handle(handle, |h| h.send(SessionCommand::RequestKeyframe));
    }
}

#[no_mangle]
pub extern "system" fn Java_com_gliff_space_core_NativeBridge_nativeSendClipboardText(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    text: JString,
) {
    let text = get_string(&mut env, text);
    unsafe {
        with_handle(handle, |h| h.send(SessionCommand::ClipboardText(text)));
    }
}

#[no_mangle]
pub extern "system" fn Java_com_gliff_space_core_NativeBridge_nativeSetAudioEnabled(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    enabled: jboolean,
) {
    unsafe {
        with_handle(handle, |h| {
            h.send(SessionCommand::SetAudioEnabled(enabled != 0));
        });
    }
}

#[no_mangle]
pub extern "system" fn Java_com_gliff_space_core_NativeBridge_nativeDisconnect(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    unsafe {
        with_handle(handle, |h| h.send(SessionCommand::Disconnect));
    }
}

#[no_mangle]
pub extern "system" fn Java_com_gliff_space_core_NativeBridge_nativeDestroy(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle != 0 {
        unsafe {
            let boxed = Box::from_raw(handle as *mut SessionHandle);
            boxed.send(SessionCommand::Disconnect);
            drop(boxed);
        }
    }
}
