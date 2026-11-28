import { useEffect, useRef, useState } from "preact/hooks";
import { api, ApiError } from "../api";
import type { CameraSettingsPatch, CameraStatus } from "../types";

interface Props {
  camera: CameraStatus | null;
  onCamera: (c: CameraStatus) => void;
  onUnauthorized: () => void;
}

type Phase = "connecting" | "playing" | "stopped";

const BLANK_IMAGE = "data:image/gif;base64,R0lGODlhAQABAAAAACH5BAEKAAEALAAAAAABAAEAAAICTAEAOw==";

/** Human explanation for a camera error code from the agent. */
export function cameraErrorText(code: string | null | undefined): string {
  if (!code) return "The stream stopped.";
  if (code === "no-permission") return "Camera permission isn't granted on the phone. Open Dogwatch on the phone to grant it.";
  if (code === "no-camera") return "This phone doesn't seem to have a usable camera.";
  if (code === "too_hot") return "The phone is too hot, so the camera is paused to let it cool down. Try again in a few minutes.";
  if (code.endsWith("in-use") || code === "disconnected") return "Another app on the phone is using the camera.";
  if (code.endsWith("disabled"))
    return "Android blocked the camera. This can happen after the phone restarts: open Dogwatch on the phone once.";
  if (code === "timeout") return "The camera didn't respond.";
  return `Camera error (${code}).`;
}

