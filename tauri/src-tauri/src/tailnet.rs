use serde::{Deserialize, Serialize};
use std::io::{BufRead, BufReader, Read, Write};
use std::path::PathBuf;
use std::process::{Child, ChildStdin, ChildStdout, Command, Stdio};
use std::sync::{Arc, Mutex};
use tauri::State;

const ERROR: &str = "Pingly could not reach its Tailscale connection service.";

#[derive(Clone, Copy, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Action {
    Status,
    Resume,
    Connect,
    Pause,
    Invite,
    ClearRoute,
}

#[derive(Deserialize, Serialize)]
pub struct Snapshot {
    configured: bool,
    connected: bool,
    can_invite: bool,
    enabled: bool,
}

#[derive(Deserialize, Serialize)]
pub struct Reply {
    status: Snapshot,
    invite: Option<String>,
    error: Option<String>,
}

struct Helper {
    process: Child,
    input: ChildStdin,
    output: BufReader<ChildStdout>,
}

impl Drop for Helper {
    fn drop(&mut self) {
        let _ = self.process.kill();
        let _ = self.process.wait();
    }
}

pub struct Tailnet {
    root: PathBuf,
    helper: Mutex<Option<Helper>>,
}

impl Tailnet {
    pub fn open(root: PathBuf) -> Self {
        Self {
            root,
            helper: Mutex::new(None),
        }
    }

    pub fn resume(&self) {
        if self.root.join("enrollment.db").is_file() {
            for _ in 0..12 {
                if crate::service::pairing_identity().is_ok() {
                    break;
                }
                std::thread::sleep(std::time::Duration::from_millis(150));
            }
            let _ = self.request(Action::Resume, "");
        }
    }

    pub fn clear_route(&self) {
        if self.root.join("enrollment.db").is_file() {
            let _ = self.request(Action::ClearRoute, "");
        }
    }

    #[cfg(not(target_os = "linux"))]
    pub fn probe(&self) -> Result<(), String> {
        let reply = self.request(Action::Status, "")?;
        if reply.error.is_some() || reply.status.configured || reply.status.connected {
            return Err(ERROR.into());
        }
        Ok(())
    }

    fn start(&self) -> Result<Helper, String> {
        let name = if cfg!(windows) {
            "pingly-tailnet.exe"
        } else {
            "pingly-tailnet"
        };
        let mut executable = std::env::current_exe()
            .map_err(|_| ERROR)?
            .with_file_name("native")
            .join(name);
        if !executable.is_file() && cfg!(debug_assertions) {
            executable = PathBuf::from(env!("PINGLY_BUILT_TAILNET_HELPER"));
        }
        let mut command = Command::new(executable);
        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            command.creation_flags(0x08000000); // CREATE_NO_WINDOW
        }
        let mut process = command
            .arg("-state")
            .arg(&self.root)
            .env_remove("TS_AUTH_KEY")
            .env_remove("TS_AUTHKEY")
            .env_remove("TS_CLIENT_ID")
            .env_remove("TS_CLIENT_SECRET")
            .env_remove("TS_ID_TOKEN")
            .env_remove("TS_AUDIENCE")
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::null())
            .spawn()
            .map_err(|_| ERROR)?;
        let (Some(input), Some(output)) = (process.stdin.take(), process.stdout.take()) else {
            let _ = process.kill();
            let _ = process.wait();
            return Err(ERROR.into());
        };
        Ok(Helper {
            process,
            input,
            output: BufReader::new(output),
        })
    }

    fn request(&self, action: Action, code: &str) -> Result<Reply, String> {
        if code.len() > 4096 || (!matches!(action, Action::Connect) && !code.is_empty()) {
            return Err("Invalid Pingly setup code.".into());
        }
        let mut state = self.helper.lock().map_err(|_| ERROR)?;
        if state.is_none() {
            *state = Some(self.start()?);
        }
        let helper = state.as_mut().ok_or(ERROR)?;
        let identity = match action {
            Action::Invite => Some(crate::service::pairing_identity()?),
            Action::Connect | Action::Resume => crate::service::pairing_identity().ok(),
            _ => None,
        };
        let request = serde_json::json!({"action": action, "code": code, "identity": identity});
        let result = (|| -> Result<Reply, String> {
            serde_json::to_writer(&mut helper.input, &request).map_err(|_| ERROR)?;
            helper.input.write_all(b"\n").map_err(|_| ERROR)?;
            helper.input.flush().map_err(|_| ERROR)?;
            let mut line = String::new();
            helper
                .output
                .by_ref()
                .take(8192)
                .read_line(&mut line)
                .map_err(|_| ERROR)?;
            serde_json::from_str(&line).map_err(|_| ERROR.into())
        })();
        if result.is_err() {
            *state = None;
        }
        result
    }
}

#[tauri::command]
pub async fn tailnet_request(
    tailnet: State<'_, Arc<Tailnet>>,
    action: Action,
    code: Option<String>,
) -> Result<Reply, String> {
    let tailnet = Arc::clone(tailnet.inner());
    tauri::async_runtime::spawn_blocking(move || {
        tailnet.request(action, code.as_deref().unwrap_or(""))
    })
    .await
    .map_err(|_| ERROR.to_string())?
}
