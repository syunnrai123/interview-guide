import assert from 'node:assert/strict';
import test from 'node:test';
import {
  extractResponseTranscript,
  extractServerEvent,
  joinTranscript,
  normalizeServerEvent,
  RealtimeVoiceClient,
} from './realtimeVoiceClient.ts';
import type { RealtimeTokenResponse } from '../api/voiceInterview.ts';

test('extractServerEvent 解析合法 JSON 并过滤非法数据', () => {
  assert.equal(extractServerEvent('not-json'), null);
  assert.equal(extractServerEvent('null'), null);
  assert.equal(extractServerEvent('{"type":""}'), null);
  assert.deepEqual(extractServerEvent('{"type":"session.created"}'), { type: 'session.created' });
});

test('normalizeServerEvent 兼容 GA 与 beta 事件名', () => {
  assert.deepEqual(
    normalizeServerEvent({ type: 'conversation.item.input_audio_transcription.delta', delta: '你好' }),
    { kind: 'user_delta', text: '你好' });
  assert.deepEqual(
    normalizeServerEvent({ type: 'conversation.item.input_audio_transcription.completed', transcript: '你好面试官' }),
    { kind: 'user_done', text: '你好面试官' });
  assert.deepEqual(
    normalizeServerEvent({ type: 'response.output_audio_transcript.delta', delta: '请' }),
    { kind: 'ai_delta', text: '请' });
  assert.deepEqual(
    normalizeServerEvent({ type: 'response.audio_transcript.delta', delta: '讲' }),
    { kind: 'ai_delta', text: '讲' });
  assert.deepEqual(
    normalizeServerEvent({ type: 'response.output_audio_transcript.done', transcript: '请讲。' }),
    { kind: 'ai_done', text: '请讲。' });
  assert.deepEqual(
    normalizeServerEvent({ type: 'response.audio_transcript.done', transcript: '旧格式。' }),
    { kind: 'ai_done', text: '旧格式。' });
  assert.deepEqual(
    normalizeServerEvent({ type: 'input_audio_buffer.speech_started' }),
    { kind: 'speech_started' });
  assert.deepEqual(
    normalizeServerEvent({ type: 'response.created', response: { id: 'resp_1' } }),
    { kind: 'response_created', responseId: 'resp_1' });
  assert.deepEqual(
    normalizeServerEvent({ type: 'error', error: { code: 'invalid_value', message: '参数错误' } }),
    { kind: 'error', code: 'invalid_value', message: '参数错误' });
  assert.deepEqual(
    normalizeServerEvent({ type: 'conversation.item.input_audio_transcription.failed' }),
    { kind: 'error', code: 'transcription_failed', message: '用户语音转写失败' });
  assert.deepEqual(normalizeServerEvent({ type: 'session.updated' }), { kind: 'ignore' });
});

test('extractResponseTranscript 从 response.output 中提取兜底转写', () => {
  assert.equal(extractResponseTranscript({
    output: [
      { content: [{ transcript: '第一句。' }] },
      { content: [{ text: '第二句。' }] },
    ],
  }), '第一句。第二句。');
  assert.equal(extractResponseTranscript(null), '');
  assert.equal(extractResponseTranscript({ output: 'bad' }), '');
});

test('joinTranscript 中文直连、英文边界补空格、保留句末标点', () => {
  assert.equal(joinTranscript('', '你好'), '你好');
  assert.equal(joinTranscript('你好', '我是面试官'), '你好我是面试官');
  assert.equal(joinTranscript('你好。', '我是面试官'), '你好。我是面试官');
  assert.equal(joinTranscript('hello', 'world'), 'hello world');
  assert.equal(joinTranscript('hello', ''), 'hello');
});

