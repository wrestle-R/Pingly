import { useState, type ReactNode } from "react";
import { ClipboardIcon } from "lucide-react";
import { invoke, type Peer, type Policy } from "@/lib/native";
import { Action } from "./common";

export function clipboardUnavailable(peer: Peer, local: Policy, remote?: Policy) {
  if (!peer.reachable) return "Your phone is offline.";
  if (!remote) return "Waiting for the phone to connect.";
  if (local.paused) return "Resume sharing on this computer to send the clipboard.";
  if (remote.paused) return "Resume sharing on your phone to send the clipboard.";
  if (!local.enabled.clipboard) return "Allow clipboard sharing on this computer.";
  if (!remote.enabled.clipboard) return "Allow clipboard sharing on your phone.";
  return "";
}

export function ClipboardAction({
  peer,
  unavailable,
  children,
}: {
  peer: Peer;
  unavailable: string;
  children?: ReactNode;
}) {
  const [status, setStatus] = useState("");
  return (
    <div className="flex min-w-0 flex-col items-start gap-2">
      <div className="flex flex-wrap items-start gap-2">
        <Action
          variant="default"
          disabled={Boolean(unavailable)}
          action={async () => {
            setStatus("Sending clipboard…");
            try {
              await invoke("send_clipboard", { deviceId: peer.id });
              setStatus(`Clipboard sent. Check ${peer.name} to confirm it arrived.`);
            } catch (error) {
              setStatus("");
              throw error;
            }
          }}
        >
          <ClipboardIcon data-icon="inline-start" aria-hidden="true" />
          Send clipboard
        </Action>
        {children}
      </div>
      <p role="status" className="wrap-anywhere text-sm text-muted-foreground empty:hidden">
        {unavailable || status}
      </p>
    </div>
  );
}
