//! Журнал: «2006/01/02 15:04:05 текст» в часовом поясе хозяина.
//! На Android дублирует вывод в Logcat (`liblog`) и вращаемый файл в cacheDir.

use std::{
    fs::{self, OpenOptions},
    io::Write,
    path::{Path, PathBuf},
    sync::{Mutex, OnceLock, RwLock},
};

const MAX_ANDROID_LOG_BYTES: u64 = 1_500_000;

static TZ: OnceLock<RwLock<jiff::tz::TimeZone>> = OnceLock::new();
static LOG_FILE: OnceLock<Mutex<Option<PathBuf>>> = OnceLock::new();

fn tz() -> &'static RwLock<jiff::tz::TimeZone> {
    TZ.get_or_init(|| RwLock::new(jiff::tz::TimeZone::UTC))
}

fn log_file_slot() -> &'static Mutex<Option<PathBuf>> {
    LOG_FILE.get_or_init(|| Mutex::new(None))
}

pub fn set_timezone(name: &str) {
    if let Ok(z) = jiff::tz::TimeZone::get(name) {
        *tz().write().unwrap() = z;
    }
}

pub fn set_log_file(path: Option<PathBuf>) {
    *log_file_slot().lock().unwrap() = path;
}

#[cfg(target_os = "android")]
#[link(name = "log")]
unsafe extern "C" {
    fn __android_log_write(
        prio: std::ffi::c_int,
        tag: *const std::ffi::c_char,
        text: *const std::ffi::c_char,
    ) -> std::ffi::c_int;
}

#[cfg(target_os = "android")]
fn write_logcat(level: log::Level, line: &str) {
    use std::ffi::CString;
    let prio = match level {
        log::Level::Error => 6,
        log::Level::Warn => 5,
        log::Level::Info => 4,
        log::Level::Debug => 3,
        log::Level::Trace => 2,
    };
    let clean = line.trim_end_matches('\n').replace('\0', " ");
    if let Ok(msg) = CString::new(clean) {
        unsafe {
            __android_log_write(prio, c"JarvisCore".as_ptr(), msg.as_ptr());
        }
    }
}

fn append_file(path: &Path, line: &str) {
    if let Ok(meta) = fs::metadata(path)
        && meta.len() > MAX_ANDROID_LOG_BYTES
    {
        let prev = path.with_extension("log.prev");
        let _ = fs::remove_file(&prev);
        let _ = fs::rename(path, &prev);
    }
    if let Some(parent) = path.parent() {
        let _ = fs::create_dir_all(parent);
    }
    if let Ok(mut f) = OpenOptions::new().create(true).append(true).open(path) {
        let _ = f.write_all(line.as_bytes());
    }
}

struct Logger;

impl log::Log for Logger {
    fn enabled(&self, m: &log::Metadata) -> bool {
        m.level() <= log::Level::Info && m.target().starts_with("jarvis")
    }

    fn log(&self, r: &log::Record) {
        if !self.enabled(r.metadata()) {
            return;
        }
        let now = jiff::Timestamp::now().to_zoned(tz().read().unwrap().clone());
        let line = format!("{} {}\n", now.strftime("%Y/%m/%d %H:%M:%S"), r.args());
        #[cfg(target_os = "android")]
        write_logcat(r.level(), &line);
        #[cfg(not(target_os = "android"))]
        let _ = std::io::stderr().lock().write_all(line.as_bytes());

        if let Some(path) = log_file_slot().lock().unwrap().as_ref() {
            append_file(path, &line);
        }
    }

    fn flush(&self) {}
}

pub fn init() {
    static L: Logger = Logger;
    let _ = log::set_logger(&L);
    log::set_max_level(log::LevelFilter::Info);
}