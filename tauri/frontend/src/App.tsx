import { useEffect, useRef, useState } from "react";
import {
  LayoutDashboardIcon,
  InboxIcon,
  ArrowLeftRightIcon,
  PhoneIcon,
  Settings2Icon,
  SunMoonIcon,
  ChevronDownIcon,
} from "lucide-react";
import {
  SidebarProvider,
  Sidebar,
  SidebarHeader,
  SidebarContent,
  SidebarGroup,
  SidebarGroupLabel,
  SidebarGroupContent,
  SidebarMenu,
  SidebarMenuItem,
  SidebarMenuButton,
  SidebarFooter,
  SidebarInset,
  SidebarTrigger,
  useSidebar,
} from "@/components/ui/sidebar";
import {
  DropdownMenu,
  DropdownMenuTrigger,
  DropdownMenuContent,
  DropdownMenuRadioGroup,
  DropdownMenuRadioItem,
  DropdownMenuLabel,
  DropdownMenuSeparator,
} from "@/components/ui/dropdown-menu";
import { Button } from "@/components/ui/button";
import { Devices } from "@/components/devices";
import { Sharing } from "@/components/sharing";
import { Inbox } from "@/components/inbox";
import { Calls, Settings } from "@/components/settings";
import { Panel } from "@/components/common";
import {
  usePoll,
  deviceIdentityLabels,
  uniquePeers,
  type Peer,
  type FeatureSnapshot,
} from "@/lib/native";
const pages = [
  {
    id: "overview",
    name: "Devices",
    icon: LayoutDashboardIcon,
  },
  {
    id: "inbox",
    name: "Inbox",
    icon: InboxIcon,
  },
  {
    id: "sharing",
    name: "Files & clipboard",
    icon: ArrowLeftRightIcon,
  },
  {
    id: "calls",
    name: "Calls",
    icon: PhoneIcon,
  },
  {
    id: "settings",
    name: "Settings",
    icon: Settings2Icon,
  },
];
function Theme() {
  const [theme, setTheme] = useState(() => {
    try {
      return localStorage.getItem("pingora-theme") || "system";
    } catch {
      return "system";
    }
  });
  useEffect(() => {
    const media = matchMedia("(prefers-color-scheme: dark)");
    const sync = () =>
      document.documentElement.classList.toggle(
        "dark",
        theme === "dark" || (theme === "system" && media.matches),
      );
    sync();
    media.addEventListener("change", sync);
    try {
      localStorage.setItem("pingora-theme", theme);
    } catch {}
    return () => media.removeEventListener("change", sync);
  }, [theme]);
  return (
    <DropdownMenu>
      <DropdownMenuTrigger asChild>
        <Button variant="outline" className="w-full justify-between">
          <span className="flex items-center gap-2">
            <SunMoonIcon className="size-4" />
            Appearance
          </span>
          <ChevronDownIcon className="size-4" />
        </Button>
      </DropdownMenuTrigger>
      <DropdownMenuContent align="start" className="min-w-48">
        <DropdownMenuLabel>Choose your theme</DropdownMenuLabel>
        <DropdownMenuSeparator />
        <DropdownMenuRadioGroup value={theme} onValueChange={setTheme}>
          <DropdownMenuRadioItem value="light">Light</DropdownMenuRadioItem>
          <DropdownMenuRadioItem value="dark">Dark</DropdownMenuRadioItem>
          <DropdownMenuRadioItem value="system">System</DropdownMenuRadioItem>
        </DropdownMenuRadioGroup>
      </DropdownMenuContent>
    </DropdownMenu>
  );
}
const retainPairedDevices = (peers: Peer[]) => peers.filter(peer => peer.paired);

function hidePrivateSnapshot(snapshot: FeatureSnapshot): FeatureSnapshot {
  return {
    ...snapshot,
    private_hidden: true,
    clipboard_available: false,
    history: [],
    transfers: [],
    folders: {},
    links: [],
  };
}

export default function App() {
  return (
    <SidebarProvider style={{ "--sidebar-width": "13rem" } as React.CSSProperties}>
      <Workspace />
    </SidebarProvider>
  );
}

