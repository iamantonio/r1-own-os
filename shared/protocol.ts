// Shared WebSocket & REST protocol between R1 Thin client, VPS Gateway, and Mac bridge daemon.

export type R1Mode = "ask" | "see" | "memo" | "agents" | "interp" | "transcribe";

export type SeeSubMode = "ask" | "doc" | "qr";

export type EngineChoice = "gemini" | "live" | "edison" | "auto";

export type MuseVoiceMode = "elevenlabs" | "muse_native";

export type MuseInputMode = "stt_text" | "native_voice";

export type PersonaChoice = "jarvis" | "crisp" | "tutor" | "brainstorm" | "witty";

export type MotorGazePreset = "front" | "desk_eye" | "park" | "desk_down" | "rear";

export interface ReplyToContext {
  source: string;
  title: string;
  snippet: string;
  job_id?: string;
}

export type EdisonEmotion =
  | "neutral"
  | "happy"
  | "curious"
  | "surprised"
  | "empathetic"
  | "focused"
  | "warning"
  | "amused";

/** "lost": the gateway has no such turn (it restarted, or the turn ended unseen); the R1 should stop waiting. */
export type TurnState = "listening" | "thinking" | "speaking" | "done" | "error" | "lost";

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
  /**
   * "launch": the gateway holds a new job until the owner approves it with the
   * PIN on the R1 (every job, whatever queued it). "tool": the bridge paused a
   * running job for a risky action. Absent means "tool" (older bridges).
   */
  kind?: "launch" | "tool";
}

export interface AgentQuestion {
  question_id: string;
  prompt: string;
  options?: string[];
  requested_at: string;
}

export type AgentJobStatus =
  | "queued"
  | "running"
  | "awaiting_approval"
  | "awaiting_answer"
  | "done"
  | "failed"
  | "interrupted";

