import type { TtsChunk } from "./stages/types.js";

/**
 * Speaks sentences in order while synthesizing ahead.
 *
 * Before, each sentence waited for the previous one to finish playing out
 * before its TTS request even started, so every sentence boundary cost a full
 * TTS round trip. Here every enqueued sentence starts synthesizing right away
 * (at most `maxConcurrent` requests in flight), its audio is buffered, and the
 * chunks are emitted strictly in sentence order. The first sentence still
 * streams chunk by chunk as it arrives.
 *
 * One failed sentence is logged and skipped; it never stalls or rejects the rest.
 */
export interface TtsPipelineChunk extends TtsChunk {
  sentenceIndex?: number;
  sentenceText?: string;
}

export class TtsPipeline {
  private emitting: Promise<void> = Promise.resolve();
  private active = 0;
  private nextIndex = 0;
  private readonly waiting: Array<() => void> = [];
  private firstChunkAt: number | null = null;

  constructor(
    private readonly synth: (text: string) => AsyncGenerator<TtsChunk, void, void>,
    private readonly emit: (chunk: TtsPipelineChunk) => void,
    private readonly isCancelled: () => boolean,
    private readonly maxConcurrent = 2,
    private readonly onError: (err: unknown, text: string) => void = (err) =>
      console.warn(`[tts] sentence failed: ${String(err)}`)
  ) {}

  /** Time the first chunk was emitted (Date.now()), or null if nothing played yet. */
  get firstEmitAt(): number | null {
    return this.firstChunkAt;
  }

  enqueue(text: string): void {
    const clean = text.trim();
    if (!clean || this.isCancelled()) return;

    const item = { index: this.nextIndex++, text: clean };
    const job: { chunks: TtsChunk[]; done: boolean; wake: (() => void) | null } = {
      chunks: [],
      done: false,
      wake: null,
    };
    const notify = () => {
      const w = job.wake;
      job.wake = null;
      w?.();
    };

    // Producer: start now (bounded), buffer chunks.
    void (async () => {
      await this.acquire();
      try {
        if (this.isCancelled()) return;
        for await (const chunk of this.synth(clean)) {
          if (this.isCancelled()) break;
          job.chunks.push(chunk);
          notify();
        }
      } catch (err) {
        this.onError(err, clean);
      } finally {
        job.done = true;
        notify();
        this.release();
      }
    })();

    // Consumer: emit after every earlier sentence has been emitted.
    this.emitting = this.emitting.then(async () => {
      while (!this.isCancelled()) {
        const next = job.chunks.shift();
        if (next) {
          if (this.firstChunkAt === null) this.firstChunkAt = Date.now();
          try {
            this.emit({ ...next, sentenceIndex: item.index, sentenceText: item.text });
          } catch (err) {
            // Keep the chain alive: a throwing emit must not skip later
            // sentences or leave an unhandled rejection behind.
            this.onError(err, clean);
          }
          continue;
        }
        if (job.done) break;
        await new Promise<void>((resolve) => {
          job.wake = resolve;
        });
      }
    });
  }

  /** Resolves once everything enqueued so far has been emitted (or cancelled). */
  drain(): Promise<void> {
    return this.emitting;
  }

  private acquire(): Promise<void> {
    if (this.active < this.maxConcurrent) {
      this.active++;
      return Promise.resolve();
    }
    return new Promise<void>((resolve) => this.waiting.push(() => {
      this.active++;
      resolve();
    }));
  }

  private release(): void {
    this.active--;
    const next = this.waiting.shift();
    next?.();
  }
}
