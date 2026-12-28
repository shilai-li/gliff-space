//! Android JNI bridge exposing `gliff_space_core` to `com.gliff.space.core.NativeBridge`.

use std::ffi::c_void;
use std::sync::atomic::Ordering;
use std::sync::Once;
use std::thread;

use bytes::Bytes;
use gliff_proto::{Axis, ChromaMode, Codec};
use jni::objects::{GlobalRef, JByteArray, JClass, JMethodID, JObject, JString, JValue};
use jni::signature::{Primitive, ReturnType};
use jni::sys::{jboolean, jdouble, jfloat, jint, jlong, jvalue, JNI_VERSION_1_6};
use jni::{JNIEnv, JavaVM};

use crate::protocol::{SessionCommand, SessionConfig, SessionEvent};
use crate::transport::{HyprAction, MonitorPlacement, MonitorSide, TransportConfig};
use crate::{spawn_session_with_audio, SessionHandle};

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

/// Cached hot-path `JMethodID`s for a `SessionCallback` instance, avoiding per-frame/per-chunk
/// `GetObjectClass` + `GetMethodID` lookups inside ART.
struct CallbackMethodIds {
    on_video_frame: Option<JMethodID>,
    on_cursor_pos: Option<JMethodID>,
    on_audio_pcm: Option<JMethodID>,
    on_stats: Option<JMethodID>,
}

impl CallbackMethodIds {
    fn resolve(env: &mut JNIEnv, cb: &GlobalRef) -> Self {
        let cls = match env.get_object_class(cb.as_obj()) {
            Ok(c) => c,
            Err(_) => {
                if env.exception_check().unwrap_or(false) {
                    let _ = env.exception_clear();
                }
                return Self {
                    on_video_frame: None,
                    on_cursor_pos: None,
                    on_audio_pcm: None,
                    on_stats: None,
                };
            }
        };
        let mut lookup = |name: &str, sig: &str| -> Option<JMethodID> {
            let res = env.get_method_id(&cls, name, sig).ok();
            if env.exception_check().unwrap_or(false) {
                let _ = env.exception_clear();
            }
            res
        };
        let mids = Self {
            on_video_frame: lookup(
                "onVideoFrame",
                "(JJZLjava/nio/ByteBuffer;Ljava/nio/ByteBuffer;)Z",
            ),
            on_cursor_pos: lookup("onCursorPos", "(DDIZ)V"),
            on_audio_pcm: lookup("onAudioPcm", "(Ljava/nio/ByteBuffer;I)V"),
            on_stats: lookup("onStats", "(FFF)V"),
        };
        let _ = env.delete_local_ref(cls);
        mids
    }
}

/// Restore the JVM/Linux thread name after `JavaVM::attach_current_thread()` (which passes a null
/// `JavaVMAttachArgs` name and causes ART to rename the thread to `Thread-N`).
fn set_java_thread_name(env: &mut JNIEnv, name: &str) {
    if let (Ok(thread_cls), Ok(jname)) = (env.find_class("java/lang/Thread"), env.new_string(name)) {
        if let Ok(cur) = env.call_static_method(
            &thread_cls,
            "currentThread",
            "()Ljava/lang/Thread;",
            &[],
        ) {
            if let Ok(cur_obj) = cur.l() {
                let _ = env.call_method(
                    &cur_obj,
                    "setName",
                    "(Ljava/lang/String;)V",
                    &[JValue::Object(&jname)],
                );
                let _ = env.delete_local_ref(cur_obj);
            }
        }
        let _ = env.delete_local_ref(jname);
        let _ = env.delete_local_ref(thread_cls);
    }
    if env.exception_check().unwrap_or(false) {
        let _ = env.exception_clear();
    }
}

/// Fixed-size pinned staging buffer wrapped once in a `GlobalRef` `DirectByteBuffer` so 50 Hz PCM
/// chunks cross JNI with zero `NewDirectByteBuffer` or `DeleteLocalRef` allocations per chunk.
struct PinnedAudioBuffer {
    // Declared before `storage` so the JVM GlobalRef is always dropped before freeing backing bytes.
    jbuf: Option<GlobalRef>,
    storage: Vec<u8>,
}

