use dbus::arg::{prop_cast, AppendAll, PropMap, ReadAll};
use dbus::blocking::{BlockingSender, SyncConnection};
use serde::{Deserialize, Serialize};
use std::collections::HashSet;
use std::process::{Child, Command, Stdio};
use std::sync::{Arc, Mutex};
use std::time::Duration;

const SERVICE: &str = "io.github.wrestle_r.pingora";
const ROOT: &str = "/modules/kdeconnect";
const DEVICE: &str = "org.kde.kdeconnect.device";
const DAEMON: &str = "org.kde.kdeconnect.daemon";

#[derive(Default)]
pub struct NativeService(Mutex<Option<Child>>);

impl NativeService {
    pub fn new(_: std::path::PathBuf) -> Self {
        Self::default()
    }

    pub fn start(&self) -> Result<(), String> {
        let mut child = self
            .0
            .lock()
            .map_err(|_| "Could not access service state")?;
        if paired_count().is_some() {
            return Ok(()); // Never replace a running service or adopt someone else's process.
        }
        if child
            .as_mut()
            .is_some_and(|process| matches!(process.try_wait(), Ok(None)))
        {
            return Ok(());
        }
        if let Some(mut old) = child.take() {
            let _ = old.kill();
            let _ = old.wait();
        }
        let packaged = std::env::current_exe()
            .ok()
            .and_then(|p| p.parent().map(|p| p.join("native/kdeconnectd")));
        let binary = packaged.filter(|p| p.is_file()).unwrap_or_else(|| {
            std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
                .join("../target/native/build/bin/kdeconnectd")
        });
        if !binary.is_file() {
            return Err("Build the native LAN service first (see tauri/native/README.md).".into());
        }
        *child = Some(
            Command::new(binary)
                .stdin(Stdio::null())
                .stdout(Stdio::null())
                .stderr(Stdio::null())
                .spawn()
                .map_err(|_| "Could not start the local LAN service")?,
        );
        Ok(())
    }
    pub fn stop(&self) -> Result<(), String> {
        let mut child = self
            .0
            .lock()
            .map_err(|_| "Could not access service state")?;
        if let Some(process) = child.as_mut() {
            match process.try_wait() {
                Ok(Some(_)) => {}
                Ok(None) => {
                    // Retain ownership if stopping fails, so it can be retried.
                    process
                        .kill()
                        .map_err(|_| "Could not stop the owned LAN service")?;
                    process
                        .wait()
                        .map_err(|_| "Could not wait for the owned LAN service")?;
                }
                Err(_) => return Err("Could not inspect the owned LAN service".into()),
            }
            *child = None;
        }
        Ok(())
    }
    pub fn owned(&self) -> bool {
        self.0.lock().ok().is_some_and(|mut child| {
            child
                .as_mut()
                .is_some_and(|process| matches!(process.try_wait(), Ok(None)))
        })
    }
}
impl Drop for NativeService {
    fn drop(&mut self) {
        let _ = self.stop();
    }
}

// Local bus only. Use fresh daemon state for each operation and never replay a
// failed call: the daemon might already have sent or drained an envelope.
static BUS: Mutex<Option<Arc<SyncConnection>>> = Mutex::new(None);
const UNAVAILABLE: &str =
    "The LAN service is unavailable or the device state changed. Refresh and try again.";

fn connection() -> Result<Arc<SyncConnection>, String> {
    let mut slot = BUS.lock().map_err(|_| UNAVAILABLE)?;
    if let Some(bus) = slot.as_ref().filter(|bus| bus.channel().is_connected()) {
        return Ok(Arc::clone(bus));
    }
    let bus = Arc::new(SyncConnection::new_session().map_err(|_| UNAVAILABLE)?);
    *slot = Some(Arc::clone(&bus));
    Ok(bus)
}

fn call<R: ReadAll>(
    path: &str,
    interface: &str,
    method: &str,
    args: impl AppendAll,
) -> Result<R, String> {
    let mut message = dbus::Message::new_method_call(SERVICE, path, interface, method)
        .map_err(|_| "Invalid LAN service request")?;
    message.append_all(args);
    let reply = connection()?
        .send_with_reply_and_block(message, Duration::from_secs(2))
        .map_err(|_| UNAVAILABLE)?;
    reply.marshal(|bytes| {
        if bytes.len() > 524_288 {
            Err("The LAN service response exceeded its limit")
        } else {
            Ok(())
        }
    })?;
    reply
        .read_all()
        .map_err(|_| "The LAN service returned an invalid response".into())
}

