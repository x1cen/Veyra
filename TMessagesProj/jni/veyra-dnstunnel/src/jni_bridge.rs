use crate::config::TunnelConfig;
use crate::engine::TunnelEngine;
use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jint, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::sync::OnceLock;

static ENGINE: OnceLock<Result<TunnelEngine, String>> = OnceLock::new();

fn init_logger() {
    #[cfg(target_os = "android")]
    {
        static INIT: OnceLock<()> = OnceLock::new();
        INIT.get_or_init(|| {
            android_logger::init_once(
                android_logger::Config::default()
                    .with_max_level(log::LevelFilter::Info)
                    .with_tag("VeyraDnsTunnel"),
            );
        });
    }
}

fn engine() -> Result<&'static TunnelEngine, String> {
    init_logger();
    match ENGINE.get_or_init(TunnelEngine::new) {
        Ok(e) => Ok(e),
        Err(e) => Err(e.clone()),
    }
}

fn to_jstring(env: &JNIEnv, value: &str) -> jstring {
    env.new_string(value)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_org_veyra_client_dnstunnel_VeyraDnsBridge_nativeStart(
    mut env: JNIEnv,
    _class: JClass,
    config_json: JString,
) -> jint {
    let eng = match engine() {
        Ok(e) => e,
        Err(e) => {
            log::error!("Engine init failed: {e}");
            return -1;
        }
    };
    let json_str: String = match env.get_string(&config_json) {
        Ok(s) => s.into(),
        Err(_) => return -2,
    };
    let cfg: TunnelConfig = match serde_json::from_str(&json_str) {
        Ok(c) => c,
        Err(e) => {
            log::error!("Invalid tunnel config JSON: {e}");
            return -3;
        }
    };
    match eng.start(cfg) {
        Ok(port) => port as jint,
        Err(e) => {
            log::error!("Tunnel start failed: {e}");
            -4
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_org_veyra_client_dnstunnel_VeyraDnsBridge_nativeStop(
    _env: JNIEnv,
    _class: JClass,
) {
    if let Ok(eng) = engine() {
        eng.stop();
    }
}

#[no_mangle]
pub extern "system" fn Java_org_veyra_client_dnstunnel_VeyraDnsBridge_nativeIsRunning(
    _env: JNIEnv,
    _class: JClass,
) -> jboolean {
    match engine() {
        Ok(eng) if eng.is_running() => JNI_TRUE,
        _ => JNI_FALSE,
    }
}

#[no_mangle]
pub extern "system" fn Java_org_veyra_client_dnstunnel_VeyraDnsBridge_nativeGetStatsJson(
    env: JNIEnv,
    _class: JClass,
) -> jstring {
    match engine() {
        Ok(eng) => {
            let snap = eng.metrics_snapshot();
            let json = serde_json::to_string(&snap).unwrap_or_else(|_| "{}".to_string());
            to_jstring(&env, &json)
        }
        Err(e) => {
            let fallback = format!(r#"{{"state":"error","last_error":"{}"}}"#, e.replace('"', "'"));
            to_jstring(&env, &fallback)
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_org_veyra_client_dnstunnel_VeyraDnsBridge_nativeGetLastError(
    env: JNIEnv,
    _class: JClass,
) -> jstring {
    match engine() {
        Ok(eng) => to_jstring(&env, &eng.last_error()),
        Err(e) => to_jstring(&env, &e),
    }
}

#[no_mangle]
pub extern "system" fn Java_org_veyra_client_dnstunnel_VeyraDnsBridge_nativeSetBackground(
    _env: JNIEnv,
    _class: JClass,
    background: jboolean,
) {
    if let Ok(eng) = engine() {
        eng.set_background(background != JNI_FALSE);
    }
}

#[no_mangle]
pub extern "system" fn Java_org_veyra_client_dnstunnel_VeyraDnsBridge_nativeRebindNetwork(
    _env: JNIEnv,
    _class: JClass,
) {
    if let Ok(eng) = engine() {
        eng.rebind_network();
    }
}

#[no_mangle]
pub extern "system" fn Java_org_veyra_client_dnstunnel_VeyraDnsBridge_nativeProbeResolver(
    mut env: JNIEnv,
    _class: JClass,
    resolver: JString,
    domain: JString,
    timeout_ms: jint,
) -> jstring {
    let Ok(eng) = engine() else {
        return to_jstring(&env, r#"{"reachable":false,"error":"engine unavailable"}"#);
    };
    let res_str: String = env.get_string(&resolver).map(|s| s.into()).unwrap_or_default();
    let dom_str: String = env.get_string(&domain).map(|s| s.into()).unwrap_or_default();
    let result = eng.probe_resolver(&res_str, &dom_str, timeout_ms.max(300) as u64);
    let json = serde_json::to_string(&result).unwrap_or_else(|_| "{}".to_string());
    to_jstring(&env, &json)
}
