import type { RealtimeTokenResponse } from '../api/voiceInterview';

/**
 * OpenAI Realtime 兼容协议 WebRTC 客户端。
 * 浏览器使用后端签发的短期 client secret 直接与上游建立 WebRTC 连接：
 * - 音频：麦克风音轨 -> WebRTC 媒体轨；AI 音频通过远端 MediaStream 播放
 * - 事件：oai-events DataChannel，用于字幕增量（用户转写 / AI 回复转写）、响应生命周期与打断
 */

export interface RealtimeServerEvent {
  type: string;
  [key: string]: unknown;
}

export type NormalizedRealtimeEvent =
  | { kind: 'user_delta'; text: string }
  | { kind: 'user_done'; text: string }
  | { kind: 'ai_delta'; text: string }
  | { kind: 'ai_done'; text: string }
  | { kind: 'speech_started' }
  | { kind: 'speech_stopped' }
  | { kind: 'response_created'; responseId: string }
  | { kind: 'response_done'; status: string; aiText: string }
  | { kind: 'error'; code: string; message: string }
  | { kind: 'ignore' };

export interface RealtimeVoiceCallbacks {
  onConnected?: () => void;
  onDisconnected?: (reason?: string) => void;
  onUserTranscript?: (text: string, isFinal: boolean) => void;
  onAiTranscript?: (text: string, isFinal: boolean) => void;
  onSpeechStarted?: () => void;
  onSpeechStopped?: () => void;
  onResponseStarted?: () => void;
  onResponseDone?: (aiText: string, userText: string) => void;
  onError?: (message: string) => void;
  onAudioBlocked?: () => void;
}

function stringValue(value: unknown): string {
  return typeof value === 'string' ? value : '';
}

/**
 * 解析 DataChannel 收到的原始事件文本，非法 JSON 或缺少 type 时返回 null。
 */
export function extractServerEvent(raw: string): RealtimeServerEvent | null {
  try {
    const parsed = JSON.parse(raw) as unknown;
    if (!parsed || typeof parsed !== 'object') {
      return null;
    }
    const type = (parsed as { type?: unknown }).type;
    if (typeof type !== 'string' || !type) {
      return null;
    }
    return parsed as RealtimeServerEvent;
  } catch {
    return null;
  }
}

/**
 * 从 response.done 的 response.output 中兜底提取助手转写文本
 * （部分兼容端点不发送 response.output_audio_transcript.done）。
 */
export function extractResponseTranscript(response: unknown): string {
  if (!response || typeof response !== 'object') {
    return '';
  }
  const output = (response as { output?: unknown }).output;
  if (!Array.isArray(output)) {
    return '';
  }
  const parts: string[] = [];
  for (const item of output) {
    if (!item || typeof item !== 'object') {
      continue;
    }
    const content = (item as { content?: unknown }).content;
    if (!Array.isArray(content)) {
      continue;
    }
    for (const part of content) {
      if (!part || typeof part !== 'object') {
        continue;
      }
      const record = part as Record<string, unknown>;
      const transcript = stringValue(record.transcript);
      const text = stringValue(record.text);
      if (transcript) {
        parts.push(transcript);
      } else if (text) {
        parts.push(text);
      }
    }
  }
  return parts.join('');
}

/**
 * 把 Realtime 服务端事件归一化为前端关心的几类事件，兼容 GA 与 beta 事件名。
 */
