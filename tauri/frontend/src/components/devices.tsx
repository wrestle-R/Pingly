import {
  Empty,
  EmptyHeader,
  EmptyTitle,
  EmptyDescription,
  EmptyMedia,
} from "@/components/ui/empty";
import { useEffect, useState } from "react";
import { SmartphoneIcon, Link2Icon, ChevronDownIcon } from "lucide-react";
import { Button } from "@/components/ui/button";
import { Badge } from "@/components/ui/badge";
import { Skeleton } from "@/components/ui/skeleton";
import {
  Collapsible,
  CollapsibleTrigger,
  CollapsibleContent,
} from "@/components/ui/collapsible";
import { Action, CheckField, Confirm, Panel, Message } from "./common";
import { ClipboardAction, clipboardUnavailable } from "./clipboard-action";
import { defaultPolicy, deviceIdentityLabels, invoke, uniquePeers, type FeatureSnapshot, type Peer } from "@/lib/native";
function Device({ peer, identity, refresh, onOpenSharing, snapshot }: {
  peer: Peer;
  identity?: string;
  refresh: () => void;
  onOpenSharing?: (id: string) => void;
  snapshot?: FeatureSnapshot | null;
}) {
  const [checked, setChecked] = useState(false);
  useEffect(
    () => setChecked(false),
    [peer.verification, peer.requested_by_peer],
  );
  const pair = (action: string) =>
    invoke("pairing", {
      deviceId: peer.id,
      action,
      expectedVerification: action === "accept" ? peer.verification : null,
    });
  return (
    <article className="device-row">
      <div className="device-icon">
        <SmartphoneIcon aria-hidden="true" />
      </div>
      <div className="min-w-0 flex-1">
        <div className="flex flex-wrap items-center gap-3">
          <h3 className="wrap-anywhere">{peer.name}</h3>
          {identity && <span className="wrap-anywhere text-xs text-muted-foreground">ID {identity}</span>}
          <Badge
            variant={peer.paired && peer.reachable ? "default" : "secondary"}
          >
            {peer.paired
              ? peer.reachable
                ? "Connected"
                : "Offline"
              : "Not paired"}
          </Badge>
        </div>
        <p className="mt-1 text-sm text-muted-foreground">
          {peer.requested_by_peer
            ? "Your phone is requesting to connect."
            : peer.requested
              ? "Waiting for approval on your phone."
              : peer.paired
                ? peer.reachable ? "" : "Open Pingly on your phone to reconnect."
                : "Compare the pairing code on your phone."}
        </p>
        {(peer.requested || peer.requested_by_peer) && (
          <>
            <code className="pair-code">
              {peer.verification || "Verification unavailable"}
            </code>
            {peer.requested_by_peer && (
              <CheckField
                id={`verify-${peer.id}`}
                label="I checked this value on my phone"
                checked={checked}
                disabled={!peer.verification}
                onChange={setChecked}
              />
            )}
          </>
        )}
        {peer.paired && peer.reachable && (
          <div className="mt-4">
            <ClipboardAction
              peer={peer}
              unavailable={clipboardUnavailable(peer, snapshot?.policies[peer.id] ?? defaultPolicy(), snapshot?.remote_policies[peer.id])}
            >
              {onOpenSharing && (
                <Button variant="outline" onClick={() => onOpenSharing(peer.id)}>Open Files & clipboard</Button>
              )}
            </ClipboardAction>
          </div>
        )}
        <div className="mt-3 flex flex-wrap items-start gap-2">
          {peer.requested_by_peer && (
            <Action
              action={() => pair("accept")}
              disabled={!checked || !peer.verification}
              done={refresh}
              variant="default"
            >
              Accept pairing
            </Action>
          )}
          {peer.requested || peer.requested_by_peer ? (
            <Action action={() => pair("cancel")} done={refresh}>
              Cancel pairing
            </Action>
          ) : peer.paired ? (
            <Confirm
              label="Unpair"
              title={`Unpair ${peer.name}?`}
              description="Sharing will stop. Both devices will need approval to connect again."
              action={async () => {
                await pair("unpair");
                refresh();
              }}
            />
          ) : (
            <Action
              action={() => pair("request")}
              disabled={!peer.reachable}
              done={refresh}
              variant="default"
            >
              Request pairing
            </Action>
          )}
        </div>
      </div>
    </article>
  );
}
export function Devices({
  peers,
  lanRunning,
  peersLoading = false,
  lanLoading = false,
  owned,
  error,
  refresh,
  onOpenSharing,
  snapshot,
}: {
  peers: Peer[] | null;
  lanRunning: boolean | null;
  peersLoading?: boolean;
  lanLoading?: boolean;
  owned: boolean;
  error: string;
  refresh: () => void;
  onOpenSharing?: (id: string) => void;
  snapshot?: FeatureSnapshot | null;
}) {
  const list = uniquePeers(peers || []);
  const labels = deviceIdentityLabels(list);
  const primary = list.filter(p => !p.paired || p.reachable);
  const saved = list.filter(p => p.paired && !p.reachable);
  const serviceRunning = owned || lanRunning === true;
  return (
    <Panel title={list.length ? "Your devices" : "Pair your phone"}>
      {error && <Message>{error}</Message>}
      {peersLoading ? (
        <Skeleton className="h-28 w-full" />
      ) : peers && !primary.length ? (
        <Empty>
          <EmptyHeader>
            <EmptyMedia variant="icon">
              <Link2Icon />
            </EmptyMedia>
            <EmptyTitle>{saved.length ? "Your phone is offline" : "No devices found"}</EmptyTitle>
            <EmptyDescription>
              Open Pingly on your phone and connect both devices to the same network.
              {saved.length === 0 && " Select your phone here and compare the pairing codes."}
            </EmptyDescription>
          </EmptyHeader>
        </Empty>
      ) : (
        primary.map((peer) => <Device key={peer.id} peer={peer} identity={labels.get(peer.id)} refresh={refresh} onOpenSharing={onOpenSharing} snapshot={snapshot} />)
      )}
      {saved.length > 0 && (
        <Collapsible className="mt-4 border-t pt-4">
          <CollapsibleTrigger asChild>
            <Button variant="ghost">
              Saved offline ({saved.length})
              <ChevronDownIcon data-icon="inline-end" />
            </Button>
          </CollapsibleTrigger>
          <CollapsibleContent>
            {saved.map((peer) => (
              <Device key={peer.id} peer={peer} identity={labels.get(peer.id)} refresh={refresh} />
            ))}
          </CollapsibleContent>
        </Collapsible>
      )}
      <div className="mt-4 flex flex-wrap items-center justify-between gap-3 border-t pt-4">
        <span className="text-sm text-muted-foreground">
          {serviceRunning
            ? "Connection service running"
            : lanRunning === false
              ? "Connection service stopped"
              : lanLoading ? "Checking connection service…" : "Connection service status unavailable"}
        </span>
        <div className="action-row">
          {!serviceRunning && !lanLoading && (
            <Action action={() => invoke("start_lan")} variant="default" done={refresh}>
              Start connection service
            </Action>
          )}
          <Button variant="outline" onClick={refresh}>Refresh devices</Button>
        </div>
      </div>
      {owned && (
        <Collapsible className="mt-2">
          <CollapsibleTrigger asChild>
            <Button variant="ghost">Manage connection service</Button>
          </CollapsibleTrigger>
          <CollapsibleContent className="pt-2">
            <Action action={() => invoke("stop_lan")} done={refresh}>Stop service</Action>
          </CollapsibleContent>
        </Collapsible>
      )}
    </Panel>
  );
}
