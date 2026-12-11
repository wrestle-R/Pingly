use crate::{model::Notice, runtime::Runtime};
use std::{
    collections::BTreeMap,
    sync::{
        mpsc::{sync_channel, SyncSender},
        Arc,
    },
};

#[derive(Clone)]
pub enum Command {
    Notice(Notice),
    Clipboard(bool),
    Remove(String, String, String),
    ClearPeer(String),
    Ring(String, bool),
}

pub fn start(runtime: Arc<Runtime>, app: tauri::AppHandle) -> SyncSender<Command> {
    let (sender, receiver) = sync_channel(128);
    std::thread::spawn(move || {
        #[cfg(windows)]
        let Some(_com) = platform::Com::initialize() else {
            return;
        };
        let mut notices: BTreeMap<(String, String), (Notice, platform::Handle)> = BTreeMap::new();
        let mut ringing = BTreeMap::new();
        while let Ok(command) = receiver.recv() {
            match command {
                Command::Notice(notice) => {
                    let Some(reveal) = runtime.notification_visibility(&notice.peer) else {
                        continue;
                    };
                    let conversation = if notice.conversation.is_empty() {
                        &notice.source
                    } else {
                        &notice.conversation
                    };
                    let key = (notice.peer.clone(), conversation.clone());
                    if let Some((_, handle)) = notices.remove(&key) {
                        platform::close(&handle, &app);
                    }
                    if notices.len() >= 128 {
                        if let Some(key) = notices
                            .iter()
                            .min_by_key(|(_, (notice, _))| notice.received)
                            .map(|(key, _)| key.clone())
                        {
                            if let Some((_, handle)) = notices.remove(&key) {
                                platform::close(&handle, &app);
                            }
                        }
                    }
                    // Native centers can retain a notification across desktop lock.
                    let (title, body) = if reveal {
                        (
                            if notice.title.is_empty() {
                                notice.sender.as_str()
                            } else {
                                notice.title.as_str()
                            },
                            notice.body.as_str(),
                        )
                    } else {
                        (
                            "New phone notification",
                            "Open Pingly to view private content.",
                        )
                    };
                    if let Some(handle) = platform::show(&app, title, body) {
                        notices.insert(key, (notice, handle));
                    }
                }
                Command::Remove(peer, source, version) => notices.retain(|_, (notice, handle)| {
                    let remove =
                        notice.peer == peer && notice.source == source && notice.version == version;
                    if remove {
                        platform::close(handle, &app);
                    }
                    !remove
                }),
                Command::ClearPeer(peer) => {
                    notices.retain(|(id, _), (_, handle)| {
                        if *id == peer {
                            platform::close(handle, &app);
                        }
                        *id != peer
                    });
                }
                Command::Clipboard(copied) => {
                    let title = if copied {
                        "Clipboard received"
                    } else {
                        "Clipboard unavailable"
                    };
                    platform::show(&app, title, "");
                }
                Command::Ring(peer, start) => {
                    if let Some(handle) = ringing.remove(&peer) {
                        platform::close(&handle, &app);
                    }
                    if start && runtime.ring_allowed(&peer) {
                        if let Some(handle) = platform::show(
                            &app,
                            "Find my computer",
                            "Your phone is looking for this computer.",
                        ) {
                            ringing.insert(peer, handle);
                        }
                    }
                }
            }
        }
        for (_, handle) in notices.into_values() {
            platform::close(&handle, &app);
        }
        for handle in ringing.into_values() {
            platform::close(&handle, &app);
        }
    });
    sender
}

#[cfg(target_os = "macos")]
mod platform {
    pub type Handle = notify_rust::NotificationHandle;

    pub fn show(_: &tauri::AppHandle, title: &str, body: &str) -> Option<Handle> {
        notification(title, body).ok()
    }

    fn notification(title: &str, body: &str) -> Result<Handle, String> {
        // This worker runs while Tauri pumps AppKit on the main thread.
        // The synchronous wrapper mistakes an active (not sleeping) main loop
        // for a stopped loop. Await the async send on this worker instead.
        let mut notice = notify_rust::Notification::new();
        notice.summary(title).body(body);
        mac_usernotifications::block_on(notice.show_async())
            .map_err(|error| format!("macOS could not post the notification: {error}"))
    }

    pub fn probe_notification_delivery() -> Result<(), String> {
        // The real Settings command has just obtained authorization in this
        // application instance. Verify the resulting OS delivery and removal.
        let handle = notification(
            "Pingly QA notification",
            "Synthetic notification delivery check",
        )?;
        let notify_rust::NotificationId::Mac(id) = handle.id() else {
            handle.close();
            return Err("macOS did not return a notification identifier.".into());
        };
        let contains = || {
            mac_usernotifications::block_on(mac_usernotifications::get_delivered_notification_ids())
                .contains(&id)
        };
        let mut delivered = false;
        for _ in 0..40 {
            if contains() {
                delivered = true;
                break;
            }
            std::thread::sleep(std::time::Duration::from_millis(50));
        }
        handle.close();
        if !delivered {
            return Err(
                "The Pingly notification did not appear in macOS Notification Center.".into(),
            );
        }
        for _ in 0..40 {
            if !contains() {
                return Ok(());
            }
            std::thread::sleep(std::time::Duration::from_millis(50));
        }
        Err("The synthetic Pingly notification remained after removal.".into())
    }

