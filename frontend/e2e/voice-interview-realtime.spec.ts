import { expect, test } from './single-user';

const SESSION_ID = 77;
const OPENING_AI_TEXT = '请介绍一下你自己。';
const USER_TEXT = '我是后端工程师。';
const FOLLOW_UP_AI_TEXT = '请说说你最近做的一个项目。';

type RealtimeWindow = Window & {
  __realtimeSent?: Record<string, unknown>[];
  __realtimeReceive?: (event: unknown) => void;
  __lastAudio?: { muted: boolean };
};

test.describe('全双工语音面试', () => {
  let createRequest: Record<string, unknown> | undefined;
  let savedMessages: Record<string, unknown>[] = [];
  let endCalled = false;

  test.beforeEach(async ({ page }) => {
    createRequest = undefined;
    savedMessages = [];
    endCalled = false;

    await page.route('https://cdn.jsdelivr.net/**', route => route.abort());

    await page.addInitScript(() => {
      const w = window as unknown as RealtimeWindow;
      w.__realtimeSent = [];

      class FakeDataChannel {
        readyState = 'open';
        onopen: (() => void) | null = null;
        onmessage: ((event: { data: string }) => void) | null = null;
        onclose: (() => void) | null = null;
        onerror: (() => void) | null = null;
        send(payload: string) {
          w.__realtimeSent!.push(JSON.parse(payload) as Record<string, unknown>);
        }
        close() {
          this.readyState = 'closed';
        }
      }

      let channel: FakeDataChannel | null = null;

      class FakePeerConnection {
        ontrack: ((event: { streams: unknown[]; track: unknown }) => void) | null = null;
        onconnectionstatechange: (() => void) | null = null;
        connectionState = 'new';
        createDataChannel() {
          channel = new FakeDataChannel();
          return channel;
        }
        addTrack() {
          return undefined;
        }
        async createOffer() {
          return { sdp: 'offer-sdp' };
        }
        async setLocalDescription() {
          return undefined;
        }
        async setRemoteDescription() {
          w.__realtimeReceive = (event: unknown) => {
            channel?.onmessage?.({ data: JSON.stringify(event) });
          };
          window.setTimeout(() => channel?.onopen?.(), 0);
        }
        close() {
          this.connectionState = 'closed';
        }
      }

      class FakeAudio {
        autoplay = false;
        muted = false;
        srcObject: unknown = null;
        constructor() {
          w.__lastAudio = this;
        }
        setAttribute() {
          return undefined;
        }
        play() {
          return Promise.resolve();
        }
        pause() {
          return undefined;
        }
      }

      (window as unknown as Record<string, unknown>).RTCPeerConnection = FakePeerConnection;
      (window as unknown as Record<string, unknown>).Audio = FakeAudio;
      Object.defineProperty(navigator, 'mediaDevices', {
        configurable: true,
        value: {
          getUserMedia: async () => ({
            getTracks: () => [{ enabled: true, stop: () => undefined }],
          }),
        },
      });
    });

    await page.route('**/api/interview/skills', route => route.fulfill({
      json: {
        code: 200,
        message: 'success',
        data: [{
          id: 'java-backend', name: 'Java 后端', description: '',
          categories: [], isPreset: true, sourceJd: null,
        }],
      },
    }));

    await page.route('**/api/voice-interview/sessions', async route => {
      if (route.request().method() !== 'POST') {
        return route.fallback();
      }
      createRequest = route.request().postDataJSON() as Record<string, unknown>;
      await route.fulfill({
        json: {
          code: 200,
          message: 'success',
          data: {
            sessionId: SESSION_ID,
            roleType: 'java-backend',
            currentPhase: 'TECH',
            status: 'IN_PROGRESS',
            startTime: '2026-08-03T00:00:00Z',
            plannedDuration: 15,
            webSocketUrl: `/ws/voice-interview/${SESSION_ID}`,
            interviewMode: 'FULL_DUPLEX',
          },
        },
      });
    });

    await page.route(`**/api/voice-interview/sessions/${SESSION_ID}/realtime-token`, route => route.fulfill({
      json: {
        code: 200,
        message: 'success',
        data: {
          clientSecret: 'ek_test',
          expiresAt: 1760000000,
          model: 'gpt-realtime',
          voice: 'alloy',
          callsUrl: '/mock-realtime/calls',
        },
      },
    }));

    await page.route(`**/api/voice-interview/sessions/${SESSION_ID}/messages`, async route => {
      if (route.request().method() === 'POST') {
        savedMessages.push(route.request().postDataJSON() as Record<string, unknown>);
      }
      await route.fulfill({
        json: { code: 200, message: 'success', data: {} },
      });
    });

    await page.route(`**/api/voice-interview/sessions/${SESSION_ID}/end`, async route => {
      endCalled = true;
      await route.fulfill({
        json: { code: 200, message: 'success', data: {} },
      });
    });

    await page.route('**/mock-realtime/calls', route => route.fulfill({
      contentType: 'text/plain',
      body: 'answer-sdp',
    }));
  });

  async function receive(page: import('@playwright/test').Page, events: unknown[]) {
    await page.evaluate((payload) => {
      const w = window as unknown as RealtimeWindow;
      for (const event of payload) {
        w.__receiveRealtimeEvent?.(event);
      }
    }, events);
  }

  test('全双工模式建立 WebRTC、实时字幕并落库对话', async ({ page }) => {
    // 通过 addInitScript 暴露的事件接收器，避免 window.__realtimeReceive 被页面重载覆盖
    await page.addInitScript(() => {
      const w = window as unknown as RealtimeWindow & {
        __receiveRealtimeEvent?: (event: unknown) => void;
      };
      w.__receiveRealtimeEvent = (event: unknown) => w.__realtimeReceive?.(event);
    });

    await page.goto(`/voice-interview?skillId=java-backend&duration=15&interviewMode=FULL_DUPLEX`);

    await expect(page.getByTestId('voice-interrupt-button')).toBeEnabled();
    await expect(page.getByText('全双工 · 实时对话')).toBeVisible();
    expect(createRequest?.interviewMode).toBe('FULL_DUPLEX');

    await expect.poll(async () => page.evaluate(() =>
      (window as unknown as RealtimeWindow).__realtimeSent ?? [],
    )).toContainEqual({ type: 'response.create' });

    // 开场问题：AI 增量字幕 -> 完成后落库（无用户文本）
    await receive(page, [
      { type: 'response.created', response: { id: 'resp_open' } },
      { type: 'response.output_audio_transcript.delta', delta: OPENING_AI_TEXT },
      { type: 'response.output_audio_transcript.done', transcript: OPENING_AI_TEXT },
    ]);
    await expect(page.getByTestId('voice-current-ai-text')).toHaveText(OPENING_AI_TEXT);

    await receive(page, [
      { type: 'response.done', response: { id: 'resp_open', status: 'completed' } },
    ]);
    await expect.poll(() => savedMessages.length).toBe(1);
    expect(savedMessages[0]).toEqual({ aiText: OPENING_AI_TEXT });

    // 用户回答 + 追问：用户转写完成后随 AI 回复一起落库
    await receive(page, [
      { type: 'conversation.item.input_audio_transcription.delta', delta: '我是' },
    ]);
    await expect(page.getByTestId('voice-current-user-text')).toHaveText('我是');

    await receive(page, [
      { type: 'conversation.item.input_audio_transcription.completed', transcript: USER_TEXT },
      { type: 'response.created', response: { id: 'resp_follow' } },
      { type: 'response.output_audio_transcript.delta', delta: FOLLOW_UP_AI_TEXT },
      { type: 'response.output_audio_transcript.done', transcript: FOLLOW_UP_AI_TEXT },
      { type: 'response.done', response: { id: 'resp_follow', status: 'completed' } },
    ]);

    await expect.poll(() => savedMessages.length).toBe(2);
    expect(savedMessages[1]).toEqual({ userText: USER_TEXT, aiText: FOLLOW_UP_AI_TEXT });
    await expect(page.getByText(OPENING_AI_TEXT)).toBeVisible();
    await expect(page.getByText(USER_TEXT)).toBeVisible();
    await expect(page.getByText(FOLLOW_UP_AI_TEXT)).toBeVisible();
  });

  test('全双工模式支持手动打断并静音，下一次回答恢复音频', async ({ page }) => {
    await page.goto(`/voice-interview?skillId=java-backend&duration=15&interviewMode=FULL_DUPLEX`);
    await expect(page.getByTestId('voice-interrupt-button')).toBeEnabled();

    const sentBefore = await page.evaluate(() =>
      (window as unknown as RealtimeWindow).__realtimeSent?.length ?? 0,
    );

    await page.evaluate(() => {
      const w = window as unknown as RealtimeWindow;
      w.__realtimeReceive?.({ type: 'response.created', response: { id: 'resp_1' } });
      w.__realtimeReceive?.({ type: 'response.output_audio_transcript.delta', delta: '正在回答中' });
    });
    await expect(page.getByTestId('voice-current-ai-text')).toHaveText('正在回答中');

    await page.getByTestId('voice-interrupt-button').click();
    await expect.poll(async () => page.evaluate((start) => {
      const sent = (window as unknown as RealtimeWindow).__realtimeSent ?? [];
      return sent.slice(start);
    }, sentBefore)).toContainEqual({ type: 'response.cancel', response_id: 'resp_1' });
    expect(await page.evaluate(() => (window as unknown as RealtimeWindow).__lastAudio?.muted)).toBe(true);

    await page.evaluate(() => {
      const w = window as unknown as RealtimeWindow;
      w.__realtimeReceive?.({ type: 'response.created', response: { id: 'resp_2' } });
    });
    expect(await page.evaluate(() => (window as unknown as RealtimeWindow).__lastAudio?.muted)).toBe(false);
  });

  test('全双工模式点击结束后调用结束接口并返回面试记录页', async ({ page }) => {
    await page.goto(`/voice-interview?skillId=java-backend&duration=15&interviewMode=FULL_DUPLEX`);
    await expect(page.getByTestId('voice-end-interview')).toBeEnabled();

    await page.getByTestId('voice-end-interview').click();

    await expect(page).toHaveURL(/\/interviews$/);
    expect(endCalled).toBe(true);
  });
});
