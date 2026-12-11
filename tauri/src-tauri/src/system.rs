use serde_json::{json, Value};
use socket2::{Domain, SockAddr, Socket, Type};
use std::{
    fs,
    io::{Read, Write},
    net::Ipv4Addr,
    os::unix::fs::PermissionsExt,
    path::Path,
    process::{Command, Stdio},
    time::Duration,
};
pub const MAX_CLIPBOARD_TEXT_BYTES: usize = 16_384;

pub fn tailscale_address() -> Option<Ipv4Addr> {
    if !std::path::Path::new("/usr/bin/tailscale").is_file() {
        return None;
    }
    let output = Command::new("/usr/bin/timeout")
        .args([
            "--kill-after=1s",
            "1s",
            "/usr/bin/tailscale",
            "status",
            "--json",
            "--peers=false",
        ])
        .stdin(Stdio::null())
        .stderr(Stdio::null())
        .output()
        .ok()?;
    if !output.status.success() || output.stdout.len() > 32_768 {
        return None;
    }
    tailscale_self_address(&serde_json::from_slice(&output.stdout).ok()?)
}

fn tailscale_self_address(status: &Value) -> Option<Ipv4Addr> {
    status["Self"]["TailscaleIPs"]
        .as_array()?
        .iter()
        .filter_map(|address| address.as_str()?.parse::<Ipv4Addr>().ok())
        .find(|address| {
            let [first, second, ..] = address.octets();
            first == 100 && (64..128).contains(&second)
        })
}

#[cfg(test)]
mod tailscale_tests {
    use super::*;

    #[test]
    fn only_advertises_the_local_enrolled_tailnet_ip() {
        let status = json!({
            "BackendState": "Stopped",
            "Self": {"TailscaleIPs": ["192.0.2.10", "fd7a:115c:a1e0::1", "100.64.1.2"]},
            "Peer": {"example": {"TailscaleIPs": ["100.64.1.3"]}}
        });
        assert_eq!(
            tailscale_self_address(&status),
            Some(Ipv4Addr::new(100, 64, 1, 2))
        );
        assert_eq!(
            tailscale_self_address(&json!({"Peer": status["Peer"]})),
            None
        );
    }
}

pub fn battery() -> Option<Value> {
    for entry in fs::read_dir("/sys/class/power_supply").ok()?.flatten() {
        let path = entry.path();
        if fs::read_to_string(path.join("type")).ok()?.trim() != "Battery" {
            continue;
        }
        let level = fs::read_to_string(path.join("capacity"))
            .ok()?
            .trim()
            .parse::<u8>()
            .ok()?;
        if level > 100 {
            return None;
        }
        let charging = fs::read_to_string(path.join("status")).ok()?.trim() == "Charging";
        return Some(json!({"level":level,"charging":charging}));
    }
    None
}
pub fn clipboard_read_text() -> Result<String, String> {
    let (program, args): (&str, &[&str]) = if std::env::var_os("WAYLAND_DISPLAY").is_some() {
        ("/usr/bin/wl-paste", &["--no-newline", "--type", "text"])
    } else {
        (
            "/usr/bin/xclip",
            &["-selection", "clipboard", "-target", "UTF8_STRING", "-out"],
        )
    };
    if !std::path::Path::new(program).is_file() {
        return Err(
            "Install wl-clipboard on Wayland or xclip on X11 to send the system clipboard.".into(),
        );
    }
    let mut child = Command::new("/usr/bin/timeout")
        .args(["--kill-after=1s", "3s", program])
        .args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()
        .map_err(|_| "Could not access the desktop clipboard.")?;
    let mut bytes = Vec::new();
    let read = child
        .stdout
        .take()
        .expect("piped stdout")
        .take((MAX_CLIPBOARD_TEXT_BYTES + 1) as u64)
        .read_to_end(&mut bytes);
    let status = child
        .wait()
        .map_err(|_| "Could not read the desktop clipboard.")?;
    if bytes.len() > MAX_CLIPBOARD_TEXT_BYTES {
        return Err("Clipboard text exceeds the 16 KiB limit.".into());
    }
    read.map_err(|_| "Could not read the desktop clipboard.")?;
    if matches!(status.code(), Some(124 | 137)) {
        return Err("The clipboard did not respond. Copy the text again and retry.".into());
    }
    if !status.success() || bytes.is_empty() {
        return Err("Copy some text first, then try again.".into());
    }
    String::from_utf8(bytes).map_err(|_| "The clipboard does not contain UTF-8 text.".into())
}

pub fn clipboard_write(text: &str) -> Result<(), String> {
    if text.len() > MAX_CLIPBOARD_TEXT_BYTES {
        return Err("Clipboard text exceeds its limit".into());
    }
    clipboard_write_bytes(text.as_bytes(), None)
}
fn local_socket_reachable(path: impl AsRef<Path>) -> bool {
    SockAddr::unix(path)
        .and_then(|addr| {
            let socket = Socket::new(Domain::UNIX, Type::STREAM, None)?;
            socket.connect_timeout(&addr, Duration::from_millis(100))?;
            if let Some(err) = socket.take_error()? {
                return Err(err);
            }
            socket.peer_addr().map(|_| true)
        })
        .unwrap_or(false)
}