function Workspace() {
  const { isMobile, openMobile, setOpenMobile } = useSidebar();
  const heading = useRef<HTMLHeadingElement>(null);
  const sidebarTrigger = useRef<HTMLButtonElement>(null);
  const focusDestination = useRef(false);
  const [page, setPage] = useState("overview"),
    [query, setQuery] = useState(""),
    [settledQuery, setSettledQuery] = useState(""),
    [selectedPhone, setSelectedPhone] = useState<string>();
  useEffect(() => {
    const timer = setTimeout(() => setSettledQuery(query), 250);
    return () => clearTimeout(timer);
  }, [query]);
  const overview = page === "overview";
  const searching = page === "inbox" && settledQuery !== query;
  const peers = usePoll<Peer[]>("device_list", {}, 3000, { onError: retainPairedDevices });
  const selected = pages.find((p) => p.id === page)!;
  const list = uniquePeers(peers.data || []);
  const connectedPeers = peers.error ? [] : list.filter((peer) => peer.paired && peer.reachable);
  const connected = connectedPeers.length;
  const lan = usePoll<boolean>("lan_running", {}, 3000, { enabled: overview });
  const owned = usePoll<boolean>("owns_lan", {}, 3000, { enabled: overview });
  const features = usePoll<FeatureSnapshot>(
    "feature_snapshot", { query: page === "inbox" ? settledQuery : null }, 2000,
    { enabled: (overview && connected > 0) || page === "sharing" || page === "inbox", onError: hidePrivateSnapshot },
  );
  const identityLabels = deviceIdentityLabels(list.filter((peer) => peer.paired));
  const navigate = (destination: string) => {
    setPage(destination);
    if (isMobile && openMobile) {
      focusDestination.current = true;
      setOpenMobile(false);
    }
  };
  const openSharing = (id: string) => {
    setSelectedPhone(id);
    navigate("sharing");
  };
  const refresh = () => {
    peers.refresh();
    lan.refresh();
    owned.refresh();
    features.refresh();
  };
  return (
    <>
      <Sidebar onMobileCloseAutoFocus={event => {
        event.preventDefault();
        (focusDestination.current ? heading.current : sidebarTrigger.current)?.focus();
        focusDestination.current = false;
      }}>
        <SidebarHeader className="p-4">
          <a
            href="#overview"
            onClick={(event) => {
              event.preventDefault();
              navigate("overview");
            }}
            className="brand"
          >
            <img src="./brand/pingly.svg" alt="" className="size-8" />
            <span>Pingly</span>
          </a>
        </SidebarHeader>
        <SidebarContent>
          <SidebarGroup>
            <SidebarGroupContent>
              <SidebarMenu>
                {pages.map((item) => (
                  <SidebarMenuItem key={item.id}>
                    <SidebarMenuButton
                      isActive={page === item.id}
                      aria-current={page === item.id ? "page" : undefined}
                      onClick={() => navigate(item.id)}
                    >
                      <item.icon />
                      <span>{item.name}</span>
                    </SidebarMenuButton>
                  </SidebarMenuItem>
                ))}
              </SidebarMenu>
            </SidebarGroupContent>
          </SidebarGroup>
          {connected > 0 && <SidebarGroup>
            <SidebarGroupLabel>Connected</SidebarGroupLabel>
            <SidebarGroupContent><SidebarMenu>
              {connectedPeers.map((peer) => {
                const identity = identityLabels.get(peer.id);
                const label = identity ? `${peer.name} (${identity})` : peer.name;
                return (
                  <SidebarMenuItem key={peer.id}>
                    <SidebarMenuButton title={label} onClick={() => openSharing(peer.id)}>
                      <span className="status-dot online shrink-0" />
                      <span>{label}</span>
                    </SidebarMenuButton>
                  </SidebarMenuItem>
                );
              })}
            </SidebarMenu></SidebarGroupContent>
          </SidebarGroup>}
        </SidebarContent>
        <SidebarFooter className="gap-4 p-5">
          <Theme />
        </SidebarFooter>
      </Sidebar>
      <SidebarInset>
        <header className="workspace-topbar">
          <SidebarTrigger ref={sidebarTrigger} />
          <div className="connection-status ml-auto">
            <span className={connected ? "status-dot online" : "status-dot"} />
            <span>
              {peers.loading ? "Checking devices…"
                : peers.error ? "Connection status unavailable"
                : connected ? `${connected} device${connected === 1 ? "" : "s"} connected`
                : "No device connected"}
            </span>
          </div>
        </header>
        <main className="workspace">
          <h1 ref={heading} tabIndex={-1} className="page-heading">{selected.name}</h1>
          {page === "overview" && (
            <>
              <Devices
                peers={peers.data}
                lanRunning={lan.data}
                owned={!!owned.data}
                error={peers.error || lan.error}
                peersLoading={peers.loading}
                lanLoading={lan.loading}
                refresh={refresh}
                onOpenSharing={openSharing}
                snapshot={features.data}
              />
            </>
          )}
          {page === "inbox" && (
            <Inbox
              snapshot={searching || features.error ? null : features.data}
              loading={searching || features.loading}
              error={searching ? "" : features.error}
              query={query}
              setQuery={setQuery}
              refresh={features.refresh}
            />
          )}
          {page === "sharing" && (
            <Sharing
              peers={list}
              snapshot={features.data}
              loading={features.loading}
              error={features.error}
              connectionError={peers.error}
              refresh={refresh}
              selectedPhone={selectedPhone}
              onPairPhone={() => navigate("overview")}
            />
          )}
          {page === "calls" && <Calls />}
          {page === "settings" && <Settings />}

        </main>
      </SidebarInset>
    </>
  );
}
