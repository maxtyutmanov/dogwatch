import { Fragment } from "preact";
import { useEffect, useRef, useState } from "preact/hooks";
import { api, ApiError, onAgentEvent } from "../api";
import { dayKey, dayLabel, timeOfDay } from "../format";
import type { AppNotification, AppSummary, NotificationRemoved } from "../types";
import { Avatar } from "./Messages";

interface Props {
  /** From the phone's status; undefined while unknown. */
  accessGranted: boolean | undefined;
  /** Whether Android has bound the listener; undefined while unknown. */
  listenerConnected: boolean | undefined;
  onUnauthorized: () => void;
}

export function NotificationsView({ accessGranted, listenerConnected, onUnauthorized }: Props) {
  const [items, setItems] = useState<AppNotification[] | null>(null);
  const [next, setNext] = useState<string | null>(null);
  const [apps, setApps] = useState<AppSummary[]>([]);
  const [filter, setFilter] = useState<string | null>(null);
  const [loadingMore, setLoadingMore] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const filterRef = useRef<string | null>(null);
  filterRef.current = filter;

  const fail = (e: unknown) => {
    if (e instanceof ApiError && e.status === 401) onUnauthorized();
    else setError("Couldn't load notifications from the phone.");
  };

  const loadApps = () => api.notificationApps().then(setApps).catch(() => undefined);

  useEffect(() => {
    setItems(null);
    api
      .notifications(null, filter)
      .then((p) => {
        setError(null);
        setItems(p.notifications);
        setNext(p.next);
      })
      .catch(fail);
  }, [filter]);

  useEffect(() => {
    loadApps();
    let appsTimer: number | undefined;
    const offPosted = onAgentEvent(["notification.posted"], (ev) => {
      const n = ev.data as AppNotification;
      // The app list (counts) changes too; refresh it once things calm down.
      window.clearTimeout(appsTimer);
      appsTimer = window.setTimeout(loadApps, 2_000);
      if (filterRef.current && filterRef.current !== n.pkg) return;
      setItems((list) => {
        if (!list) return list;
        const rest = list.filter((x) => x.id !== n.id);
        return [n, ...rest].sort((a, b) => b.postedAt - a.postedAt || b.id - a.id);
      });
    });
    const offRemoved = onAgentEvent(["notification.removed"], (ev) => {
      const { key, at } = ev.data as NotificationRemoved;
      setItems((list) => list?.map((x) => (x.key === key && x.removedAt == null ? { ...x, removedAt: at } : x)) ?? list);
    });
    return () => {
      offPosted();
      offRemoved();
      window.clearTimeout(appsTimer);
    };
  }, []);

  const loadMore = async () => {
    if (!next) return;
    setLoadingMore(true);
    try {
      const p = await api.notifications(next, filter);
      setItems((list) => [...(list ?? []), ...p.notifications.filter((n) => !list?.some((o) => o.id === n.id))]);
      setNext(p.next);
    } catch (e) {
      fail(e);
    } finally {
      setLoadingMore(false);
    }
  };

  return (
    <div class="stack">
      {accessGranted === false && (
        <section class="banner" role="status">
          <b>Notification access is off on the phone.</b> New notifications aren't being recorded. Open Dogwatch on the
          phone and turn on <i>Notification access</i>.
        </section>
      )}

      {accessGranted === true && listenerConnected === false && (
        <section class="banner" role="status">
          <b>Android has disconnected Dogwatch's notification listener.</b> New notifications aren't being recorded
          right now. Dogwatch reconnects it automatically within a few minutes; if it stays like this, tap
          <i> Reconnect</i> in the Dogwatch app on the phone.
        </section>
      )}

      {apps.length > 1 && (
        <div class="chips" role="radiogroup" aria-label="Filter by app">
          <button role="radio" aria-checked={filter == null} class={filter == null ? "chip active" : "chip"} onClick={() => setFilter(null)}>
            All
          </button>
          {apps.map((a) => (
            <button
              role="radio"
              aria-checked={filter === a.pkg}
              class={filter === a.pkg ? "chip active" : "chip"}
              onClick={() => setFilter(filter === a.pkg ? null : a.pkg)}
            >
              <AppIcon pkg={a.pkg} app={a.app} size="small" />
              {a.app}
              <span class="chip-count">{a.count}</span>
            </button>
          ))}
        </div>
      )}

      {error && <section class="card notice-card">{error}</section>}
      {!error && !items && <div class="center muted">Loading notifications…</div>}
      {items && items.length === 0 && (
        <section class="card notice-card muted">
          {filter ? "No notifications from this app." : "No notifications recorded yet. New ones will appear here as they arrive."}
        </section>
      )}

      {items && items.length > 0 && (
        <section class="notif-feed" aria-label="Notifications">
          {items.map((n, i) => (
            <Fragment key={n.id}>
              {(i === 0 || dayKey(items[i - 1].postedAt) !== dayKey(n.postedAt)) && (
                <div class="day-sep">{dayLabel(n.postedAt)}</div>
              )}
              <NotificationCard n={n} superseded={items.slice(0, i).some((x) => x.key === n.key)} />
            </Fragment>
          ))}
          {next && (
            <button class="secondary load-more" disabled={loadingMore} onClick={loadMore}>
              {loadingMore ? "Loading…" : "Show older"}
            </button>
          )}
        </section>
      )}
    </div>
  );
}

