use jni::{
    JNIEnv,
    objects::{JClass, JIntArray, JShortArray, JString},
    sys::{jboolean, jint, jstring},
};
use serde::Deserialize;
use serde_json::json;
use std::{
    path::PathBuf,
    sync::{Mutex, OnceLock},
    thread::{self, JoinHandle},
    time::Duration,
};
use tokio::sync::{oneshot, watch};

#[derive(Deserialize)]
struct StartPayload {
    data_dir: String,
    cache_dir: String,
    native_lib_dir: String,
    listen: String,
    #[serde(default)]
    listen_explicit: bool,
    #[serde(default)]
    mode: String,
}

struct RuntimeSlot {
    state: String,
    port: u16,
    mode: String,
    last_error: String,
    shutdown: Option<watch::Sender<bool>>,
    worker: Option<JoinHandle<()>>,
}

impl Default for RuntimeSlot {
    fn default() -> Self {
        Self {
            state: "STOPPED".into(),
            port: 0,
            mode: "hybrid".into(),
            last_error: String::new(),
            shutdown: None,
            worker: None,
        }
    }
}

fn slot() -> &'static Mutex<RuntimeSlot> {
    static SLOT: OnceLock<Mutex<RuntimeSlot>> = OnceLock::new();
    SLOT.get_or_init(|| Mutex::new(RuntimeSlot::default()))
}

fn start_internal(raw_json: &str) -> Result<u16, String> {
    let payload: StartPayload =
        serde_json::from_str(raw_json).map_err(|e| format!("Invalid config JSON: {e}"))?;
    let companion_only = payload.mode.eq_ignore_ascii_case("companion");
    let mode_label = if payload.mode.is_empty() {
        "hybrid".to_string()
    } else {
        payload.mode.to_ascii_lowercase()
    };

    {
        let g = slot().lock().unwrap();
        if g.state == "RUNNING" && g.port > 0 {
            return Ok(g.port);
        }
    }

    let (stop_tx, stop_rx) = watch::channel(false);
    let (bound_tx, bound_rx) = oneshot::channel::<Result<u16, String>>();
    let bound_tx_cell = std::sync::Arc::new(Mutex::new(Some(bound_tx)));

    let cfg = jarvis_core::EmbeddedConfig {
        data_dir: PathBuf::from(&payload.data_dir),
        cache_dir: PathBuf::from(&payload.cache_dir),
        listen: payload.listen,
        listen_explicit: payload.listen_explicit,
        companion_only,
        native_lib_dir: (!payload.native_lib_dir.is_empty())
            .then(|| PathBuf::from(&payload.native_lib_dir)),
    };

    {
        let mut g = slot().lock().unwrap();
        g.state = "STARTING".into();
        g.port = 0;
        g.mode = mode_label;
        g.last_error.clear();
        g.shutdown = Some(stop_tx);
    }

    let bound_tx_err = bound_tx_cell.clone();
    let handle = thread::Builder::new()
        .name("jarvis-core-main".into())
        .stack_size(2 * 1024 * 1024)
        .spawn(move || {
            let rt = match tokio::runtime::Builder::new_multi_thread()
                .worker_threads(2)
                .max_blocking_threads(8)
                .thread_stack_size(1024 * 1024)
                .enable_all()
                .build()
            {
                Ok(rt) => rt,
                Err(e) => {
                    let msg = format!("tokio build failed: {e}");
                    if let Some(tx) = bound_tx_err.lock().unwrap().take() {
                        let _ = tx.send(Err(msg.clone()));
                    }
                    let mut g = slot().lock().unwrap();
                    g.state = "ERROR".into();
                    g.last_error = msg;
                    return;
                }
            };

            let bound_tx_ok = bound_tx_cell.clone();
            let res = rt.block_on(jarvis_core::run_embedded(cfg, stop_rx, move |port| {
                {
                    let mut g = slot().lock().unwrap();
                    g.state = "RUNNING".into();
                    g.port = port;
                    g.last_error.clear();
                }
                if let Some(tx) = bound_tx_ok.lock().unwrap().take() {
                    let _ = tx.send(Ok(port));
                }
            }));

            match res {
                Ok(()) => {
                    let mut g = slot().lock().unwrap();
                    g.state = "STOPPED".into();
                    g.port = 0;
                    g.shutdown = None;
                }
                Err(err) => {
                    if let Some(tx) = bound_tx_err.lock().unwrap().take() {
                        let _ = tx.send(Err(err.clone()));
                    }
                    let mut g = slot().lock().unwrap();
                    g.state = "ERROR".into();
                    g.port = 0;
                    g.last_error = err;
                    g.shutdown = None;
                }
            }
        })
        .map_err(|e| format!("spawn failed: {e}"))?;

    {
        let mut g = slot().lock().unwrap();
        g.worker = Some(handle);
    }

    match bound_rx.blocking_recv() {
        Ok(Ok(port)) => Ok(port),
        Ok(Err(e)) => Err(e),
        Err(_) => Err("Core thread exited before binding HTTP port".into()),
    }
}