export function normalizeServerEvent(event: RealtimeServerEvent): NormalizedRealtimeEvent {
  switch (event.type) {
    case 'conversation.item.input_audio_transcription.delta':
      return { kind: 'user_delta', text: stringValue(event.delta) };
    case 'conversation.item.input_audio_transcription.text': {
      const text = stringValue(event.text) + stringValue(event.stash);
      return { kind: 'user_delta', text };
    }
    case 'conversation.item.input_audio_transcription.completed':
      return { kind: 'user_done', text: stringValue(event.transcript) };
    case 'response.output_audio_transcript.delta':
    case 'response.audio_transcript.delta':
    case 'response.output_text.delta':
      return { kind: 'ai_delta', text: stringValue(event.delta) };
    case 'response.output_audio_transcript.done':
    case 'response.audio_transcript.done':
      return { kind: 'ai_done', text: stringValue(event.transcript) };
    case 'response.output_text.done':
      return { kind: 'ai_done', text: stringValue(event.text) };
    case 'input_audio_buffer.speech_started':
      return { kind: 'speech_started' };
    case 'input_audio_buffer.speech_stopped':
      return { kind: 'speech_stopped' };
    case 'response.created': {
      const response = event.response;
      const id = response && typeof response === 'object'
        ? stringValue((response as Record<string, unknown>).id)
        : '';
      return { kind: 'response_created', responseId: id };
    }
    case 'response.done': {
      const response = event.response;
      const status = response && typeof response === 'object'
        ? stringValue((response as Record<string, unknown>).status)
        : '';
      return { kind: 'response_done', status, aiText: extractResponseTranscript(response) };
    }
    case 'error': {
      const error = event.error;
      if (error && typeof error === 'object') {
        const record = error as Record<string, unknown>;
        return {
          kind: 'error',
          code: stringValue(record.code),
          message: stringValue(record.message) || '语音服务返回错误',
        };
      }
      return { kind: 'error', code: '', message: '语音服务返回错误' };
    }
    case 'conversation.item.input_audio_transcription.failed':
      return { kind: 'error', code: 'transcription_failed', message: '用户语音转写失败' };
    default:
      return { kind: 'ignore' };
  }
}

/**
 * 拼接多段已完成的转写文本：中文直接相连，英文/数字边界补空格。
 */
export function joinTranscript(existing: string, incoming: string): string {
  const prev = existing.trim();
  const next = incoming.trim();
  if (!prev) {
    return next;
  }
  if (!next) {
    return prev;
  }
  if (/[。！？!?.;；，,、]$/.test(prev)) {
    return prev + next;
  }
  const asciiBoundary = /[A-Za-z0-9]/.test(prev[prev.length - 1])
    && /[A-Za-z0-9]/.test(next[0]);
  return prev + (asciiBoundary ? ' ' : '') + next;
}

export class RealtimeVoiceClient {
  private readonly token: RealtimeTokenResponse;
  private readonly callbacks: RealtimeVoiceCallbacks;
  private pc: RTCPeerConnection | null = null;
  private dataChannel: RTCDataChannel | null = null;
  private audioElement: HTMLAudioElement | null = null;
  private localStream: MediaStream | null = null;
  private closed = false;
  private connected = false;
  private responseActive = false;
  private responseId = '';
  private aiBuffer = '';
  private userCompleted: string[] = [];
  private userPartial = '';
  private audioMuted = false;
  private audioBlocked = false;
  private openingSent = false;

  constructor(token: RealtimeTokenResponse, callbacks: RealtimeVoiceCallbacks = {}) {
    this.token = token;
    this.callbacks = callbacks;
  }

  get isConnected(): boolean {
    return this.connected;
  }

