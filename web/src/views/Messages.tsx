import { Fragment } from "preact";
import { useEffect, useLayoutEffect, useRef, useState } from "preact/hooks";
import { api, ApiError, onAgentEvent } from "../api";
import { dayKey, dayLabel, shortDate, timeOfDay } from "../format";
import type { SmsEvent, SmsMessage, SmsThread } from "../types";

interface Props {
  threadId: number | null;
  navigate: (to: string) => void;
  onUnauthorized: () => void;
}

export function MessagesView({ threadId, navigate, onUnauthorized }: Props) {
  return threadId == null ? (
    <ThreadList navigate={navigate} onUnauthorized={onUnauthorized} />
  ) : (
    <ThreadView threadId={threadId} navigate={navigate} onUnauthorized={onUnauthorized} />
  );
}

/** Explains an SMS API failure, or signals logout. Returns the text to show. */
function useSmsError(onUnauthorized: () => void) {
  const [error, setError] = useState<string | null>(null);
  const handle = (e: unknown) => {
    if (e instanceof ApiError && e.status === 401) return onUnauthorized();
    if (e instanceof ApiError && e.code === "no-permission") {
      setError("The phone hasn't granted Dogwatch access to SMS. Open Dogwatch on the phone and allow “SMS”.");
    } else if (e instanceof ApiError && e.status === 404) {
      setError("This conversation doesn't exist any more.");
    } else {
      setError("Couldn't load messages from the phone.");
    }
  };
  return [error, handle, setError] as const;
}

// ---- Conversation list ---------------------------------------------------------------------------

function ThreadList({ navigate, onUnauthorized }: Omit<Props, "threadId">) {
  const [threads, setThreads] = useState<SmsThread[] | null>(null);
  const [next, setNext] = useState<string | null>(null);
  const [loadingMore, setLoadingMore] = useState(false);
  const [error, handleError, setError] = useSmsError(onUnauthorized);

  const loadFirst = () =>
    api
      .smsThreads()
      .then((p) => {
        setError(null);
        setThreads(p.threads);
        setNext(p.next);
      })
      .catch(handleError);

  useEffect(() => {
    loadFirst();
    // Any change on the phone (new message, read on the phone, deleted) → refresh the list.
    return onAgentEvent(["sms.changed"], () => loadFirst());
  }, []);

  const loadMore = async () => {
    if (!next) return;
    setLoadingMore(true);
    try {
      const p = await api.smsThreads(next);
      setThreads((t) => [...(t ?? []), ...p.threads.filter((n) => !t?.some((o) => o.id === n.id))]);
      setNext(p.next);
    } catch (e) {
      handleError(e);
    } finally {
      setLoadingMore(false);
    }
  };

  if (error) return <section class="card notice-card">{error}</section>;
  if (!threads) return <div class="center muted">Loading messages…</div>;
  if (threads.length === 0) return <section class="card notice-card muted">No text messages on the phone yet.</section>;

  return (
    <section class="card thread-list" aria-label="Conversations">
      <ul>
        {threads.map((t) => {
          const title = t.name ?? (t.address || "Unknown");
          return (
            <li key={t.id}>
              <a
                href={`/messages/${t.id}`}
                class={t.unread > 0 ? "thread-row unread" : "thread-row"}
                onClick={(e) => {
                  e.preventDefault();
                  navigate(`/messages/${t.id}`);
                }}
              >
                <Avatar label={title} />
                <div class="thread-main">
                  <div class="thread-top">
                    <span class="thread-name">{title}</span>
                    <time class="thread-date" dateTime={new Date(t.lastDate).toISOString()}>
                      {shortDate(t.lastDate)}
                    </time>
                  </div>
                  <div class="thread-bottom">
                    <span class="thread-snippet">
                      {t.lastType !== "inbox" && <span class="muted">You: </span>}
                      {t.snippet}
                    </span>
                    {t.unread > 0 && (
                      <span class="unread-badge" aria-label={`${t.unread} unread`}>
                        {t.unread}
                      </span>
                    )}
                  </div>
                </div>
              </a>
            </li>
          );
        })}
      </ul>
      {next && (
        <button class="secondary load-more" disabled={loadingMore} onClick={loadMore}>
          {loadingMore ? "Loading…" : "Show older conversations"}
        </button>
      )}
    </section>
  );
}

export function Avatar({ label }: { label: string }) {
  const letter = /[\p{L}]/u.exec(label)?.[0]?.toUpperCase() ?? "#";
  let h = 0;
  for (const ch of label) h = (h * 31 + ch.charCodeAt(0)) % 360;
  return (
    <span class="avatar" style={{ "--avatar-hue": h }} aria-hidden="true">
      {letter}
    </span>
  );
}

// ---- One conversation ----------------------------------------------------------------------------

const STATUS_LABEL: Record<string, string> = {
  outbox: "Sending…",
  queued: "Queued",
  failed: "Not sent",
  draft: "Draft",
};