pub fn pairing_identity() -> Result<serde_json::Value, String> {
    let (identity,): (String,) = call(ROOT, DAEMON, "pinglyPairingIdentity", ())?;
    if identity.len() > 1024 {
        return Err("The local pairing identity is invalid.".into());
    }
    serde_json::from_str(&identity).map_err(|_| "The local pairing service is unavailable.".into())
}

fn ids(paired: bool) -> Result<Vec<String>, String> {
    let (ids,): (Vec<String>,) = call(ROOT, DAEMON, "devices", (false, paired))?;
    let mut seen = HashSet::new();
    let mut ordered = Vec::new();
    for id in &ids {
        if id.is_empty()
            || id.len() > 128
            || !id
                .bytes()
                .all(|c| c.is_ascii_alphanumeric() || matches!(c, b'_' | b'-'))
        {
            return Err("Invalid device identity".into());
        }
        if seen.insert(id) {
            if ordered.len() == 32 {
                return Err(
                    "Too many devices discovered. Narrow the network before pairing.".into(),
                );
            }
            ordered.push(id.to_owned());
        }
    }
    Ok(ordered)
}
pub fn paired_count() -> Option<usize> {
    ids(true).ok().map(|ids| ids.len())
}

#[derive(Serialize)]
pub struct Peer {
    pub id: String,
    pub name: String,
    pub reachable: bool,
    pub paired: bool,
    pub requested: bool,
    pub requested_by_peer: bool,
    pub verification: String,
}
fn peer(id: String) -> Result<Peer, String> {
    let path = format!("{ROOT}/devices/{id}");
    let (props,): (PropMap,) = call(
        &path,
        "org.freedesktop.DBus.Properties",
        "GetAll",
        (DEVICE,),
    )?;
    let flag = |key: &str| {
        prop_cast::<bool>(&props, key)
            .copied()
            .ok_or("Incomplete device status")
    };
    let requested = flag("isPairRequested")?;
    let requested_by_peer = flag("isPairRequestedByPeer")?;
    let name = prop_cast::<String>(&props, "name")
        .ok_or("Missing device name")?
        .chars()
        .take(100)
        .collect();
    let verification = if requested || requested_by_peer {
        prop_cast::<String>(&props, "verificationKey")
            .map(String::as_str)
            .unwrap_or("")
            .chars()
            .take(200)
            .collect()
    } else {
        String::new()
    };
    Ok(Peer {
        id,
        name,
        reachable: flag("isReachable")?,
        paired: flag("isPaired")?,
        requested,
        requested_by_peer,
        verification,
    })
}
pub fn peers() -> Result<Vec<Peer>, String> {
    ids(false)?.into_iter().map(peer).collect()
}

#[derive(Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum PairAction {
    Request,
    Accept,
    Cancel,
    Unpair,
}
pub fn pairing(
    id: &str,
    action: PairAction,
    expected_verification: Option<&str>,
) -> Result<(), String> {
    // Resolve against a fresh service-owned list before constructing any object path.
    let known = ids(false)?
        .into_iter()
        .find(|known| known == id)
        .ok_or("Device is no longer available")?;
    let state = peer(known)?;
    let method = match action {
        PairAction::Request
            if state.reachable && !state.paired && !state.requested && !state.requested_by_peer =>
        {
            "requestPairing"
        }
        PairAction::Accept if state.reachable && state.requested_by_peer => {
            if state.verification.is_empty()
                || expected_verification != Some(state.verification.as_str())
            {
                return Err(
                    "Compare the current verification value again before accepting.".into(),
                );
            }
            "acceptPairing"
        }
        PairAction::Cancel if state.requested || state.requested_by_peer => "cancelPairing",
        PairAction::Unpair if state.paired => "unpair",
        _ => return Err("The pairing state changed. Refresh before continuing.".into()),
    };
    call(&format!("{ROOT}/devices/{id}"), DEVICE, method, ())
}

pub fn send(id: &str, envelope: &str) -> Result<(), String> {
    if envelope.len() > 32768 {
        return Err("Message exceeds transport limit".into());
    }
    let known = ids(true)?
        .into_iter()
        .find(|known| known == id)
        .ok_or("Device is not paired")?;
    let (sent,): (bool,) = call(
        &format!("{ROOT}/devices/{known}"),
        DEVICE,
        "sendEnvelope",
        (envelope,),
    )?;
    if !sent {
        return Err("Paired device is offline or incompatible".into());
    }
    Ok(())
}
pub fn take(id: &str) -> Result<Vec<String>, String> {
    let known = ids(true)?
        .into_iter()
        .find(|known| known == id)
        .ok_or("Device is not paired")?;
    let (items,): (Vec<String>,) = call(
        &format!("{ROOT}/devices/{known}"),
        DEVICE,
        "takeEnvelopes",
        (),
    )?;
    if items.len() > 8 {
        return Err("Transport batch exceeded its limit".into());
    }
    if items.iter().any(|item| item.len() > 32768) {
        return Err("Invalid transport message".into());
    }
    Ok(items)
}