impl PinnedAudioBuffer {
    fn new(env: &mut JNIEnv, capacity: usize) -> Self {
        let mut storage = vec![0u8; capacity.max(4096)];
        let jbuf = unsafe { env.new_direct_byte_buffer(storage.as_mut_ptr(), storage.len()) }
            .ok()
            .and_then(|local| {
                let global = env.new_global_ref(&local).ok();
                let _ = env.delete_local_ref(local);
                global
            });
        Self { storage, jbuf }
    }

    fn ensure_capacity(&mut self, env: &mut JNIEnv, min_cap: usize) -> Option<&GlobalRef> {
        if min_cap > self.storage.len() || self.jbuf.is_none() {
            // Drop old GlobalRef before reallocating so the JVM never holds a dangling pointer.
            self.jbuf = None;
            let new_cap = min_cap.next_power_of_two().max(4096);
            self.storage.resize(new_cap, 0);
            self.jbuf = unsafe {
                env.new_direct_byte_buffer(self.storage.as_mut_ptr(), self.storage.len())
            }
            .ok()
            .and_then(|local| {
                let global = env.new_global_ref(&local).ok();
                let _ = env.delete_local_ref(local);
                global
            });
        }
        self.jbuf.as_ref()
    }
}

fn start_with_config(env: &mut JNIEnv, cfg: SessionConfig, callback: JObject) -> jlong {
    init_android_logging();
    let Ok(vm) = env.get_java_vm() else {
        return 0;
    };
    let Ok(cb_ref) = env.new_global_ref(&callback) else {
        return 0;
    };
    let Ok(audio_cb_ref) = env.new_global_ref(&callback) else {
        return 0;
    };
    let Ok(audio_vm) = env.get_java_vm() else {
        return 0;
    };

    let (handle, mut event_rx, mut audio_rx) = spawn_session_with_audio(cfg);
    let fast_ack_tx = handle.fast_ack_sender();
    let fallback_ack_tx = handle.cmd_sender();
    let pending_video = handle.pending_video_counter();
    let video_active = handle.video_active_flag();

    // Dedicated video/control JNI callback thread at URGENT_DISPLAY priority (-8).
    // Sends FrameAck directly onto the writer task's biased fast lane immediately after
    // `onVideoFrame` returns, keeping gliff-server's GCC RTT jitter minimal and preventing
    // in-flight credit deadlocks even if a frame is dropped while awaiting a keyframe.
    let _ = thread::Builder::new()
        .name("gliff-jni-cb".into())
        .spawn(move || {
            let Ok(mut env) = vm.attach_current_thread() else {
                return;
            };
            set_java_thread_name(&mut env, "gliff-jni-cb");
            // android.os.Process.setThreadPriority(THREAD_PRIORITY_URGENT_DISPLAY = -8)
            if let Ok(proc_cls) = env.find_class("android/os/Process") {
                let _ = env.call_static_method(
                    &proc_cls,
                    "setThreadPriority",
                    "(I)V",
                    &[JValue::Int(-8)],
                );
                let _ = env.delete_local_ref(proc_cls);
                if env.exception_check().unwrap_or(false) {
                    let _ = env.exception_clear();
                }
            }
            let mids = CallbackMethodIds::resolve(&mut env, &cb_ref);
            let mut fallback_audio_buf = PinnedAudioBuffer::new(&mut env, 4096);
            while let Some(ev) = event_rx.blocking_recv() {
                let frame_id_to_ack = match &ev {
                    SessionEvent::VideoFrame { frame_id, .. } => {
                        if let Some(ref c) = pending_video {
                            c.fetch_sub(1, Ordering::AcqRel);
                        }
                        Some(*frame_id)
                    }
                    _ => None,
                };
                let skip_dispatch = !video_active.load(Ordering::Acquire)
                    && matches!(
                        ev,
                        SessionEvent::VideoFrame { .. } | SessionEvent::CursorPos { .. }
                    );
                if !skip_dispatch {
                    let _accepted =
                        dispatch_event(&mut env, &cb_ref, &mids, &mut fallback_audio_buf, ev);
                    if env.exception_check().unwrap_or(false) {
                        let _ = env.exception_describe();
                        let _ = env.exception_clear();
                    }
                }
                if let Some(frame_id) = frame_id_to_ack {
                    let ts = crate::protocol::now_ms();
                    if let Some(ref tx) = fast_ack_tx {
                        let _ = tx.send((frame_id, ts));
                    } else {
                        let _ = fallback_ack_tx.send(SessionCommand::FrameAck {
                            frame_id,
                            decoded_at_ms: ts,
                        });
                    }
                }
            }
            // Drop GlobalRefs while thread is still attached to JVM (and before backing Vec drops).
            drop(fallback_audio_buf);
            drop(cb_ref);
        });

    // Dedicated audio JNI callback thread so 50 Hz PCM chunks never contend with video FrameAcks.
    let _ = thread::Builder::new()
        .name("gliff-jni-audio".into())
        .spawn(move || {
            let Ok(mut env) = audio_vm.attach_current_thread() else {
                return;
            };
            set_java_thread_name(&mut env, "gliff-jni-audio");
            let mids = CallbackMethodIds::resolve(&mut env, &audio_cb_ref);
            let mut pinned = PinnedAudioBuffer::new(&mut env, 4096);
            while let Some(pcm) = audio_rx.blocking_recv() {
                dispatch_audio_pcm(&mut env, &audio_cb_ref, &mids, &mut pinned, &pcm);
                if env.exception_check().unwrap_or(false) {
                    let _ = env.exception_describe();
                    let _ = env.exception_clear();
                }
            }
            drop(pinned);
            drop(audio_cb_ref);
        });

    Box::into_raw(Box::new(handle)) as jlong
}