/** [superseded]: the app later updated this notification (a newer row with the same key is shown above). */
function NotificationCard({ n, superseded }: { n: AppNotification; superseded: boolean }) {
  const [expanded, setExpanded] = useState(false);
  const body = n.messages.length > 0 ? null : expanded && n.bigText ? n.bigText : n.text ?? n.bigText;
  const expandable = n.messages.length === 0 && !!n.bigText && n.bigText !== n.text;
  return (
    <article class={n.removedAt == null || superseded ? "card notif" : "card notif dismissed"}>
      <AppIcon pkg={n.pkg} app={n.app} />
      <div class="notif-main">
        <div class="notif-head">
          <span class="notif-app">{n.app}</span>
          {n.subText && <span class="muted"> · {n.subText}</span>}
          <time class="notif-time" dateTime={new Date(n.postedAt).toISOString()}>
            {timeOfDay(n.postedAt)}
          </time>
        </div>
        {n.title && <div class="notif-title">{n.title}</div>}
        {body && <div class={expanded ? "notif-text" : "notif-text clamp"}>{body}</div>}
        {!n.title && !body && n.messages.length === 0 && <div class="muted small">(no readable text)</div>}
        {n.messages.length > 0 && (
          <ul class="notif-messages">
            {n.messages.map((m) => (
              <li>
                {m.sender && m.sender !== n.title && <b>{m.sender}: </b>}
                {m.text}
              </li>
            ))}
          </ul>
        )}
        <div class="notif-foot">
          {superseded ? (
            <span />
          ) : n.removedAt == null ? (
            <span class="on-phone" title="Still shown in the phone's notification shade">● On the phone</span>
          ) : (
            <span class="muted">Dismissed</span>
          )}
          {expandable && (
            <button class="link-button" onClick={() => setExpanded(!expanded)} aria-expanded={expanded}>
              {expanded ? "Show less" : "Show more"}
            </button>
          )}
        </div>
      </div>
    </article>
  );
}

/** The app's real icon from the phone, or a letter avatar if it can't be loaded. */
function AppIcon({ pkg, app, size }: { pkg: string; app: string; size?: "small" }) {
  const [failed, setFailed] = useState(false);
  const cls = size === "small" ? "app-icon small" : "app-icon";
  if (failed) {
    return (
      <span class={cls}>
        <Avatar label={app} />
      </span>
    );
  }
  return <img class={cls} src={`/api/apps/${encodeURIComponent(pkg)}/icon.png`} alt="" onError={() => setFailed(true)} />;
}