fn clipboard_image_writer() -> Option<&'static str> {
    let executable = |program| {
        fs::metadata(program)
            .is_ok_and(|meta| meta.is_file() && meta.permissions().mode() & 0o111 != 0)
    };
    let wayland = std::env::var_os("WAYLAND_DISPLAY").filter(|name| !name.is_empty());
    if executable("/usr/bin/wl-copy")
        && wayland.is_some_and(|display| {
            let display = Path::new(&display);
            if display.is_absolute() {
                return local_socket_reachable(display);
            }
            std::env::var_os("XDG_RUNTIME_DIR")
                .is_some_and(|dir| local_socket_reachable(Path::new(&dir).join(display)))
        })
    {
        return Some("/usr/bin/wl-copy");
    }
    if !executable("/usr/bin/xclip") {
        return None;
    }
    let display = std::env::var("DISPLAY").ok()?;
    if let Some(local) = display
        .strip_prefix(':')
        .or_else(|| display.strip_prefix("unix:"))
    {
        let number = local.split('.').next()?;
        if number.is_empty() || !number.bytes().all(|byte| byte.is_ascii_digit()) {
            return None;
        }
        let path = format!("/tmp/.X11-unix/X{number}");
        let live = local_socket_reachable(&path) || local_socket_reachable(format!("\0{path}"));
        return live.then_some("/usr/bin/xclip");
    }
    // Forwarded X11 sessions use a TCP display. Let Xlib verify its address and
    // credentials within a deadline when the display utility is installed.
    if !executable("/usr/bin/xdpyinfo") {
        return None;
    }
    Command::new("/usr/bin/timeout")
        .args(["--kill-after=1s", "1s", "/usr/bin/xdpyinfo"])
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .status()
        .is_ok_and(|status| status.success())
        .then_some("/usr/bin/xclip")
}

pub fn supports_clipboard_images() -> bool {
    clipboard_image_writer().is_some()
}

pub fn clipboard_write_bytes(bytes: &[u8], mime: Option<&str>) -> Result<(), String> {
    let program = if mime.is_some() {
        clipboard_image_writer().ok_or("Images need an active desktop clipboard")?
    } else if std::env::var_os("WAYLAND_DISPLAY").is_some() {
        "/usr/bin/wl-copy"
    } else {
        "/usr/bin/xclip"
    };
    if !Path::new(program).is_file() {
        return Err("Install wl-clipboard (Wayland) or xclip (X11), or copy text manually".into());
    }
    let mut command = Command::new("/usr/bin/timeout");
    command.arg("3s").arg(program);
    if program.ends_with("xclip") {
        command.args(["-selection", "clipboard"]);
        if let Some(mime) = mime {
            command.args(["-target", mime]);
        }
    } else if let Some(mime) = mime {
        command.args(["--type", mime]);
    }
    let mut child = command
        .stdin(Stdio::piped())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
        .map_err(|_| "Could not access desktop clipboard")?;
    child
        .stdin
        .take()
        .ok_or("Clipboard unavailable")?
        .write_all(bytes)
        .map_err(|_| "Could not write clipboard")?;
    if !child
        .wait()
        .map_err(|_| "Could not write clipboard")?
        .success()
    {
        return Err("Clipboard service unavailable".into());
    }
    Ok(())
}

/// Read local status through bounded, fixed commands; never probe internet hosts.
fn status_command(program: &str, args: &[&str]) -> Option<String> {
    let result = Command::new("/usr/bin/timeout")
        .arg("2s")
        .arg(program)
        .args(args)
        .output()
        .ok()?;
    if !result.status.success() || result.stdout.len() > 8192 {
        return None;
    }
    String::from_utf8(result.stdout)
        .ok()
        .map(|v| v.trim().to_string())
}

pub fn valid_power_profile(value: &str) -> bool {
    matches!(value, "power-saver" | "balanced" | "performance")
}

pub fn laptop_status() -> Value {
    start_metrics();
    let cpu = SYSTEM_CPU.lock().ok().and_then(|value| *value);
    let memory = fs::read_to_string("/proc/meminfo")
        .ok()
        .and_then(|text| memory_usage(&text));
    let profile =
        status_command("/usr/bin/powerprofilesctl", &["get"]).filter(|v| valid_power_profile(v));
    let available = status_command("/usr/bin/powerprofilesctl", &["list"]).unwrap_or_default();
    let profiles: Vec<&str> = ["power-saver", "balanced", "performance"]
        .into_iter()
        .filter(|value| {
            available
                .lines()
                .any(|line| line.trim().trim_start_matches('*').trim() == format!("{value}:"))
        })
        .collect();
    let internet = status_command("/usr/bin/nmcli", &["-t", "-f", "CONNECTIVITY", "general"])
        .filter(|v| {
            matches!(
                v.as_str(),
                "full" | "limited" | "portal" | "none" | "unknown"
            )
        });
    json!({"battery":battery(), "power_profile":profile, "power_profiles":profiles,
        "internet":internet.unwrap_or_else(|| "unknown".into()),"cpu_percent":cpu,
        "ram_used_bytes":memory.map(|(used,_)|used),"ram_total_bytes":memory.map(|(_,total)|total)})
}

