// Shared WebSocket & REST protocol between R1 Thin client, VPS Gateway, and Mac bridge daemon.

export type R1Mode = "ask" | "see" | "memo" | "agents" | "interp";

export type SeeSubMode = "ask" | "doc" | "qr";

export type EngineChoice = "edison" | "muse" | "auto";

export type PersonaChoice = "crisp" | "tutor" | "brainstorm" | "witty";

export type EdisonEmotion =
  | "neutral"
  | "happy"
  | "curious"
  | "surprised"
  | "empathetic"
  | "focused"
  | "warning"
  | "amused";

export type TurnState = "listening" | "thinking" | "speaking" | "done" | "error";

export interface CardMessage {
  type: "card";
  id: string;
  mode: R1Mode;
  title: string;
  body: string;
  created_at: string;
  meta?: Record<string, string>;
}

export interface AgentApproval {
  approval_id: string;
  action: string;
  detail: string;
  requested_at: string;
}

export type AgentJobStatus =
  | "queued"
  | "running"
  | "awaiting_approval"
  | "done"
  | "failed"
  | "interrupted";

export interface AgentJob {
  job_id: string;
  prompt: string;
  worker: string;
  status: AgentJobStatus;
  summary: string;
  log_tail?: string;
  created_at: string;
  updated_at: string;
  approval?: AgentApproval | null;
  vault_note?: string;
}

export interface OtaManifest {
  versionCode: number;
  versionName: string;
  sha256: string;
  size: number;
  url: string;
  notes: string;
  published_at: string;
}

// ---- Device -> Gateway WS ----
export type DeviceToGatewayMsg =
  | { type: "hello"; device_id: string; app_version: number; modes: R1Mode[] }
  | {
      type: "turn_start";
      turn_id: string;
      mode: R1Mode;
      sample_rate: number;
      has_image?: boolean;
      see_submode?: SeeSubMode;
      target_lang?: string;
    }
  | { type: "audio_chunk"; turn_id: string; seq: number; pcm_b64: string }
  | { type: "image_frame"; turn_id: string; mime: "image/jpeg"; jpeg_b64: string }
  | { type: "turn_end"; turn_id: string; text_override?: string }
  | { type: "barge_in"; turn_id: string }
  | { type: "tts_replay"; turn_id: string; text: string }
  | { type: "session_reset" }
  | { type: "set_engine"; engine: EngineChoice }
  | { type: "set_persona"; persona: PersonaChoice }
  | { type: "agent_approve"; job_id: string; approval_id: string; approved: boolean; pin: string }
  | { type: "agent_list" }
  | { type: "muse_ble_start" }
  | { type: "muse_ble_stop" }
  | { type: "muse_ble_rx"; hex: string }
  | { type: "muse_ble_mtu"; mtu: number }
  | { type: "muse_ble_disconnect" }
  | { type: "ping" };

// ---- Gateway -> Device WS ----
export type GatewayToDeviceMsg =
  | {
      type: "welcome";
      server_time: string;
      provider: string;
      active_engine?: EngineChoice;
      available_engines?: EngineChoice[];
      active_persona?: PersonaChoice;
      mac_bridge_online: boolean;
      muse_paired?: boolean;
      muse_connected?: boolean;
      latest_ota?: OtaManifest | null;
    }
  | {
      type: "turn_state";
      turn_id: string;
      state: TurnState;
      transcript?: string;
      error?: string;
    }
  | {
      type: "tool_status";
      turn_id: string;
      tool: string;
      label: string;
    }
  | {
      type: "turn_emotion";
      turn_id: string;
      emotion: EdisonEmotion;
    }
  | {
      type: "proactive_push";
      id: string;
      source: string;
      title: string;
      body: string;
      emotion?: EdisonEmotion;
    }
  | {
      type: "r1_skill_invoke";
      call_id: string;
      skill: string;
      params: Record<string, unknown>;
    }
  | {
      type: "timer_set";
      id: string;
      label: string;
      duration_sec: number;
      fire_at_ms: number;
    }
  | {
      type: "timer_cancel";
      id?: string;
    }
  | CardMessage
  | {
      type: "tts_chunk";
      turn_id: string;
      seq: number;
      pcm_b64: string;
      sample_rate: number;
      final?: boolean;
    }
  | { type: "agent_update"; mac_bridge_online: boolean; jobs: AgentJob[] }
  | { type: "approval_result"; approval_id: string; ok: boolean; error?: string }
  | { type: "muse_ble_ready"; ble_name: string }
  | { type: "muse_ble_tx"; hex: string }
  | { type: "muse_ble_disconnect"; delay: number }
  | { type: "muse_ble_paired"; username: string; ble_name: string }
  | { type: "muse_ble_error"; error: string }
  | { type: "pong" };

// ---- Mac Bridge <-> Gateway WS ----
export type BridgeToGatewayMsg =
  | { type: "bridge_hello"; hostname: string; capabilities: string[] }
  | { type: "bridge_heartbeat"; active_jobs: string[] }
  | { type: "job_progress"; job_id: string; status: AgentJobStatus; summary: string; log_tail?: string }
  | { type: "job_request_approval"; job_id: string; approval_id: string; action: string; detail: string }
  | { type: "job_complete"; job_id: string; status: "done" | "failed"; result: string; vault_note?: string };

export type GatewayToBridgeMsg =
  | { type: "bridge_welcome"; server_time: string; queued_count: number }
  | { type: "job_dispatch"; job: AgentJob }
  | { type: "job_approval_decision"; job_id: string; approval_id: string; approved: boolean };

// ---- Offline Capture REST ----
export interface OfflineCaptureRequest {
  capture_id: string;
  mode: "memo" | "see";
  recorded_at: string;
  audio_b64?: string;
  sample_rate?: number;
  jpeg_b64?: string;
  text_note?: string;
  sha256: string;
}

export interface OfflineCaptureResponse {
  ok: boolean;
  capture_id: string;
  sha256: string;
  note_path: string;
  title: string;
  summary: string;
}
