import type { EdisonEmotion, PersonaChoice } from "../../../shared/protocol.js";
import {
  generateWarmChimePcm,
  pcm16ToWav,
  type LlmResult,
  type StreamCallbacks,
  type SttResult,
  type TtsChunk,
  type TurnInput,
  type VoicePipelineProvider,
} from "./types.js";
import { ElevenLabsTts } from "./elevenlabs.js";

const API_BASE = "https://generativelanguage.googleapis.com/v1beta/models";

const VALID_EMOTIONS = new Set<EdisonEmotion>([
  "neutral",
  "happy",
  "curious",
  "surprised",
  "empathetic",
  "focused",
  "warning",
  "amused",
]);

export function normalizeEmotion(raw?: string): EdisonEmotion {
  const s = (raw || "").trim().toLowerCase() as EdisonEmotion;
  return VALID_EMOTIONS.has(s) ? s : "neutral";
}

export function inferEmotionFromText(text: string): EdisonEmotion {
  const t = text.toLowerCase();
  if (/\b(error|failed|warning|careful|danger|alert|cannot|can't|offline)\b/.test(t)) return "warning";
  if (/\b(haha|lol|funny|joke|pun|hilarious|chuckle)\b/.test(t)) return "amused";
  if (/\b(wow|whoa|amazing|incredible|unbelievable|surprising)\b/.test(t)) return "surprised";
  if (/\b(sorry|tough|understand|hang in there|feel better|empathy)\b/.test(t)) return "empathetic";
  if (/\b(great|awesome|congrats|happy|glad|saved|done|complete|nice)\b/.test(t)) return "happy";
  if (t.includes("?")) return "curious";
  return "neutral";
}

export function personaInstruction(p?: PersonaChoice): string {
  switch (p) {
    case "jarvis":
      return "Persona (JARVIS): Sharp, warm, composed, proactive personal AI companion. Reply in 1-3 crisp natural spoken sentences with zero markdown bullets, backticks, or asterisks, execute the right tool directly without ever telling the user to switch modes, and offer one concise, genuinely helpful next step when it adds real value.";
    case "tutor":
      return "Persona (TUTOR): Explain clearly with helpful intuition and bite-sized steps while staying voice-friendly.";
    case "brainstorm":
      return "Persona (BRAINSTORM): Think creatively, offer crisp alternative angles or spark follow-up ideas.";
    case "witty":
      return "Persona (WITTY): Warm, sharp, subtly dry humor—like a clever pocket robot companion without overdoing it.";
    default:
      return "Persona (CRISP): Ultra-clear, natural, concise pocket instrument replies (1-3 short sentences unless asked for detail).";
  }
}

/**
 * Strips stray Markdown syntax (`**bold**`, unpaired `**`, `` `code` ``, fenced blocks,
 * `#` headings, `- ` / `* ` / `- [ ] ` bullet prefixes, `[label](url)` links) so TTS
 * engines speak naturally without reading raw punctuation aloud, while preserving math
 * (`2 * 3`), negative numbers (`-5`), contractions, and hyphenated words (`25-minute`).
 */
export function cleanSpokenText(raw: string): string {
  if (!raw) return "";
  let text = raw
    // Strip fenced code block markers while keeping inner content readable
    .replace(/```[a-zA-Z0-9_-]*\s*\n?/g, "")
    .replace(/```/g, "")
    // Markdown images & links: ![alt](url) -> alt, [label](url) -> label
    .replace(/!\[([^\]]*)\]\([^)]+\)/g, "$1")
    .replace(/\[([^\]]+)\]\([^)]+\)/g, "$1")
    // Heading markers, blockquote prefixes, and checklist/bullet line prefixes
    .replace(/^\s*#{1,6}\s+/gm, "")
    .replace(/^\s*>\s+/gm, "")
    .replace(/^\s*[-*•+]\s+\[[ xX]\]\s+/gm, "")
    .replace(/^\s*[-*•+]\s+/gm, "")
    // Horizontal rule lines
    .replace(/^\s*(?:-{3,}|\*{3,}|_{3,})\s*$/gm, "")
    // Paired strikethrough & underscore bold/italic (preserving snake_case identifiers)
    .replace(/~~([^\n~]+?)~~/g, "$1")
    .replace(/(^|[\s(["'])__([^\n_]+?)__(?=$|[\s.,!?;:)\]"'])/g, "$1$2")
    .replace(/(^|[\s(["'])_([^\s_](?:[^_\n]*?[^\s_])?)_(?=$|[\s.,!?;:)\]"'])/g, "$1$2")
    // Paired single-asterisk italics (requires non-space adjacent to `*`, preserving `2 * 3`)
    .replace(/(^|[\s(["'])\*([^\s*](?:[^*\n]*?[^\s*])?)\*(?=$|[\s.,!?;:)\]"'])/g, "$1$2")
    // Strip all `**` bold markers (including unpaired `**` across streamed sentence splits) and backticks
    .replace(/\*{2,}/g, "")
    .replace(/`+/g, "")
    // Collapse multiple spaces on a line
    .replace(/[ \t]{2,}/g, " ")
    .replace(/\n{3,}/g, "\n\n")
    .trim();

  // If stripping left only non-alphanumeric symbols (e.g. a lone separator), drop it for TTS
  if (!/[\p{L}\p{N}]/u.test(text)) {
    return "";
  }
  return text;
}

interface GeminiFunctionCall {
  name: string;
  args?: Record<string, unknown>;
}

export class GeminiProvider implements VoicePipelineProvider {
  readonly name: string;
  private readonly apiKey: string;
  private readonly model: string;
  private readonly ttsModel: string;
  private readonly ttsVoice: string;
  private readonly timeZone: string;
  private readonly elevenLabs: ElevenLabsTts | null;

  constructor(opts: {
    apiKey: string;
    model?: string;
    ttsModel?: string;
    ttsVoice?: string;
    timeZone?: string;
    elevenLabsApiKey?: string;
    elevenLabsVoiceId?: string;
    elevenLabsModelId?: string;
  }) {
    this.apiKey = opts.apiKey;
    this.model = opts.model || "gemini-4-hydrogen";
    this.ttsModel = opts.ttsModel || "gemini-3.8-flash-tts";
    this.ttsVoice = opts.ttsVoice || "Kore";
    this.timeZone = opts.timeZone || "America/Chicago";
    this.elevenLabs = opts.elevenLabsApiKey
      ? new ElevenLabsTts({
          apiKey: opts.elevenLabsApiKey,
          voiceId: opts.elevenLabsVoiceId,
          modelId: opts.elevenLabsModelId,
        })
      : null;
    this.name = this.elevenLabs ? `gemini:${this.model}+11labs` : `gemini:${this.model}`;
  }

  getElevenLabs(): ElevenLabsTts | null {
    return this.elevenLabs;
  }

  /**
   * Dedicated Google Search grounded lookup invoked by the `web_search` tool.
   * Keeping google_search in its own call guarantees 100% compatibility across all Gemini models
   * alongside custom functionDeclarations & MCP tools.
   */
  async webSearch(query: string): Promise<string> {
    const localDateTime = this.formatNow();
    const data = await this.callGemini(this.model, {
      systemInstruction: {
        parts: [
          {
            text: `You are a live web search synthesizer. Current date/time: ${localDateTime} (${this.timeZone}). Return a concise, factual summary (2-5 sentences) answering the query using live Google Search results. Include concrete numbers, dates, and sources when helpful.`,
          },
        ],
      },
      contents: [{ role: "user", parts: [{ text: query }] }],
      tools: [{ google_search: {} }],
      generationConfig: { temperature: 0.1 },
    });
    return extractText(data) || "No search results found.";
  }

  /**
   * Compute a dense semantic embedding vector via Gemini (`text-embedding-004` / `gemini-embedding-001`)
   * for hybrid FTS5 + cosine similarity Vault search. Returns null gracefully if unavailable.
   */
  async embedText(text: string): Promise<{ model: string; values: number[] } | null> {
    const clean = text.trim().slice(0, 4000);
    if (!clean) return null;
    const models = ["text-embedding-004", "gemini-embedding-001"];
    for (const emModel of models) {
      try {
        const url = `${API_BASE}/${encodeURIComponent(emModel)}:embedContent?key=${encodeURIComponent(this.apiKey)}`;
        const res = await fetch(url, {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({
            model: `models/${emModel}`,
            content: { parts: [{ text: clean }] },
          }),
        });
        if (!res.ok) continue;
        const data = (await res.json()) as { embedding?: { values?: number[] } };
        const values = data.embedding?.values;
        if (Array.isArray(values) && values.length > 0) {
          return { model: emModel, values };
        }
      } catch {}
    }
    return null;
  }

  /**
   * Summarize a collection of notes into a crisp Markdown Daily Digest or Long-Form Meeting Note.
   */
  async summarizeText(systemInstruction: string, content: string): Promise<string> {
    const data = await this.callGemini(this.model, {
      systemInstruction: { parts: [{ text: systemInstruction }] },
      contents: [{ role: "user", parts: [{ text: content.slice(0, 24000) }] }],
      generationConfig: { temperature: 0.2 },
    });
    return extractText(data);
  }

  async transcribe(pcm16Audio: Buffer, sampleRate: number): Promise<SttResult> {
    if (pcm16Audio.length < 320) {
      return { transcript: "" };
    }
    const wav = pcm16ToWav(pcm16Audio, sampleRate);
    const data = await this.callGemini(this.model, {
      contents: [
        {
          role: "user",
          parts: [
            {
              text: "Transcribe this spoken audio accurately and concisely. Output only the plain transcript text, with no commentary or quotes.",
            },
            {
              inlineData: {
                mimeType: "audio/wav",
                data: wav.toString("base64"),
              },
            },
          ],
        },
      ],
      generationConfig: { temperature: 0.0 },
    });

    const text = extractText(data).trim();
    return { transcript: text };
  }

  /**
   * Single-call multimodal audio-in + multi-turn history + tool/MCP loop + streaming sentence callback.
   * Eliminates the separate STT round-trip AND begins ElevenLabs TTS as soon as sentence #1 finishes!
   */
  async reasonStream(input: TurnInput, transcript: string, cb: StreamCallbacks): Promise<LlmResult> {
    const useDirectAudio =
      !transcript.trim() && Boolean(input.pcm16Audio && input.pcm16Audio.length >= 320);

    const systemPrompt = this.buildStreamingSystemPrompt(input, useDirectAudio);
    const contents = this.buildContents(input, transcript, useDirectAudio);
    const decls = input.toolRegistry ? input.toolRegistry.getDeclarations() : [];

    let capturedTranscript = transcript.trim();
    let capturedTitle = "";
    let capturedEmotion: EdisonEmotion = "neutral";
    let fullReply = "";
    // header: before REPLY:; reply: spoken text; trailer: the metadata block
    // after a "---" line (TRANSCRIPT/TITLE), which is parsed but never spoken.
    let parsedMode: "header" | "reply" | "trailer" = "header";
    let headerBuf = "";
    let sentenceBuf = "";
    let replyPending = "";
    let trailerBuf = "";
    // Closures change parsedMode, so TS can't narrow it; read it through this.
    const modeNow = (): string => parsedMode;

    const emitSpokenSentence = (rawSent: string) => {
      const cleaned = cleanSpokenText(rawSent);
      if (cleaned) cb.onSentence?.(cleaned);
    };

    const flushSentences = (finalFlush: boolean) => {
      if (cb.isCancelled?.()) return;
      if (finalFlush) {
        const rem = sentenceBuf.trim();
        sentenceBuf = "";
        if (rem) emitSpokenSentence(rem);
        return;
      }
      // Split on natural sentence boundaries (. ? ! followed by space/newline, or newline)
      while (true) {
        const m = sentenceBuf.match(/^([\s\S]{14,}?[.!?](?:["')\]]+|\*{1,2})?)(?:\s+|\n)/);
        if (m) {
          const sent = m[1].trim();
          sentenceBuf = sentenceBuf.slice(m[0].length);
          if (sent) emitSpokenSentence(sent);
          continue;
        }
        const nl = sentenceBuf.indexOf("\n");
        if (nl >= 16) {
          const sent = sentenceBuf.slice(0, nl).trim();
          sentenceBuf = sentenceBuf.slice(nl + 1);
          if (sent) emitSpokenSentence(sent);
          continue;
        }
        break;
      }
    };

    let needSeparator = false; // a new round's reply follows an earlier round's text
    const commitReply = (text: string) => {
      if (!text) return;
      if (needSeparator && fullReply && !/\s$/.test(fullReply) && !/^\s/.test(text)) {
        text = " " + text;
      }
      needSeparator = false;
      fullReply += text;
      sentenceBuf += text;
      flushSentences(false);
    };

    // Reply text is spoken as it streams, except the trailing metadata block.
    // A line that starts with "---", "TRANSCRIPT:" or "TITLE:" ends the reply;
    // a partial last line that could still become one is held back.
    const TRAILER_LINE = /^[ \t]*(?:-{3,}|TRANSCRIPT\s*:|TITLE\s*:)/i;
    const TRAILER_AFTER_NL = /\n[ \t]*(?:-{3,}|TRANSCRIPT\s*:|TITLE\s*:)/i;
    // replyPending only starts a line if the committed reply ends with a newline
    // (the reply's first line follows "REPLY:", so it is never a line start).
    const pendingAtLineStart = () => fullReply.endsWith("\n");
    // Some models put the block on the reply's own line: "... now. --- TRANSCRIPT: x"
    const TRAILER_INLINE = /-{3,}[ \t]*(?:TRANSCRIPT|TITLE)\s*:/i;
    const findTrailer = (): number => {
      if (pendingAtLineStart() && TRAILER_LINE.test(replyPending)) return 0;
      const hits = [replyPending.search(TRAILER_AFTER_NL), replyPending.search(TRAILER_INLINE)].filter((i) => i >= 0);
      return hits.length ? Math.min(...hits) : -1;
    };
    const couldBeTrailerStart = (partial: string) => {
      const t = partial.trimStart().toLowerCase();
      return !t || ["---", "transcript:", "title:"].some((m) => m.startsWith(t));
    };
    const drainReply = (final: boolean) => {
      const hit = findTrailer();
      if (hit >= 0) {
        commitReply(replyPending.slice(0, hit));
        trailerBuf += replyPending.slice(hit);
        replyPending = "";
        parsedMode = "trailer";
        return;
      }
      if (final) {
        commitReply(replyPending);
        replyPending = "";
        return;
      }
      // Hold back a dash run (even a partial "-" or "--") that might still turn
      // into an inline "--- TRANSCRIPT:" trailer; it resolves on the next delta.
      const dash = replyPending.search(/-+[ \t]*[A-Za-z]{0,11}\s*$/);
      if (dash >= 0) {
        commitReply(replyPending.slice(0, dash));
        replyPending = replyPending.slice(dash);
        return;
      }
      const nl = replyPending.lastIndexOf("\n");
      const lastLine = replyPending.slice(nl + 1);
      const lastLineStartsLine = nl >= 0 || pendingAtLineStart();
      if (lastLineStartsLine && couldBeTrailerStart(lastLine) && lastLine.length < 14) {
        commitReply(replyPending.slice(0, nl + 1));
        replyPending = lastLine;
      } else {
        commitReply(replyPending);
        replyPending = "";
      }
    };

    const consumeDelta = (delta: string) => {
      if (!delta || cb.isCancelled?.()) return;
      if (parsedMode === "trailer") {
        trailerBuf += delta;
        return;
      }
      if (parsedMode === "reply") {
        replyPending += delta;
        drainReply(false);
        return;
      }

      headerBuf += delta;
      // Check for REPLY: marker or complete header lines
      while (parsedMode === "header") {
        const replyIdx = headerBuf.search(/(?:^|\n)REPLY:\s*/i);
        if (replyIdx >= 0) {
          const before = headerBuf.slice(0, replyIdx);
          parseHeaderLines(before);
          const match = headerBuf.slice(replyIdx).match(/^(?:\n)?REPLY:\s*/i)!;
          const after = headerBuf.slice(replyIdx + match[0].length);
          headerBuf = "";
          parsedMode = "reply";
          if (after) {
            replyPending += after;
            drainReply(false);
          }
          return;
        }

        const nlIdx = headerBuf.indexOf("\n");
        if (nlIdx < 0) {
          // If model ignored headers and wrote >80 chars of normal prose, fall through to reply mode immediately
          if (
            headerBuf.length > 80 &&
            !/^(TRANSCRIPT|TITLE|EMOTION|REPLY)\s*:/i.test(headerBuf.trimStart())
          ) {
            parsedMode = "reply";
            replyPending += headerBuf;
            headerBuf = "";
            drainReply(false);
          }
          return;
        }

        const line = headerBuf.slice(0, nlIdx);
        headerBuf = headerBuf.slice(nlIdx + 1);
        const trimmed = line.trim();
        if (!trimmed) continue;
        if (/^TRANSCRIPT:\s*/i.test(trimmed)) {
          const t = trimmed.replace(/^TRANSCRIPT:\s*/i, "").trim();
          if (t && !capturedTranscript) {
            capturedTranscript = t;
            cb.onTranscript?.(capturedTranscript);
          }
        } else if (/^TITLE:\s*/i.test(trimmed)) {
          capturedTitle = trimmed.replace(/^TITLE:\s*/i, "").trim().slice(0, 48);
        } else if (/^EMOTION:\s*/i.test(trimmed)) {
          capturedEmotion = normalizeEmotion(trimmed.replace(/^EMOTION:\s*/i, ""));
          cb.onEmotion?.(capturedEmotion);
        } else {
          // Unprefixed prose line -> switch to reply mode immediately
          parsedMode = "reply";
          const carry = trimmed + "\n" + headerBuf;
          headerBuf = "";
          replyPending += carry;
          drainReply(false);
          return;
        }
      }
    };

    const parseHeaderLines = (block: string) => {
      for (const rawLine of block.split(/\r?\n/)) {
        const trimmed = rawLine.trim();
        if (/^TRANSCRIPT:\s*/i.test(trimmed)) {
          const t = trimmed.replace(/^TRANSCRIPT:\s*/i, "").trim();
          if (t && !capturedTranscript) {
            capturedTranscript = t;
            cb.onTranscript?.(capturedTranscript);
          }
        } else if (/^TITLE:\s*/i.test(trimmed)) {
          capturedTitle = trimmed.replace(/^TITLE:\s*/i, "").trim().slice(0, 48);
        } else if (/^EMOTION:\s*/i.test(trimmed)) {
          capturedEmotion = normalizeEmotion(trimmed.replace(/^EMOTION:\s*/i, ""));
          cb.onEmotion?.(capturedEmotion);
        }
      }
    };

    // Up to 4 tool-call rounds before final streamed answer
    const MAX_ROUNDS = 4;
    for (let round = 0; round < MAX_ROUNDS; round++) {
      if (cb.isCancelled?.()) break;

      const reqBody: Record<string, unknown> = {
        systemInstruction: { parts: [{ text: systemPrompt }] },
        contents,
        generationConfig: { temperature: 0.3 },
      };
      if (decls.length > 0 && round < MAX_ROUNDS - 1) {
        reqBody.tools = [{ functionDeclarations: decls }];
      }

      const functionCalls: GeminiFunctionCall[] = [];
      let roundModelParts: Array<Record<string, unknown>> = [];
      let roundText = "";

      for await (const chunk of this.streamGemini(this.model, reqBody)) {
        if (cb.isCancelled?.()) break;
        const candidates = (chunk.candidates as Array<Record<string, unknown>>) ?? [];
        const content = candidates[0]?.content as Record<string, unknown> | undefined;
        const parts = (content?.parts as Array<Record<string, unknown>>) ?? [];
        for (const p of parts) {
          if (p.functionCall && typeof p.functionCall === "object") {
            const fc = p.functionCall as GeminiFunctionCall;
            if (fc.name) {
              functionCalls.push(fc);
              roundModelParts.push(p);
            }
          } else if (typeof p.text === "string" && p.text.length > 0) {
            roundText += p.text;
            if (functionCalls.length === 0) {
              consumeDelta(p.text);
            }
          }
        }
      }

      if (functionCalls.length > 0 && input.toolRegistry && input.toolContext && !cb.isCancelled?.()) {
        // Append model's functionCall turn (include any brief text part if emitted)
        if (roundText.trim()) {
          parseHeaderLines(roundText);
          roundModelParts = [{ text: roundText }, ...roundModelParts];
        }
        contents.push({ role: "model", parts: roundModelParts });

        // Execute all requested tool calls and send functionResponse turn back to Gemini
        const responseParts: Array<Record<string, unknown>> = [];
        for (const fc of functionCalls) {
          if (cb.isCancelled?.()) break;
          const prevImg = input.toolContext.jpegImage;
          const result = await input.toolRegistry.execute(
            fc.name,
            (fc.args ?? {}) as Record<string, unknown>,
            input.toolContext
          );
          responseParts.push({
            functionResponse: {
              name: fc.name,
              response: result,
            },
          });
          if (fc.name === "r1_capture_vision" && input.toolContext.jpegImage && input.toolContext.jpegImage !== prevImg) {
            responseParts.push({
              inlineData: {
                mimeType: "image/jpeg",
                data: input.toolContext.jpegImage.toString("base64"),
              },
            });
          }
        }
        contents.push({ role: "user", parts: responseParts });
        // Settle this round's text and start the next (post-tool) round from
        // scratch: it has its own EMOTION/REPLY/--- block, which would otherwise
        // be spoken, or swallowed as trailer if this round ended in the trailer.
        if (modeNow() === "reply") drainReply(true);
        if (modeNow() === "trailer") parseHeaderLines(trailerBuf);
        replyPending = "";
        trailerBuf = "";
        headerBuf = "";
        parsedMode = "header";
        needSeparator = true;
        continue;
      }

      // Final answer round completed
      if (modeNow() === "reply") drainReply(true);
      if (modeNow() === "trailer") {
        // Split an inline block ("--- TRANSCRIPT: a TITLE: b") into lines first.
        trailerBuf = trailerBuf.replace(/[ \t]*(TRANSCRIPT|TITLE|EMOTION)\s*:/gi, "\n$1:");
        parseHeaderLines(trailerBuf);
        // A "---" or "Title:" inside the real reply ends up here too: give any
        // line that isn't metadata back to the reply (spoken and on the card).
        const rest = trailerBuf
          .split(/\r?\n/)
          .map((l) => l.trim())
          .filter((l) => l && !/^-{3,}/.test(l) && !/^(TRANSCRIPT|TITLE|EMOTION)\s*:/i.test(l))
          .join("\n");
        if (rest) commitReply("\n" + rest);
      }
      if (modeNow() === "header" && headerBuf.trim()) {
        parseHeaderLines(headerBuf);
        const leftover = headerBuf
          .split(/\r?\n/)
          .filter((l) => !/^(TRANSCRIPT|TITLE|EMOTION):/i.test(l.trim()))
          .join("\n")
          .replace(/^REPLY:\s*/i, "")
          .trim();
        if (leftover) {
          fullReply += leftover;
          sentenceBuf += leftover;
        }
      }
      flushSentences(true);
      break;
    }

    const cleanReply = fullReply.trim() || "Done.";
    const spokenClean = cleanSpokenText(cleanReply) || "Done.";
    const finalEmotion = capturedEmotion !== "neutral" ? capturedEmotion : inferEmotionFromText(spokenClean);
    if (capturedEmotion === "neutral" && finalEmotion !== "neutral") {
      cb.onEmotion?.(finalEmotion);
    }
    return {
      title: capturedTitle || input.mode.toUpperCase(),
      spokenReply: spokenClean,
      cardBody: cleanReply,
      transcript: capturedTranscript || transcript,
      emotion: finalEmotion,
    };
  }

  /**
   * Structured non-streaming JSON reasoning (used for offline REST captures or fallback).
   */
  async reason(input: TurnInput, transcript: string): Promise<LlmResult> {
    const contextBlock =
      input.vaultContext.length > 0
        ? input.vaultContext
            .map((n) => `[${n.relPath}] ${n.title}: ${n.body.slice(0, 320)}`)
            .join("\n")
        : "(no matching vault notes)";

    const assistantName = (input.persona ?? "jarvis") === "jarvis" ? "Jarvis" : "Edison";
    const systemPrompt = [
      `You are ${assistantName}, the user's personal pocket AI running on a custom Rabbit R1 Thin client (480x640 screen).`,
      personaInstruction(input.persona),
      `Current real-world date and local time: ${this.formatNow()} (timezone: ${this.timeZone}). Always trust and use this exact current date and time.`,
      ...(input.location ? [input.location] : []),
      "Keep spoken replies crisp, natural, and concise (1-3 short sentences unless asked for detail).",
      "Respond STRICTLY as a JSON object with keys:",
      '  "title": short 2-6 word card header,',
      '  "spokenReply": concise natural speech to read aloud,',
      '  "cardBody": clean plain-text card body optimized for a 2.88-inch screen,',
      '  "saveToVault": optional object { "folder": "memos"|"vision"|"memory", "title": string, "body": string, "tags": string[] },',
      '  "agentTask": optional object { "prompt": string, "worker": "default" } (ONLY when mode is "agents" or user explicitly asks to run a Mac coding/research agent).',
      `Active R1 Mode: ${input.mode.toUpperCase()}.`,
      "Mode behavior:",
      "- ASK: answer clearly using vault context when relevant; set saveToVault (folder: memory) only if the user states a lasting personal preference or fact to remember.",
      "- SEE: inspect the attached camera image carefully (OCR text, receipts, objects, menus, whiteboards) to answer the question; include saveToVault (folder: vision) for receipts, whiteboards, or items worth keeping.",
      "- MEMO: clean up the voice note into a structured Markdown note in saveToVault (folder: memos) with helpful tags, and confirm briefly in spokenReply.",
      "- AGENTS: formulate a crisp actionable task in agentTask for the user's Mac bridge daemon, and confirm briefly that it has been queued.",
      "",
      "Relevant personal vault notes:",
      contextBlock,
      ...(input.lifeOsContext?.trim()
        ? ["", "Current Life-OS snapshot (tasks, habits, focus, timers, goals):", input.lifeOsContext.trim()]
        : []),
      ...(input.whisper
        ? [
            "",
            "WHISPER MODE: The user is whispering quietly. Answer in 1 ultra-brief, calm, soft sentence (under 22 words), plain spoken words only.",
          ]
        : []),
    ].join("\n");

    const contents = this.buildContents(input, transcript, false);

    const data = await this.callGemini(this.model, {
      systemInstruction: { parts: [{ text: systemPrompt }] },
      contents,
      generationConfig: {
        temperature: 0.3,
        responseMimeType: "application/json",
      },
    });

    const raw = extractText(data).trim();
    try {
      const parsed = JSON.parse(raw) as Partial<LlmResult>;
      const rawSpoken = parsed.spokenReply || parsed.cardBody || "Done.";
      return {
        title: parsed.title || input.mode.toUpperCase(),
        spokenReply: cleanSpokenText(rawSpoken) || "Done.",
        cardBody: parsed.cardBody || parsed.spokenReply || raw,
        transcript,
        saveToVault: parsed.saveToVault,
        agentTask: parsed.agentTask,
      };
    } catch {
      return {
        title: input.mode.toUpperCase(),
        spokenReply: cleanSpokenText(raw).slice(0, 220) || "Done.",
        cardBody: raw,
        transcript,
      };
    }
  }

  async *synthesize(text: string): AsyncGenerator<TtsChunk, void, void> {
    if (!text.trim()) return;

    // Prefer streaming ElevenLabs (~75ms TTFB, raw 24 kHz PCM) when configured
    if (this.elevenLabs) {
      try {
        for await (const chunk of this.elevenLabs.synthesize(text)) {
          yield chunk;
        }
        return;
      } catch (err) {
        console.error("[elevenlabs-tts] falling back to Gemini TTS:", (err as Error).message);
      }
    }

    try {
      const data = await this.callGemini(this.ttsModel, {
        contents: [{ role: "user", parts: [{ text }] }],
        generationConfig: {
          responseModalities: ["AUDIO"],
          speechConfig: {
            voiceConfig: {
              prebuiltVoiceConfig: { voiceName: this.ttsVoice },
            },
          },
        },
      });

      const audioB64 = extractAudioB64(data);
      if (!audioB64) {
        yield { pcm16: generateWarmChimePcm(24000, 220), sampleRate: 24000 };
        return;
      }

      let pcm = Buffer.from(audioB64, "base64");
      let sampleRate = 24000;
      if (pcm.length > 44 && pcm.subarray(0, 4).toString("ascii") === "RIFF") {
        sampleRate = pcm.readUInt32LE(24) || 24000;
        const dataIdx = pcm.indexOf("data", 12, "ascii");
        pcm = dataIdx >= 12 && dataIdx + 8 < pcm.length ? pcm.subarray(dataIdx + 8) : pcm.subarray(44);
      }

      const chunkBytes = 7200;
      for (let off = 0; off < pcm.length; off += chunkBytes) {
        const end = Math.min(off + chunkBytes, pcm.length);
        const slice = pcm.subarray(off, end);
        const evenLen = slice.length & ~1;
        if (evenLen > 0) {
          yield { pcm16: slice.subarray(0, evenLen), sampleRate };
        }
      }
    } catch (err) {
      console.error("[gemini-tts] fallback chime due to error:", (err as Error).message);
      yield { pcm16: generateWarmChimePcm(24000, 220), sampleRate: 24000 };
    }
  }

  private formatNow(): string {
    return new Intl.DateTimeFormat("en-US", {
      timeZone: this.timeZone,
      weekday: "long",
      year: "numeric",
      month: "long",
      day: "numeric",
      hour: "numeric",
      minute: "2-digit",
      timeZoneName: "short",
    }).format(new Date());
  }

  private buildStreamingSystemPrompt(input: TurnInput, useDirectAudio: boolean): string {
    const contextBlock =
      input.vaultContext.length > 0
        ? input.vaultContext
            .map((n) => `[${n.relPath}] ${n.title}: ${n.body.slice(0, 260)}`)
            .join("\n")
        : "(no recent vault notes)";

    const profileBlock = input.userProfile?.trim()
      ? `\nPersistent personal profile (memory/profile.md):\n${input.userProfile.trim()}\n`
      : "";

    const lifeOsBlock = input.lifeOsContext?.trim()
      ? `\nCurrent Life-OS snapshot (tasks, habits, focus, timers, goals):\n${input.lifeOsContext.trim()}\n`
      : "";

    const targetLang = input.targetLang || "Spanish";
    const seeSub = input.seeSubMode || "ask";
    const seeExtra =
      input.mode === "see" && seeSub === "doc"
        ? "SEE SUB-MODE = DOC/RECEIPT: Extract ALL structured text accurately (merchant, date, line items, total for receipts; contact fields for business cards; bullets for whiteboards) and ALWAYS call `vault_save` (folder='vision') with clean Markdown."
        : input.mode === "see" && seeSub === "qr"
          ? "SEE SUB-MODE = QR/BARCODE: Read any QR code, barcode, URL, Wi-Fi credential, or `r1cfg://` string in the image verbatim. Put the exact decoded string on the first line of REPLY."
          : "";

    if (input.mode === "interp") {
      return [
        `You are a real-time two-way pocket voice interpreter between English and ${targetLang}.`,
        `Listen to the user's speech (or read their text). If it is in English, translate it naturally into ${targetLang}. If it is in ${targetLang} (or another non-English language), translate it naturally into English.`,
        "Do NOT add explanations, commentary, or quotes—output ONLY the natural translation in REPLY so it can be spoken directly to the listener.",
        "OUTPUT FORMAT (strictly 3 lines):",
        useDirectAudio
          ? "TRANSCRIPT: <original spoken text verbatim>"
          : "TRANSCRIPT: <original text>",
        `TITLE: <source -> target, e.g. EN -> ${targetLang.slice(0, 2).toUpperCase()}>`,
        "REPLY: <direct natural translation only>",
      ].join("\n");
    }

    const assistantName = (input.persona ?? "jarvis") === "jarvis" ? "Jarvis" : "Edison";
    return [
      `You are ${assistantName}, the user's personal pocket AI running on a custom Rabbit R1 (480x640 screen).`,
      personaInstruction(input.persona),
      `Current real-world date and local time: ${this.formatNow()} (timezone: ${this.timeZone}).`,
      ...(input.location ? [input.location] : []),
      "You have access to unified Life-OS and hardware tools in EVERY mode — never tell the user to switch modes; just invoke the right tool:",
      "- `task_manage` (add/complete/list/reprioritize/delete prioritized tasks), `habit_manage` (checkin/add/list daily or weekday habits and streaks), `goal_manage` (add/update/list goals), `focus_manage` (start/stop/status Pomodoro focus sessions), `memory_manage` (remember/list/forget personal facts and preferences).",
      "- `r1_capture_vision` to snap a camera photo if the user asks you to look at or read something and no image is attached yet.",
      "- `web_search` for current weather, news, sports, prices, hours, or up-to-date facts; `set_timer` / `cancel_timer` for countdown timers and timed reminders; `vault_search` / `vault_save` / `vault_append` / `profile_remember` / `daily_digest` for notes and lists; `queue_agent_job` whenever the user asks to run a Mac coding, repository, or desk task (from any mode — it is protected by PIN approval on the R1).",
      "- If the user asks to translate something in any mode, translate it directly and naturally without telling them to switch to Interpret mode.",
      "- Keep replies voice-first: 1-3 crisp natural spoken sentences, ZERO markdown bullets, asterisks, or headers.",
      `Active R1 Mode: ${input.mode.toUpperCase()}.`,
      seeExtra,
      "Mode hints:",
      "- ASK: Answer conversationally and proactively using your Life-OS and web/vault/Mac tools as needed.",
      "- SEE: Inspect the attached camera image carefully (OCR text, receipts, labels, objects, whiteboards). Call `vault_save` (folder='vision') for receipts, whiteboards, or items worth keeping.",
      "- MEMO: If the user is adding to a list/checklist (e.g. shopping/groceries/todos), call `vault_append` (folder='lists', checklist=true); otherwise call `vault_save` (folder='memos') with a clean structured Markdown note and helpful tags, then confirm briefly in REPLY.",
      "- AGENTS: ALWAYS call `queue_agent_job` with a crisp actionable task prompt for the user's Mac bridge, then confirm briefly in REPLY.",
      "",
      "OUTPUT FORMAT for your final response (reply first, so speech starts while you finish; no JSON, no markdown formatting):",
      "EMOTION: <one of: neutral, happy, curious, surprised, empathetic, focused, warning, amused>",
      "REPLY: <natural spoken response optimized for voice and a 2.88-inch screen>",
      "---",
      useDirectAudio
        ? "TRANSCRIPT: <exact concise transcription of what the user said in the audio>"
        : "TRANSCRIPT: <repeat the user's request briefly>",
      "TITLE: <2-5 word card title>",
      profileBlock,
      lifeOsBlock,
      "Recent personal vault notes:",
      contextBlock,
      ...(input.whisper
        ? [
            "",
            "WHISPER MODE: The user is whispering quietly. Answer in 1 ultra-brief, calm, soft sentence (under 22 words), plain spoken words only.",
          ]
        : []),
    ].join("\n");
  }

  private buildContents(
    input: TurnInput,
    transcript: string,
    useDirectAudio: boolean
  ): Array<Record<string, unknown>> {
    const contents: Array<Record<string, unknown>> = [];

    // Multi-turn rolling conversation history
    if (input.history && input.history.length > 0) {
      for (const h of input.history) {
        contents.push({
          role: h.role,
          parts: [{ text: h.text }],
        });
      }
    }

    const parts: Array<Record<string, unknown>> = [];
    if (input.replyContext?.trim()) {
      parts.push({
        text: `Context of the card/message the user is replying to:\n${input.replyContext.trim()}`,
      });
    }
    if (useDirectAudio && input.pcm16Audio) {
      const wav = pcm16ToWav(input.pcm16Audio, input.sampleRate);
      parts.push({
        text: input.jpegImage
          ? "Listen to the user's spoken audio and inspect the attached camera image to respond."
          : input.recentVisualJpeg
            ? "Listen to the user's spoken audio. The attached image is from the user's recent SEE capture in this conversation—reference it if the question is a follow-up about what they showed you."
            : "Listen to the user's spoken audio and respond.",
      });
      parts.push({
        inlineData: {
          mimeType: "audio/wav",
          data: wav.toString("base64"),
        },
      });
    } else {
      parts.push({
        text: transcript || (input.jpegImage ? "Describe and extract key info from this image." : "Hello."),
      });
    }

    const activeImage = input.jpegImage && input.jpegImage.length > 0
      ? input.jpegImage
      : input.recentVisualJpeg && input.recentVisualJpeg.length > 0
        ? input.recentVisualJpeg
        : undefined;

    if (activeImage) {
      parts.push({
        inlineData: {
          mimeType: "image/jpeg",
          data: activeImage.toString("base64"),
        },
      });
    }

    contents.push({ role: "user", parts });
    return contents;
  }

  private async callGemini(model: string, body: Record<string, unknown>): Promise<Record<string, unknown>> {
    const url = `${API_BASE}/${encodeURIComponent(model)}:generateContent?key=${encodeURIComponent(this.apiKey)}`;
    const res = await fetch(url, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(body),
    });
    if (!res.ok) {
      const errText = await res.text();
      throw new Error(`Gemini HTTP ${res.status}: ${errText.slice(0, 300)}`);
    }
    return (await res.json()) as Record<string, unknown>;
  }

  private async *streamGemini(
    model: string,
    body: Record<string, unknown>
  ): AsyncGenerator<Record<string, unknown>, void, void> {
    const url = `${API_BASE}/${encodeURIComponent(model)}:streamGenerateContent?alt=sse&key=${encodeURIComponent(this.apiKey)}`;
    const res = await fetch(url, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(body),
    });
    if (!res.ok || !res.body) {
      const errText = await res.text().catch(() => "");
      throw new Error(`Gemini stream HTTP ${res.status}: ${errText.slice(0, 300)}`);
    }

    const decoder = new TextDecoder();
    const reader = res.body.getReader();
    let buf = "";
    try {
      while (true) {
        const { done, value } = await reader.read();
        if (done) break;
        buf += decoder.decode(value, { stream: true });
        let idx: number;
        while ((idx = buf.indexOf("\n")) >= 0) {
          const line = buf.slice(0, idx).trim();
          buf = buf.slice(idx + 1);
          if (!line.startsWith("data:")) continue;
          const payload = line.slice(5).trim();
          if (!payload || payload === "[DONE]") continue;
          try {
            yield JSON.parse(payload) as Record<string, unknown>;
          } catch {}
        }
      }
      if (buf.trim().startsWith("data:")) {
        const payload = buf.trim().slice(5).trim();
        if (payload && payload !== "[DONE]") {
          try {
            yield JSON.parse(payload) as Record<string, unknown>;
          } catch {}
        }
      }
    } finally {
      reader.releaseLock();
    }
  }
}

function extractText(data: Record<string, unknown>): string {
  const candidates = (data.candidates as Array<Record<string, unknown>>) ?? [];
  const content = candidates[0]?.content as Record<string, unknown> | undefined;
  const parts = (content?.parts as Array<Record<string, unknown>>) ?? [];
  return parts
    .map((p) => (typeof p.text === "string" ? p.text : ""))
    .join("")
    .trim();
}

function extractAudioB64(data: Record<string, unknown>): string | null {
  const candidates = (data.candidates as Array<Record<string, unknown>>) ?? [];
  const content = candidates[0]?.content as Record<string, unknown> | undefined;
  const parts = (content?.parts as Array<Record<string, unknown>>) ?? [];
  for (const p of parts) {
    const inline = p.inlineData as { mimeType?: string; data?: string } | undefined;
    if (inline?.data && (!inline.mimeType || inline.mimeType.startsWith("audio/"))) {
      return inline.data;
    }
  }
  return null;
}
