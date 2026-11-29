import { render } from "preact";
import { useEffect, useState } from "preact/hooks";
import { api, ApiError, connectEvents, type ConnectionState } from "./api";
import type { CameraStatus, DeviceStatus } from "./types";
import { PairView } from "./views/Pair";
import { StatusView } from "./views/Status";
import { LiveView } from "./views/Live";
import { MessagesView } from "./views/Messages";
import { NotificationsView } from "./views/Notifications";
import { PawIcon } from "./PawIcon";
import "./style.css";

type Auth = "checking" | "unpaired" | "paired";
type Tab = "/status" | "/live" | "/messages" | "/notifications";

const TABS: { path: Tab; label: string; icon: string }[] = [
  { path: "/live", label: "Live", icon: "●" },
  { path: "/messages", label: "Messages", icon: "✉" },
  { path: "/notifications", label: "Notifications", icon: "🔔" },
  { path: "/status", label: "Status", icon: "♥" },
];

/** The tab a path belongs to: `/messages/42` → `/messages`. Unknown paths show Live. */
function tabOf(path: string): Tab {
  return TABS.find((t) => path === t.path || path.startsWith(t.path + "/"))?.path ?? "/live";
}

function threadIdOf(path: string): number | null {
  const m = path.match(/^\/messages\/(\d+)$/);
  return m ? Number(m[1]) : null;
}

/** Reads and removes `#pair=<token>` from the URL so the token doesn't linger in history. */
function takePairingToken(): string | null {
  const m = location.hash.match(/(?:^#|&)pair=([^&]+)/);
  if (!m) return null;
  history.replaceState(null, "", location.pathname + location.search);
  return decodeURIComponent(m[1]);
}

function App() {
  const [auth, setAuth] = useState<Auth>("checking");
  const [pairError, setPairError] = useState<string | null>(null);
  const [path, setPath] = useState(location.pathname);
  const route = tabOf(path);
  const [status, setStatus] = useState<DeviceStatus | null>(null);
  const [camera, setCamera] = useState<CameraStatus | null>(null);
  const [conn, setConn] = useState<ConnectionState>("connecting");

  // camera.state events and settings responses don't carry the boot-probe result; keep the last one.
  const updateCamera = (c: CameraStatus) =>
    setCamera((prev) => ({ ...c, lastOpenProbe: c.lastOpenProbe ?? prev?.lastOpenProbe ?? null }));

  const onUnauthorized = () => {
    setStatus(null);
    setAuth("unpaired");
  };

  // 1. Pair from the QR-code link if present, else check for an existing session.
  useEffect(() => {
    const token = takePairingToken();
    const check = token ? api.pair(token) : api.me();
    check
      .then(() => setAuth("paired"))
      .catch((e) => {
        if (token) setPairError(describePairError(e));
        setAuth("unpaired");
      });

    // A pairing link pasted into an already-open tab only changes the fragment.
    const onHash = () => {
      const t = takePairingToken();
      if (!t) return;
      api
        .pair(t)
        .then(() => {
          setPairError(null);
          setAuth("paired");
        })
        .catch((e) => setPairError(describePairError(e)));
    };
    window.addEventListener("hashchange", onHash);
    return () => window.removeEventListener("hashchange", onHash);
  }, []);

  // 2. Once paired, load status and keep it fresh over the event socket.
  useEffect(() => {
    if (auth !== "paired") return;
    const applyStatus = (s: DeviceStatus) => {
      setStatus(s);
      setCamera(s.camera);
    };
    api.status().then(applyStatus).catch((e) => e instanceof ApiError && e.status === 401 && onUnauthorized());
    return connectEvents(
      (ev) => {
        if (ev.type === "status") applyStatus(ev.data as DeviceStatus);
        if (ev.type === "camera.state") updateCamera(ev.data as CameraStatus);
      },
      setConn,
    );
  }, [auth]);

  useEffect(() => {
    const onPop = () => setPath(location.pathname);
    window.addEventListener("popstate", onPop);
    return () => window.removeEventListener("popstate", onPop);
  }, []);

  const navigate = (to: string) => {
    if (to !== location.pathname) history.pushState(null, "", to);
    setPath(to);
    window.scrollTo(0, 0);
  };

  if (auth === "checking") return <div class="center muted">Connecting to the phone…</div>;

  if (auth === "unpaired") {
    return (
      <PairView
        initialError={pairError}
        onPair={async (token) => {
          await api.pair(token);
          setPairError(null);
          setAuth("paired");
        }}
        describeError={describePairError}
      />
    );
  }

  return (
    <div class="app">
      <header class="topbar">
        <div class="brand">
          <PawIcon />
          <span>Dogwatch</span>
        </div>
        <div class={`conn conn-${conn}`} title="Live updates from the phone">
          <span class="dot" />
          {conn === "open" ? "Connected" : conn === "connecting" ? "Connecting" : "Reconnecting"}
        </div>
      </header>

      <nav class="tabs" aria-label="Sections">
        {TABS.map((t) => (
          <a
            href={t.path}
            class={route === t.path ? "tab active" : "tab"}
            aria-current={route === t.path ? "page" : undefined}
            onClick={(e) => {
              e.preventDefault();
              navigate(t.path);
            }}
          >
            <span class="tab-icon" aria-hidden="true">{t.icon}</span>
            {t.label}
          </a>
        ))}
      </nav>

      <main class="content">
        {route === "/status" && <StatusView status={status} onUnauthorized={onUnauthorized} />}
        {route === "/live" && <LiveView camera={camera} onCamera={updateCamera} onUnauthorized={onUnauthorized} />}
        {route === "/messages" && (
          <MessagesView threadId={threadIdOf(path)} navigate={navigate} onUnauthorized={onUnauthorized} />
        )}
        {route === "/notifications" && (
          <NotificationsView
            accessGranted={status?.permissions.notificationAccess}
            listenerConnected={status?.notificationCapture?.listenerConnected}
            onUnauthorized={onUnauthorized}
          />
        )}
      </main>
    </div>
  );
}

function describePairError(e: unknown): string {
  if (e instanceof ApiError) {
    if (e.status === 429) return `Too many attempts. Try again in ${Math.ceil((e.retryAfterSec ?? 60) / 60)} min.`;
    if (e.status === 401) return "That pairing code isn't valid. It may have been rotated on the phone.";
    if (e.status === 403) return "The phone refused this connection. Are you connected through Tailscale?";
  }
  return "Couldn't reach the phone. Check that it's online and Tailscale is connected.";
}

render(<App />, document.getElementById("app")!);