export function LiveView({ camera, onCamera, onUnauthorized }: Props) {
  const [visible, setVisible] = useState(document.visibilityState === "visible");
  const [streamKey, setStreamKey] = useState(0);
  const [phase, setPhase] = useState<Phase>("connecting");
  const [stopReason, setStopReason] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState<string | null>(null);
  const [aspect, setAspect] = useState("4 / 3");
  const imgRef = useRef<HTMLImageElement>(null);
  const frameRef = useRef<HTMLDivElement>(null);

  // Stop streaming while the tab is in the background: saves the phone's battery and your data.
  useEffect(() => {
    const onVis = () => {
      const v = document.visibilityState === "visible";
      setVisible(v);
      if (v) restart();
    };
    document.addEventListener("visibilitychange", onVis);
    return () => document.removeEventListener("visibilitychange", onVis);
  }, []);

  // MJPEG in an <img> doesn't reliably fire `load`, so watch for decoded frames, and follow their
  // shape (rotation or lens changes can turn landscape frames into portrait ones).
  useEffect(() => {
    if (phase === "stopped" || !visible) return;
    const t = window.setInterval(() => {
      const img = imgRef.current;
      if (!img || img.naturalWidth === 0) return;
      if (phase === "connecting") setPhase("playing");
      const ratio = `${img.naturalWidth} / ${img.naturalHeight}`;
      setAspect((a) => (a === ratio ? a : ratio));
    }, phase === "connecting" ? 300 : 1000);
    return () => window.clearInterval(t);
  }, [phase, visible, streamKey]);

  // The agent reports camera failures as events; end the stream view when that happens.
  useEffect(() => {
    if (!camera || phase === "stopped") return;
    if (camera.state === "error" || camera.state === "unavailable") {
      setPhase("stopped");
      setStopReason(camera.error);
    }
  }, [camera?.state, camera?.error]);

  const restart = () => {
    setStopReason(null);
    setPhase("connecting");
    setStreamKey((k) => k + 1);
  };

  const onStreamError = () => {
    setPhase("stopped");
    api
      .camera()
      .then((c) => {
        onCamera(c);
        setStopReason(c.error);
      })
      .catch((e) => {
        if (e instanceof ApiError && e.status === 401) onUnauthorized();
        else setStopReason("unreachable");
      });
  };

  const change = async (patch: CameraSettingsPatch) => {
    setBusy(true);
    setNotice(null);
    try {
      onCamera(await api.cameraSettings(patch));
    } catch (e) {
      if (e instanceof ApiError && e.status === 401) return onUnauthorized();
      setNotice("Couldn't change the setting.");
    } finally {
      setBusy(false);
    }
  };

  const snapshot = async () => {
    setNotice(null);
    try {
      const res = await fetch(`/api/camera/snapshot.jpg?t=${Date.now()}`, { credentials: "same-origin" });
      if (!res.ok) {
        const err = await res.json().catch(() => ({}));
        throw new Error(err.error ?? "error");
      }
      const url = URL.createObjectURL(await res.blob());
      const a = document.createElement("a");
      a.href = url;
      a.download = `dogwatch-${new Date().toISOString().replace(/[:.]/g, "-").slice(0, 19)}.jpg`;
      a.click();
      window.setTimeout(() => URL.revokeObjectURL(url), 10_000);
    } catch (e) {
      setNotice(`Snapshot failed: ${cameraErrorText((e as Error).message)}`);
    }
  };

  const fullscreen = () => {
    const el = frameRef.current;
    if (!el) return;
    if (document.fullscreenElement) document.exitFullscreen();
    else el.requestFullscreen?.().catch(() => undefined);
  };

  const streaming = visible && phase !== "stopped";

  // Chrome keeps an MJPEG request open even after its <img> leaves the page, which would keep the
  // phone's camera running. Pointing the image elsewhere first makes the browser cancel it.
  useEffect(() => {
    const img = imgRef.current;
    return () => {
      if (img) img.src = BLANK_IMAGE;
    };
  }, [streaming, streamKey]);

  return (
    <div class="stack">
      <div class="live-frame" ref={frameRef} onDblClick={fullscreen} style={{ aspectRatio: aspect }}>
        {streaming && (
          <img
            key={streamKey}
            ref={imgRef}
            class={phase === "playing" ? "live-img" : "live-img loading"}
            src={`/api/camera/mjpeg?s=${streamKey}`}
            alt="Live view from the home phone"
            onLoad={() => setPhase("playing")}
            onError={onStreamError}
          />
        )}
        {streaming && phase === "connecting" && (
          <div class="live-overlay">
            <span class="spinner" aria-hidden="true" />
            Starting the camera…
          </div>
        )}
        {!visible && <div class="live-overlay">Paused while this tab is in the background.</div>}
        {visible && phase === "stopped" && (
          <div class="live-overlay" role="alert">
            <p>{cameraErrorText(stopReason)}</p>
            <button onClick={restart}>Try again</button>
          </div>
        )}
        {phase === "playing" && camera && camera.viewers > 1 && (
          <span class="live-badge">{camera.viewers} watching</span>
        )}
      </div>

      {camera?.throttled && (
        <p class="banner small" role="status">
          The phone is warm, so the stream runs in Low quality until it cools down.
        </p>
      )}
      {notice && <p class="error">{notice}</p>}

      {camera && camera.state !== "unavailable" && (
        <div class="controls">
          {camera.lenses.length > 1 && (
            <Segmented
              label="Camera"
              value={camera.lens}
              options={camera.lenses.map((l) => ({ value: l, label: l === "back" ? "Back" : l === "front" ? "Front" : l }))}
              disabled={busy}
              onChange={(lens) => change({ lens })}
            />
          )}
          <Segmented
            label="Quality"
            value={camera.profile}
            options={[
              { value: "low", label: "Low" },
              { value: "hd", label: "HD" },
            ]}
            disabled={busy}
            onChange={(profile) => change({ profile })}
          />
          <div class="control-buttons">
            {camera.torchAvailable && (
              <button
                class={camera.torch ? "toggle on" : "toggle"}
                aria-pressed={camera.torch}
                disabled={busy}
                onClick={() => change({ torch: !camera.torch })}
              >
                {camera.torch ? "Light on" : "Light off"}
              </button>
            )}
            <button class="secondary" disabled={busy} onClick={() => change({ rotation: (camera.rotation + 90) % 360 })} title="Rotate 90° clockwise">
              Rotate ↻
            </button>
            <button class="secondary" onClick={snapshot}>
              Snapshot
            </button>
            {document.fullscreenEnabled && (
              <button class="secondary" onClick={fullscreen}>
                Full screen
              </button>
            )}
          </div>
        </div>
      )}
    </div>
  );
}

function Segmented({
  label,
  value,
  options,
  disabled,
  onChange,
}: {
  label: string;
  value: string;
  options: { value: string; label: string }[];
  disabled: boolean;
  onChange: (v: string) => void;
}) {
  return (
    <div class="segmented" role="radiogroup" aria-label={label}>
      {options.map((o) => (
        <button
          role="radio"
          aria-checked={o.value === value}
          class={o.value === value ? "seg active" : "seg"}
          disabled={disabled}
          onClick={() => o.value !== value && onChange(o.value)}
        >
          {o.label}
        </button>
      ))}
    </div>
  );
}