  /**
   * 采集麦克风、建立 WebRTC 连接并把 SDP offer 发给上游 /v1/realtime/calls。
   * DataChannel 打开后触发 onConnected。
   */
  async connect(): Promise<void> {
    if (typeof RTCPeerConnection === 'undefined') {
      throw new Error('当前浏览器不支持 WebRTC，请使用新版 Chrome/Edge');
    }
    if (!this.token?.callsUrl || !this.token?.clientSecret) {
      throw new Error('全双工语音凭证无效，请刷新页面重试');
    }

    try {
      this.localStream = await navigator.mediaDevices.getUserMedia({
        audio: {
          echoCancellation: true,
          noiseSuppression: true,
          autoGainControl: true,
        },
      });

      const pc = new RTCPeerConnection();
      this.pc = pc;

      this.audioElement = new Audio();
      this.audioElement.autoplay = true;
      this.audioElement.setAttribute('playsinline', 'true');

      pc.ontrack = (event) => {
        const stream = event.streams[0] ?? new MediaStream([event.track]);
        if (this.audioElement) {
          this.audioElement.srcObject = stream;
          this.tryPlayAudio();
        }
      };
      pc.onconnectionstatechange = () => {
        if (this.closed) {
          return;
        }
        const state = pc.connectionState;
        if (state === 'failed' || state === 'closed') {
          this.connected = false;
          this.callbacks.onDisconnected?.(state);
        }
      };

      this.dataChannel = pc.createDataChannel('oai-events');
      this.dataChannel.onopen = () => {
        this.connected = true;
        this.callbacks.onConnected?.();
        this.tryPlayAudio();
      };
      this.dataChannel.onmessage = (event) => {
        this.handleRawMessage(event.data);
      };
      this.dataChannel.onclose = () => {
        if (!this.closed) {
          this.connected = false;
          this.callbacks.onDisconnected?.('data-channel-closed');
        }
      };
      this.dataChannel.onerror = () => {
        if (!this.closed) {
          this.callbacks.onError?.('全双工语音数据通道异常');
        }
      };

      for (const track of this.localStream.getTracks()) {
        pc.addTrack(track, this.localStream);
      }

      const offer = await pc.createOffer();
      await pc.setLocalDescription(offer);

      const sdpResponse = await fetch(this.token.callsUrl, {
        method: 'POST',
        headers: {
          Authorization: `Bearer ${this.token.clientSecret}`,
          'Content-Type': 'application/sdp',
        },
        body: offer.sdp ?? '',
      });
      if (!sdpResponse.ok) {
        const detail = await sdpResponse.text().catch(() => '');
        throw new Error(
          `建立全双工语音连接失败: HTTP ${sdpResponse.status}${detail ? ` ${detail.slice(0, 300)}` : ''}`
        );
      }
      const answerSdp = await sdpResponse.text();
      await pc.setRemoteDescription({ type: 'answer', sdp: answerSdp });
    } catch (error) {
      this.close();
      throw error;
    }
  }

  /**
   * 通过 oai-events DataChannel 发送客户端事件。
   */
  sendEvent(event: Record<string, unknown>): boolean {
    if (!this.dataChannel || this.dataChannel.readyState !== 'open') {
      return false;
    }
    this.dataChannel.send(JSON.stringify(event));
    return true;
  }

  /**
   * 请求模型生成开场白/第一个问题（仅发送一次）。
   */
  startInterview(): boolean {
    if (this.openingSent) {
      return false;
    }
    this.openingSent = true;
    return this.sendEvent({ type: 'response.create' });
  }

  /**
   * 开/关本地麦克风音轨（静音时继续保持连接和接收 AI 音频）。
   */
  setMicrophoneEnabled(enabled: boolean): void {
    if (!this.localStream) {
      return;
    }
    for (const track of this.localStream.getTracks()) {
      track.enabled = enabled;
    }
  }

  /**
   * 手动打断 AI 播报：取消当前 response 并立即静音远端音频，
   * 下一次 response.created 时恢复播放。
   */
  interrupt(): void {
    if (this.responseActive) {
      const event: Record<string, unknown> = { type: 'response.cancel' };
      if (this.responseId) {
        event.response_id = this.responseId;
      }
      this.sendEvent(event);
      this.responseActive = false;
    }
    this.setAudioMuted(true);
  }

  /**
   * 用户点击后重试播放（浏览器自动播放策略拦截时）。
   */
  async resumeAudio(): Promise<boolean> {
    if (!this.audioElement || !this.audioElement.srcObject) {
      return false;
    }
    try {
      await this.audioElement.play();
      this.audioBlocked = false;
      return true;
    } catch {
      return false;
    }
  }

  /**
   * 关闭连接并释放麦克风与音频资源。
   */
  close(): void {
    if (this.closed) {
      return;
    }
    this.closed = true;
    this.connected = false;
    this.responseActive = false;

    try {
      this.dataChannel?.close();
    } catch (error) {
      console.warn('关闭 Realtime 数据通道失败:', error);
    }
    this.dataChannel = null;

    try {
      this.pc?.close();
    } catch (error) {
      console.warn('关闭 WebRTC 连接失败:', error);
    }
    this.pc = null;

    if (this.localStream) {
      for (const track of this.localStream.getTracks()) {
        track.stop();
      }
      this.localStream = null;
    }

    if (this.audioElement) {
      try {
        this.audioElement.pause();
        this.audioElement.srcObject = null;
      } catch (error) {
        console.warn('释放音频播放器失败:', error);
      }
      this.audioElement = null;
    }
  }