function ThreadView({ threadId, navigate, onUnauthorized }: Props & { threadId: number }) {
  const [thread, setThread] = useState<SmsThread | null>(null);
  // Oldest first, as displayed.
  const [messages, setMessages] = useState<SmsMessage[] | null>(null);
  const [next, setNext] = useState<string | null>(null);
  const [loadingOlder, setLoadingOlder] = useState(false);
  const [error, handleError] = useSmsError(onUnauthorized);
  const endRef = useRef<HTMLDivElement>(null);
  const scrollMode = useRef<"bottom" | "keep" | "none">("bottom");
  const keepFrom = useRef(0);

  const nearBottom = () => window.innerHeight + window.scrollY >= document.documentElement.scrollHeight - 120;

  /** Adds or updates messages by id, keeping display order. */
  const merge = (incoming: SmsMessage[]) =>
    setMessages((current) => {
      const byId = new Map((current ?? []).map((m) => [m.id, m]));
      incoming.forEach((m) => byId.set(m.id, m));
      return [...byId.values()].sort((a, b) => a.date - b.date || a.id - b.id);
    });

  const loadLatest = (initial: boolean) =>
    api
      .smsMessages(threadId)
      .then((p) => {
        setThread(p.thread);
        if (initial) {
          setNext(p.next);
          setMessages([...p.messages].reverse());
        } else {
          scrollMode.current = nearBottom() ? "bottom" : "none";
          merge(p.messages);
        }
      })
      .catch(handleError);

  useEffect(() => {
    scrollMode.current = "bottom";
    setMessages(null);
    loadLatest(true);
    const offNew = onAgentEvent(["sms.received", "sms.sent"], (ev) => {
      const { message, thread: t } = ev.data as SmsEvent;
      if (message.threadId !== threadId) return;
      scrollMode.current = nearBottom() ? "bottom" : "none";
      merge([message]);
      if (t) setThread(t);
    });
    // Read state / outbox → sent changes don't add ids: refresh the newest page.
    const offChanged = onAgentEvent(["sms.changed"], () => loadLatest(false));
    return () => {
      offNew();
      offChanged();
    };
  }, [threadId]);

  // Keep the view pinned to the newest message, or steady when older ones are prepended.
  useLayoutEffect(() => {
    if (!messages) return;
    if (scrollMode.current === "bottom") endRef.current?.scrollIntoView({ block: "end" });
    if (scrollMode.current === "keep") window.scrollTo(0, document.documentElement.scrollHeight - keepFrom.current);
    scrollMode.current = "none";
  }, [messages]);

  const loadOlder = async () => {
    if (!next) return;
    setLoadingOlder(true);
    try {
      const p = await api.smsMessages(threadId, next);
      keepFrom.current = document.documentElement.scrollHeight - window.scrollY;
      scrollMode.current = "keep";
      merge(p.messages);
      setNext(p.next);
    } catch (e) {
      handleError(e);
    } finally {
      setLoadingOlder(false);
    }
  };

  const title = thread?.name ?? (thread?.address || "Conversation");
  const multiSim = new Set((messages ?? []).map((m) => m.subId).filter((x) => x != null)).size > 1;

  return (
    <div class="stack">
      <header class="thread-header">
        <a
          href="/messages"
          class="back"
          onClick={(e) => {
            e.preventDefault();
            navigate("/messages");
          }}
        >
          ← Messages
        </a>
        <div>
          <h1 class="thread-title">{title}</h1>
          {thread?.name && <div class="muted small">{thread.address}</div>}
        </div>
      </header>

      {error && <section class="card notice-card">{error}</section>}
      {!error && !messages && <div class="center muted">Loading…</div>}

      {messages && (
        <section class="bubbles" aria-label={`Messages with ${title}`}>
          {next && (
            <button class="secondary load-more" disabled={loadingOlder} onClick={loadOlder}>
              {loadingOlder ? "Loading…" : "Show older messages"}
            </button>
          )}
          {messages.map((m, i) => {
            const newDay = i === 0 || dayKey(messages[i - 1].date) !== dayKey(m.date);
            const incoming = m.type === "inbox";
            return (
              <Fragment key={m.id}>
                {newDay && <div class="day-sep">{dayLabel(m.date)}</div>}
                <div class={incoming ? "bubble-row in" : "bubble-row out"}>
                  <div class={`bubble ${incoming ? "in" : "out"} ${m.type}`}>
                    <div class="bubble-text">{m.body}</div>
                    <div class="bubble-meta">
                      {multiSim && m.subId != null && <span>SIM {m.subId} · </span>}
                      {STATUS_LABEL[m.type] && <span class="bubble-status">{STATUS_LABEL[m.type]} · </span>}
                      <time dateTime={new Date(m.date).toISOString()}>{timeOfDay(m.date)}</time>
                    </div>
                  </div>
                </div>
              </Fragment>
            );
          })}
          <div ref={endRef} />
        </section>
      )}
      <p class="muted small read-only-note">Read-only: replies can't be sent from here.</p>
    </div>
  );
}
