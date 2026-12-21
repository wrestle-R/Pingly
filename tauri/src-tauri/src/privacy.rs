//! Linux lock probes. Never cache a positive answer between operations.
use dbus::blocking::{stdintf::org_freedesktop_dbus::Properties, Connection};
use std::{
    io::{self, Read, Write},
    os::unix::net::UnixStream,
    path::Path,
    sync::Mutex,
    time::Duration,
};

const TIMEOUT: Duration = Duration::from_millis(300);

fn connect(path: &Path) -> io::Result<UnixStream> {
    let stream = UnixStream::connect(path)?;
    stream.set_read_timeout(Some(TIMEOUT))?;
    stream.set_write_timeout(Some(TIMEOUT))?;
    Ok(stream)
}

fn shell_open(socket: &mut UnixStream) -> io::Result<bool> {
    socket.write_all(b"check\n")?;
    let mut byte = [0];
    socket.read_exact(&mut byte)?;
    Ok(byte == [b'1'])
}

fn compositor_open(path: &Path) -> io::Result<bool> {
    let mut stream = connect(path)?;
    stream.write_all(b"j/locked")?;
    let mut bytes = vec![];
    stream.take(512).read_to_end(&mut bytes)?;
    Ok(serde_json::from_slice::<serde_json::Value>(&bytes)
        .is_ok_and(|reply| reply["locked"] == false))
}

pub fn hypr_open() -> bool {
    // Serialize request/response pairs and drop a stalled connection so an old
    // reply can never be consumed by the next check after a shell reload.
    static SHELL: Mutex<Option<UnixStream>> = Mutex::new(None);
    let (Some(runtime), Some(session)) = (
        std::env::var_os("XDG_RUNTIME_DIR"),
        std::env::var_os("HYPRLAND_INSTANCE_SIGNATURE"),
    ) else {
        return false;
    };
    let dir = Path::new(&runtime).join("hypr").join(session);
    let Ok(mut socket) = SHELL.lock() else {
        return false;
    };
    if socket.is_none() {
        match connect(&dir.join("privacy.sock")) {
            Ok(stream) => *socket = Some(stream),
            Err(e) if e.kind() == io::ErrorKind::NotFound => {
                // Compatibility with the original Slumber IPC on older shells.
                let state = crate::slumber_status();
                return state.available
                    && !state.secure
                    && !state.active
                    && compositor_open(&dir.join(".socket.sock")).unwrap_or(false);
            }
            Err(_) => return false,
        }
    }
    match shell_open(socket.as_mut().unwrap()) {
        Ok(true) => compositor_open(&dir.join(".socket.sock")).unwrap_or(false),
        Ok(false) => false,
        Err(_) => {
            *socket = None;
            false
        }
    }
}

pub fn session_open() -> bool {
    let Ok(id) = std::env::var("XDG_SESSION_ID") else {
        return false;
    };
    let Ok(bus) = Connection::new_system() else {
        return false;
    };
    let service = "org.freedesktop.login1";
    let session: Result<(dbus::Path<'static>,), _> = bus
        .with_proxy(service, "/org/freedesktop/login1", TIMEOUT)
        .method_call("org.freedesktop.login1.Manager", "GetSession", (id,));
    let Ok((path,)) = session else { return false };
    matches!(
        bus.with_proxy(service, path, TIMEOUT)
            .get::<bool>("org.freedesktop.login1.Session", "LockedHint"),
        Ok(false)
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn a_previous_unlock_cannot_authorize_the_next_request() {
        let (mut client, mut server) = UnixStream::pair().unwrap();
        let worker = std::thread::spawn(move || {
            for reply in [b'1', b'0', b'?'] {
                let mut req = [0; 6];
                server.read_exact(&mut req).unwrap();
                assert_eq!(&req, b"check\n");
                server.write_all(&[reply]).unwrap();
            }
        });
        assert!(shell_open(&mut client).unwrap());
        assert!(!shell_open(&mut client).unwrap());
        assert!(!shell_open(&mut client).unwrap());
        worker.join().unwrap();
        assert!(shell_open(&mut client).is_err());
    }
}
