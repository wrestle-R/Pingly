import { useEffect, useState } from "react";
import { Message, Panel } from "@/components/common";
import { Button } from "@/components/ui/button";
import { Field, FieldGroup, FieldLabel } from "@/components/ui/field";
import { Input } from "@/components/ui/input";
import { errorText, invoke } from "@/lib/native";

type Status = {
  configured: boolean;
  connected: boolean;
  can_invite: boolean;
};

type Reply = { status: Status; invite: string | null; error: string | null };

export function TailnetSetup() {
  const [status, setStatus] = useState<Status>();
  const [setupCode, setSetupCode] = useState("");
  const [invite, setInvite] = useState("");
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState("");

  useEffect(() => {
    let mounted = true;
    void invoke<Reply>("tailnet_request", { action: "status" })
      .then((reply) => { if (mounted) setStatus(reply.status); })
      .catch((error: unknown) => { if (mounted) setMessage(errorText(error)); });
    return () => { mounted = false; };
  }, []);

  async function run(action: "connect" | "pause" | "invite") {
    setBusy(true);
    setInvite("");
    setMessage("");
    const code = setupCode.trim();
    setSetupCode("");
    try {
      const reply = await invoke<Reply>("tailnet_request", { action, code: action === "connect" ? code : "" });
      setStatus(reply.status);
      setMessage(reply.error ?? "");
      setInvite(reply.invite ?? "");
    } catch (error) {
      setMessage(errorText(error));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Panel title="Tailscale setup" description={status?.connected ? "Pingly has joined your tailnet." : "Connect this computer using your Pingly setup code."}>
      {status?.connected ? (
        <div className="flex flex-wrap gap-3">
          {status.can_invite && <Button disabled={busy} onClick={() => void run("invite")}>Invite a device</Button>}
          <Button variant="outline" disabled={busy} onClick={() => void run("pause")}>Disconnect</Button>
        </div>
      ) : (
        <form onSubmit={(event) => { event.preventDefault(); void run("connect"); }}>
          <FieldGroup>
            <Field>
              <FieldLabel htmlFor="tailnet-setup-code">Pingly setup code</FieldLabel>
              <Input id="tailnet-setup-code" type="password" autoComplete="off" maxLength={4096} disabled={busy}
                value={setupCode} onChange={(event) => setSetupCode(event.target.value)} />
            </Field>
            <div>
              <Button type="submit" disabled={busy || (!status?.configured && !setupCode.trim())}>
                {busy ? "Connecting…" : status?.configured && !setupCode.trim() ? "Reconnect" : "Connect"}
              </Button>
            </div>
          </FieldGroup>
        </form>
      )}
      {invite && (
        <div className="flex flex-wrap items-center gap-3">
          <Button variant="outline" onClick={() => {
            void navigator.clipboard.writeText(invite)
              .then(() => { setInvite(""); setMessage("Setup code copied."); })
              .catch(() => setMessage("Could not copy the setup code."));
          }}>Copy setup code</Button>
          <span className="text-sm text-muted-foreground">Paste it into Pingly on the device you want to enroll.</span>
        </div>
      )}
      <Message>{message}</Message>
    </Panel>
  );
}
