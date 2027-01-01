export interface ProviderPreset {
  baseUrl: string;
  /** 候选聊天模型；纯向量预设为空数组 */
  models: string[];
  /** 候选向量模型；纯聊天预设为 null */
  embeddingModel: string | null;
  embeddingDimensions: number | null;
  temperature: number | null;
}

/** 一个 Provider 只承担一种功能：supportsEmbedding 为 true 是向量用途，false 是聊天用途 */
export interface ProviderItem {
  id: string;
  baseUrl: string;
  maskedApiKey: string;
  /** 聊天用途才有值 */
  model: string | null;
  /** 向量用途才有值 */
  embeddingModel: string | null;
  embeddingDimensions: number | null;
  supportsEmbedding: boolean;
  temperature: number | null;
  defaultChatProvider: boolean;
  defaultEmbeddingProvider: boolean;
}

/** 聊天用途只填 model，向量用途只填 embeddingModel，另一个传空串表示清空 */
export interface CreateProviderRequest {
  id: string;
  baseUrl: string;
  apiKey: string;
  model?: string | null;
  embeddingModel?: string | null;
  embeddingDimensions?: number | null;
  supportsEmbedding?: boolean;
  temperature?: number;
}

export interface UpdateProviderRequest {
  baseUrl?: string;
  apiKey?: string;
  model?: string | null;
  embeddingModel?: string | null;
  embeddingDimensions?: number | null;
  supportsEmbedding?: boolean;
  temperature?: number;
}

export interface ProviderTestResult {
  success: boolean;
  message: string;
  model: string | null;
  /** 向量用途测试返回的实际维度 */
  dimensions?: number | null;
}

export interface DefaultProvider {
  defaultProvider: string;
  defaultEmbeddingProvider: string;
  pendingEmbeddingProvider?: string | null;
  embeddingRebuildFailed?: boolean;
}

/** ASR 接入协议：REALTIME_WS=OpenAI Realtime WebSocket；HTTP_TRANSCRIPTION=/audio/transcriptions 兼容 HTTP 端点 */
export type AsrProtocol = 'REALTIME_WS' | 'HTTP_TRANSCRIPTION';

export interface AsrConfig {
  protocol: AsrProtocol;
  url: string;
  model: string;
  maskedApiKey: string;
  language: string;
  format: string;
  sampleRate: number;
  enableTurnDetection: boolean;
  turnDetectionType: string;
  turnDetectionThreshold: number;
  turnDetectionSilenceDurationMs: number;
  vadEnergyThreshold: number;
  vadMinSpeechMs: number;
  vadMaxSegmentMs: number;
}

/** TTS 接入协议：OPENAI=OpenAI /audio/speech 兼容 HTTP 端点；EDGE_TTS=微软 Edge 在线语音合成（免 API Key） */
export type TtsProtocol = 'OPENAI' | 'EDGE_TTS';

export interface TtsConfig {
  protocol: TtsProtocol;
  provider: string;
  model: string;
  maskedApiKey: string;
  voice: string;
  format: string;
  sampleRate: number;
  speed: number;
}

/** Edge 在线 TTS 的音色，shortName 形如 zh-CN-XiaoxiaoNeural */
export interface EdgeVoice {
  shortName: string;
  friendlyName: string;
  gender: string;
  locale: string;
  status: string;
  personalityTags: string[];
}

export interface AsrConfigRequest {
  protocol?: AsrProtocol;
  url?: string;
  model?: string;
  apiKey?: string;
  language?: string;
  format?: string;
  sampleRate?: number;
  enableTurnDetection?: boolean;
  turnDetectionType?: string;
  turnDetectionThreshold?: number;
  turnDetectionSilenceDurationMs?: number;
  vadEnergyThreshold?: number;
  vadMinSpeechMs?: number;
  vadMaxSegmentMs?: number;
}

export interface TtsConfigRequest {
  protocol?: TtsProtocol;
  model?: string;
  apiKey?: string;
  voice?: string;
  speed?: number;
}

export interface RealtimeConfig {
  enabled: boolean;
  baseUrl: string;
  model: string;
  maskedApiKey: string;
  voice: string;
  transcriptionModel: string;
  language: string;
  turnDetectionType: string;
  turnDetectionThreshold: number;
  turnDetectionSilenceDurationMs: number;
}

export interface RealtimeConfigRequest {
  enabled?: boolean;
  baseUrl?: string;
  model?: string;
  apiKey?: string;
  voice?: string;
  transcriptionModel?: string;
  language?: string;
  turnDetectionType?: string;
  turnDetectionThreshold?: number;
  turnDetectionSilenceDurationMs?: number;
}