fn dispatch_audio_pcm(
    env: &mut JNIEnv,
    cb: &GlobalRef,
    mids: &CallbackMethodIds,
    pinned: &mut PinnedAudioBuffer,
    pcm: &[u8],
) {
    let len = pcm.len();
    if len == 0 {
        return;
    }
    if pinned.ensure_capacity(env, len).is_none() {
        return;
    }
    pinned.storage[..len].copy_from_slice(pcm);
    let Some(ref jbuf) = pinned.jbuf else {
        return;
    };
    let obj = cb.as_obj();
    if let Some(mid) = mids.on_audio_pcm {
        let args = [
            jvalue { l: jbuf.as_raw() },
            jvalue { i: len as jint },
        ];
        // SAFETY: `mid` matches `(Ljava/nio/ByteBuffer;I)V` on `cb`'s class and `pinned.storage`
        // stays alive and immutable until this synchronous JNI call returns.
        let _ = unsafe {
            env.call_method_unchecked(obj, mid, ReturnType::Primitive(Primitive::Void), &args)
        };
    } else {
        let _ = env.call_method(
            obj,
            "onAudioPcm",
            "(Ljava/nio/ByteBuffer;I)V",
            &[JValue::Object(jbuf.as_obj()), JValue::Int(len as jint)],
        );
    }
}