test('RealtimeVoiceClient 建立 WebRTC、处理字幕与打断', async () => {
  const sent: string[] = [];
  const events: string[] = [];
  const audioElement = {
    muted: false,
    paused: false,
    srcObject: null as unknown,
    autoplay: false,
    setAttribute: () => undefined,
    play: () => Promise.resolve(),
    pause: () => { audioElement.paused = true; },
  };
  const tracks = [{ enabled: true, stopped: false, stop() { this.stopped = true; } }];
  const fakeStream = { getTracks: () => tracks };

  let dataChannelFake: {
    readyState: string;
    onopen: (() => void) | null;
    onmessage: ((event: { data: string }) => void) | null;
    onclose: (() => void) | null;
    onerror: (() => void) | null;
    closed: boolean;
    send: (payload: string) => void;
    close: () => void;
  };
  const addedTracks: unknown[] = [];
  let pcClosed = false;
  let fetchedUrl = '';
  let fetchedInit: RequestInit | undefined;

  class FakeDataChannel {
    readyState = 'open';
    onopen: (() => void) | null = null;
    onmessage: ((event: { data: string }) => void) | null = null;
    onclose: (() => void) | null = null;
    onerror: (() => void) | null = null;
    closed = false;
    send(payload: string) { sent.push(payload); }
    close() { this.closed = true; }
  }

  class FakePeerConnection {
    ontrack: ((event: { streams: unknown[]; track: unknown }) => void) | null = null;
    onconnectionstatechange: (() => void) | null = null;
    connectionState = 'new';
    createDataChannel() {
      dataChannelFake = new FakeDataChannel() as unknown as typeof dataChannelFake;
      return dataChannelFake as unknown as RTCDataChannel;
    }
    addTrack(track: unknown) { addedTracks.push(track); }
    async createOffer() { return { sdp: 'offer-sdp' }; }
    async setLocalDescription() { return undefined; }
    async setRemoteDescription(desc: { sdp: string }) {
      this.remoteSdp = desc.sdp;
    }
    remoteSdp = '';
    close() { pcClosed = true; }
  }

  const originalFetch = globalThis.fetch;
  const originalRTCPeerConnection = (globalThis as Record<string, unknown>).RTCPeerConnection;
  const originalAudio = (globalThis as Record<string, unknown>).Audio;
  const originalNavigator = Object.getOwnPropertyDescriptor(globalThis, 'navigator');

  (globalThis as Record<string, unknown>).RTCPeerConnection = FakePeerConnection;
  (globalThis as Record<string, unknown>).Audio = function FakeAudio() { return audioElement; };
  globalThis.fetch = (async (url: string, init?: RequestInit) => {
    fetchedUrl = url;
    fetchedInit = init;
    return {
      ok: true,
      status: 200,
      text: async () => 'answer-sdp',
    } as Response;
  }) as typeof fetch;
  Object.defineProperty(globalThis, 'navigator', {
    configurable: true,
    value: { mediaDevices: { getUserMedia: async () => fakeStream } },
  });

  try {
    const token: RealtimeTokenResponse = {
      clientSecret: 'ek_test',
      callsUrl: 'https://api.example.com/v1/realtime/calls',
    };
    const client = new RealtimeVoiceClient(token, {
      onConnected: () => events.push('connected'),
      onSpeechStarted: () => events.push('speech_started'),
      onResponseStarted: () => events.push('response_started'),
      onAiTranscript: (text, isFinal) => events.push(`ai:${isFinal}:${text}`),
      onUserTranscript: (text, isFinal) => events.push(`user:${isFinal}:${text}`),
      onResponseDone: (aiText, userText) => events.push(`done:${aiText}|${userText}`),
    });

    await client.connect();

    assert.equal(fetchedUrl, 'https://api.example.com/v1/realtime/calls');
    assert.equal(fetchedInit?.method, 'POST');
    assert.equal((fetchedInit?.headers as Record<string, string>).Authorization, 'Bearer ek_test');
    assert.equal((fetchedInit?.headers as Record<string, string>)['Content-Type'], 'application/sdp');
    assert.equal(fetchedInit?.body, 'offer-sdp');
    assert.equal(addedTracks.length, 1);

    dataChannelFake!.onopen?.();
    assert.deepEqual(events, ['connected']);
    assert.equal(client.startInterview(), true);
    assert.equal(client.startInterview(), false);
    assert.deepEqual(sent, [JSON.stringify({ type: 'response.create' })]);

    // AI 开始回复，增量字幕 + 完成字幕
    dataChannelFake!.onmessage?.({ data: JSON.stringify({ type: 'response.created', response: { id: 'resp_1' } }) });
    dataChannelFake!.onmessage?.({ data: JSON.stringify({ type: 'response.output_audio_transcript.delta', delta: '请介绍' }) });
    dataChannelFake!.onmessage?.({ data: JSON.stringify({ type: 'response.output_audio_transcript.done', transcript: '请介绍一下你自己。' }) });
    assert.equal(audioElement.muted, false);
    assert.ok(events.includes('ai:false:请介绍'));
    assert.ok(events.includes('ai:true:请介绍一下你自己。'));

    // 用户开口打断：发送 response.cancel 并立即静音
    sent.length = 0;
    dataChannelFake!.onmessage?.({ data: JSON.stringify({ type: 'input_audio_buffer.speech_started' }) });
    assert.ok(events.includes('speech_started'));
    assert.equal(audioElement.muted, true);
    assert.deepEqual(sent, [JSON.stringify({ type: 'response.cancel', response_id: 'resp_1' })]);

    // 用户转写完成后响应完成：提交本轮（无新 response.created，AI 文本取 response.done 的 output）
    dataChannelFake!.onmessage?.({ data: JSON.stringify({ type: 'conversation.item.input_audio_transcription.delta', delta: '我是' }) });
    dataChannelFake!.onmessage?.({ data: JSON.stringify({ type: 'conversation.item.input_audio_transcription.completed', transcript: '我是后端工程师' }) });
    dataChannelFake!.onmessage?.({
      data: JSON.stringify({
        type: 'response.done',
        response: { id: 'resp_1', status: 'cancelled', output: [{ content: [{ transcript: '请介绍一下你自己。' }] }] },
      }),
    });
    assert.ok(events.includes('done:请介绍一下你自己。|我是后端工程师'));
    assert.ok(events.includes('user:false:我是'));
    assert.ok(events.includes('user:true:我是后端工程师'));

    // 下一轮 response.created 恢复播放
    dataChannelFake!.onmessage?.({ data: JSON.stringify({ type: 'response.created', response: { id: 'resp_2' } }) });
    assert.equal(audioElement.muted, false);

    // 手动打断
    sent.length = 0;
    client.interrupt();
    assert.equal(audioElement.muted, true);
    assert.deepEqual(sent, [JSON.stringify({ type: 'response.cancel', response_id: 'resp_2' })]);

    client.close();
    assert.equal(dataChannelFake!.closed, true);
    assert.equal(pcClosed, true);
    assert.equal(tracks[0].stopped, true);
    assert.equal(audioElement.paused, true);
  } finally {
    globalThis.fetch = originalFetch;
    if (originalRTCPeerConnection === undefined) {
      delete (globalThis as Record<string, unknown>).RTCPeerConnection;
    } else {
      (globalThis as Record<string, unknown>).RTCPeerConnection = originalRTCPeerConnection;
    }
    if (originalAudio === undefined) {
      delete (globalThis as Record<string, unknown>).Audio;
    } else {
      (globalThis as Record<string, unknown>).Audio = originalAudio;
    }
    if (originalNavigator) {
      Object.defineProperty(globalThis, 'navigator', originalNavigator);
    }
  }
});
