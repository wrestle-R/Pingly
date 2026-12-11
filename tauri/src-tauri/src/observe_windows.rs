use crate::{
    model::Notice,
    runtime::{self, Runtime},
};
use std::{
    collections::{BTreeMap, HashSet},
    sync::{atomic::Ordering, Arc},
    time::Duration,
};
use windows::{
    ApplicationModel::AppInfo,
    UI::Notifications::{
        KnownNotificationBindings,
        Management::{
            UserNotificationListener as Listener, UserNotificationListenerAccessStatus as Access,
        },
        NotificationKinds, UserNotification,
    },
};

pub async fn request_permission(app: tauri::AppHandle) -> Result<(), String> {
    let (sender, receiver) = std::sync::mpsc::sync_channel(1);
    app.run_on_main_thread(move || {
        let request = Listener::Current().and_then(|listener| listener.RequestAccessAsync());
        let _ = sender.send(request);
    })
    .map_err(|_| "Could not open Windows notification access")?;
    let request =
        tauri::async_runtime::spawn_blocking(move || receiver.recv_timeout(Duration::from_secs(4)))
            .await
            .map_err(|_| "Could not request notification access")?
            .map_err(|_| "Could not request notification access")?
            .map_err(|_| "Notification access requires the installed Pingly package.")?;
    match request.await {
        Ok(Access::Allowed) => Ok(()),
        _ => Err("Windows did not grant notification access.".into()),
    }
}

fn allowed_listener() -> Option<Listener> {
    let listener = Listener::Current().ok()?;
    (listener.GetAccessStatus().ok()? == Access::Allowed).then_some(listener)
}

fn app_identity(notice: &UserNotification, own: &str) -> Option<(String, String)> {
    let info = notice.AppInfo().ok()?;
    let id = info.AppUserModelId().ok()?.to_string_lossy();
    if id.is_empty() || id.len() > 256 || id == own {
        return None;
    }
    let label = info
        .DisplayInfo()
        .and_then(|display| display.DisplayName())
        .ok()
        .map_or_else(|| id.clone(), |value| value.to_string_lossy());
    Some((id, label.chars().take(100).collect()))
}

pub fn apps() -> Result<Vec<(String, String)>, String> {
    let _com =
        crate::native::Com::initialize().ok_or("Could not read Windows notification apps")?;
    let listener =
        allowed_listener().ok_or("Allow notification access in Pingly Settings first.")?;
    let own = own_identity().ok_or("Pingly needs an installed package identity.")?;
    let notices = listener
        .GetNotificationsAsync(NotificationKinds::Toast)
        .and_then(|operation| operation.join())
        .map_err(|_| "Could not read Windows notification apps")?;
    Ok(notices
        .into_iter()
        .take(500)
        .filter_map(|notice| app_identity(&notice, &own))
        .collect::<BTreeMap<_, _>>()
        .into_iter()
        .collect())
}

fn own_identity() -> Option<String> {
    let id = AppInfo::Current()
        .ok()?
        .AppUserModelId()
        .ok()?
        .to_string_lossy();
    (!id.is_empty()).then_some(id)
}

pub fn dismiss(id: u32, version: &str) -> bool {
    let Some(_com) = crate::native::Com::initialize() else {
        return false;
    };
    allowed_listener().is_some_and(|listener| {
        listener
            .GetNotification(id)
            .and_then(|notice| notice.CreationTime())
            .is_ok_and(|created| {
                format!("{id}:{}", created.UniversalTime) == version
                    && listener.RemoveNotification(id).is_ok()
            })
    })
}

fn read_notice(
    native: &UserNotification,
    app: String,
    label: String,
    id: u32,
    created: i64,
) -> Option<Notice> {
    let visual = native.Notification().ok()?.Visual().ok()?;
    let binding = visual
        .GetBinding(&KnownNotificationBindings::ToastGeneric().ok()?)
        .ok()?;
    let mut text = binding
        .GetTextElements()
        .ok()?
        .into_iter()
        .take(5)
        .filter_map(|text| text.Text().ok().map(|value| value.to_string_lossy()));
    let title = text.next().unwrap_or_default();
    let body = text.collect::<Vec<_>>().join("\n");
    Some(Notice {
        peer: String::new(),
        source: format!("desktop:windows:{id}"),
        app,
        conversation: String::new(),
        version: format!("{id}:{created}"),
        sender: label,
        title,
        body,
        received: runtime::now(),
        active: true,
        reply: false,
        read: false,
    })
}

pub fn start(runtime: Arc<Runtime>) {
    std::thread::spawn(move || {
        let Some(_com) = crate::native::Com::initialize() else {
            return;
        };
        let Some(own) = own_identity() else { return };
        let mut seen = None;
        let mut published = BTreeMap::new();
        while !runtime.stop.load(Ordering::Relaxed) {
            let listener = allowed_listener();
            runtime.observer_health(listener.is_some());
            let snapshot = listener
                .filter(|_| runtime.desktop_observation_enabled() && runtime::unlocked())
                .and_then(|listener| {
                    listener
                        .GetNotificationsAsync(NotificationKinds::Toast)
                        .ok()
                })
                .and_then(|operation| operation.join().ok());
            if let Some(snapshot) = snapshot {
                let mut current = HashSet::new();
                for native in snapshot.into_iter().take(500) {
                    let (Ok(id), Ok(time)) = (native.Id(), native.CreationTime()) else {
                        continue;
                    };
                    let key = (id, time.UniversalTime);
                    current.insert(key);
                    if seen
                        .as_ref()
                        .is_none_or(|seen: &HashSet<_>| seen.contains(&key))
                    {
                        continue;
                    }
                    let Some((app, name)) = app_identity(&native, &own) else {
                        continue;
                    };
                    if !runtime.desktop_app_selected(&app) {
                        continue;
                    }
                    if let Some(notice) =
                        read_notice(&native, app.clone(), name, id, time.UniversalTime)
                    {
                        runtime.desktop_notice(notice, id);
                        published.insert(id, (key, app));
                    }
                }
                published.retain(|id, (key, app)| {
                    let keep = current.contains(key) && runtime.desktop_app_selected(app);
                    if !keep {
                        runtime.desktop_removed(&format!("desktop:windows:{id}"));
                    }
                    keep
                });
                seen = Some(current);
            } else {
                seen = None;
                for id in std::mem::take(&mut published).into_keys() {
                    runtime.desktop_removed(&format!("desktop:windows:{id}"));
                }
            }
            std::thread::sleep(Duration::from_secs(1));
        }
        runtime.observer_health(false);
    });
}
