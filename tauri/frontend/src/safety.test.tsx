import { describe, it, expect, vi, beforeEach } from "vitest";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { Devices } from "./components/devices";
import { Inbox } from "./components/inbox";
import { Sharing } from "./components/sharing";
import App from "./App";
import { Settings } from "./components/settings";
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
            : { native_service: false },
    );
    render(<App />);
    await user.click(screen.getByRole("button", { name: "Appearance" }));
    await user.keyboard("{ArrowDown}{ArrowDown}{Enter}");
    expect(screen.queryByRole("menu")).toBeNull();
    await user.click(screen.getByRole("button", { name: "Files & clipboard" }));
    expect(
      screen.getByRole("heading", { level: 1, name: "Files & clipboard" }),
    ).toBeTruthy();
  });
  it("keeps the connected workspace and opens sharing for the selected identity", async () => {
    const user = userEvent.setup();
    const other = { ...phone, id: "second-phone" };
    native.mockImplementation(async (command) =>
      command === "device_list" ? [phone, phone, other]
        : command === "feature_snapshot" ? snapshot
          : command === "owns_lan" ? false
            : command === "desktop_apps" ? []
              : { native_service: true },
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
            : { native_service: true },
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
        health={null}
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
        health={null}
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
