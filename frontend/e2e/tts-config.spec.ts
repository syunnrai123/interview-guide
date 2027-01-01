import { expect, test, type Page, type Route } from '@playwright/test';

function success(route: Route, data: unknown) {
  return route.fulfill({ json: { code: 200, message: 'success', data } });
}

const EDGE_VOICES = [
  { shortName: 'zh-CN-XiaoxiaoNeural', friendlyName: 'Xiaoxiao', gender: 'Female', locale: 'zh-CN', status: 'GA',
    personalityTags: ['Warm', 'Lively'] },
  { shortName: 'zh-CN-YunxiNeural', friendlyName: 'Yunxi', gender: 'Male', locale: 'zh-CN', status: 'GA',
    personalityTags: ['Lively'] },
  { shortName: 'en-US-EmmaMultilingualNeural', friendlyName: 'Emma', gender: 'Female', locale: 'en-US', status: 'GA',
    personalityTags: [] },
];

async function mockSettingsApis(page: Page, tts: Record<string, unknown>) {
  // 未单独 mock 的接口一律返回空成功；只拦截以 /api/ 开头的路径，避免误拦 Vite 的 /src/api/*.ts 源码模块
  await page.route(url => url.pathname.startsWith('/api/'), route => success(route, null));
  await page.route('**/api/auth/config', route =>
    success(route, { authEnabled: true, registrationEnabled: false }));
  await page.route('**/api/auth/session', route =>
    success(route, { id: 1, username: 'admin', admin: true }));
  await page.route('**/api/auth/csrf', route =>
    success(route, { headerName: 'X-CSRF-TOKEN', token: 'test-csrf' }));
  await page.route('**/api/llm-provider/list', route => success(route, []));
  await page.route('**/api/llm-provider/catalog/presets', route => success(route, {}));
  await page.route('**/api/llm-provider/default-provider', route => success(route, {
    defaultProvider: null, defaultEmbeddingProvider: null, embeddingRebuildFailed: false }));
  await page.route('**/api/llm-provider/voice/asr', route => success(route, {
    protocol: 'REALTIME_WS', url: 'wss://api.openai.com/v1/realtime', model: 'gpt-4o-transcribe',
    maskedApiKey: 'sk-***', language: 'zh', format: 'pcm16', sampleRate: 16000, enableTurnDetection: true,
    turnDetectionType: 'server_vad', turnDetectionThreshold: 0.5, turnDetectionSilenceDurationMs: 2000,
    vadEnergyThreshold: 0.015, vadMinSpeechMs: 250, vadMaxSegmentMs: 20000 }));
  await page.route('**/api/llm-provider/voice/realtime', route => success(route, {
    enabled: true, baseUrl: 'https://api.openai.com', model: 'gpt-realtime', maskedApiKey: 'sk-***',
    voice: 'alloy', transcriptionModel: 'gpt-4o-transcribe', language: 'zh', turnDetectionType: 'server_vad',
    turnDetectionThreshold: 0.5, turnDetectionPrefixPaddingMs: 300, turnDetectionSilenceDurationMs: 500 }));
  await page.route('**/api/llm-provider/voice/tts', route => {
    if (route.request().method() === 'GET') {
      return success(route, tts);
    }
    Object.assign(tts, route.request().postDataJSON());
    return success(route, null);
  });
}

/** 模态框里的表单控件没有 htmlFor 关联，按标签文本找紧随其后的控件 */
const fieldAfter = (page: Page, label: string) =>
  page.locator('label', { hasText: new RegExp(`^${label}`) }).locator('xpath=following-sibling::*[1]');

const ttsCard = (page: Page) =>
  page.getByText('TTS 语音合成', { exact: true }).locator('xpath=ancestor::*[contains(@class,"min-h-[330px]")][1]');