fn stop_internal() -> bool {
    let worker = {
        let mut g = slot().lock().unwrap();
        if let Some(tx) = g.shutdown.take() {
            let _ = tx.send(true);
        }
        g.worker.take()
    };
    if let Some(handle) = worker {
        let _ = handle.join();
    }
    let mut g = slot().lock().unwrap();
    g.state = "STOPPED".into();
    g.port = 0;
    true
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_alicebridge_jarvis_JarvisNative_nativeStartCore<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    config_json: JString<'local>,
) -> jint {
    let raw: String = match env.get_string(&config_json) {
        Ok(s) => s.into(),
        Err(_) => return -2,
    };
    match start_internal(&raw) {
        Ok(port) => port as jint,
        Err(err) => {
            let mut g = slot().lock().unwrap();
            g.state = "ERROR".into();
            g.last_error = err;
            -1
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_alicebridge_jarvis_JarvisNative_nativeStopCore<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jboolean {
    u8::from(stop_internal())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_alicebridge_jarvis_JarvisNative_nativeGetStatusJson<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    let payload = {
        let g = slot().lock().unwrap();
        json!({
            "schema": 1,
            "state": g.state,
            "port": g.port,
            "mode": g.mode,
            "last_error": g.last_error,
        })
        .to_string()
    };
    env.new_string(payload)
        .map(JString::into_raw)
        .unwrap_or(std::ptr::null_mut())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_alicebridge_jarvis_JarvisNative_nativeSetAudioMode<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    mode: JString<'local>,
) -> jboolean {
    let raw: String = match env.get_string(&mode) {
        Ok(s) => s.into(),
        Err(_) => return 0,
    };
    let companion = raw.eq_ignore_ascii_case("companion");
    #[cfg(target_os = "android")]
    jarvis_core::android_set_companion_mode(companion);
    #[cfg(not(target_os = "android"))]
    let _ = companion;
    slot().lock().unwrap().mode = raw.to_ascii_lowercase();
    1
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_alicebridge_jarvis_JarvisNative_nativePushMicPcm<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    samples: JShortArray<'local>,
    length: jint,
) -> jboolean {
    if length <= 0 || length > 16_000 {
        return 0;
    }
    let mut buf = vec![0i16; length as usize];
    if env.get_short_array_region(&samples, 0, &mut buf).is_err() {
        return 0;
    }
    #[cfg(target_os = "android")]
    {
        u8::from(jarvis_core::android_push_mic_pcm(&buf))
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = buf;
        0
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_alicebridge_jarvis_JarvisNative_nativePollPlaybackPcm<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    out_buffer: JShortArray<'local>,
    out_meta: JIntArray<'local>,
    timeout_ms: jint,
) -> jint {
    let cap = match env.get_array_length(&out_buffer) {
        Ok(len) if len > 0 => (len as usize).min(48_000),
        _ => return -1,
    };
    #[cfg(target_os = "android")]
    {
        let mut buf = vec![0i16; cap];
        let timeout = Duration::from_millis(timeout_ms.clamp(10, 1000) as u64);
        let Some((count, rate, gen_id)) = jarvis_core::android_poll_playback(&mut buf, timeout)
        else {
            return -1;
        };
        if count > 0 && env.set_short_array_region(&out_buffer, 0, &buf[..count]).is_err() {
            return -1;
        }
        let meta = [rate as i32, (gen_id & 0x7fff_ffff) as i32];
        let _ = env.set_int_array_region(&out_meta, 0, &meta);
        count as jint
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = (cap, out_meta, timeout_ms);
        -1
    }
}