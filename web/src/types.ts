// Mirrors agent-android/core/src/main/kotlin/dogwatch/core/model/Status.kt and auth/PairingManager.kt.

export interface DeviceStatus {
  device: { manufacturer: string; model: string; androidVersion: string; sdkInt: number };
  battery: { level: number; charging: boolean; tempC: number | null };
  network: {
    wifiConnected: boolean;
    wifiRssi: number | null;
    tailnetAddress: string | null;
    tailscaleInstalled: boolean;
    tailnetOutages: TailnetOutage[];
  };
  storageFreeMb: number;
  deviceUptimeSec: number;
  agentUptimeSec: number;
  permissions: Record<string, boolean>;
  camera: CameraStatus;
  warnings: string[];
  agentVersion: string;
}

export interface CameraStatus {
  /** off | starting | on | error | unavailable */
  state: string;
  viewers: number;
  lens: string;
  /** low | hd */
  profile: string;
  throttled: boolean;
  torch: boolean;
  rotation: number;
  lenses: string[];
  torchAvailable: boolean;
  error: string | null;
  lastOpenProbe: CameraProbeResult | null;
}

export interface CameraSettingsPatch {
  lens?: string;
  profile?: string;
  torch?: boolean;
  rotation?: number;
}

export interface CameraProbeResult {
  at: number;
  startedFrom: string;
  result: string;
}

export interface SessionInfo {
  id: string;
  createdAt: number;
  lastSeenAt: number;
  userAgent: string;
  remoteAddress: string;
}

export interface AgentEvent<T = unknown> {
  type: string;
  ts: number;
  data: T;
}

export interface SmsMessage {
  id: number;
  threadId: number;
  address: string;
  body: string;
  date: number;
  /** inbox | sent | outbox | queued | failed | draft */
  type: string;
  read: boolean;
  subId: number | null;
}

export interface SmsThread {
  id: number;
  address: string;
  name: string | null;
  snippet: string;
  lastDate: number;
  lastType: string;
  unread: number;
  count: number;
}

export interface SmsThreadPage {
  threads: SmsThread[];
  next: string | null;
}

export interface SmsMessagePage {
  thread: SmsThread | null;
  messages: SmsMessage[];
  next: string | null;
}

export interface SmsEvent {
  message: SmsMessage;
  thread: SmsThread | null;
}

export interface TailnetOutage {
  start: number;
  end: number | null;
  reconnectAttempts: number;
}
