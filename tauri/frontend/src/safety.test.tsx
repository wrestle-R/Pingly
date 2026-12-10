import { describe, it, expect, vi, beforeEach } from "vitest";
import { act, fireEvent, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { Devices } from "./components/devices";
import { Inbox } from "./components/inbox";
import { Sharing } from "./components/sharing";
import App from "./App";
import { Settings } from "./components/settings";
import { TailnetSetup } from "./components/tailnet-setup";
import {
  invoke,
  uniquePeers,
  type Peer,
  type FeatureSnapshot,
} from "./lib/native";
vi.mock("@tauri-apps/api/core", () => ({ invoke: vi.fn() }));
const native = vi.mocked(invoke),
  refresh = vi.fn();
const phone: Peer = {
  id: "one",
  name: "Test phone",
  paired: true,
  reachable: true,
  requested: false,
  requested_by_peer: false,
  verification: "",
};
const snapshot: FeatureSnapshot = {
  policies: {},
  remote_policies: {},
  history: [],
  battery: {},
  clipboard_available: false,
  private_hidden: false,
  transfers: [],
  folders: {},
  links: [],
};
beforeEach(() => {
  native.mockReset();
  refresh.mockReset();
  native.mockResolvedValue([]);
});
describe("native frontend safety boundaries", () => {
  it("retries setup, copies an invite and disconnects inside Pingly", async () => {
    const user = userEvent.setup();
    const fresh = { configured: false, connected: false, can_invite: false };
    const joined = { configured: true, connected: true, can_invite: true };
    native
      .mockResolvedValueOnce({ status: fresh })
      .mockResolvedValueOnce({ status: fresh, error: "The setup code expired." })
      .mockResolvedValueOnce({ status: joined })
      .mockResolvedValueOnce({ status: joined, invite: "test-pairing-invite" })
      .mockResolvedValueOnce({ status: { ...fresh, configured: true } });
    render(<TailnetSetup />);

    const field = screen.getByLabelText("Pingly setup code") as HTMLInputElement;
    expect(field.type).toBe("password");
    await user.type(field, "expired");
    await user.click(screen.getByRole("button", { name: "Connect" }));
    expect(await screen.findByText("The setup code expired.")).toBeTruthy();
    expect(field.value).toBe("");

    await user.type(field, "replacement");
    await user.click(screen.getByRole("button", { name: "Connect" }));
    await user.click(await screen.findByRole("button", { name: "Invite a device" }));
    await user.click(await screen.findByRole("button", { name: "Copy setup code" }));
    expect(await navigator.clipboard.readText()).toBe("test-pairing-invite");
    expect(await screen.findByText("Setup code copied.")).toBeTruthy();

    await user.click(screen.getByRole("button", { name: "Disconnect" }));
    expect(await screen.findByRole("button", { name: "Reconnect" })).toBeTruthy();
    expect(native.mock.calls).toEqual([
      ["tailnet_request", { action: "status" }],
      ["tailnet_request", { action: "connect", code: "expired" }],
      ["tailnet_request", { action: "connect", code: "replacement" }],
      ["tailnet_request", { action: "invite", code: "" }],
      ["tailnet_request", { action: "pause", code: "" }],
    ]);
  });

  it("sends the system clipboard to the selected phone with one click", async () => {
    const user = userEvent.setup();
    native.mockImplementation(async (command) => {
      if (command === "send_clipboard" && native.mock.calls.filter(([c]) => c === command).length > 1) {
        throw "Copy some text first, then try again.";
      }
      return [];
    });
    const ready = { ...snapshot, remote_policies: { one: {
      paused: false, show_locked: false, enabled: { clipboard: true }, desktop_apps: [],
    } } };
    const view = render(<Sharing peers={[phone]} snapshot={ready} refresh={refresh} />);
    expect(native).not.toHaveBeenCalledWith("send_clipboard", expect.anything());
    await user.click(screen.getByRole("button", { name: "Send clipboard" }));
    expect(native).toHaveBeenCalledWith("send_clipboard", { deviceId: "one" });
    expect(await screen.findByText("Clipboard sent. Check Test phone to confirm it arrived.")).toBeTruthy();
    await user.click(screen.getByRole("button", { name: "Send clipboard" }));
    expect((await screen.findByRole("alert")).textContent).toContain("Copy some text first");
    expect(screen.queryByText(/Clipboard sent/)).toBeNull();
    view.rerender(<Sharing peers={[{ ...phone, reachable: false }]} snapshot={ready} refresh={refresh} />);
    await user.click(screen.getByRole("button", { name: "Saved offline phones (1)" }));
    expect((screen.getByRole("button", { name: "Send clipboard" }) as HTMLButtonElement).disabled).toBe(true);
    expect(screen.getByText("Your phone is offline.")).toBeTruthy();
  });
  it("exposes outgoing progress and cancellation without cancellation on sent receipts", async () => {
    const user = userEvent.setup();
    const outgoing = {
      id: "out",
      peer: "one",
      name: "synthetic.txt",
      size: 10,
      received: 5,
      state: "sending",
      direction: "send" as const,
    };
    const view = render(
      <Sharing
        peers={[phone]}
        snapshot={{ ...snapshot, transfers: [outgoing] }}
        refresh={refresh}
      />,
    );
    await user.click(screen.getByRole("button", { name: "Reject or cancel" }));
    expect(native).toHaveBeenCalledWith("feature_action", {
      deviceId: "one",
      kind: "file_cancel",
      data: { id: "out" },
    });
    view.rerender(
      <Sharing
        peers={[phone]}
        snapshot={{
          ...snapshot,
          transfers: [{ ...outgoing, received: 10, state: "sent" }],
        }}
        refresh={refresh}
      />,
    );
    expect(
      screen.queryByRole("button", { name: "Reject or cancel" }),
    ).toBeNull();
    expect(screen.getByText("Sent to your phone.")).toBeTruthy();
  });
  it("renders the React workspace and supports keyboard theme selection", async () => {
    const user = userEvent.setup();
    native.mockImplementation(async (command) =>
      command === "device_list"
        ? []
        : command === "feature_snapshot"
          ? snapshot
          : command === "owns_lan"
            ? false
            : false,
    );
    render(<App />);
    expect(await screen.findByText("No devices found")).toBeTruthy();
    expect(native).not.toHaveBeenCalledWith("feature_snapshot", expect.anything());
    await user.click(screen.getByRole("button", { name: "Appearance" }));
    await user.keyboard("{ArrowDown}{ArrowDown}{Enter}");
    expect(screen.queryByRole("menu")).toBeNull();
    await user.click(screen.getByRole("button", { name: "Files & clipboard" }));
    expect(
      screen.getByRole("heading", { level: 1, name: "Files & clipboard" }),
    ).toBeTruthy();
  });
  it("keeps the paired device visible if the service status check fails", async () => {
    native.mockImplementation(async command => {
      if (command === "device_list") return [phone];
      if (command === "lan_running") throw "Could not read connection health";
      if (command === "feature_snapshot") return snapshot;
      return false;
    });
    render(<App />);
    expect((await screen.findByRole("alert")).textContent).toContain("Could not read connection health");
    expect(screen.getByRole("button", { name: "Test phone" })).toBeTruthy();
    expect(screen.getByText("1 device connected")).toBeTruthy();
  });
  it("keeps the connected workspace and opens sharing for the selected identity", async () => {
    const user = userEvent.setup();
    const other = { ...phone, id: "second-phone" };
    native.mockImplementation(async (command) =>
      command === "device_list" ? [phone, phone, other]
        : command === "feature_snapshot" ? snapshot
          : command === "owns_lan" ? false
            : command === "desktop_apps" ? []
              : true,
    );
    const view = render(<App />);
    await user.click(await screen.findByRole("button", { name: "Test phone (-phone)" }));
    expect(screen.getByRole("heading", { name: "Files & clipboard" })).toBeTruthy();
    const ids = [...view.container.querySelectorAll('[data-slot="card-description"]')];
    expect(ids[0]?.textContent).toContain("ID -phone");
    expect(ids[1]?.textContent).toContain("ID one");
  });
  it("sends clipboard from Devices without opening the sharing page", async () => {
    const user = userEvent.setup();
    const remote = {
      paused: false, show_locked: false, enabled: { clipboard: true }, desktop_apps: [],
    };
    native.mockImplementation(async (command) =>
      command === "device_list" ? [phone, phone]
        : command === "feature_snapshot" ? { ...snapshot, remote_policies: { one: remote } }
          : command === "owns_lan" ? false
            : true,
    );
    render(<App />);
    const send = await screen.findByRole<HTMLButtonElement>("button", { name: "Send clipboard" });
    await waitFor(() => expect(send.disabled).toBe(false));
    await user.click(send);
    expect(native.mock.calls.filter(([command]) => command === "send_clipboard"))
      .toEqual([["send_clipboard", { deviceId: "one" }]]);
    expect(screen.getByRole("heading", { level: 1, name: "Devices" })).toBeTruthy();
  });
  it("shares only with the live identity when an offline saved peer has the same name", async () => {
    const user=userEvent.setup();
    render(<Sharing peers={[{...phone,id:"old",reachable:false},phone]} snapshot={snapshot} refresh={refresh} />);
    expect(screen.getAllByRole("button",{name:"Browse phone folders"})).toHaveLength(1);
    await user.click(screen.getByRole("button",{name:"Browse phone folders"}));
    expect(native).toHaveBeenCalledWith("feature_action",{deviceId:phone.id,kind:"folder_list",data:{}});
  });
  it("deduplicates protocol identities without merging trust by display name", () => {
    const other = { ...phone, id: "two", paired: false };
    expect(uniquePeers([other, { ...phone, paired: false }, phone])).toEqual([
      phone,
      other,
    ]);
  });
  it("coalesces multiple routes and reconnects for one paired ID while keeping an equal-name peer", () => {
    const offline = { ...phone, reachable: false };
    const other = { ...phone, id: "two", reachable: false };
    expect(uniquePeers([offline, phone, phone, other])).toEqual([phone, other]);
    expect(uniquePeers([offline, other])).toEqual([offline, other]);
    expect(uniquePeers([phone, other, offline])).toEqual([phone, other]);
    expect(uniquePeers([offline, { ...phone, paired: false }, other])).toEqual([offline, other]);
  });
  it("requires a fresh comparison when the pairing value changes", async () => {
    const user = userEvent.setup();
    const pending = {
      ...phone,
      paired: false,
      requested_by_peer: true,
      verification: "synthetic-one",
    };
    const view = render(
      <Devices
        peers={[pending]}
        lanRunning={null}
        owned={false}
        error=""
        refresh={refresh}
      />,
    );
    const accept = screen.getByRole("button", { name: "Accept pairing" });
    expect((accept as HTMLButtonElement).disabled).toBe(true);
    await user.click(screen.getByRole("checkbox"));
    await user.click(accept);
    expect(native).toHaveBeenCalledWith("pairing", {
      deviceId: "one",
      action: "accept",
      expectedVerification: "synthetic-one",
    });
    view.rerender(
      <Devices
        peers={[{ ...pending, verification: "synthetic-two" }]}
        lanRunning={null}
        owned={false}
        error=""
        refresh={refresh}
      />,
    );
    expect(
      (
        screen.getByRole("button", {
          name: "Accept pairing",
        }) as HTMLButtonElement
      ).disabled,
    ).toBe(true);
  });
  it("removes visible notification text and actions when privacy becomes hidden", () => {
    const item = {
      peer: "one",
      source: "synthetic",
      version: "1",
      app: "Test app",
      sender: "Test sender",
      title: "Test",
      body: "Synthetic private message",
      received: 0,
      conversation: "",
      active: true,
      reply: true,
      read: true,
    };
    const view = render(
      <Inbox
        snapshot={{ ...snapshot, history: [item] }}
        query=""
        setQuery={() => {}}
        refresh={refresh}
      />,
    );
    expect(screen.getByText(item.body)).toBeTruthy();
    view.rerender(
      <Inbox
        snapshot={{ ...snapshot, history: [item], private_hidden: true }}
        query=""
        setQuery={() => {}}
        refresh={refresh}
      />,
    );
    expect(screen.queryByText(item.body)).toBeNull();
    expect(screen.queryByRole("button", { name: "Send reply" })).toBeNull();
  });
  it("keeps entered text on refresh and preserves the last confirmed permission during a second save", async () => {
    const user = userEvent.setup();
    render(<Sharing peers={[phone]} snapshot={{ ...snapshot, policies: { one: { paused: false, show_locked: false, enabled: {}, desktop_apps: [] } } }} refresh={refresh} />);
    await user.click(screen.getByRole("button", { name: "Enter text manually" }));
    await user.type(
      screen.getByLabelText("Text to send to the phone clipboard"),
      "https://example.com",
    );
    await user.click(screen.getByRole("button", { name: "Device permissions & privacy" }));
    await user.click(screen.getByLabelText("Allow clipboard"));
    await waitFor(() =>
      expect(native).toHaveBeenCalledWith(
        "feature_policy",
        expect.objectContaining({
          policy: expect.objectContaining({ enabled: { clipboard: true } }),
        }),
      ),
    );
    await user.click(screen.getByLabelText("Allow files"));
    await waitFor(() =>
      expect(native).toHaveBeenCalledWith(
        "feature_policy",
        expect.objectContaining({
          policy: expect.objectContaining({
            enabled: { clipboard: true, files: true },
          }),
        }),
      ),
    );
    expect(
      (screen.getByLabelText("Text to send to the phone clipboard") as HTMLInputElement).value,
    ).toBe("https://example.com");
  });
  it("loads desktop apps on demand and hides private sharing content while polling recovers", async () => {
    const user = userEvent.setup();
    const sharingSnapshot: FeatureSnapshot = { ...snapshot, links: [["one", "https://example.test/private"]] };
    let result: FeatureSnapshot | undefined = sharingSnapshot;
    let peerListAvailable = true;
    native.mockImplementation(async command => {
      switch (command) {
        case "device_list":
          if (!peerListAvailable) throw "Could not check devices";
          return [phone];
        case "lan_running": return true;
        case "desktop_apps": return [["synthetic", "Synthetic app"]];
        case "feature_snapshot":
          if (!result) throw "Storage busy";
          return result;
        default: return false;
      }
    });
    render(<App />);
    await user.click(screen.getByRole("button", { name: "Files & clipboard" }));
    expect(await screen.findByText("https://example.test/private")).toBeTruthy();
    expect(native.mock.calls.some(([command]) => command === "desktop_apps")).toBe(false);
    const apps = screen.getByRole("button", { name: /Desktop notification apps/ });
    await user.click(apps);
    expect(await screen.findByLabelText("Synthetic app")).toBeTruthy();
    await user.click(apps);
    await user.click(apps);
    expect(await screen.findByLabelText("Synthetic app")).toBeTruthy();
    expect(native.mock.calls.filter(([command]) => command === "desktop_apps")).toHaveLength(1);
    await user.click(screen.getByRole("button", { name: "Enter text manually" }));
    const draft = () => screen.queryByLabelText<HTMLTextAreaElement>("Text to send to the phone clipboard");
    await user.type(draft()!, "a draft");

    native.mockClear();
    result = undefined;
    peerListAvailable = false;
    await act(async () => document.dispatchEvent(new Event("visibilitychange")));
    expect(screen.getByText("Storage busy")).toBeTruthy();
    expect(screen.queryByText("https://example.test/private")).toBeNull();
    expect(draft()).toBeNull();
    expect(native.mock.calls.some(([command]) => command === "lan_running" || command === "owns_lan")).toBe(false);

    result = sharingSnapshot;
    peerListAvailable = true;
    await act(async () => document.dispatchEvent(new Event("visibilitychange")));
    expect(draft()?.value).toBe("a draft");
    result = { ...snapshot, private_hidden: true };
    await act(async () => document.dispatchEvent(new Event("visibilitychange")));
    expect(draft()).toBeNull();
    result = sharingSnapshot;
    await act(async () => document.dispatchEvent(new Event("visibilitychange")));
    expect(draft()?.value).toBe("");
  });

  it("debounces inbox search and discards late results for a previous query", async () => {
    const user = userEvent.setup();
    const notice = (body: string) => ({
      peer: "one", source: "one", version: "1", app: "Synthetic", sender: "",
      title: "Test", body, received: 0, conversation: "", active: true, reply: true, read: false,
    });
    let finishOld: (value: FeatureSnapshot) => void = () => {};
    native.mockImplementation(async (command, args) => {
      if (command === "device_list") return [];
      if (command !== "feature_snapshot") return false;
      const query = args && "query" in args ? args.query : undefined;
      switch (query) {
        case "first":
          return new Promise<FeatureSnapshot>(resolve => { finishOld = resolve; });
        case "latest":
          return { ...snapshot, history: [notice("Latest result")] };
        default:
          return { ...snapshot, history: query === "" ? [notice("Initial result")] : [] };
      }
    });
    render(<App />);
    await user.click(screen.getByRole("button", { name: "Inbox" }));
    expect(await screen.findByText("Initial result")).toBeTruthy();
    const search = screen.getByRole("searchbox");
    native.mockClear();
    fireEvent.change(search, { target: { value: "f" } });
    fireEvent.change(search, { target: { value: "first" } });
    expect(screen.getByText("Loading inbox…")).toBeTruthy();
    expect(screen.queryByText("Initial result")).toBeNull();
    await waitFor(() => expect(native).toHaveBeenCalledWith("feature_snapshot", { query: "first" }));
    expect(native).not.toHaveBeenCalledWith("feature_snapshot", { query: "f" });
    fireEvent.change(search, { target: { value: "latest" } });
    expect(await screen.findByText("Latest result")).toBeTruthy();
    await act(async () => finishOld({ ...snapshot, history: [notice("Old result")] }));
    expect(screen.queryByText("Old result")).toBeNull();
    expect(screen.getByText("Latest result")).toBeTruthy();
  });

  it("offers code copy only in an OTP context and labels each peer's reply independently", async () => {
    const user = userEvent.setup();
    const item = {
      peer: "one", source: "same", version: "1", app: "Synthetic", sender: "",
      title: "Test", body: "Order number 739201", received: 0, conversation: "",
      active: true, reply: true, read: false,
    };
    render(<Inbox snapshot={{ ...snapshot, history: [
      item, { ...item, peer: "two", body: "Your verification code is 408227" },
    ] }} query="" setQuery={() => {}} refresh={refresh} />);
    const replies = screen.getAllByLabelText("Reply");
    expect(replies).toHaveLength(2);
    expect(replies[0].id).not.toBe(replies[1].id);
    await user.click(screen.getByRole("button", { name: "Copy code" }));
    expect(await navigator.clipboard.readText()).toBe("408227");
  });

  it("clears downloaded approval when a new update check fails", async () => {
    const user = userEvent.setup();
    native.mockImplementation(async (command) => {
      if (command === "check_updates")
        return {
          version: "0.1.2",
          size: 1024,
          downloaded: false,
          message: "Test candidate",
        };
      if (command === "download_update")
        return { version: "0.1.2", size: 1024, downloaded: true, message: "" };
      return undefined;
    });
    render(<Settings />);
    await user.click(screen.getByRole("button", { name: "Check for updates" }));
    await user.click(
      screen.getByRole("button", { name: "Download and verify" }),
    );
    await user.click(
      screen.getByLabelText("I approve installing this verified update"),
    );
    expect(
      (
        screen.getByRole("button", {
          name: "Install update",
        }) as HTMLButtonElement
      ).disabled,
    ).toBe(false);
    native.mockRejectedValueOnce("Synthetic offline");
    await user.click(screen.getByRole("button", { name: "Check for updates" }));
    expect(
      (
        screen.getByRole("button", {
          name: "Install update",
        }) as HTMLButtonElement
      ).disabled,
    ).toBe(true);
    expect(
      (screen.getByRole("checkbox") as HTMLInputElement).getAttribute(
        "data-state",
      ),
    ).toBe("unchecked");
  });
});
