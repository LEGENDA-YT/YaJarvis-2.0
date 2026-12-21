//! Какая это колонка: по дереву устройств и настройкам Алисы; на Android — профиль приложения.

#[cfg(not(target_os = "android"))]
use std::sync::OnceLock;

pub use jarvis_station::model::Model;
#[cfg(not(target_os = "android"))]
pub use jarvis_station::model::detect;

#[cfg(target_os = "android")]
pub fn station_model() -> &'static Model {
    static M: Model = Model {
        id: "android",
        name: "Android (YaJarvis-2.0)",
    };
    &M
}

#[cfg(not(target_os = "android"))]
pub fn station_model() -> &'static Model {
    static M: OnceLock<Model> = OnceLock::new();
    M.get_or_init(|| {
        let read = |p: &str| std::fs::read_to_string(p).unwrap_or_default();
        // тип устройства Алисы (quasar.cfg: "deviceType") — запасной признак
        let cfg = read("/system/vendor/quasar/quasar.cfg");
        let product = cfg
            .find("\"deviceType\"")
            .and_then(|i| {
                let rest = &cfg[i + 12..];
                let rest = &rest[rest.find(':')? + 1..];
                let rest = &rest[rest.find('"')? + 1..];
                Some(rest[..rest.find('"')?].to_string())
            })
            .unwrap_or_default();
        detect(
            &read("/proc/device-tree/compatible"),
            &read("/proc/device-tree/amlogic-dt-id"),
            &product,
            &read("/proc/device-tree/model"),
        )
    })
}