fn dispatch_event(
    env: &mut JNIEnv,
    cb: &GlobalRef,
    mids: &CallbackMethodIds,
    audio_buf: &mut PinnedAudioBuffer,
    ev: SessionEvent,
) -> bool {
    let obj = cb.as_obj();
    match ev {
        SessionEvent::Connecting => {
            let _ = env.call_method(obj, "onConnecting", "()V", &[]);
            true
        }
        SessionEvent::HostKeyFingerprint(fp) => {
            if let Ok(jfp) = env.new_string(fp) {
                let _ = env.call_method(
                    obj,
                    "onHostKeyFingerprint",
                    "(Ljava/lang/String;)V",
                    &[JValue::Object(&jfp)],
                );
                let _ = env.delete_local_ref(jfp);
            }
            true
        }
        SessionEvent::HostMacAddress(mac) => {
            if let Ok(jmac) = env.new_string(mac) {
                let _ = env.call_method(
                    obj,
                    "onHostMacAddress",
                    "(Ljava/lang/String;)V",
                    &[JValue::Object(&jmac)],
                );
                let _ = env.delete_local_ref(jmac);
            }
            true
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
                let _ = env.delete_local_ref(jout);
                let _ = env.delete_local_ref(jpipe);
            }
            true
        }
        SessionEvent::StreamConfig {
            codec,
            chroma,
            width,
            height,
            view_width,
            view_height,
            scale_milli,
            fps_cap,
            extradata,
            aux_extradata,
        } => {
            let mime = match codec {
                Codec::Av1 => "video/av01",
                Codec::H265 => "video/hevc",
                _ => "video/avc",
            };
            let chroma_label = match chroma {
                ChromaMode::Dual420 => "dual420",
                ChromaMode::Native444 => "native444",
                ChromaMode::Single420 => "single420",
            };
            if let (Ok(jmime), Ok(jchroma), Ok(jextra), Ok(jaux)) = (
                env.new_string(mime),
                env.new_string(chroma_label),
                env.byte_array_from_slice(&extradata),
                env.byte_array_from_slice(&aux_extradata),
            ) {
                let _ = env.call_method(
                    obj,
                    "onStreamConfig",
                    "(Ljava/lang/String;Ljava/lang/String;IIIIII[B[B)V",
                    &[
                        JValue::Object(&jmime),
                        JValue::Object(&jchroma),
                        JValue::Int(width as jint),
                        JValue::Int(height as jint),
                        JValue::Int(view_width as jint),
                        JValue::Int(view_height as jint),
                        JValue::Int(scale_milli as jint),
                        JValue::Int(fps_cap as jint),
                        JValue::Object(&jextra),
                        JValue::Object(&jaux),
                    ],
                );
                let _ = env.delete_local_ref(jmime);
                let _ = env.delete_local_ref(jchroma);
                let _ = env.delete_local_ref(jextra);
                let _ = env.delete_local_ref(jaux);
            }
            true
        }
        SessionEvent::VideoFrame {
            frame_id,
            pts_us,
            keyframe,
            data,
            aux_data,
        } => {
            if data.is_empty() {
                return false;
            }
            // SAFETY: `data` and `aux_data` stay alive for the synchronous duration of
            // `onVideoFrame`, copying straight into MediaCodec input buffers without Java arrays.
            if let Ok(jbuf) =
                unsafe { env.new_direct_byte_buffer(data.as_ptr() as *mut u8, data.len()) }
            {
                let jaux_opt = if !aux_data.is_empty() {
                    unsafe {
                        env.new_direct_byte_buffer(aux_data.as_ptr() as *mut u8, aux_data.len())
                    }
                    .ok()
                } else {
                    None
                };
                let accepted = if let Some(mid) = mids.on_video_frame {
                    let args = [
                        jvalue { j: frame_id as jlong },
                        jvalue { j: pts_us as jlong },
                        jvalue { z: keyframe as jboolean },
                        jvalue { l: jbuf.as_raw() },
                        jvalue {
                            l: jaux_opt
                                .as_ref()
                                .map_or(std::ptr::null_mut(), |b| b.as_raw()),
                        },
                    ];
                    unsafe {
                        env.call_method_unchecked(
                            obj,
                            mid,
                            ReturnType::Primitive(Primitive::Boolean),
                            &args,
                        )
                    }
                    .and_then(|v| v.z())
                    .unwrap_or(false)
                } else {
                    let null_obj = JObject::null();
                    let aux_obj = jaux_opt
                        .as_ref()
                        .map(|b| b.as_ref())
                        .unwrap_or(&null_obj);
                    env.call_method(
                        obj,
                        "onVideoFrame",
                        "(JJZLjava/nio/ByteBuffer;Ljava/nio/ByteBuffer;)Z",
                        &[
                            JValue::Long(frame_id as jlong),
                            JValue::Long(pts_us as jlong),
                            JValue::Bool(keyframe as u8),
                            JValue::Object(&jbuf),
                            JValue::Object(aux_obj),
                        ],
                    )
                    .and_then(|v| v.z())
                    .unwrap_or(false)
                };
                if let Some(jaux) = jaux_opt {
                    let _ = env.delete_local_ref(jaux);
                }
                let _ = env.delete_local_ref(jbuf);
                accepted
            } else {
                false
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
            true
        }
        SessionEvent::CursorPos {
            x,
            y,
            shape_id,
            visible,
        } => {
            if let Some(mid) = mids.on_cursor_pos {
                let args = [
                    jvalue { d: x },
                    jvalue { d: y },
                    jvalue { i: shape_id as jint },
                    jvalue { z: visible as jboolean },
                ];
                let _ = unsafe {
                    env.call_method_unchecked(
                        obj,
                        mid,
                        ReturnType::Primitive(Primitive::Void),
                        &args,
                    )
                };
            } else {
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
            true
        }
        SessionEvent::ClipboardText(text) => {
            if let Ok(jtext) = env.new_string(text) {
                let _ = env.call_method(
                    obj,
                    "onClipboardText",
                    "(Ljava/lang/String;)V",
                    &[JValue::Object(&jtext)],
                );
                let _ = env.delete_local_ref(jtext);
            }
            true
        }
        SessionEvent::ClipboardImage { mime, data } => {
            if let (Ok(jmime), Ok(jdata)) =
                (env.new_string(mime), env.byte_array_from_slice(&data))
            {
                let _ = env.call_method(
                    obj,
                    "onClipboardImage",
                    "(Ljava/lang/String;[B)V",
                    &[JValue::Object(&jmime), JValue::Object(&jdata)],
                );
                let _ = env.delete_local_ref(jmime);
                let _ = env.delete_local_ref(jdata);
            }
            true
        }
        SessionEvent::ClipboardFilesOffered {
            serial,
            names,
            sizes,
        } => {
            if let Ok(str_cls) = env.find_class("java/lang/String") {
                if let (Ok(jnames), Ok(jsizes)) = (
                    env.new_object_array(names.len() as i32, &str_cls, JObject::null()),
                    env.new_long_array(sizes.len() as i32),
                ) {
                    for (i, n) in names.iter().enumerate() {
                        if let Ok(js) = env.new_string(n) {
                            let _ = env.set_object_array_element(&jnames, i as i32, &js);
                            let _ = env.delete_local_ref(js);
                        }
                    }
                    let jlong_sizes: Vec<jlong> = sizes.iter().map(|&s| s as jlong).collect();
                    let _ = env.set_long_array_region(&jsizes, 0, &jlong_sizes);
                    let _ = env.call_method(
                        obj,
                        "onClipboardFilesOffered",
                        "(I[Ljava/lang/String;[J)V",
                        &[
                            JValue::Int(serial as jint),
                            JValue::Object(&jnames),
                            JValue::Object(&jsizes),
                        ],
                    );
                    let _ = env.delete_local_ref(jnames);
                    let _ = env.delete_local_ref(jsizes);
                }
                let _ = env.delete_local_ref(str_cls);
            }
            true
        }
        SessionEvent::ClipboardFileSaved {
            name,
            dest_path,
            size,
        } => {
            if let (Ok(jname), Ok(jpath)) = (env.new_string(name), env.new_string(dest_path)) {
                let _ = env.call_method(
                    obj,
                    "onClipboardFileSaved",
                    "(Ljava/lang/String;Ljava/lang/String;J)V",
                    &[
                        JValue::Object(&jname),
                        JValue::Object(&jpath),
                        JValue::Long(size as jlong),
                    ],
                );
                let _ = env.delete_local_ref(jname);
                let _ = env.delete_local_ref(jpath);
            }
            true
        }
        SessionEvent::AudioPcm(pcm) => {
            dispatch_audio_pcm(env, cb, mids, audio_buf, &pcm);
            true
        }
        SessionEvent::Stats { fps, mbit, rtt_ms } => {
            if let Some(mid) = mids.on_stats {
                let args = [
                    jvalue { f: fps },
                    jvalue { f: mbit },
                    jvalue { f: rtt_ms },
                ];
                let _ = unsafe {
                    env.call_method_unchecked(
                        obj,
                        mid,
                        ReturnType::Primitive(Primitive::Void),
                        &args,
                    )
                };
            } else {
                let _ = env.call_method(
                    obj,
                    "onStats",
                    "(FFF)V",
                    &[
                        JValue::Float(fps),
                        JValue::Float(mbit),
                        JValue::Float(rtt_ms),
                    ],
                );
            }
            true
        }
        SessionEvent::ActionFeedback { message } => {
            if let Ok(jmsg) = env.new_string(message) {
                let _ = env.call_method(
                    obj,
                    "onActionFeedback",
                    "(Ljava/lang/String;)V",
                    &[JValue::Object(&jmsg)],
                );
                let _ = env.delete_local_ref(jmsg);
            }
            true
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
                let _ = env.delete_local_ref(jmsg);
            }
            true
        }
        SessionEvent::Closed => {
            let _ = env.call_method(obj, "onClosed", "()V", &[]);
            true
        }
    }
}