test('TTS 切到 Edge 在线协议后隐藏密钥与模型，音色来自在线列表，可保存并测试', async ({ page }) => {
  const tts: Record<string, unknown> = {
    protocol: 'OPENAI', provider: 'openai', model: 'gpt-4o-mini-tts', maskedApiKey: 'sk-***key',
    voice: 'alloy', format: 'pcm', sampleRate: 24000, speed: 1,
  };
  await mockSettingsApis(page, tts);
  await page.route('**/api/llm-provider/voice/tts/edge-voices', route => success(route, EDGE_VOICES));
  await page.route('**/api/llm-provider/voice/tts/test', route =>
    success(route, { success: true, message: 'Edge TTS 合成成功，音色: zh-CN-YunxiNeural', model: 'zh-CN-YunxiNeural' }));

  await page.goto('/settings');
  await expect(page.getByText('OpenAI 兼容端点', { exact: true })).toBeVisible();
  await expect(page.getByText('gpt-4o-mini-tts', { exact: true })).toBeVisible();

  await ttsCard(page).getByRole('button', { name: '编辑' }).click();
  await expect(page.getByRole('heading', { name: '编辑 TTS 语音合成' })).toBeVisible();
  await expect(fieldAfter(page, 'Model')).toBeVisible();
  await expect(fieldAfter(page, 'API Key')).toBeVisible();

  await fieldAfter(page, '接入协议').selectOption('EDGE_TTS');
  await expect(fieldAfter(page, 'Model')).toHaveCount(0);
  await expect(fieldAfter(page, 'API Key')).toHaveCount(0);
  // 音色 alloy 不是 Edge 音色，切协议后回退为默认中文音色，语言筛选随之显示为中文
  await expect(fieldAfter(page, '音色语言')).toHaveValue('zh');
  const voice = fieldAfter(page, 'Voice');
  await expect(voice).toHaveValue('zh-CN-XiaoxiaoNeural');
  await expect(voice.locator('option', { hasText: 'Xiaoxiao · 女声' })).toHaveCount(1);
  await expect(voice.locator('option', { hasText: 'Yunxi · 男声' })).toHaveCount(1);
  // 默认只列中文音色
  await expect(voice.locator('option', { hasText: 'Emma' })).toHaveCount(0);
  await expect(page.getByText('zh-CN-XiaoxiaoNeural · Warm / Lively')).toBeVisible();

  await voice.selectOption('zh-CN-YunxiNeural');
  const save = page.waitForRequest(request =>
    request.method() === 'PUT' && request.url().endsWith('/api/llm-provider/voice/tts'));
  await page.getByRole('button', { name: '保存', exact: true }).click();
  const body = (await save).postDataJSON();
  expect(body).toMatchObject({ protocol: 'EDGE_TTS', voice: 'zh-CN-YunxiNeural' });
  expect(body).not.toHaveProperty('apiKey');

  await expect(page.getByText('Edge 在线合成（免密钥）', { exact: true })).toBeVisible();
  await expect(page.getByText('无需密钥', { exact: true })).toBeVisible();
  await expect(page.getByText('gpt-4o-mini-tts', { exact: true })).toHaveCount(0);

  const probe = page.waitForRequest(request =>
    request.method() === 'POST' && request.url().endsWith('/api/llm-provider/voice/tts/test'));
  await ttsCard(page).getByRole('button', { name: '测试' }).click();
  await probe;
  await expect(page.getByText('Edge TTS 合成成功，音色: zh-CN-YunxiNeural')).toBeVisible();
});

test('音色列表不可用时仍可手输音色并保存 Edge 协议', async ({ page }) => {
  const tts: Record<string, unknown> = {
    protocol: 'OPENAI', provider: 'openai', model: 'gpt-4o-mini-tts', maskedApiKey: 'sk-***key',
    voice: 'alloy', format: 'pcm', sampleRate: 24000, speed: 1,
  };
  await mockSettingsApis(page, tts);
  await page.route('**/api/llm-provider/voice/tts/edge-voices', route =>
    route.fulfill({ json: { code: 500, message: '获取 Edge TTS 音色列表失败，请稍后重试' } }));

  await page.goto('/settings');
  await ttsCard(page).getByRole('button', { name: '编辑' }).click();
  await fieldAfter(page, '接入协议').selectOption('EDGE_TTS');

  const voice = fieldAfter(page, 'Voice');
  await expect(voice).toHaveAttribute('placeholder', 'zh-CN-XiaoxiaoNeural');
  await expect(page.getByText('音色列表暂不可用，可直接手输音色名')).toBeVisible();
  await voice.fill('zh-CN-YunyangNeural');

  const save = page.waitForRequest(request => request.method() === 'PUT');
  await page.getByRole('button', { name: '保存', exact: true }).click();
  expect((await save).postDataJSON()).toMatchObject({ protocol: 'EDGE_TTS', voice: 'zh-CN-YunyangNeural' });
});