  private tryPlayAudio(): void {
    if (!this.audioElement || !this.audioElement.srcObject) {
      return;
    }
    this.audioElement.muted = this.audioMuted;
    const playPromise = this.audioElement.play();
    if (playPromise && typeof playPromise.catch === 'function') {
      playPromise.then(() => {
        this.audioBlocked = false;
      }).catch(() => {
        if (!this.audioBlocked) {
          this.audioBlocked = true;
          this.callbacks.onAudioBlocked?.();
        }
      });
    }
  }

  private setAudioMuted(muted: boolean): void {
    this.audioMuted = muted;
    if (this.audioElement) {
      this.audioElement.muted = muted;
    }
  }

  private handleRawMessage(raw: unknown): void {
    if (typeof raw !== 'string') {
      return;
    }
    const event = extractServerEvent(raw);
    if (!event) {
      return;
    }
    this.handleEvent(event);
  }

  private handleEvent(event: RealtimeServerEvent): void {
    const normalized = normalizeServerEvent(event);
    switch (normalized.kind) {
      case 'user_delta':
        this.userPartial += normalized.text;
        this.callbacks.onUserTranscript?.(this.buildUserText(true), false);
        break;
      case 'user_done':
        if (normalized.text.trim()) {
          this.userCompleted.push(normalized.text);
        }
        this.userPartial = '';
        this.callbacks.onUserTranscript?.(this.buildUserText(false), true);
        break;
      case 'ai_delta':
        this.aiBuffer += normalized.text;
        this.callbacks.onAiTranscript?.(this.aiBuffer, false);
        break;
      case 'ai_done':
        if (normalized.text.trim()) {
          this.aiBuffer = normalized.text;
        }
        this.callbacks.onAiTranscript?.(this.aiBuffer, true);
        break;
      case 'speech_started': {
        const hadPartial = this.userPartial.length > 0;
        this.userPartial = '';
        this.handleBargeIn();
        if (hadPartial) {
          this.callbacks.onUserTranscript?.(this.buildUserText(false), false);
        }
        this.callbacks.onSpeechStarted?.();
        break;
      }
      case 'speech_stopped':
        this.callbacks.onSpeechStopped?.();
        break;
      case 'response_created':
        this.responseActive = true;
        this.responseId = normalized.responseId;
        this.aiBuffer = '';
        this.setAudioMuted(false);
        this.callbacks.onResponseStarted?.();
        break;
      case 'response_done': {
        const aiText = normalized.aiText.trim() ? normalized.aiText : this.aiBuffer;
        const completedUserText = this.buildUserText(false);
        const userText = completedUserText.trim() ? completedUserText : this.buildUserText(true);
        this.responseActive = false;
        this.responseId = '';
        if (normalized.status === 'failed') {
          this.callbacks.onError?.('AI 语音响应失败');
        }
        this.callbacks.onResponseDone?.(aiText, userText);
        this.aiBuffer = '';
        if (aiText.trim()) {
          this.userCompleted = [];
          this.userPartial = '';
        }
        break;
      }
      case 'error':
        if (normalized.code === 'response_cancel_not_active') {
          break;
        }
        if (/no active response/i.test(normalized.message)) {
          break;
        }
        this.callbacks.onError?.(normalized.message);
        break;
      default:
        break;
    }
  }

  /**
   * 用户开口时立即打断：取消进行中的 response 并本地静音，直到下一次 response.created。
   */
  private handleBargeIn(): void {
    if (this.responseActive) {
      const cancel: Record<string, unknown> = { type: 'response.cancel' };
      if (this.responseId) {
        cancel.response_id = this.responseId;
      }
      this.sendEvent(cancel);
      this.responseActive = false;
    }
    this.setAudioMuted(true);
  }

  private buildUserText(includePartial: boolean): string {
    let text = '';
    for (const segment of this.userCompleted) {
      text = joinTranscript(text, segment);
    }
    if (includePartial && this.userPartial.trim()) {
      text = joinTranscript(text, this.userPartial);
    }
    return text;
  }
}