pub fn set_power_profile(value: &str) -> bool {
    valid_power_profile(value)
        && status_command("/usr/bin/powerprofilesctl", &["set", value]).is_some()
}

#[cfg(test)]
mod profile_tests {
    #[test]
    fn only_explicit_profiles_are_accepted() {
        for value in ["power-saver", "balanced", "performance"] {
            assert!(super::valid_power_profile(value));
        }
        for value in ["", "performance; reboot", "sleep", "--help", "BALANCED"] {
            assert!(!super::valid_power_profile(value));
        }
    }
}

#[derive(Clone, Copy)]
struct CpuCounters {
    total: u64,
    idle: u64,
}
fn cpu_counters(text: &str) -> Option<CpuCounters> {
    let line = text.lines().next()?;
    let mut fields = line.split_whitespace();
    if fields.next()? != "cpu" {
        return None;
    }
    let values: Vec<u64> = fields
        .take(8)
        .map(str::parse)
        .collect::<Result<_, _>>()
        .ok()?;
    if values.len() < 4 {
        return None;
    }
    Some(CpuCounters {
        total: values.iter().sum(),
        idle: values[3] + values.get(4).copied().unwrap_or(0),
    })
}
fn cpu_usage(previous: CpuCounters, current: CpuCounters) -> Option<f64> {
    let total = current.total.checked_sub(previous.total)?;
    let idle = current.idle.checked_sub(previous.idle)?;
    if total == 0 || idle > total {
        return None;
    }
    Some((total - idle) as f64 * 100.0 / total as f64)
}
static SYSTEM_CPU: std::sync::Mutex<Option<f64>> = std::sync::Mutex::new(None);
static METRICS_STARTED: std::sync::Once = std::sync::Once::new();
pub fn start_metrics() {
    METRICS_STARTED.call_once(|| {
        std::thread::spawn(|| {
            let mut previous = fs::read_to_string("/proc/stat")
                .ok()
                .and_then(|text| cpu_counters(&text));
            loop {
                std::thread::sleep(std::time::Duration::from_secs(2));
                let current = fs::read_to_string("/proc/stat")
                    .ok()
                    .and_then(|text| cpu_counters(&text));
                if let Ok(mut value) = SYSTEM_CPU.lock() {
                    *value = previous.zip(current).and_then(|(p, c)| cpu_usage(p, c));
                }
                previous = current;
            }
        });
    });
}
fn memory_usage(text: &str) -> Option<(u64, u64)> {
    let value = |name: &str| {
        text.lines().find_map(|line| {
            let mut fields = line.split_whitespace();
            if fields.next()? != name {
                return None;
            }
            fields.next()?.parse::<u64>().ok()?.checked_mul(1024)
        })
    };
    let total = value("MemTotal:")?;
    let available = value("MemAvailable:")?;
    if total == 0 || available > total {
        return None;
    }
    Some((total - available, total))
}
#[cfg(test)]
mod system_metrics_tests {
    use super::*;
    #[test]
    fn cpu_delta_ignores_guest_double_counting_and_rejects_resets() {
        let first = cpu_counters("cpu 10 0 10 80 0 0 0 0 999 999").unwrap();
        let second = cpu_counters("cpu 30 0 30 140 0 0 0 0 999 999").unwrap();
        assert_eq!(cpu_usage(first, second), Some(40.0));
        assert!(cpu_usage(second, first).is_none());
        assert!(cpu_usage(first, first).is_none());
    }
    #[test]
    fn ram_uses_available_instead_of_treating_reclaimable_cache_as_used() {
        assert_eq!(
            memory_usage("MemTotal: 1000 kB\nMemFree: 10 kB\nMemAvailable: 400 kB"),
            Some((600 * 1024, 1000 * 1024))
        );
        assert!(memory_usage("MemTotal: 1 kB\nMemAvailable: 2 kB").is_none());
    }
}

#[cfg(test)]
mod clipboard_session_tests {
    use super::*;
    use socket2::SockRef;
    use std::net::Shutdown;
    use std::os::unix::net::UnixListener;

    #[test]
    fn clipboard_probe_distinguishes_live_socket_from_stale_socket_path() {
        let path =
            std::env::temp_dir().join(format!("pingly-clipboard-{}.sock", std::process::id()));
        let socket = UnixListener::bind(&path).unwrap();
        let reachable = local_socket_reachable(&path);
        // A concurrent fork can inherit the listener until it execs.
        SockRef::from(&socket).shutdown(Shutdown::Both).unwrap();
        drop(socket);
        let stale_reachable = local_socket_reachable(&path);
        fs::remove_file(path).unwrap();
        assert!(reachable);
        assert!(!stale_reachable);
    }
}
