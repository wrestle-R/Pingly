import { useEffect, useRef, useState } from "react";
import { Input } from "@/components/ui/input";
import { Textarea } from "@/components/ui/textarea";
import {
  Field,
  FieldGroup,
  FieldLabel,
  FieldSet,
  FieldLegend,
} from "@/components/ui/field";
import {
  Collapsible,
  CollapsibleTrigger,
  CollapsibleContent,
} from "@/components/ui/collapsible";
import { Button } from "@/components/ui/button";
import { Action, CheckField, Panel, Message } from "./common";
import { ClipboardAction, clipboardUnavailable } from "./clipboard-action";
import {
  defaultPolicy,
  deviceIdentityLabels,
  errorText,
  invoke,
  type Peer,
  type Policy,
  type FeatureSnapshot,
  usePoll,
  uniquePeers,
} from "@/lib/native";
type DesktopApps = ReturnType<typeof usePoll<[string, string][]>>;

function SharingPeer({
  peer,
  identity,
  apps,
  requestApps,
  snapshotError,
  snapshot,
  refresh,
}: {
  peer: Peer;
  identity?: string;
  apps: DesktopApps;
  requestApps: () => void;
  snapshotError: string;
  snapshot: FeatureSnapshot;
  refresh: () => void;
}) {
  const [policy, setPolicy] = useState(
    () => snapshot.policies[peer.id] || defaultPolicy(),
  );
  const [busy, setBusy] = useState(false),
    [error, setError] = useState(""),
    [search, setSearch] = useState(""),
    [text, setText] = useState("");
  const guard = useRef(false);
  const locked = snapshot.private_hidden && !snapshotError;
  useEffect(() => {
    if (locked) setText("");
  }, [locked]);
  async function save(next: Policy) {
    if (guard.current) return;
    guard.current = true;
    setBusy(true);
    setError("");
    try {
      await invoke("feature_policy", { deviceId: peer.id, policy: next });
      setPolicy(next);
      refresh();
    } catch (e) {
      setError(errorText(e));
    } finally {
      guard.current = false;
      setBusy(false);
    }
  }
  const act = (kind: string, data = {}) =>
    invoke("feature_action", { deviceId: peer.id, kind, data });
  const remote = snapshot.remote_policies[peer.id],
    battery = snapshot.battery[peer.id],
    listing = snapshot.folders[peer.id];
  const unavailable = clipboardUnavailable(peer, policy, remote);
  return (
    <Panel
      title={peer.name}
      description={
        (identity ? `ID ${identity} · ` : "") + (!peer.reachable
          ? "Offline"
          : remote
          ? `Phone sharing is ${remote.paused ? "paused" : "ready"}.`
          : "Waiting for the phone to connect.")
      }
    >
      <ClipboardAction peer={peer} unavailable={unavailable} />
      {!peer.reachable && (
        <Button variant="outline" className="mt-2" onClick={refresh}>Refresh connection</Button>
      )}
      <div className="section-divider">
        <p className="mb-3 text-sm text-muted-foreground">
          {battery
            ? `Phone battery ${battery.level}%${battery.charging ? " · charging" : ""}`
            : "Phone battery unavailable"}
        </p>
        <div className="action-row">
          <Action disabled={!peer.reachable} action={() => act("battery_request")}> Refresh battery</Action>
          <Action disabled={!peer.reachable} action={() => act("ring")}> Ring phone · 30 seconds</Action>
          <Action disabled={!peer.reachable} action={() => act("ring_stop")}> Stop ringing</Action>
          <Action disabled={!peer.reachable} action={() => invoke("offer_file", { deviceId: peer.id })}>
            Choose file to send
          </Action>
          <Action disabled={!peer.reachable} action={() => act("folder_list")}>
            Browse phone folders
          </Action>
        </div>
      </div>
      {snapshot.transfers
        .filter((t) => t.peer === peer.id)
        .map((t) => (
          <div className="section-divider" key={t.id}>
            <p className="mb-3">
              {t.name} · {t.received}/{t.size} bytes{" "}
              {t.direction === "send" ? "sent" : "received"} · {t.state}
            </p>
            <div className="action-row">
              {t.state === "approval_required" && (
                <Action action={() => act("file_accept", { id: t.id })}>
                  Accept transfer
                </Action>
              )}
              {t.state !== "saved" && t.state !== "sent" ? (
                <Action action={() => act("file_cancel", { id: t.id })}>
                  Reject or cancel
                </Action>
              ) : (
                <p className="text-sm text-muted-foreground">
                  {t.state === "sent"
                    ? "Sent to your phone."
                    : "Saved to Downloads/Pingly. Nothing was opened."}
                </p>
              )}
            </div>
          </div>
        ))}
      {listing && (
        <div className="section-divider flex flex-col gap-3">
          <Action action={() => act("folder_list")}>Shared folder roots</Action>
          {listing.error && (
            <Message>Folder access is unavailable or was revoked.</Message>
          )}
          {!listing.error && !listing.entries?.length && <Message>No accessible folders. On your phone, open Settings → Phone storage access, or choose a read-only folder.</Message>}
          {listing.entries?.map((entry) => (
            <div key={entry.id}>
              <Action
                action={() =>
                  act(entry.directory ? "folder_list" : "folder_read", {
                    node: entry.id,
                  })
                }
              >
                {entry.directory ? "Browse" : "Request download"}: {entry.name}
              </Action>
            </div>
          ))}
          {listing.next_offset != null && <Action action={() => act("folder_list", {node: listing.node || "", offset: listing.next_offset})}>Next page</Action>}
        </div>
      )}
      <Collapsible className="section-divider device-preferences">
        <CollapsibleTrigger asChild><Button variant="ghost">Device permissions & privacy</Button></CollapsibleTrigger>
        <CollapsibleContent className="pt-4">
      <FieldSet>
        <FieldLegend>Connection permissions</FieldLegend>
        <FieldGroup className="settings-grid">
          {[
            "paused",
            "show_locked",
            "notifications",
            "clipboard",
            "files",
            "folders",
            "battery",
            "ring",
            "slumber",
            "power",
          ].map((feature) => (
            <CheckField
              key={feature}
              id={`${peer.id}-${feature}`}
              label={
                feature === "paused"
                  ? "Pause sharing"
                  : feature === "show_locked"
                    ? "Show private content while locked"
                    : `Allow ${feature}`
              }
              description={
                feature === "show_locked"
                  ? "Applies to this laptop only. Leave off for private notifications."
                  : undefined
              }
              checked={
                feature === "paused"
                  ? policy.paused
                  : feature === "show_locked"
                    ? policy.show_locked
                    : (policy.enabled[feature] ?? feature === "power")
              }
              disabled={busy}
              onChange={(checked) =>
                void save({
                  ...policy,
                  ...(feature === "paused" || feature === "show_locked"
                    ? { [feature]: checked }
                    : { enabled: { ...policy.enabled, [feature]: checked } }),
                })
              }
            />
          ))}
        </FieldGroup>
      </FieldSet>
        </CollapsibleContent>
      </Collapsible>
      <Message>{error}</Message>
      {snapshot.desktop_notification_sharing !== false && (
      <Collapsible className="section-divider" onOpenChange={open => {
        if (open) requestApps();
      }}>
        <CollapsibleTrigger asChild>
          <Button variant="outline">
            Desktop notification apps · {policy.desktop_apps.includes("*") ? "All apps" : `${policy.desktop_apps.length} selected`}
          </Button>
        </CollapsibleTrigger>
        <CollapsibleContent className="mt-4 flex flex-col gap-3">
          <CheckField id={`${peer.id}-all-apps`} label="Share notifications from all desktop apps"
            checked={policy.desktop_apps.includes("*")} disabled={busy}
            onChange={(checked) => void save({ ...policy, desktop_apps: checked ? ["*"] : [] })} />
          <Input
            aria-label="Find a desktop app"
            placeholder="Find an app…"
            value={search}
            onChange={(e) => setSearch(e.target.value)}
          />
          <div className="max-h-64 overflow-auto flex flex-col gap-3">
            {apps.loading && <p role="status" className="text-sm text-muted-foreground">Loading desktop apps…</p>}
            {apps.error && <Message>{apps.error}</Message>}
            {apps.data
              ?.filter(([id, name]) =>
                `${id} ${name}`.toLowerCase().includes(search.toLowerCase()),
              )
              .map(([id, name]) => (
                <CheckField
                  key={id}
                  id={`${peer.id}-app-${id}`}
                  label={name}
                  checked={policy.desktop_apps.includes("*") || policy.desktop_apps.includes(id)}
                  disabled={busy || policy.desktop_apps.includes("*")}
                  onChange={(checked) =>
                    void save({
                      ...policy,
                      desktop_apps: checked
                        ? [...new Set([...policy.desktop_apps, id])]
                        : policy.desktop_apps.filter((value) => value !== id),
                    })
                  }
                />
              ))}
          </div>
        </CollapsibleContent>
      </Collapsible>
      )}
      <Collapsible className="section-divider">
        <CollapsibleTrigger asChild>
          <Button variant="ghost">Enter text manually</Button>
        </CollapsibleTrigger>
        <CollapsibleContent className="pt-3">
          {snapshot.private_hidden ? (
            <Message>{locked ? "Unlock this laptop to enter clipboard text." : "Waiting for clipboard status."}</Message>
          ) : (
          <FieldGroup>
        <Field>
          <FieldLabel htmlFor={`clipboard-${peer.id}`}>
            Text to send to the phone clipboard
          </FieldLabel>
          <Textarea
            id={`clipboard-${peer.id}`}
            maxLength={16384}
            value={text}
            onChange={(e) => setText(e.target.value)}
          />
        </Field>
        <Action
          disabled={!text || Boolean(unavailable)}
          action={async () => {
            await act("clipboard", { text });
            setText("");
          }}
        >
          Send clipboard text
        </Action>
          </FieldGroup>
          )}
        </CollapsibleContent>
      </Collapsible>
    </Panel>
  );
}
export function Sharing({
  peers,
  snapshot,
  loading = false,
  error = "",
  connectionError = "",
  refresh,
  onPairPhone,
  selectedPhone,
}: {
  peers: Peer[];
  snapshot: FeatureSnapshot | null;
  loading?: boolean;
  error?: string;
  connectionError?: string;
  refresh: () => void;
  onPairPhone?: () => void;
  selectedPhone?: string;
}) {
  const [appsRequested, setAppsRequested] = useState(false);
  const apps = usePoll<[string, string][]>("desktop_apps", {}, null, { enabled: appsRequested });
  const requestApps = () => {
    setAppsRequested(true);
    if (apps.error) apps.refresh();
  };
  const paired = uniquePeers(peers).filter(peer => peer.paired);
  const labels = deviceIdentityLabels(paired);
  const connected = paired.filter(peer => peer.reachable)
    .sort((a, b) => Number(b.id === selectedPhone) - Number(a.id === selectedPhone));
  const offline = paired.filter(peer => !peer.reachable);
  const renderPeer = (peer: Peer, current: FeatureSnapshot) => (
    <SharingPeer key={peer.id} peer={peer} identity={labels.get(peer.id)} apps={apps} requestApps={requestApps} snapshotError={error} snapshot={current} refresh={refresh} />
  );
  return (
    <div className="flex flex-col gap-6">
      {error && <Message>{error}</Message>}
      {connectionError && connectionError !== error && <Message>{connectionError}</Message>}
      {loading ? (
        <p role="status" className="text-sm text-muted-foreground">Loading sharing…</p>
      ) : !snapshot ? (
        !error && <Message>Sharing is unavailable. Check the connection service.</Message>
      ) : (
        <>
          {connected.map(peer => renderPeer(peer, snapshot))}
          {offline.length > 0 && (
            <Collapsible>
              <CollapsibleTrigger asChild>
                <Button variant="outline">Saved offline phones ({offline.length})</Button>
              </CollapsibleTrigger>
              <CollapsibleContent className="flex flex-col gap-3 pt-3">
                {offline.map(peer => renderPeer(peer, snapshot))}
              </CollapsibleContent>
            </Collapsible>
          )}
          {paired.length === 0 && (
            <Panel title="No phone paired">
              <p className="mb-3 text-muted-foreground">
                Pair your phone to share files and clipboard content.
              </p>
              {onPairPhone && <Button onClick={onPairPhone}>Pair a phone</Button>}
            </Panel>
          )}
          {(snapshot.clipboard_available || snapshot.links.length > 0) && (
            <Panel title="Received from your phone">
              <div className="flex flex-col gap-4">
                {snapshot.clipboard_available && (
                  <Action
                    action={async () =>
                      navigator.clipboard.writeText(
                        await invoke<string>("received_clipboard"),
                      )
                    }
                  >
                    Copy received clipboard
                  </Action>
                )}
                {snapshot.links.map(([peer, url], i) => (
                  <div key={`${peer}-${i}`} className="flex flex-col gap-2">
                    <p className="break-all text-sm">{url}</p>
                    <Action
                      action={() => invoke("open_received_link", { url })}
                    >
                      Open received link
                    </Action>
                  </div>
                ))}
              </div>
            </Panel>
          )}
        </>
      )}
    </div>
  );
}