#[cfg(test)]
mod tests {
    use super::*;
    use dbus::arg::Variant;
    use dbus::channel::{Channel, MatchingReceiver, Sender};
    use dbus::message::MatchRule;
    use std::io::{BufRead, BufReader};

    #[test]
    fn service_calls_keep_pairing_and_transport_bounds() {
        // Run the public adapter on an isolated session bus without changing this
        // test process's environment or contacting the user's native daemon.
        const FIXTURE_CLIENT: &str = "PINGLY_TEST_LAN_BUS_CLIENT";
        if std::env::var_os(FIXTURE_CLIENT).is_some() {
            let peer = peers().unwrap().pop().unwrap();
            assert_eq!(peer.id, "phone");
            assert!(peer.reachable && peer.paired);
            assert_eq!(peer.name, "Test phone");
            assert!(send("stranger", "{}").is_err());
            assert!(send("phone", &"x".repeat(32769)).is_err());
            send("phone", "{\"text\":\"Grüße\"}").unwrap();
            assert_eq!(take("phone").unwrap(), ["one", "two"]);
            assert!(take("phone").is_err());
            return;
        }

        let mut daemon = Command::new("dbus-daemon")
            .args(["--session", "--nofork", "--print-address=1"])
            .stdout(Stdio::piped())
            .spawn()
            .unwrap();
        let mut address = String::new();
        BufReader::new(daemon.stdout.take().unwrap())
            .read_line(&mut address)
            .unwrap();
        let mut channel = Channel::open_private(address.trim()).unwrap();
        channel.register().unwrap();
        let server = dbus::blocking::Connection::from(channel);
        server.request_name(SERVICE, false, true, false).unwrap();
        let mut sender = None;
        let mut batches = [vec!["one", "two"], vec!["too many"; 9]].into_iter();
        server.start_receive(
            MatchRule::new_method_call(),
            Box::new(move |message, connection| {
                let caller = message.sender().unwrap().to_string();
                assert_eq!(sender.get_or_insert(caller.clone()), &caller);
                let method = message.member().unwrap();
                let reply = message.method_return();
                let reply = match method.as_ref() {
                    "devices" => {
                        let (only_reachable, _only_paired): (bool, bool) =
                            message.read_all().unwrap();
                        assert!(!only_reachable);
                        reply.append1(vec!["phone"])
                    }
                    "GetAll" => {
                        assert_eq!(message.read1::<&str>().unwrap(), DEVICE);
                        let mut props = PropMap::new();
                        props.insert("name".into(), Variant(Box::new("Test phone".to_owned())));
                        for (key, value) in [
                            ("isReachable", true),
                            ("isPaired", true),
                            ("isPairRequested", false),
                            ("isPairRequestedByPeer", false),
                        ] {
                            props.insert(key.into(), Variant(Box::new(value)));
                        }
                        reply.append1(props)
                    }
                    "sendEnvelope" => {
                        assert_eq!(
                            &*message.path().unwrap(),
                            "/modules/kdeconnect/devices/phone"
                        );
                        assert_eq!(message.read1::<&str>().unwrap(), "{\"text\":\"Grüße\"}");
                        reply.append1(true)
                    }
                    "takeEnvelopes" => reply.append1(batches.next().unwrap()),
                    _ => panic!("Unexpected method"),
                };
                connection.send(reply).unwrap();
                true
            }),
        );
        let mut client = Command::new(std::env::current_exe().unwrap())
            .args([
                "--exact",
                "service::tests::service_calls_keep_pairing_and_transport_bounds",
            ])
            .env(FIXTURE_CLIENT, "1")
            .env("DBUS_SESSION_BUS_ADDRESS", address.trim())
            .spawn()
            .unwrap();
        let deadline = std::time::Instant::now() + Duration::from_secs(10);
        let status = loop {
            if let Some(status) = client.try_wait().unwrap() {
                break status;
            }
            if std::time::Instant::now() >= deadline {
                let _ = client.kill();
                break client.wait().unwrap();
            }
            server.process(Duration::from_millis(20)).unwrap();
        };
        let _ = daemon.kill();
        let _ = daemon.wait();
        assert!(status.success());
    }
}
