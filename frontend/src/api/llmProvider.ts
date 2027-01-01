import request from './request';
import type {
  ProviderItem,
  ProviderPreset,
  CreateProviderRequest,
  UpdateProviderRequest,
  ProviderTestResult,
  DefaultProvider,
  AsrConfig,
  TtsConfig,
  AsrConfigRequest,
  TtsConfigRequest,
  EdgeVoice,
  RealtimeConfig,
  RealtimeConfigRequest,
} from '../types/llmProvider';

// Provider ID 允许含斜杠（如 BAAI/bge-m3），拼进路径前必须编码
const providerPath = (id: string) => `/api/llm-provider/${encodeURIComponent(id)}`;

export const llmProviderApi = {
  presets: () => request.get<Record<string, ProviderPreset>>('/api/llm-provider/catalog/presets'),

  list: () => request.get<ProviderItem[]>('/api/llm-provider/list'),

  get: (id: string) => request.get<ProviderItem>(providerPath(id)),

  create: (data: CreateProviderRequest) =>
    request.post<void>('/api/llm-provider', data),

  update: (id: string, data: UpdateProviderRequest) =>
    request.put<void>(providerPath(id), data),

  delete: (id: string) =>
    request.delete<void>(providerPath(id)),

  test: (id: string) =>
    request.post<ProviderTestResult>(`${providerPath(id)}/test`),

  reload: () =>
    request.post<void>('/api/llm-provider/reload'),

  getDefaultProvider: () =>
    request.get<DefaultProvider>('/api/llm-provider/default-provider'),

  updateDefaultProvider: (data: DefaultProvider) =>
    request.put<void>('/api/llm-provider/default-provider', data),

  updateDefaultEmbeddingProvider: (data: DefaultProvider) =>
    request.put<void>('/api/llm-provider/default-embedding-provider', data),

  // Voice ASR/TTS Config
  getAsrConfig: () =>
    request.get<AsrConfig>('/api/llm-provider/voice/asr'),

  updateAsrConfig: (data: AsrConfigRequest) =>
    request.put<void>('/api/llm-provider/voice/asr', data),

  getTtsConfig: () =>
    request.get<TtsConfig>('/api/llm-provider/voice/tts'),

  updateTtsConfig: (data: TtsConfigRequest) =>
    request.put<void>('/api/llm-provider/voice/tts', data),

  testAsr: () =>
    request.post<ProviderTestResult>('/api/llm-provider/voice/asr/test'),

  testTts: () =>
    request.post<ProviderTestResult>('/api/llm-provider/voice/tts/test'),

  listEdgeVoices: () =>
    request.get<EdgeVoice[]>('/api/llm-provider/voice/tts/edge-voices'),

  // Voice Realtime (Full Duplex) Config
  getRealtimeConfig: () =>
    request.get<RealtimeConfig>('/api/llm-provider/voice/realtime'),

  updateRealtimeConfig: (data: RealtimeConfigRequest) =>
    request.put<void>('/api/llm-provider/voice/realtime', data),

  testRealtime: () =>
    request.post<ProviderTestResult>('/api/llm-provider/voice/realtime/test'),
};
