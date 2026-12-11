use serde_json::{json, Value};
use std::sync::{Mutex, OnceLock};

pub const MAX_CLIPBOARD_TEXT_BYTES: usize = 16_384;

pub fn clipboard_read_text() -> Result<String, String> {
    let mut clipboard =
        arboard::Clipboard::new().map_err(|_| "Could not access the desktop clipboard.")?;
    let text = clipboard
        .get_text()
        .map_err(|_| "Copy some text first, then try again.")?;
    if text.len() > MAX_CLIPBOARD_TEXT_BYTES {
        return Err("Clipboard text exceeds the 16 KiB limit.".into());
    }
    if text.is_empty() {
        return Err("Copy some text first, then try again.".into());
    }
    Ok(text)
}

pub fn clipboard_write(text: &str) -> Result<(), String> {
    if text.len() > MAX_CLIPBOARD_TEXT_BYTES {
        return Err("Clipboard text exceeds its limit".into());
    }
    arboard::Clipboard::new()
        .and_then(|mut clipboard| clipboard.set_text(text))
        .map_err(|_| "Could not write to the desktop clipboard.".into())
}

pub fn supports_clipboard_images() -> bool {
    arboard::Clipboard::new().is_ok()
}

pub fn clipboard_write_bytes(bytes: &[u8], mime: Option<&str>) -> Result<(), String> {
    use image::{ImageFormat, ImageReader, Limits};
    let format = match mime {
        Some("image/png") => ImageFormat::Png,
        Some("image/jpeg") => ImageFormat::Jpeg,
        Some("image/webp") => ImageFormat::WebP,
        Some("image/gif") => ImageFormat::Gif,
        _ => return Err("Clipboard image format is unsupported.".into()),
    };
    let mut reader = ImageReader::with_format(std::io::Cursor::new(bytes), format);
    let mut limits = Limits::default();
    limits.max_image_width = Some(8192);
    limits.max_image_height = Some(8192);
    limits.max_alloc = Some(64 * 1024 * 1024);
    reader.limits(limits);
    let image = reader
        .decode()
        .map_err(|_| "Could not decode the clipboard image.")?
        .into_rgba8();
    let (width, height) = image.dimensions();
    arboard::Clipboard::new()
        .and_then(|mut clipboard| {
            clipboard.set_image(arboard::ImageData {
                width: width as usize,
                height: height as usize,
                bytes: image.into_raw().into(),
            })
        })
        .map_err(|_| "Could not write to the desktop clipboard.".into())
}

pub fn valid_power_profile(_: &str) -> bool {
    false
}

pub fn set_power_profile(_: &str) -> bool {
    false
}

pub fn laptop_status() -> Value {
    static SYSTEM: OnceLock<Mutex<sysinfo::System>> = OnceLock::new();
    let metrics = SYSTEM.get_or_init(|| {
        let mut system = sysinfo::System::new();
        system.refresh_cpu_usage();
        Mutex::new(system)
    });
    let (cpu, used, total) = metrics
        .lock()
        .ok()
        .map_or((None, None, None), |mut system| {
            system.refresh_memory();
            system.refresh_cpu_usage();
            (
                Some(system.global_cpu_usage()),
                Some(system.used_memory()),
                Some(system.total_memory()),
            )
        });
    json!({"battery": battery(), "power_profile": null, "power_profiles": [],
        "internet": "unknown", "cpu_percent": cpu, "ram_used_bytes": used, "ram_total_bytes": total})
}

#[cfg(windows)]
pub fn battery() -> Option<Value> {
    use windows::Win32::System::Power::{GetSystemPowerStatus, SYSTEM_POWER_STATUS};
    let mut power = SYSTEM_POWER_STATUS::default();
    // The API writes exactly one SYSTEM_POWER_STATUS to this initialized buffer.
    unsafe { GetSystemPowerStatus(&mut power) }.ok()?;
    (power.BatteryLifePercent <= 100 && power.BatteryFlag != 255 && power.BatteryFlag & 128 == 0)
        .then(|| json!({"level": power.BatteryLifePercent, "charging": power.BatteryFlag & 8 != 0}))
}

#[cfg(target_os = "macos")]
pub fn battery() -> Option<Value> {
    let result = std::process::Command::new("/usr/bin/pmset")
        .args(["-g", "batt"])
        .output()
        .ok()?;
    if !result.status.success() || result.stdout.len() > 4096 {
        return None;
    }
    let output = std::str::from_utf8(&result.stdout).ok()?;
    let battery = output
        .lines()
        .find(|line| line.contains("InternalBattery"))?;
    let (level, status) = battery.split_once("%;")?;
    let level = level.split_whitespace().last()?.parse::<u8>().ok()?;
    (level <= 100)
        .then(|| json!({"level": level, "charging": status.trim_start().starts_with("charging;")}))
}

#[cfg(windows)]
pub fn unlocked() -> bool {
    use windows::{core::PWSTR, Win32::System::RemoteDesktop::*};
    let mut buffer = PWSTR::null();
    let mut bytes = 0;
    // WTS allocates an aligned WTSINFOEXW buffer and requires WTSFreeMemory.
    unsafe {
        if WTSQuerySessionInformationW(
            None,
            WTS_CURRENT_SESSION,
            WTSSessionInfoEx,
            &mut buffer,
            &mut bytes,
        )
        .is_err()
        {
            return false;
        }
        let unlocked =
            !buffer.is_null() && bytes as usize >= std::mem::size_of::<WTSINFOEXW>() && {
                let info = &*buffer.0.cast::<WTSINFOEXW>();
                info.Level == 1 && {
                    let session = info.Data.WTSInfoExLevel1;
                    session.SessionState == WTSActive
                        && session.SessionFlags == WTS_SESSIONSTATE_UNLOCK as i32
                }
            };
        WTSFreeMemory(buffer.0.cast());
        unlocked
    }
}

#[cfg(target_os = "macos")]
static FOCUSED: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);

#[cfg(target_os = "macos")]
pub fn set_focused(focused: bool) {
    FOCUSED.store(focused, std::sync::atomic::Ordering::Release);
}

#[cfg(target_os = "macos")]
pub fn unlocked() -> bool {
    // Only reveal private app content while Pingly has foreground focus.
    FOCUSED.load(std::sync::atomic::Ordering::Acquire)
}