unsafe fn with_handle(handle: jlong, f: impl FnOnce(&SessionHandle)) {
    if handle != 0 {
        let h = &*(handle as *const SessionHandle);
        f(h);
    }
}

#[allow(clippy::too_many_arguments)]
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
    prefer_444: jboolean,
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
        monitor_placement: None,
        prefer_444: prefer_444 != 0,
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
    monitor_side: JString,
    anchor_output: JString,
    prefer_444: jboolean,
    callback: JObject,
) -> jlong {
    let side_raw = get_string(&mut env, monitor_side);
    let anchor_opt = get_opt_string(&mut env, anchor_output);
    let monitor_placement = MonitorSide::parse(&side_raw).map(|side| MonitorPlacement {
        side,
        anchor_output: anchor_opt,
    });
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
        monitor_placement,
        prefer_444: prefer_444 != 0,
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
pub extern "system" fn Java_com_gliff_space_core_NativeBridge_nativeSendClipboardImage(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    mime: JString,
    data: JByteArray,
) {
    let mime = get_string(&mut env, mime);
    if mime.is_empty() || data.is_null() {
        return;
    }
    let Ok(bytes) = env.convert_byte_array(&data) else {
        return;
    };
    if bytes.is_empty() {
        return;
    }
    unsafe {
        with_handle(handle, |h| {
            h.send(SessionCommand::ClipboardImage {
                mime,
                data: Bytes::from(bytes),
            });
        });
    }
}

#[no_mangle]
pub extern "system" fn Java_com_gliff_space_core_NativeBridge_nativeSendClipboardFile(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    name: JString,
    local_path: JString,
) {
    let name = get_string(&mut env, name);
    let local_path = get_string(&mut env, local_path);
    if name.is_empty() || local_path.is_empty() {
        return;
    }
    unsafe {
        with_handle(handle, |h| {
            h.send(SessionCommand::ClipboardFile { name, local_path });
        });
    }
}

#[no_mangle]
pub extern "system" fn Java_com_gliff_space_core_NativeBridge_nativeFetchRemoteClipboardFile(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    serial: jint,
    index: jint,
    dest_path: JString,
) {
    let dest_path = get_string(&mut env, dest_path);
    if dest_path.is_empty() || index < 0 {
        return;
    }
    unsafe {
        with_handle(handle, |h| {
            h.send(SessionCommand::FetchRemoteClipboardFile {
                serial: serial as u32,
                index: index as u32,
                dest_path,
            });
        });
    }
}

#[no_mangle]
pub extern "system" fn Java_com_gliff_space_core_NativeBridge_nativeSetVideoActive(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    active: jboolean,
) {
    unsafe {
        with_handle(handle, |h| {
            h.set_video_active(active != 0);
        });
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
pub extern "system" fn Java_com_gliff_space_core_NativeBridge_nativeSetMicEnabled(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    enabled: jboolean,
) {
    unsafe {
        with_handle(handle, |h| {
            h.send(SessionCommand::SetMicEnabled(enabled != 0));
        });
    }
}

#[no_mangle]
pub extern "system" fn Java_com_gliff_space_core_NativeBridge_nativeSendMicPcm(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    pcm: JByteArray,
    length: jint,
) {
    if pcm.is_null() || length <= 0 {
        return;
    }
    let Ok(mut bytes) = env.convert_byte_array(&pcm) else {
        return;
    };
    let clamped = (length as usize).min(bytes.len());
    bytes.truncate(clamped);
    if bytes.is_empty() {
        return;
    }
    unsafe {
        with_handle(handle, |h| {
            h.send(SessionCommand::MicPcm(Bytes::from(bytes)));
        });
    }
}

#[no_mangle]
pub extern "system" fn Java_com_gliff_space_core_NativeBridge_nativeRunHyprAction(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    action: JString,
) {
    let raw = get_string(&mut env, action);
    let Some(parsed) = HyprAction::parse(&raw) else {
        return;
    };
    unsafe {
        with_handle(handle, |h| {
            h.send(SessionCommand::RunHyprAction(parsed));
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