export interface AgentJob {
  job_id: string;
  prompt: string;
  worker: string;
  workspace?: string;
  status: AgentJobStatus;
  summary: string;
  log_tail?: string;
  result_full?: string;
  created_at: string;
  updated_at: string;
  approval?: AgentApproval | null;
  question?: AgentQuestion | null;
  vault_note?: string;
  parent_job_id?: string;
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

export interface MuseOptionPrompt {
  prompt_id: string;
  message_id: string;
  widget_id: string;
  question: string;
  options: string[];
  state_version?: number;
}

export interface MuseCommandConfirmPrompt {
  confirm_id: string;
  command: string;
  summary: string;
  detail: string;
  require_pin: boolean;
}

export interface DeviceTelemetry {
  battery_pct: number;
  charging: boolean;
  wifi_rssi?: number;
  temp_c?: number;
  screen_on: boolean;
  volume_pct?: number;
  camera_angle?: number;
  /** Device-measured PTT release -> first TTS audio of the last turn. */
  voice_latency_ms?: number;
}

export interface HudTask {
  id: string;
  title: string;
  priority: 1 | 2 | 3;
  done: boolean;
  due_label?: string;
  project?: string;
}

export interface HudHabit {
  id: string;
  name: string;
  done_today: boolean;
  streak: number;
}

export interface HudTimer {
  id: string;
  label: string;
  fire_at_ms: number;
  duration_sec: number;
}

export interface HudFocusSession {
  id: string;
  label: string;
  ends_at_ms: number;
  duration_sec: number;
}

export interface HudInsight {
  id: string;
  kind: "nudge" | "brief" | "focus" | "overdue" | "streak" | "agent";
  title: string;
  body: string;
  emotion: EdisonEmotion;
}

// ---- Device -> Gateway WS ----
export type DeviceToGatewayMsg =
  | {
      type: "hello";
      device_id: string;
      app_version: number;
      modes: R1Mode[];
      caps?: string[];
      /** The turn the R1 is still waiting on, if any; answered with turn_state "lost" when the gateway doesn't have it. */
      active_turn?: string;
    }
  /** Device received a proactive_push (sent only by builds that announce caps: ["push_ack"]). */
  | { type: "push_ack"; id: string }
  | { type: "device_telemetry"; telemetry: DeviceTelemetry }
  | { type: "r1_skill_result"; call_id: string; ok: boolean; payload?: Record<string, unknown>; error?: string }
  | { type: "muse_cmd_confirm_decision"; confirm_id: string; approved: boolean; pin?: string }
  | { type: "muse_option_select"; prompt_id: string; widget_id: string; message_id: string; option_index: number; option_text: string; state_version?: number }
  | { type: "muse_side_chat"; session_id: string | null }
  | { type: "muse_history_sync"; limit?: number }
  | { type: "muse_avatar_refresh" }
  | {
      type: "turn_start";
      turn_id: string;
      mode: R1Mode;
      sample_rate: number;
      has_image?: boolean;
      see_submode?: SeeSubMode;
      target_lang?: string;
      whisper?: boolean;
      reply_to?: ReplyToContext;
    }
  | { type: "audio_chunk"; turn_id: string; seq: number; pcm_b64: string }
  | { type: "image_frame"; turn_id: string; mime: "image/jpeg"; jpeg_b64: string }
  | { type: "turn_end"; turn_id: string; text_override?: string; whisper?: boolean }
  | { type: "request_brief"; reason?: "manual" | "morning" | "catchup" }
  | { type: "request_hud" }
  | {
      type: "hud_action";
      action: "toggle_task" | "checkin_habit" | "start_focus" | "stop_focus" | "refresh";
      target_id?: string;
    }
  | { type: "barge_in"; turn_id: string }
  | { type: "tts_replay"; turn_id: string; text: string }
  | { type: "session_reset" }
  | { type: "set_engine"; engine: EngineChoice }
  | { type: "set_persona"; persona: PersonaChoice }
  | { type: "set_muse_config"; voice_mode?: MuseVoiceMode; input_mode?: MuseInputMode }
  | { type: "agent_approve"; job_id: string; approval_id: string; approved: boolean; pin: string }
  | { type: "agent_cancel"; job_id: string }
  | { type: "agent_retry"; job_id: string }
  | { type: "agent_answer"; job_id: string; question_id: string; answer: string }
  | { type: "agent_followup"; parent_job_id: string; prompt: string }
  | { type: "agent_list" }
  | { type: "muse_ble_start" }
  | { type: "muse_ble_stop" }
  | { type: "muse_ble_rx"; hex: string }
  | { type: "muse_ble_mtu"; mtu: number }
  | { type: "muse_ble_disconnect" }
  | { type: "call_start"; mode: "voice" | "video"; full_duplex?: boolean; thread_id?: string }
  | { type: "call_video_frame"; jpeg_b64: string }
  | { type: "call_barge_in" }
  | { type: "call_hold"; held: boolean }
  | { type: "call_hangup" }
  | { type: "wake_word_triggered" }
  | { type: "ping" };

// ---- Gateway -> Device WS ----
export type GatewayToDeviceMsg =
  | {
      type: "welcome";
      /** "bin_audio": the device may send turn audio as binary 0x55 frames. */
      caps?: string[];
      server_time: string;
      provider: string;
      active_engine?: EngineChoice;
      available_engines?: EngineChoice[];
      active_persona?: PersonaChoice;
      mac_bridge_online: boolean;
      muse_paired?: boolean;
      muse_connected?: boolean;
      muse_name?: string;
      muse_voice_mode?: MuseVoiceMode;
      muse_input_mode?: MuseInputMode;
      muse_session_id?: string | null;
      muse_avatar_etag?: string | null;
      muse_avatar_bg?: string | null;
      latest_ota?: OtaManifest | null;
    }
  | {
      type: "turn_state";
      turn_id: string;
      state: TurnState;
      transcript?: string;
      error?: string;
    }
  /**
   * The reply text as it grows: Muse, and the Gemini Live voice's own transcript for builds
   * that announce caps: ["captions"]. The R1 captions speech from this when the voice sends
   * no tts_sentence markers.
   */
  | {
      type: "turn_delta";
      turn_id: string;
      delta: string;
      full_text: string;
    }
  | {
      type: "tool_status";
      turn_id: string;
      tool: string;
      label: string;
    }
  | {
      type: "thinking_ack";
      turn_id: string;
      label: string;
      heartbeat?: boolean;
    }
  /**
   * The exact text of the sentence whose audio follows, sent before that sentence's first
   * tts_chunk. The R1 shows it as closed captions, timed against the sentence's audio.
   */
  | {
      type: "tts_sentence";
      turn_id: string;
      index: number;
      text: string;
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
      prop?: "none" | "umbrella" | "laptop" | "notetaker";
      job_id?: string;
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
  | { type: "muse_option_prompt"; prompt: MuseOptionPrompt }
  | { type: "muse_cmd_confirm"; prompt: MuseCommandConfirmPrompt }
  | { type: "muse_show_image"; id: string; url: string; caption?: string; duration_ms: number }
  | { type: "muse_avatar_updated"; etag: string; bg_hex?: string; has_pixel?: boolean }
  | { type: "muse_history_batch"; messages: Array<{ id: string; role: string; text: string; created_at?: string }> }
  | {
      type: "call_state";
      state: "connecting" | "active" | "working" | "ended" | "error";
      mode: "voice" | "video";
      reason?: string;
      error?: string;
    }
  | {
      type: "call_caption";
      response_id?: string;
      delta?: string;
      text?: string;
      final?: boolean;
    }
  | { type: "call_flush" }
  | {
      type: "hud_state";
      version: 1;
      updated_at: string;
      greeting: string;
      headline: string;
      briefing_summary: string;
      insight?: HudInsight | null;
      tasks: HudTask[];
      open_task_count: number;
      habits: HudHabit[];
      habits_done_today: number;
      focus?: HudFocusSession | null;
      timers: HudTimer[];
      pending_approvals: number;
      running_agents: number;
      memory_count: number;
      vault_note_count: number;
    }
  | { type: "pong" };

// ---- Mac Bridge <-> Gateway WS ----
export type BridgeToGatewayMsg =
  | { type: "bridge_hello"; hostname: string; capabilities: string[]; workspaces?: string[]; workers?: string[] }
  | { type: "bridge_heartbeat"; active_jobs: string[] }
  | { type: "job_progress"; job_id: string; status: AgentJobStatus; summary: string; log_tail?: string }
  | { type: "job_request_approval"; job_id: string; approval_id: string; action: string; detail: string }
  | { type: "job_question"; job_id: string; question_id: string; prompt: string; options?: string[] }
  | { type: "job_complete"; job_id: string; status: "done" | "failed"; result: string; vault_note?: string };

export type GatewayToBridgeMsg =
  | { type: "bridge_welcome"; server_time: string; queued_count: number }
  | { type: "job_dispatch"; job: AgentJob }
  | { type: "job_cancel"; job_id: string }
  | { type: "job_question_answer"; job_id: string; question_id: string; answer: string }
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
