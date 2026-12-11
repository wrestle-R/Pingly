use serde::{de::DeserializeOwned, Deserialize, Serialize};
use serde_json::{json, Value};
use std::{
    io::{BufRead, BufReader, Read, Write},
    path::{Path, PathBuf},
    process::{Child, Command, Stdio},
    sync::{mpsc, Mutex},
    time::Duration,
};

const UNAVAILABLE: &str =
    "The LAN service is unavailable or the device state changed. Refresh and try again.";
const MAX_REPLY_BYTES: u64 = 1024 * 1024;
static SERVICE: Mutex<Option<Service>> = Mutex::new(None);

pub struct NativeService {
    state_directory: PathBuf,
}

struct Call {
    request: Value,
    reply: mpsc::SyncSender<Result<Value, String>>,
}

struct Service {
    child: Child,
    queue: mpsc::SyncSender<Call>,
}

impl Drop for Service {
    fn drop(&mut self) {
        let _ = self.child.kill();
        let _ = self.child.wait();
    }
}

impl Service {
    fn launch(state_directory: &Path) -> Result<Self, String> {
        let name = if cfg!(windows) {
            "kdeconnectd.exe"
        } else {
            "kdeconnectd"
        };
        let executable = std::env::current_exe()
            .map_err(|_| UNAVAILABLE)?
            .with_file_name("native")
            .join(name);
        let executable = if !executable.is_file() && cfg!(debug_assertions) {
            PathBuf::from(env!("CARGO_MANIFEST_DIR"))
                .join("../target/native/build/bin")
                .join(name)
        } else {
            executable
        };
        let mut command = Command::new(executable);
        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            command.creation_flags(0x08000000); // CREATE_NO_WINDOW
        }
        let child = command
            .arg("--pingly-stdio")
            .arg(state_directory)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::null())
            .spawn()
            .map_err(|_| "Could not start the local LAN service")?;
        let (queue, requests) = mpsc::sync_channel::<Call>(1);
        let mut service = Self { child, queue };
        let mut input = service.child.stdin.take().ok_or(UNAVAILABLE)?;
        let mut output = BufReader::new(service.child.stdout.take().ok_or(UNAVAILABLE)?);
        std::thread::Builder::new()
            .name("pingly-lan-service".into())
            .spawn(move || {
                let mut line = Vec::new();
                for call in requests {
                    let reply = (|| {
                        serde_json::to_writer(&mut input, &call.request)
                            .map_err(|_| UNAVAILABLE)?;
                        input.write_all(b"\n").map_err(|_| UNAVAILABLE)?;
                        input.flush().map_err(|_| UNAVAILABLE)?;
                        line.clear();
                        output
                            .by_ref()
                            .take(MAX_REPLY_BYTES)
                            .read_until(b'\n', &mut line)
                            .map_err(|_| UNAVAILABLE)?;
                        if line.last() != Some(&b'\n') {
                            return Err(UNAVAILABLE);
                        }
                        serde_json::from_slice(&line).map_err(|_| UNAVAILABLE)
                    })();
                    let failed = reply.is_err();
                    let _ = call.reply.send(reply.map_err(str::to_owned));
                    if failed {
                        break;
                    }
                }
            })
            .map_err(|_| UNAVAILABLE)?;
        Ok(service)
    }

    fn call(&self, request: Value) -> Result<Value, String> {
        let (reply, result) = mpsc::sync_channel(1);
        self.queue
            .try_send(Call { request, reply })
            .map_err(|_| UNAVAILABLE)?;
        result
            .recv_timeout(Duration::from_secs(2))
            .map_err(|_| UNAVAILABLE)?
    }
}

impl NativeService {
    pub fn new(state_directory: PathBuf) -> Self {
        Self { state_directory }
    }

    pub fn start(&self) -> Result<(), String> {
        let mut slot = SERVICE.lock().map_err(|_| UNAVAILABLE)?;
        if slot
            .as_mut()
            .is_some_and(|service| matches!(service.child.try_wait(), Ok(None)))
        {
            return Ok(());
        }
        *slot = None;
        let service = Service::launch(&self.state_directory)?;
        let response = service.call(json!({"action": "paired_count"}))?;
        if response.get("result").and_then(Value::as_u64).is_none() {
            return Err(UNAVAILABLE.into());
        }
        *slot = Some(service);
        Ok(())
    }

    pub fn stop(&self) -> Result<(), String> {
        *SERVICE.lock().map_err(|_| UNAVAILABLE)? = None;
        Ok(())
    }

    pub fn owned(&self) -> bool {
        SERVICE.lock().ok().is_some_and(|mut slot| {
            slot.as_mut()
                .is_some_and(|service| matches!(service.child.try_wait(), Ok(None)))
        })
    }
}

impl Drop for NativeService {
    fn drop(&mut self) {
        let _ = self.stop();
    }
}

fn call<T: DeserializeOwned>(request: Value) -> Result<T, String> {
    let mut slot = SERVICE.lock().map_err(|_| UNAVAILABLE)?;
    let result = slot.as_ref().ok_or(UNAVAILABLE)?.call(request);
    let mut reply = match result {
        Ok(reply) => reply,
        Err(error) => {
            // The service may already have performed the operation. Do not replay it.
            *slot = None;
            return Err(error);
        }
    };
    if let Some(error) = reply.get("error").and_then(Value::as_str) {
        return Err(error.to_owned());
    }
    let value = reply.get_mut("result").ok_or(UNAVAILABLE)?.take();
    serde_json::from_value(value).map_err(|_| UNAVAILABLE.into())
}

pub fn pairing_identity() -> Result<Value, String> {
    call(json!({"action": "identity"}))
}

pub fn paired_count() -> Option<usize> {
    call(json!({"action": "paired_count"})).ok()
}

#[derive(Serialize, Deserialize)]
pub struct Peer {
    pub id: String,
    pub name: String,
    pub reachable: bool,
    pub paired: bool,
    pub requested: bool,
    pub requested_by_peer: bool,
    pub verification: String,
}

pub fn peers() -> Result<Vec<Peer>, String> {
    call(json!({"action": "peers"}))
}

#[derive(Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum PairAction {
    Request,
    Accept,
    Cancel,
    Unpair,
}

pub fn pairing(id: &str, operation: PairAction, verification: Option<&str>) -> Result<(), String> {
    call(
        json!({"action": "pairing", "id": id, "operation": operation, "verification": verification}),
    )
}

pub fn send(id: &str, envelope: &str) -> Result<(), String> {
    if envelope.len() > 32768 {
        return Err("Message exceeds transport limit".into());
    }
    call(json!({"action": "send", "id": id, "envelope": envelope}))
}

pub fn take(id: &str) -> Result<Vec<String>, String> {
    let items: Vec<String> = call(json!({"action": "take", "id": id}))?;
    if items.len() > 8 || items.iter().any(|item| item.len() > 32768) {
        return Err("Invalid transport batch".into());
    }
    Ok(items)
}