    pub fn close(handle: &Handle, _: &tauri::AppHandle) {
        handle.close();
    }
}

#[cfg(windows)]
pub use platform::Com;

#[cfg(any(windows, target_os = "macos"))]
pub fn probe_notification_delivery() -> Result<(), String> {
    platform::probe_notification_delivery()
}

#[cfg(windows)]
mod platform {
    use std::sync::atomic::{AtomicU64, Ordering};
    use tauri::Manager;
    use windows::{
        core::HSTRING,
        Data::Xml::Dom::XmlDocument,
        Win32::System::WinRT::{RoInitialize, RoUninitialize, RO_INIT_MULTITHREADED},
        UI::Notifications::{ToastNotification, ToastNotificationManager},
    };

    pub type Handle = HSTRING;
    pub struct Com;

    impl Com {
        pub fn initialize() -> Option<Self> {
            // This is a dedicated worker thread. COM is balanced on the same thread.
            unsafe { RoInitialize(RO_INIT_MULTITHREADED) }.ok()?;
            Some(Self)
        }
    }

    impl Drop for Com {
        fn drop(&mut self) {
            unsafe { RoUninitialize() };
        }
    }

    pub fn show(app: &tauri::AppHandle, title: &str, body: &str) -> Option<Handle> {
        show_with_app(Some(app), title, body)
    }

    fn show_with_app(app: Option<&tauri::AppHandle>, title: &str, body: &str) -> Option<Handle> {
        static NEXT: AtomicU64 = AtomicU64::new(1);
        let sequence = NEXT.fetch_add(1, Ordering::Relaxed);
        let tag = HSTRING::from(format!("{:08x}{:08x}", std::process::id(), sequence as u32));
        let xml = XmlDocument::new().ok()?;
        xml.LoadXml(&HSTRING::from("<toast><visual><binding template='ToastGeneric'><text/><text/></binding></visual></toast>")).ok()?;
        let text_nodes = xml.GetElementsByTagName(&HSTRING::from("text")).ok()?;
        for (index, value) in [title, body].iter().enumerate() {
            text_nodes
                .Item(index as u32)
                .ok()?
                .SetInnerText(&HSTRING::from(*value))
                .ok()?;
        }
        let toast = ToastNotification::CreateToastNotification(&xml).ok()?;
        toast.SetGroup(&HSTRING::from("Pingly")).ok()?;
        toast.SetTag(&tag).ok()?;
        if let Some(app) = app {
            let app = app.clone();
            toast
                .Activated(&windows::Foundation::TypedEventHandler::new(move |_, _| {
                    if let Some(window) = app.get_webview_window("main") {
                        let _ = window.show();
                        let _ = window.set_focus();
                    }
                    Ok(())
                }))
                .ok()?;
        }
        ToastNotificationManager::CreateToastNotifier()
            .ok()?
            .Show(&toast)
            .ok()?;
        Some(tag)
    }

    pub fn probe_notification_delivery() -> Result<(), String> {
        let _com = Com::initialize().ok_or("Could not initialize Windows notifications.")?;
        windows::ApplicationModel::AppInfo::Current().map_err(|error| {
            format!("The notification probe needs the installed Pingly identity: {error}")
        })?;
        let tag = show_with_app(
            None,
            "Pingly QA notification",
            "Synthetic notification delivery check",
        )
        .ok_or("Windows did not accept the Pingly notification.")?;
        let history = ToastNotificationManager::History()
            .map_err(|_| "Could not read Pingly's own notification history.")?;
        let contains = || -> Result<bool, String> {
            Ok(history
                .GetHistory()
                .map_err(|_| "Could not read Pingly's own notification history.")?
                .into_iter()
                .any(|notice| notice.Tag().is_ok_and(|value| value == tag)))
        };
        let result: Result<(), String> = (|| {
            let mut delivered = false;
            for _ in 0..40 {
                if contains()? {
                    delivered = true;
                    break;
                }
                std::thread::sleep(std::time::Duration::from_millis(50));
            }
            if !delivered {
                return Err(
                    "The Pingly notification did not appear in Windows notification history."
                        .into(),
                );
            }
            Ok(())
        })();
        history
            .RemoveGroupedTag(&tag, &HSTRING::from("Pingly"))
            .map_err(|_| "Could not remove the synthetic Pingly notification.")?;
        result?;
        for _ in 0..40 {
            if !contains()? {
                return Ok(());
            }
            std::thread::sleep(std::time::Duration::from_millis(50));
        }
        Err("The synthetic Pingly notification remained after removal.".into())
    }

    pub fn close(tag: &Handle, _: &tauri::AppHandle) {
        if let Ok(history) = ToastNotificationManager::History() {
            let _ = history.RemoveGroupedTag(tag, &HSTRING::from("Pingly"));
        }
    }
}
