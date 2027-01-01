import { useState, useEffect, useCallback, useMemo } from 'react';
import type { ReactNode } from 'react';
import { motion, AnimatePresence } from 'framer-motion';
import {
  Settings, Plus, Trash2, Plug, CheckCircle, XCircle,
  Loader2, Eye, EyeOff, RefreshCw, Server, Edit2, Mic, Volume2, ChevronDown, Database, Users,
  MessageSquare, Radio,
} from 'lucide-react';
import { llmProviderApi } from '../api/llmProvider';
import AccountSettingsPanel from '../components/AccountSettingsPanel';
import ConfirmDialog from '../components/ConfirmDialog';
import type { UserSession } from '../types/auth';
import type {
  DefaultProvider, ProviderPreset, ProviderItem, UpdateProviderRequest,
  ProviderTestResult, AsrConfig, TtsConfig, AsrConfigRequest, TtsConfigRequest, AsrProtocol,
  RealtimeConfig, RealtimeConfigRequest, EdgeVoice, TtsProtocol,
} from '../types/llmProvider';

type ConfigRowProps = {
  label: string;
  value: ReactNode;
  title?: string;
  monospace?: boolean;
  emphasis?: boolean;
};

const INPUT_CLASS = `w-full rounded-xl border border-slate-200 bg-white px-4 py-2.5 text-sm text-slate-900
  transition-shadow focus:border-primary-400 focus:outline-none focus:ring-2 focus:ring-primary-500/50
  dark:border-slate-600 dark:bg-slate-700 dark:text-white`;

const TTS_PROTOCOL_LABELS: Record<TtsProtocol, string> = {
  OPENAI: 'OpenAI 兼容端点',
  EDGE_TTS: 'Edge 在线合成（免密钥）',
};

// 切到 Edge 协议但音色仍是 OpenAI 音色名（如 alloy）时使用的默认中文音色；判定规则与后端一致
const DEFAULT_EDGE_VOICE = 'zh-CN-XiaoxiaoNeural';
const EDGE_VOICE_PATTERN = /^[a-z]{2,}(-[A-Z][a-z]{3})?-[A-Z]{2,}-.+Neural$/;

function genderLabel(gender: string) {
  return gender === 'Female' ? '女声' : gender === 'Male' ? '男声' : gender;
}

/** 语言代码转中文名（zh → 中文），运行环境不支持时回退为代码本身 */
function languageDisplayName(language: string) {
  try {
    return new Intl.DisplayNames(['zh-CN'], { type: 'language' }).of(language) ?? language;
  } catch {
    return language;
  }
}

type StatusBadgeProps = {
  icon: ReactNode;
  children: ReactNode;
};

const CARD_CLASS = `flex h-full min-h-[330px] flex-col rounded-xl border border-slate-200
  bg-white p-5 shadow-sm transition-shadow hover:shadow-md dark:border-slate-700
  dark:bg-slate-800`;

const ICON_WRAP_CLASS = `flex h-9 w-9 flex-shrink-0 items-center justify-center rounded-lg
  bg-primary-50 text-primary-600 dark:bg-primary-900/30 dark:text-primary-300`;

const DETAILS_CLASS = `mb-4 flex-1 space-y-1 rounded-lg border border-slate-100 bg-slate-50/70
  p-3 dark:border-slate-700/80 dark:bg-slate-900/30`;

const ACTION_BAR_CLASS = `mt-auto flex min-h-12 flex-wrap items-center gap-2 border-t
  border-slate-100 pt-3 dark:border-slate-700`;

const ACTION_BUTTON_CLASS = `inline-flex h-8 items-center gap-1.5 rounded-lg px-3 text-xs
  font-medium transition-colors disabled:cursor-not-allowed disabled:opacity-50`;

// 一个 Provider 只承担一种功能：聊天或向量
type ProviderPurpose = 'chat' | 'embedding';

// 提交时 baseUrl 与两个模型字段总是携带（空串表示清空），维度与温度按需携带
type ProviderPayload = Required<Pick<UpdateProviderRequest, 'baseUrl' | 'supportsEmbedding' | 'model' | 'embeddingModel'>>
  & Pick<UpdateProviderRequest, 'embeddingDimensions' | 'temperature'>;

const PURPOSE_OPTIONS: { value: ProviderPurpose; label: string; description: string }[] = [
  { value: 'chat', label: '聊天', description: '文本生成 / 对话' },
  { value: 'embedding', label: '向量', description: '知识库向量化' },
];

function StatusBadge({ icon, children }: StatusBadgeProps) {
  return (
    <span className="inline-flex h-6 items-center gap-1.5 rounded-full bg-primary-50 px-2.5 text-xs font-semibold text-primary-700 dark:bg-primary-900/30 dark:text-primary-300">
      {icon}
      {children}
    </span>
  );
}

function ConfigRow({ label, value, title, monospace = false, emphasis = false }: ConfigRowProps) {
  return (
    <div
      className={`grid grid-cols-[108px_minmax(0,1fr)] items-start gap-3 rounded-md px-2 py-2 text-xs ${
        emphasis ? 'bg-white shadow-sm ring-1 ring-slate-100 dark:bg-slate-800/80 dark:ring-slate-700' : ''
      }`}
    >
      <dt className="whitespace-nowrap text-slate-500 dark:text-slate-400">{label}</dt>
      <dd
        className={`min-w-0 truncate text-right font-medium text-slate-700 dark:text-slate-200 ${
          monospace ? 'font-mono' : ''
        }`}
        title={title}
      >
        {value}
      </dd>
    </div>
  );
}

interface SettingsPageProps {
  authEnabled?: boolean;
  session?: UserSession | null;
}

export default function SettingsPage({ authEnabled = false, session = null }: SettingsPageProps) {
  const isOrdinaryUser = authEnabled && session !== null && !session.admin;
  // 管理员维护全局 LLM 配置；普通用户只读查看，账号信息管理对所有人开放
  const canEditSettings = !isOrdinaryUser;
  const showAccountTab = authEnabled;
  const [activeTab, setActiveTab] = useState<'providers' | 'accounts'>(
    isOrdinaryUser ? 'accounts' : 'providers');
  const [presets, setPresets] = useState<Map<string, ProviderPreset>>(() => new Map());
  const [providers, setProviders] = useState<ProviderItem[]>([]);
  const [defaultProviderId, setDefaultProviderId] = useState('');
  const [embeddingStatus, setEmbeddingStatus] = useState<DefaultProvider | null>(null);
  const defaultEmbeddingProviderId = embeddingStatus?.defaultEmbeddingProvider ?? '';
  const rebuilding = !!embeddingStatus?.pendingEmbeddingProvider && !embeddingStatus.embeddingRebuildFailed;
  const [loading, setLoading] = useState(true);

  // Modal state
  const [showModal, setShowModal] = useState(false);
  const [editingProvider, setEditingProvider] = useState<ProviderItem | null>(null);
  const [saving, setSaving] = useState(false);

  // Form fields
  const [formId, setFormId] = useState('');
  const [formBaseUrl, setFormBaseUrl] = useState('');
  const [formApiKey, setFormApiKey] = useState('');
  // 用途决定 formModel 是聊天模型还是向量模型，一条配置只有一个模型
  const [formPurpose, setFormPurpose] = useState<ProviderPurpose>('chat');
  const [formModel, setFormModel] = useState('');
  const [formEmbeddingDimensions, setFormEmbeddingDimensions] = useState('1024');
  const [formTemperature, setFormTemperature] = useState('');
  const [showApiKey, setShowApiKey] = useState(false);
  const [showModelDropdown, setShowModelDropdown] = useState(false);

  // 当前表单 Provider ID 匹配的预设
  const currentPreset = presets.get(formId.toLowerCase());
  const presetCandidates = formPurpose === 'embedding'
    ? (currentPreset?.embeddingModel ? [currentPreset.embeddingModel] : [])
    : (currentPreset?.models ?? []);

  // Test state
  const [testingId, setTestingId] = useState<string | null>(null);
  const [testResults, setTestResults] = useState<Record<string, ProviderTestResult>>({});

  // Delete confirmation
  const [deleteConfirmId, setDeleteConfirmId] = useState<string | null>(null);
  const [deleting, setDeleting] = useState(false);
  const [pendingDefaultProviderId, setPendingDefaultProviderId] = useState<string | null>(null);
  const [pendingDefaultEmbeddingProviderId, setPendingDefaultEmbeddingProviderId] = useState<string | null>(null);
  const [settingDefault, setSettingDefault] = useState(false);
  const [settingEmbeddingDefault, setSettingEmbeddingDefault] = useState(false);

  const pendingEmbeddingProvider = useMemo(
    () => providers.find(provider => provider.id === pendingDefaultEmbeddingProviderId) ?? null,
    [pendingDefaultEmbeddingProviderId, providers],
  );

  // Voice config state
  const [asrConfig, setAsrConfig] = useState<AsrConfig | null>(null);
  const [ttsConfig, setTtsConfig] = useState<TtsConfig | null>(null);
  const [realtimeConfig, setRealtimeConfig] = useState<RealtimeConfig | null>(null);
  const [showVoiceModal, setShowVoiceModal] = useState<'asr' | 'tts' | 'realtime' | null>(null);
  const [testingAsr, setTestingAsr] = useState(false);
  const [asrTestResult, setAsrTestResult] = useState<ProviderTestResult | null>(null);
  const [testingTts, setTestingTts] = useState(false);
  const [ttsTestResult, setTtsTestResult] = useState<ProviderTestResult | null>(null);
  const [edgeVoices, setEdgeVoices] = useState<EdgeVoice[] | null>(null);
  const [edgeVoicesLoading, setEdgeVoicesLoading] = useState(false);
  // 为 null 时音色语言跟随当前表单音色；用户手动切换语言后才固定
  const [edgeVoiceLanguageOverride, setEdgeVoiceLanguageOverride] = useState<string | null>(null);
  const [testingRealtime, setTestingRealtime] = useState(false);
  const [realtimeTestResult, setRealtimeTestResult] = useState<ProviderTestResult | null>(null);
  const [voiceSaving, setVoiceSaving] = useState(false);

  // ASR/TTS/Realtime form fields
  const [asrForm, setAsrForm] = useState<AsrConfigRequest>({});
  const [ttsForm, setTtsForm] = useState<TtsConfigRequest>({});
  const [realtimeForm, setRealtimeForm] = useState<RealtimeConfigRequest>({});

  // Toast notification
  const [toast, setToast] = useState<{ message: string; type: 'success' | 'error' } | null>(null);

  const showToast = useCallback((message: string, type: 'success' | 'error' = 'success') => {
    setToast({ message, type });
    setTimeout(() => setToast(null), 3000);
  }, []);

  const isGlobalDefaultProvider = useCallback((providerId: string) => (
    defaultProviderId === providerId
  ), [defaultProviderId]);

  const isDefaultEmbeddingProvider = useCallback((providerId: string) => (
    defaultEmbeddingProviderId === providerId
  ), [defaultEmbeddingProviderId]);

  const loadData = useCallback(async () => {
    try {
      const [providerList, defaultProvider, asr, tts, realtime, providerPresets] = await Promise.all([
        llmProviderApi.list(),
        llmProviderApi.getDefaultProvider(),
        llmProviderApi.getAsrConfig(),
        llmProviderApi.getTtsConfig(),
        llmProviderApi.getRealtimeConfig(),
        llmProviderApi.presets().catch(err => {
          console.warn('模型预设加载失败，可手动填写模型配置', err);
          return null;
        }),
      ]);
      if (providerPresets) setPresets(new Map(Object.entries(providerPresets)));
      setProviders(providerList);
      setDefaultProviderId(defaultProvider.defaultProvider);
      setEmbeddingStatus(defaultProvider);
      setAsrConfig(asr);
      setTtsConfig(tts);
      setRealtimeConfig(realtime);
    } catch (err) {
      console.error('Failed to load settings:', err);
      showToast('加载数据失败', 'error');
    } finally {
      setLoading(false);
    }
  }, [showToast]);

  useEffect(() => {
    // 普通用户也读取模型配置做只读展示；未登录的单人模式同样可维护
    loadData();
  }, [loadData]);

  useEffect(() => {
    if (!rebuilding) return;
    let active = true;
    const timer = window.setInterval(async () => {
      try {
        const status = await llmProviderApi.getDefaultProvider();
        if (active) setEmbeddingStatus(status);
      } catch (error) {
        console.warn('读取向量重建状态失败', error);
      }
    }, 5000);
    return () => { active = false; window.clearInterval(timer); };
  }, [rebuilding]);

  // --- Modal helpers ---
  // 使用部署提供的预设填充连接参数；预设只有向量候选时直接切到向量用途，否则默认聊天用途
  const applyPreset = (preset: ProviderPreset | undefined) => {
    if (!preset) return;
    setFormBaseUrl(preset.baseUrl);
    setFormTemperature(preset.temperature?.toString() ?? '');
    if (preset.embeddingModel && preset.models.length === 0) {
      setFormPurpose('embedding');
      setFormModel(preset.embeddingModel);
      setFormEmbeddingDimensions(String(preset.embeddingDimensions ?? 1024));
    } else {
      setFormPurpose('chat');
      setFormModel(preset.models[0] ?? '');
    }
  };

  const handlePurposeChange = (purpose: ProviderPurpose) => {
    setFormPurpose(purpose);
    setShowModelDropdown(false);
    if (!currentPreset) return;
    const candidate = purpose === 'embedding' ? currentPreset.embeddingModel : currentPreset.models[0];
    setFormModel(candidate ?? '');
    if (purpose === 'embedding') {
      setFormEmbeddingDimensions(String(currentPreset.embeddingDimensions ?? 1024));
    }
  };

  const openCreateModal = () => {
    setEditingProvider(null);
    setFormId('');
    setFormBaseUrl('');
    setFormApiKey('');
    setFormPurpose('chat');
    setFormModel('');
    setFormTemperature('');
    setFormEmbeddingDimensions('1024');
    setShowApiKey(false);
    setShowModelDropdown(false);
    setShowModal(true);
  };

  const openEditModal = (provider: ProviderItem) => {
    setEditingProvider(provider);
    setFormId(provider.id);
    setFormBaseUrl(provider.baseUrl);
    setFormApiKey('');
    const purpose: ProviderPurpose = provider.supportsEmbedding ? 'embedding' : 'chat';
    setFormPurpose(purpose);
    setFormModel((purpose === 'embedding' ? provider.embeddingModel : provider.model) ?? '');
    setFormEmbeddingDimensions(provider.embeddingDimensions != null ? String(provider.embeddingDimensions) : '1024');
    setFormTemperature(provider.temperature != null ? String(provider.temperature) : '');
    setShowApiKey(false);
    setShowModelDropdown(false);
    setShowModal(true);
  };

  const closeModal = () => {
    setShowModal(false);
    setEditingProvider(null);
  };

  // --- CRUD handlers ---
  const embeddingDimensionsValid = () => {
    const value = parseInt(formEmbeddingDimensions.trim(), 10);
    return Number.isFinite(value) && value > 0;
  };

  // 聊天用途只提交 model，向量用途只提交 embeddingModel；另一个传空串，后端据此清空
  const buildPayload = (): ProviderPayload => {
    const isEmbedding = formPurpose === 'embedding';
    const payload: ProviderPayload = {
      baseUrl: formBaseUrl.trim(),
      supportsEmbedding: isEmbedding,
      model: isEmbedding ? '' : formModel.trim(),
      embeddingModel: isEmbedding ? formModel.trim() : '',
    };
    if (isEmbedding) {
      payload.embeddingDimensions = parseInt(formEmbeddingDimensions.trim(), 10);
    }
    const temperature = parseFloat(formTemperature.trim());
    if (!isNaN(temperature)) payload.temperature = temperature;
    return payload;
  };

  const handleCreate = async () => {
    if (!formId.trim() || !formBaseUrl.trim() || !formApiKey.trim() || !formModel.trim()) {
      showToast('请填写必填字段', 'error');
      return;
    }
    if (formPurpose === 'embedding' && !embeddingDimensionsValid()) {
      showToast('向量维度必须为正整数，当前 pgvector 表为 1024 维', 'error');
      return;
    }
    setSaving(true);
    try {
      await llmProviderApi.create({ id: formId.trim(), apiKey: formApiKey.trim(), ...buildPayload() });
      showToast('Provider 创建成功');
      closeModal();
      await loadData();
    } catch (err) {
      console.error('Failed to create provider:', err);
      showToast(err instanceof Error ? err.message : '创建失败', 'error');
    } finally {
      setSaving(false);
    }
  };

  const handleUpdate = async () => {
    if (!editingProvider) return;
    if (!formBaseUrl.trim() || !formModel.trim()) {
      showToast('请填写必填字段', 'error');
      return;
    }
    if (formPurpose === 'embedding' && !embeddingDimensionsValid()) {
      showToast('向量维度必须为正整数，当前 pgvector 表为 1024 维', 'error');
      return;
    }
    setSaving(true);
    try {
      const payload = buildPayload();
      const apiKey = formApiKey.trim();
      // 编辑时留空表示不修改 API Key
      await llmProviderApi.update(editingProvider.id, apiKey ? { ...payload, apiKey } : payload);
      showToast('Provider 更新成功');
      closeModal();
      await loadData();
    } catch (err) {
      console.error('Failed to update provider:', err);
      showToast(err instanceof Error ? err.message : '更新失败', 'error');
    } finally {
      setSaving(false);
    }
  };

  const handleDelete = async () => {
    if (!deleteConfirmId) return;
    setDeleting(true);
    try {
      await llmProviderApi.delete(deleteConfirmId);
      showToast('Provider 已删除');
      setDeleteConfirmId(null);
      await loadData();
    } catch (err) {
      console.error('Failed to delete provider:', err);
      showToast(err instanceof Error ? err.message : '删除失败', 'error');
    } finally {
      setDeleting(false);
    }
  };

  const handleTest = async (id: string) => {
    setTestingId(id);
    setTestResults(prev => {
      const next = { ...prev };
      delete next[id];
      return next;
    });
    try {
      const result = await llmProviderApi.test(id);
      setTestResults(prev => ({ ...prev, [id]: result }));
    } catch (err) {
      console.error('Test failed:', err);
      setTestResults(prev => ({
        ...prev,
        [id]: {
          success: false,
          message: err instanceof Error ? err.message : '连接测试失败',
          model: '',
        },
      }));
    } finally {
      setTestingId(null);
    }
  };

  const handleSetDefault = async (providerId: string) => {
    setPendingDefaultProviderId(providerId);
  };

  const handleConfirmSetDefault = async () => {
    if (!pendingDefaultProviderId) {
      return;
    }
    setSettingDefault(true);
    try {
      await llmProviderApi.updateDefaultProvider({
        defaultProvider: pendingDefaultProviderId,
        defaultEmbeddingProvider: defaultEmbeddingProviderId,
      });
      showToast(`已将 "${pendingDefaultProviderId}" 设为默认聊天服务`);
      setPendingDefaultProviderId(null);
      await loadData();
    } catch (err) {
      console.error('Failed to set default:', err);
      showToast(err instanceof Error ? err.message : '设置默认 Provider 失败', 'error');
    } finally {
      setSettingDefault(false);
    }
  };

  const handleSetEmbeddingDefault = async (provider: ProviderItem) => {
    if (!provider.supportsEmbedding || !provider.embeddingModel) {
      showToast('该 Provider 不支持 Embedding，不能作为知识库向量服务', 'error');
      return;
    }
    setPendingDefaultEmbeddingProviderId(provider.id);
  };

  const handleConfirmSetEmbeddingDefault = async () => {
    if (!pendingDefaultEmbeddingProviderId) {
      return;
    }
    setSettingEmbeddingDefault(true);
    try {
      await llmProviderApi.updateDefaultEmbeddingProvider({
        defaultProvider: defaultProviderId,
        defaultEmbeddingProvider: pendingDefaultEmbeddingProviderId,
      });
      showToast(`已提交 "${pendingDefaultEmbeddingProviderId}" 的索引切换请求`);
      setPendingDefaultEmbeddingProviderId(null);
      await loadData();
    } catch (err) {
      console.error('Failed to set embedding default:', err);
      showToast(err instanceof Error ? err.message : '设置默认向量 Provider 失败', 'error');
    } finally {
      setSettingEmbeddingDefault(false);
    }
  };

  const handleSaveModal = () => {
    if (editingProvider) {
      handleUpdate();
    } else {
      handleCreate();
    }
  };

  // --- Voice config handlers ---
  const openAsrModal = () => {
    if (!asrConfig) return;
    setAsrForm({
      protocol: asrConfig.protocol ?? 'REALTIME_WS',
      url: asrConfig.url,
      model: asrConfig.model,
      language: asrConfig.language,
      format: asrConfig.format,
      sampleRate: asrConfig.sampleRate,
      enableTurnDetection: asrConfig.enableTurnDetection,
      turnDetectionType: asrConfig.turnDetectionType,
      turnDetectionThreshold: asrConfig.turnDetectionThreshold,
      turnDetectionSilenceDurationMs: asrConfig.turnDetectionSilenceDurationMs,
      vadEnergyThreshold: asrConfig.vadEnergyThreshold,
      vadMinSpeechMs: asrConfig.vadMinSpeechMs,
      vadMaxSegmentMs: asrConfig.vadMaxSegmentMs,
    });
    setShowVoiceModal('asr');
  };

  const openTtsModal = () => {
    if (!ttsConfig) return;
    const protocol = ttsConfig.protocol ?? 'OPENAI';
    const voice = protocol === 'EDGE_TTS' && !EDGE_VOICE_PATTERN.test(ttsConfig.voice)
      ? DEFAULT_EDGE_VOICE
      : ttsConfig.voice;
    setTtsForm({ protocol, model: ttsConfig.model, voice, speed: ttsConfig.speed });
    setEdgeVoiceLanguageOverride(null);
    setShowVoiceModal('tts');
    if (protocol === 'EDGE_TTS') {
      void loadEdgeVoices();
    }
  };

  /** 音色列表来自微软在线服务，失败时保留手输，不影响保存 */
  const loadEdgeVoices = async () => {
    if (edgeVoices || edgeVoicesLoading) return;
    setEdgeVoicesLoading(true);
    try {
      setEdgeVoices(await llmProviderApi.listEdgeVoices());
    } catch (err) {
      showToast(err instanceof Error ? err.message : '获取 Edge 音色列表失败', 'error');
    } finally {
      setEdgeVoicesLoading(false);
    }
  };

  // 音色随协议切换而回退时，音色语言由派生逻辑自动跟随，无需单独同步
  const switchTtsProtocol = (protocol: TtsProtocol) => {
    setTtsForm(f => ({
      ...f,
      protocol,
      voice: protocol === 'EDGE_TTS' && !EDGE_VOICE_PATTERN.test(f.voice ?? '')
        ? DEFAULT_EDGE_VOICE
        : f.voice,
    }));
    if (protocol === 'EDGE_TTS') {
      void loadEdgeVoices();
    }
  };

  const handleSaveAsr = async () => {
    setVoiceSaving(true);
    try {
      await llmProviderApi.updateAsrConfig(asrForm);
      showToast('ASR 配置已更新');
      setShowVoiceModal(null);
      await loadData();
    } catch (err) {
      showToast(err instanceof Error ? err.message : '更新失败', 'error');
    } finally {
      setVoiceSaving(false);
    }
  };

  const handleSaveTts = async () => {
    setVoiceSaving(true);
    try {
      await llmProviderApi.updateTtsConfig(ttsForm);
      showToast('TTS 配置已更新');
      setShowVoiceModal(null);
      await loadData();
    } catch (err) {
      showToast(err instanceof Error ? err.message : '更新失败', 'error');
    } finally {
      setVoiceSaving(false);
    }
  };

  const handleTestAsr = async () => {
    setTestingAsr(true);
    setAsrTestResult(null);
    try {
      const result = await llmProviderApi.testAsr();
      setAsrTestResult(result);
    } catch (err) {
      setAsrTestResult({
        success: false,
        message: err instanceof Error ? err.message : '连接测试失败',
        model: '',
      });
    } finally {
      setTestingAsr(false);
    }
  };

  const asrIsHttp = (asrConfig?.protocol ?? 'REALTIME_WS') === 'HTTP_TRANSCRIPTION';
  const asrFormIsHttp = (asrForm.protocol ?? 'REALTIME_WS') === 'HTTP_TRANSCRIPTION';

  const ttsIsEdge = (ttsConfig?.protocol ?? 'OPENAI') === 'EDGE_TTS';
  const ttsFormIsEdge = (ttsForm.protocol ?? 'OPENAI') === 'EDGE_TTS';
  const edgeVoiceLanguages = useMemo(() => (
    Array.from(new Set((edgeVoices ?? []).map(voice => voice.locale.split('-')[0]))).sort()
  ), [edgeVoices]);
  const edgeVoiceLanguage = edgeVoiceLanguageOverride ?? ((ttsForm.voice ?? '').split('-')[0] || 'zh');
  // 优先只列正式发布的音色；该语言没有正式音色时退而列出全部
  const visibleEdgeVoices = useMemo(() => {
    const languageVoices = (edgeVoices ?? []).filter(voice => voice.locale.startsWith(`${edgeVoiceLanguage}-`));
    const released = languageVoices.filter(voice => voice.status === 'GA');
    return released.length > 0 ? released : languageVoices;
  }, [edgeVoices, edgeVoiceLanguage]);
  const selectedEdgeVoice = useMemo(() => (
    (edgeVoices ?? []).find(voice => voice.shortName === ttsForm.voice) ?? null
  ), [edgeVoices, ttsForm.voice]);

  const handleTestTts = async () => {
    setTestingTts(true);
    setTtsTestResult(null);
    try {
      setTtsTestResult(await llmProviderApi.testTts());
    } catch (err) {
      setTtsTestResult({
        success: false,
        message: err instanceof Error ? err.message : '连接测试失败',
        model: '',
      });
    } finally {
      setTestingTts(false);
    }
  };

  const openRealtimeModal = () => {
    if (!realtimeConfig) return;
    setRealtimeForm({
      enabled: realtimeConfig.enabled,
      baseUrl: realtimeConfig.baseUrl,
      model: realtimeConfig.model,
      voice: realtimeConfig.voice,
      transcriptionModel: realtimeConfig.transcriptionModel,
      language: realtimeConfig.language,
      turnDetectionType: realtimeConfig.turnDetectionType,
      turnDetectionThreshold: realtimeConfig.turnDetectionThreshold,
      turnDetectionSilenceDurationMs: realtimeConfig.turnDetectionSilenceDurationMs,
    });
    setShowVoiceModal('realtime');
  };

  const handleSaveRealtime = async () => {
    setVoiceSaving(true);
    try {
      const payload: RealtimeConfigRequest = { ...realtimeForm };
      if (!payload.apiKey) {
        delete payload.apiKey;
      }
      await llmProviderApi.updateRealtimeConfig(payload);
      showToast('全双工语音配置已更新');
      setShowVoiceModal(null);
      await loadData();
    } catch (err) {
      showToast(err instanceof Error ? err.message : '更新失败', 'error');
    } finally {
      setVoiceSaving(false);
    }
  };

  const handleTestRealtime = async () => {
    setTestingRealtime(true);
    setRealtimeTestResult(null);
    try {
      const result = await llmProviderApi.testRealtime();
      setRealtimeTestResult(result);
    } catch (err) {
      setRealtimeTestResult({
        success: false,
        message: err instanceof Error ? err.message : '连接测试失败',
        model: '',
      });
    } finally {
      setTestingRealtime(false);
    }
  };

  // --- Render ---
  return (
    <div className="max-w-4xl mx-auto">
      {/* Page header */}
      <div className="mb-8">
        <div className="flex items-center gap-4 mb-2">
          <div className="p-3 rounded-xl bg-gradient-to-r from-primary-500 to-primary-600 shadow-lg shadow-primary-500/25">
            <Settings className="w-6 h-6 text-white" />
          </div>
          <div>
            <h1 className="text-2xl font-bold text-slate-800 dark:text-white">
              {isOrdinaryUser ? '账号设置' : '系统设置'}
            </h1>
            <p className="text-slate-500 dark:text-slate-400 mt-0.5 text-sm">
              {isOrdinaryUser
                ? '查看模型服务配置（由管理员维护）与个人账号信息'
                : showAccountTab && Boolean(session?.admin)
                  ? '管理聊天模型、向量模型、语音服务与平台账号'
                  : '管理聊天模型、向量模型和模块配置'}
            </p>
          </div>
        </div>
        {showAccountTab && (
          <div
            role="tablist"
            aria-label="设置分类"
            className="mt-5 inline-flex rounded-xl bg-slate-100 p-1 dark:bg-slate-800"
          >
            <button
              type="button"
              role="tab"
              aria-selected={activeTab === 'providers'}
              onClick={() => setActiveTab('providers')}
              className={`inline-flex items-center gap-2 rounded-lg px-4 py-2 text-sm font-medium transition-colors ${
                activeTab === 'providers'
                  ? 'bg-white text-slate-900 shadow-sm dark:bg-slate-700 dark:text-white'
                  : 'text-slate-600 hover:text-slate-900 dark:text-slate-400 dark:hover:text-white'
              }`}
            >
              <Server className="h-4 w-4" />
              {canEditSettings ? '模型与语音配置' : '模型服务（只读）'}
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={activeTab === 'accounts'}
              onClick={() => setActiveTab('accounts')}
              className={`inline-flex items-center gap-2 rounded-lg px-4 py-2 text-sm font-medium transition-colors ${
                activeTab === 'accounts'
                  ? 'bg-white text-slate-900 shadow-sm dark:bg-slate-700 dark:text-white'
                  : 'text-slate-600 hover:text-slate-900 dark:text-slate-400 dark:hover:text-white'
              }`}
            >
              <Users className="h-4 w-4" />
              {canEditSettings ? '账号管理' : '账号设置'}
            </button>
          </div>
        )}
      </div>

      {showAccountTab && activeTab === 'accounts' && session ? (
        <AccountSettingsPanel session={session} onNotify={showToast} />
      ) : loading ? (
        <div className="flex items-center justify-center py-20">
          <Loader2 className="w-8 h-8 text-primary-500 animate-spin" />
        </div>
      ) : (
        <AnimatePresence mode="wait">
          <motion.div
            key="providers"
            initial={{ opacity: 0, y: 10 }}
            animate={{ opacity: 1, y: 0 }}
            exit={{ opacity: 0, y: -10 }}
            transition={{ duration: 0.15 }}
          >
              {/* Provider header */}
              <div className="flex items-center justify-between mb-4">
                <h2 className="text-lg font-bold text-slate-800 dark:text-white">
                  模型服务
                </h2>
                {canEditSettings && (
                  <motion.button
                    onClick={openCreateModal}
                    whileHover={{ scale: 1.02 }}
                    whileTap={{ scale: 0.98 }}
                    className="flex items-center gap-2 px-4 py-2.5 rounded-xl font-medium text-sm
                      bg-gradient-to-r from-primary-500 to-primary-600 text-white shadow-lg shadow-primary-500/25
                      hover:from-primary-600 hover:to-primary-700 transition-all"
                  >
                    <Plus className="w-4 h-4" />
                    新增 Provider
                  </motion.button>
                )}
              </div>

              {embeddingStatus?.pendingEmbeddingProvider && (
                <p role="status" className="mb-4 text-sm text-slate-600 dark:text-slate-300">
                  {embeddingStatus.embeddingRebuildFailed
                    ? `切换至 ${embeddingStatus.pendingEmbeddingProvider} 失败。当前仍使用 ${defaultEmbeddingProviderId}，可编辑目标配置，再点击“重试重建”。`
                    : `正在为 ${embeddingStatus.pendingEmbeddingProvider} 重建索引，当前查询继续使用 ${defaultEmbeddingProviderId}。`}
                </p>
              )}
              {/* Provider grid */}
              {providers.length === 0 ? (
                <div className="text-center py-16 bg-white dark:bg-slate-800 rounded-xl border border-slate-200 dark:border-slate-700">
                  <Server className="w-12 h-12 text-slate-300 dark:text-slate-600 mx-auto mb-3" />
                  <p className="text-slate-500 dark:text-slate-400 text-sm">
                    {canEditSettings ? '暂无 Provider，点击上方按钮新增' : '暂无可用模型服务，请联系管理员配置'}
                  </p>
                </div>
              ) : (
                <div className="grid grid-cols-1 items-stretch gap-4 md:grid-cols-2">
                  {providers.map((provider, index) => {
                    const isGlobalDefault = isGlobalDefaultProvider(provider.id);
                    const isEmbeddingDefault = isDefaultEmbeddingProvider(provider.id);
                    const isEmbedding = provider.supportsEmbedding;
                    const canUseEmbedding = isEmbedding && !!provider.embeddingModel;
                    const retryRebuild = embeddingStatus?.embeddingRebuildFailed && embeddingStatus.pendingEmbeddingProvider === provider.id;
                    const purposeLabel = isEmbedding ? '向量（知识库向量化）' : '聊天（文本生成 / 对话）';
                    const purposeModel = isEmbedding ? provider.embeddingModel : provider.model;

                    return (
                    <motion.div
                      key={provider.id}
                      initial={{ opacity: 0, y: 10 }}
                      animate={{ opacity: 1, y: 0 }}
                      transition={{ delay: index * 0.05 }}
                      className={CARD_CLASS}
                    >
                      {/* Card header */}
                      <div className="mb-4 flex items-start justify-between gap-3">
                        <div className="flex min-w-0 items-center gap-3">
                          <div className={ICON_WRAP_CLASS}>
                            {isEmbedding ? <Database className="h-4 w-4" /> : <MessageSquare className="h-4 w-4" />}
                          </div>
                          <div className="min-w-0">
                            <h3 className="truncate text-sm font-semibold text-slate-800 dark:text-white">
                              {provider.id}
                            </h3>
                            <p className="mt-1 text-xs text-slate-500 dark:text-slate-400">
                              {isEmbedding ? '向量模型服务' : '聊天模型服务'}
                            </p>
                          </div>
                        </div>
                        <div className="flex flex-col items-end gap-1">
                          {isGlobalDefault && (
                            <StatusBadge icon={<Plug className="h-3 w-3" />}>文字默认</StatusBadge>
                          )}
                          {isEmbeddingDefault && (
                            <StatusBadge icon={<Database className="h-3 w-3" />}>向量默认</StatusBadge>
                          )}
                        </div>
                      </div>

                      {/* Card details */}
                      <dl className={DETAILS_CLASS}>
                        <ConfigRow label="Base URL" value={provider.baseUrl} title={provider.baseUrl} emphasis />
                        <ConfigRow label="用途" value={purposeLabel} />
                        <ConfigRow
                          label={isEmbedding ? '向量模型' : '聊天模型'}
                          value={purposeModel ?? '未配置'}
                          title={purposeModel ?? undefined}
                          emphasis={isEmbedding ? isEmbeddingDefault : isGlobalDefault}
                        />
                        {canUseEmbedding && (
                          <ConfigRow label="向量维度" value={`${provider.embeddingDimensions ?? 1024} 维`} emphasis={isEmbeddingDefault} />
                        )}
                        {provider.temperature != null && (
                          <ConfigRow label="温度" value={provider.temperature} />
                        )}
                        <ConfigRow
                          label="API Key"
                          value={provider.maskedApiKey}
                          title={provider.maskedApiKey}
                          monospace
                          emphasis
                        />
                      </dl>

                      {/* Test result */}
                      {testResults[provider.id] && (
                        <motion.div
                          initial={{ opacity: 0, height: 0 }}
                          animate={{ opacity: 1, height: 'auto' }}
                          className={`mb-3 px-3 py-2 rounded-lg text-xs font-medium ${
                            testResults[provider.id].success
                              ? 'bg-emerald-50 dark:bg-emerald-900/20 text-emerald-700 dark:text-emerald-300'
                              : 'bg-red-50 dark:bg-red-900/20 text-red-700 dark:text-red-300'
                          }`}
                        >
                          <div className="flex items-center gap-1.5">
                            {testResults[provider.id].success
                              ? <CheckCircle className="w-3.5 h-3.5 flex-shrink-0" />
                              : <XCircle className="w-3.5 h-3.5 flex-shrink-0" />
                            }
                            <span>{testResults[provider.id].message}</span>
                          </div>
                        </motion.div>
                      )}

                      {/* Card actions（全局配置维护仅管理员可见，普通用户只读） */}
                      {canEditSettings && (
                        <div className={ACTION_BAR_CLASS}>
                          <button
                            onClick={() => openEditModal(provider)}
                            className={`${ACTION_BUTTON_CLASS} text-slate-600 hover:bg-slate-100 dark:text-slate-300 dark:hover:bg-slate-700`}
                            title="编辑"
                          >
                            <Edit2 className="w-3.5 h-3.5" />
                            编辑
                          </button>
                          <button
                            onClick={() => handleTest(provider.id)}
                            disabled={testingId === provider.id}
                            className={`${ACTION_BUTTON_CLASS} text-blue-600 hover:bg-blue-50 dark:text-blue-400 dark:hover:bg-blue-900/20`}
                            title="测试连接"
                          >
                            {testingId === provider.id
                              ? <Loader2 className="w-3.5 h-3.5 animate-spin" />
                              : <RefreshCw className="w-3.5 h-3.5" />
                            }
                            测试
                          </button>
                          <button
                            onClick={() => handleSetDefault(provider.id)}
                            disabled={isGlobalDefault || isEmbedding || settingDefault}
                            className={`${ACTION_BUTTON_CLASS} text-primary-600 hover:bg-primary-50 dark:text-primary-400 dark:hover:bg-primary-900/20 disabled:hover:bg-transparent dark:disabled:hover:bg-transparent`}
                            title={isEmbedding ? '向量用途的 Provider 不能作为默认聊天服务' : '设为默认文字服务'}
                          >
                            <Plug className="w-3.5 h-3.5" />
                            设为文字
                          </button>
                          <button
                            onClick={() => handleSetEmbeddingDefault(provider)}
                            disabled={!canUseEmbedding || isEmbeddingDefault || rebuilding || settingEmbeddingDefault}
                            className={`${ACTION_BUTTON_CLASS} text-emerald-600 hover:bg-emerald-50 dark:text-emerald-400 dark:hover:bg-emerald-900/20 disabled:hover:bg-transparent dark:disabled:hover:bg-transparent`}
                            title={canUseEmbedding ? undefined : '聊天用途的 Provider 不能作为向量服务'}
                          >
                            <Database className="w-3.5 h-3.5" />
                            {retryRebuild ? '重试重建' : '设为向量'}
                          </button>
                          <button
                            onClick={() => setDeleteConfirmId(provider.id)}
                            className={`${ACTION_BUTTON_CLASS} ml-auto text-slate-400 hover:bg-red-50 hover:text-red-500 dark:text-slate-500 dark:hover:bg-red-900/20 dark:hover:text-red-300`}
                            title="删除"
                          >
                            <Trash2 className="w-3.5 h-3.5" />
                          </button>
                        </div>
                      )}
                    </motion.div>
                    );
                  })}
                </div>
              )}

              {/* Voice service cards */}
              <div className="mt-6">
                <h2 className="text-lg font-bold text-slate-800 dark:text-white mb-4">
                  语音服务
                </h2>
                <div className="grid grid-cols-1 items-stretch gap-4 md:grid-cols-2">
                  {/* ASR Card */}
                  {asrConfig && (
                    <motion.div
                      initial={{ opacity: 0, y: 10 }}
                      animate={{ opacity: 1, y: 0 }}
                      className={CARD_CLASS}
                    >
                      <div className="mb-4 flex items-start justify-between gap-3">
                        <div className="flex min-w-0 items-center gap-3">
                          <div className={ICON_WRAP_CLASS}>
                            <Mic className="h-4 w-4" />
                          </div>
                          <div className="min-w-0">
                            <h3 className="truncate text-sm font-semibold text-slate-800 dark:text-white">
                              ASR 语音识别
                            </h3>
                            <p className="mt-1 text-xs text-slate-500 dark:text-slate-400">
                              {asrIsHttp ? 'HTTP 分段转写（本地断句）' : '实时语音转写配置'}
                            </p>
                          </div>
                        </div>
                        <StatusBadge icon={<Mic className="h-3 w-3" />}>语音服务</StatusBadge>
                      </div>

                      <dl className={DETAILS_CLASS}>
                        <ConfigRow label="接入协议" value={asrIsHttp ? 'HTTP 整段转写' : 'Realtime WebSocket'} />
                        <ConfigRow
                          label={asrIsHttp ? '接口 Base URL' : 'WebSocket URL'}
                          value={asrConfig.url}
                          title={asrConfig.url}
                          emphasis
                        />
                        <ConfigRow label="识别模型" value={asrConfig.model} title={asrConfig.model} emphasis />
                        <ConfigRow label="识别语言" value={asrConfig.language || '自动检测'} />
                        <ConfigRow label="采样率" value={`${asrConfig.sampleRate}Hz`} />
                        <ConfigRow
                          label="API Key"
                          value={asrConfig.maskedApiKey}
                          title={asrConfig.maskedApiKey}
                          monospace
                          emphasis
                        />
                      </dl>

                      {asrTestResult && (
                        <div className={`mb-3 px-3 py-2 rounded-lg text-xs font-medium ${
                          asrTestResult.success
                            ? 'bg-emerald-50 dark:bg-emerald-900/20 text-emerald-700 dark:text-emerald-300'
                            : 'bg-red-50 dark:bg-red-900/20 text-red-700 dark:text-red-300'
                        }`}>
                          <div className="flex items-center gap-1.5">
                            {asrTestResult.success
                              ? <CheckCircle className="w-3.5 h-3.5 flex-shrink-0" />
                              : <XCircle className="w-3.5 h-3.5 flex-shrink-0" />
                            }
                            <span>{asrTestResult.message}</span>
                          </div>
                        </div>
                      )}

                      {canEditSettings && (
                        <div className={ACTION_BAR_CLASS}>
                          <button
                            onClick={openAsrModal}
                            className={`${ACTION_BUTTON_CLASS} text-slate-600 hover:bg-slate-100 dark:text-slate-300 dark:hover:bg-slate-700`}
                          >
                            <Edit2 className="w-3.5 h-3.5" />
                            编辑
                          </button>
                          <button
                            onClick={handleTestAsr}
                            disabled={testingAsr}
                            className={`${ACTION_BUTTON_CLASS} text-blue-600 hover:bg-blue-50 dark:text-blue-400 dark:hover:bg-blue-900/20`}
                          >
                            {testingAsr
                              ? <Loader2 className="w-3.5 h-3.5 animate-spin" />
                              : <RefreshCw className="w-3.5 h-3.5" />
                            }
                            测试
                          </button>
                        </div>
                      )}
                    </motion.div>
                  )}

                  {/* TTS Card */}
                  {ttsConfig && (
                    <motion.div
                      initial={{ opacity: 0, y: 10 }}
                      animate={{ opacity: 1, y: 0 }}
                      transition={{ delay: 0.05 }}
                      className={CARD_CLASS}
                    >
                      <div className="mb-4 flex items-start justify-between gap-3">
                        <div className="flex min-w-0 items-center gap-3">
                          <div className={ICON_WRAP_CLASS}>
                            <Volume2 className="h-4 w-4" />
                          </div>
                          <div className="min-w-0">
                            <h3 className="truncate text-sm font-semibold text-slate-800 dark:text-white">
                              TTS 语音合成
                            </h3>
                            <p className="mt-1 text-xs text-slate-500 dark:text-slate-400">
                              {ttsIsEdge ? '微软 Edge 在线合成，免 API Key' : '文本转语音输出配置'}
                            </p>
                          </div>
                        </div>
                        <StatusBadge icon={<Volume2 className="h-3 w-3" />}>语音服务</StatusBadge>
                      </div>

                      <dl className={DETAILS_CLASS}>
                        <ConfigRow label="接入协议" value={TTS_PROTOCOL_LABELS[ttsConfig.protocol ?? 'OPENAI']} />
                        {!ttsIsEdge && (
                          <ConfigRow label="合成模型" value={ttsConfig.model} title={ttsConfig.model} emphasis />
                        )}
                        <ConfigRow label="音色" value={ttsConfig.voice} title={ttsConfig.voice} emphasis />
                        <ConfigRow label="语速" value={ttsConfig.speed} />
                        <ConfigRow label="采样率" value={`${ttsConfig.sampleRate}Hz`} />
                        <ConfigRow
                          label="API Key"
                          value={ttsIsEdge ? '无需密钥' : ttsConfig.maskedApiKey}
                          title={ttsConfig.maskedApiKey}
                          monospace
                          emphasis
                        />
                      </dl>

                      {ttsTestResult && (
                        <div className={`mb-3 px-3 py-2 rounded-lg text-xs font-medium ${
                          ttsTestResult.success
                            ? 'bg-emerald-50 dark:bg-emerald-900/20 text-emerald-700 dark:text-emerald-300'
                            : 'bg-red-50 dark:bg-red-900/20 text-red-700 dark:text-red-300'
                        }`}>
                          <div className="flex items-center gap-1.5">
                            {ttsTestResult.success
                              ? <CheckCircle className="w-3.5 h-3.5 flex-shrink-0" />
                              : <XCircle className="w-3.5 h-3.5 flex-shrink-0" />
                            }
                            <span>{ttsTestResult.message}</span>
                          </div>
                        </div>
                      )}

                      {canEditSettings && (
                        <div className={ACTION_BAR_CLASS}>
                          <button
                            onClick={openTtsModal}
                            className={`${ACTION_BUTTON_CLASS} text-slate-600 hover:bg-slate-100 dark:text-slate-300 dark:hover:bg-slate-700`}
                          >
                            <Edit2 className="w-3.5 h-3.5" />
                            编辑
                          </button>
                          <button
                            onClick={handleTestTts}
                            disabled={testingTts}
                            className={`${ACTION_BUTTON_CLASS} text-blue-600 hover:bg-blue-50 dark:text-blue-400 dark:hover:bg-blue-900/20`}
                          >
                            {testingTts
                              ? <Loader2 className="w-3.5 h-3.5 animate-spin" />
                              : <RefreshCw className="w-3.5 h-3.5" />
                            }
                            测试
                          </button>
                        </div>
                      )}
                    </motion.div>
                  )}

                  {/* Realtime Full Duplex Card */}
                  {realtimeConfig && (
                    <motion.div
                      initial={{ opacity: 0, y: 10 }}
                      animate={{ opacity: 1, y: 0 }}
                      transition={{ delay: 0.1 }}
                      className={CARD_CLASS}
                    >
                      <div className="mb-4 flex items-start justify-between gap-3">
                        <div className="flex min-w-0 items-center gap-3">
                          <div className={ICON_WRAP_CLASS}>
                            <Radio className="h-4 w-4" />
                          </div>
                          <div className="min-w-0">
                            <h3 className="truncate text-sm font-semibold text-slate-800 dark:text-white">
                              全双工语音
                            </h3>
                            <p className="mt-1 text-xs text-slate-500 dark:text-slate-400">OpenAI Realtime WebRTC 直连配置</p>
                          </div>
                        </div>
                        <StatusBadge icon={<Radio className="h-3 w-3" />}>
                          {realtimeConfig.enabled ? '已启用' : '已停用'}
                        </StatusBadge>
                      </div>

                      <dl className={DETAILS_CLASS}>
                        <ConfigRow label="Base URL" value={realtimeConfig.baseUrl} title={realtimeConfig.baseUrl} emphasis />
                        <ConfigRow label="全双工模型" value={realtimeConfig.model} title={realtimeConfig.model} emphasis />
                        <ConfigRow label="音色" value={realtimeConfig.voice} title={realtimeConfig.voice} />
                        <ConfigRow label="转写模型" value={realtimeConfig.transcriptionModel} title={realtimeConfig.transcriptionModel} />
                        <ConfigRow label="VAD 静音" value={`${realtimeConfig.turnDetectionSilenceDurationMs}ms`} />
                        <ConfigRow
                          label="API Key"
                          value={realtimeConfig.maskedApiKey}
                          title={realtimeConfig.maskedApiKey}
                          monospace
                          emphasis
                        />
                      </dl>

                      {realtimeTestResult && (
                        <div className={`mb-3 px-3 py-2 rounded-lg text-xs font-medium ${
                          realtimeTestResult.success
                            ? 'bg-emerald-50 dark:bg-emerald-900/20 text-emerald-700 dark:text-emerald-300'
                            : 'bg-red-50 dark:bg-red-900/20 text-red-700 dark:text-red-300'
                        }`}>
                          <div className="flex items-center gap-1.5">
                            {realtimeTestResult.success
                              ? <CheckCircle className="w-3.5 h-3.5 flex-shrink-0" />
                              : <XCircle className="w-3.5 h-3.5 flex-shrink-0" />
                            }
                            <span>{realtimeTestResult.message}</span>
                          </div>
                        </div>
                      )}

                      {canEditSettings && (
                        <div className={ACTION_BAR_CLASS}>
                          <button
                            onClick={openRealtimeModal}
                            className={`${ACTION_BUTTON_CLASS} text-slate-600 hover:bg-slate-100 dark:text-slate-300 dark:hover:bg-slate-700`}
                          >
                            <Edit2 className="w-3.5 h-3.5" />
                            编辑
                          </button>
                          <button
                            onClick={handleTestRealtime}
                            disabled={testingRealtime}
                            className={`${ACTION_BUTTON_CLASS} text-blue-600 hover:bg-blue-50 dark:text-blue-400 dark:hover:bg-blue-900/20`}
                          >
                            {testingRealtime
                              ? <Loader2 className="w-3.5 h-3.5 animate-spin" />
                              : <RefreshCw className="w-3.5 h-3.5" />
                            }
                            测试
                          </button>
                        </div>
                      )}
                    </motion.div>
                  )}
                </div>
              </div>
          </motion.div>
        </AnimatePresence>
      )}

      {/* Create / Edit Modal */}
      <AnimatePresence>
        {showModal && (
          <>
            <motion.div
              initial={{ opacity: 0 }}
              animate={{ opacity: 1 }}
              exit={{ opacity: 0 }}
              onClick={closeModal}
              className="fixed inset-0 bg-black/50 backdrop-blur-sm z-50"
            />
            <div className="fixed inset-0 z-50 flex items-center justify-center p-4">
              <motion.div
                initial={{ opacity: 0, scale: 0.95, y: 20 }}
                animate={{ opacity: 1, scale: 1, y: 0 }}
                exit={{ opacity: 0, scale: 0.95, y: 20 }}
                onClick={(e) => e.stopPropagation()}
                className="bg-white dark:bg-slate-800 rounded-2xl shadow-2xl max-w-lg w-full p-6"
              >
                <h3 className="text-xl font-bold text-slate-900 dark:text-white mb-5">
                  {editingProvider ? '编辑 Provider' : '新增 Provider'}
                </h3>

                <div className="space-y-4">
                  {/* Provider ID */}
                  <div>
                    <label className="block text-sm font-medium text-slate-700 dark:text-slate-300 mb-1.5">
                      Provider ID <span className="text-red-500">*</span>
                    </label>
                    <input
                      type="text"
                      value={formId}
                      onChange={(e) => {
                        const newId = e.target.value;
                        setFormId(newId);
                        // 使用部署提供的预设填充连接参数与候选模型
                        if (!editingProvider) {
                          applyPreset(presets.get(newId.toLowerCase()));
                        }
                      }}
                      disabled={!!editingProvider}
                      placeholder="例如: dashscope、dashscope-embedding、BAAI/bge-m3"
                      className="w-full px-4 py-2.5 rounded-xl border border-slate-200 dark:border-slate-600
                        bg-white dark:bg-slate-700 text-sm text-slate-900 dark:text-white
                        placeholder:text-slate-400 focus:outline-none focus:ring-2
                        focus:ring-primary-500/50 focus:border-primary-400 transition-shadow
                        disabled:opacity-50 disabled:cursor-not-allowed"
                    />
                  </div>

                  {/* Base URL */}
                  <div>
                    <label className="block text-sm font-medium text-slate-700 dark:text-slate-300 mb-1.5">
                      Base URL <span className="text-red-500">*</span>
                    </label>
                    <input
                      type="text"
                      value={formBaseUrl}
                      onChange={(e) => setFormBaseUrl(e.target.value)}
                      placeholder="例如: https://api.openai.com/v1"
                      className="w-full px-4 py-2.5 rounded-xl border border-slate-200 dark:border-slate-600
                        bg-white dark:bg-slate-700 text-sm text-slate-900 dark:text-white
                        placeholder:text-slate-400 focus:outline-none focus:ring-2
                        focus:ring-primary-500/50 focus:border-primary-400 transition-shadow"
                    />
                  </div>

                  {/* API Key */}
                  <div>
                    <label className="block text-sm font-medium text-slate-700 dark:text-slate-300 mb-1.5">
                      API Key{' '}
                      {editingProvider && (
                        <span className="text-slate-400 font-normal">(留空则不修改)</span>
                      )}
                      {!editingProvider && <span className="text-red-500">*</span>}
                    </label>
                    <div className="relative">
                      <input
                        type={showApiKey ? 'text' : 'password'}
                        value={formApiKey}
                        onChange={(e) => setFormApiKey(e.target.value)}
                        placeholder={editingProvider ? '留空则保持原值' : '输入 API Key'}
                        className="w-full px-4 py-2.5 pr-10 rounded-xl border border-slate-200 dark:border-slate-600
                          bg-white dark:bg-slate-700 text-sm text-slate-900 dark:text-white
                          placeholder:text-slate-400 focus:outline-none focus:ring-2
                          focus:ring-primary-500/50 focus:border-primary-400 transition-shadow"
                      />
                      <button
                        type="button"
                        onClick={() => setShowApiKey(!showApiKey)}
                        className="absolute right-3 top-1/2 -translate-y-1/2 text-slate-400
                          hover:text-slate-600 dark:hover:text-slate-300 transition-colors"
                      >
                        {showApiKey ? <EyeOff className="w-4 h-4" /> : <Eye className="w-4 h-4" />}
                      </button>
                    </div>
                  </div>

                  {/* 用途：一个 Provider 只承担一种功能 */}
                  <div>
                    <label className="block text-sm font-medium text-slate-700 dark:text-slate-300 mb-1.5">
                      用途 <span className="text-red-500">*</span>
                    </label>
                    <div role="radiogroup" aria-label="Provider 用途" className="grid grid-cols-2 gap-2">
                      {PURPOSE_OPTIONS.map((option) => {
                        const selected = formPurpose === option.value;
                        return (
                          <button
                            key={option.value}
                            type="button"
                            role="radio"
                            aria-checked={selected}
                            onClick={() => handlePurposeChange(option.value)}
                            className={`flex items-center gap-3 rounded-xl border px-4 py-2.5 text-left transition-colors ${
                              selected
                                ? 'border-primary-400 bg-primary-50 dark:bg-primary-900/30'
                                : 'border-slate-200 hover:bg-slate-50 dark:border-slate-600 dark:hover:bg-slate-700'
                            }`}
                          >
                            {option.value === 'embedding'
                              ? <Database className="h-4 w-4 flex-shrink-0 text-primary-600 dark:text-primary-300" />
                              : <MessageSquare className="h-4 w-4 flex-shrink-0 text-primary-600 dark:text-primary-300" />}
                            <span>
                              <span className={`block text-sm font-medium ${
                                selected ? 'text-primary-700 dark:text-primary-300' : 'text-slate-700 dark:text-slate-200'
                              }`}>
                                {option.label}
                              </span>
                              <span className="block text-xs text-slate-400 dark:text-slate-500">{option.description}</span>
                            </span>
                          </button>
                        );
                      })}
                    </div>
                    {editingProvider && formPurpose !== (editingProvider.supportsEmbedding ? 'embedding' : 'chat') && (
                      <p className="mt-1.5 text-xs text-amber-600 dark:text-amber-400">
                        切换用途后原{editingProvider.supportsEmbedding ? '向量' : '聊天'}模型会被清空，请重新填写{formPurpose === 'embedding' ? '向量' : '聊天'}模型名
                      </p>
                    )}
                  </div>

                  {/* Model：按用途只填一个模型 */}
                  <div>
                    <label className="block text-sm font-medium text-slate-700 dark:text-slate-300 mb-1.5">
                      {formPurpose === 'embedding' ? '向量模型' : '聊天模型'} <span className="text-red-500">*</span>
                    </label>
                    <div className="relative">
                      <input
                        type="text"
                        value={formModel}
                        onChange={(e) => {
                          setFormModel(e.target.value);
                          setShowModelDropdown(false);
                        }}
                        onFocus={() => presetCandidates.length > 0 && setShowModelDropdown(true)}
                        onBlur={() => setTimeout(() => setShowModelDropdown(false), 150)}
                        placeholder={formPurpose === 'embedding'
                          ? (presetCandidates.length > 0 ? '从下拉列表选择或输入自定义向量模型名' : '输入服务商提供的向量模型 ID，例如 BAAI/bge-m3')
                          : (presetCandidates.length > 0 ? '从下拉列表选择或输入自定义聊天模型名' : '输入服务商提供的聊天模型 ID')}
                        className="w-full px-4 py-2.5 rounded-xl border border-slate-200 dark:border-slate-600
                          bg-white dark:bg-slate-700 text-sm text-slate-900 dark:text-white
                          placeholder:text-slate-400 focus:outline-none focus:ring-2
                          focus:ring-primary-500/50 focus:border-primary-400 transition-shadow"
                      />
                      {presetCandidates.length > 0 && (
                        <button
                          type="button"
                          onClick={() => setShowModelDropdown(!showModelDropdown)}
                          className="absolute right-3 top-1/2 -translate-y-1/2 text-slate-400
                            hover:text-slate-600 dark:hover:text-slate-300 transition-colors"
                        >
                          <ChevronDown className="w-4 h-4" />
                        </button>
                      )}
                      {showModelDropdown && presetCandidates.length > 0 && (
                        <div className="absolute z-10 mt-1 w-full bg-white dark:bg-slate-700
                          border border-slate-200 dark:border-slate-600 rounded-xl shadow-lg
                          max-h-60 overflow-auto">
                          {presetCandidates.map((m) => (
                            <button
                              key={m}
                              type="button"
                              onClick={() => {
                                setFormModel(m);
                                setShowModelDropdown(false);
                              }}
                              className={`w-full px-4 py-2.5 text-left text-sm hover:bg-primary-50
                                dark:hover:bg-slate-600 transition-colors flex justify-between items-center
                                ${formModel === m
                                  ? 'text-primary-600 dark:text-primary-400 font-medium bg-primary-50 dark:bg-slate-600'
                                  : 'text-slate-700 dark:text-slate-200'}`}
                            >
                              <span className="font-mono">{m}</span>
                            </button>
                          ))}
                        </div>
                      )}
                    </div>
                  </div>

                  {formPurpose === 'embedding' && (
                    <div>
                      <label className="block text-sm font-medium text-slate-700 dark:text-slate-300 mb-1.5">
                        向量维度 <span className="text-slate-400 font-normal">(必须与 pgvector 表一致，当前为 1024)</span>
                      </label>
                      <input
                        type="number"
                        min={1}
                        value={formEmbeddingDimensions}
                        onChange={(e) => setFormEmbeddingDimensions(e.target.value)}
                        placeholder="1024"
                        className="w-full px-4 py-2.5 rounded-xl border border-slate-200 dark:border-slate-600
                          bg-white dark:bg-slate-700 text-sm text-slate-900 dark:text-white
                          placeholder:text-slate-400 focus:outline-none focus:ring-2
                          focus:ring-primary-500/50 focus:border-primary-400 transition-shadow"
                      />
                    </div>
                  )}

                  {formPurpose === 'chat' && (
                    <div>
                      <label className="block text-sm font-medium text-slate-700 dark:text-slate-300 mb-1.5">
                        Temperature <span className="text-slate-400 font-normal">(可选, 默认 0.2)</span>
                      </label>
                      <input
                        type="text"
                        value={formTemperature}
                        onChange={(e) => setFormTemperature(e.target.value)}
                        placeholder="例如: 0.2, 0.7, 1"
                        className="w-full px-4 py-2.5 rounded-xl border border-slate-200 dark:border-slate-600
                          bg-white dark:bg-slate-700 text-sm text-slate-900 dark:text-white
                          placeholder:text-slate-400 focus:outline-none focus:ring-2
                          focus:ring-primary-500/50 focus:border-primary-400 transition-shadow"
                      />
                    </div>
                  )}
                </div>

                {/* Modal actions */}
                <div className="flex gap-3 justify-end mt-6">
                  <motion.button
                    onClick={closeModal}
                    disabled={saving}
                    className="px-5 py-2.5 border border-slate-200 dark:border-slate-600
                      text-slate-600 dark:text-slate-300 rounded-xl font-medium text-sm
                      hover:bg-slate-50 dark:hover:bg-slate-700 transition-all
                      disabled:opacity-50 disabled:cursor-not-allowed"
                    whileHover={{ scale: 1.02 }}
                    whileTap={{ scale: 0.98 }}
                  >
                    取消
                  </motion.button>
                  <motion.button
                    onClick={handleSaveModal}
                    disabled={saving}
                    className="px-5 py-2.5 text-white rounded-xl font-semibold text-sm
                      bg-gradient-to-r from-primary-500 to-primary-600
                      shadow-lg shadow-primary-500/25
                      hover:from-primary-600 hover:to-primary-700
                      transition-all disabled:opacity-50 disabled:cursor-not-allowed"
                    whileHover={{ scale: 1.02 }}
                    whileTap={{ scale: 0.98 }}
                  >
                    {saving ? (
                      <span className="flex items-center gap-2">
                        <Loader2 className="w-4 h-4 animate-spin" />
                        保存中...
                      </span>
                    ) : (
                      '保存'
                    )}
                  </motion.button>
                </div>
              </motion.div>
            </div>
          </>
        )}
      </AnimatePresence>

      {/* Voice Edit Modal */}
      <AnimatePresence>
        {showVoiceModal && (
          <>
            <motion.div
              initial={{ opacity: 0 }}
              animate={{ opacity: 1 }}
              exit={{ opacity: 0 }}
              onClick={() => setShowVoiceModal(null)}
              className="fixed inset-0 bg-black/50 backdrop-blur-sm z-50"
            />
            <div className="fixed inset-0 z-50 flex items-center justify-center p-4">
              <motion.div
                initial={{ opacity: 0, scale: 0.95, y: 20 }}
                animate={{ opacity: 1, scale: 1, y: 0 }}
                exit={{ opacity: 0, scale: 0.95, y: 20 }}
                onClick={(e) => e.stopPropagation()}
                className="bg-white dark:bg-slate-800 rounded-2xl shadow-2xl max-w-lg w-full p-6 max-h-[85vh] overflow-y-auto"
              >
                <h3 className="text-xl font-bold text-slate-900 dark:text-white mb-5">
                  {showVoiceModal === 'asr'
                    ? '编辑 ASR 语音识别'
                    : showVoiceModal === 'tts'
                      ? '编辑 TTS 语音合成'
                      : '编辑全双工语音'}
                </h3>

                {showVoiceModal === 'asr' ? (
                  <div className="space-y-4">
                    <p className="text-xs font-semibold text-slate-500 dark:text-slate-400 uppercase tracking-wider">连接配置</p>
                    <div>
                      <label className="block text-sm font-medium text-slate-700 dark:text-slate-300 mb-1.5">接入协议</label>
                      <select value={asrForm.protocol ?? 'REALTIME_WS'} onChange={(e) => setAsrForm(f => ({ ...f, protocol: e.target.value as AsrProtocol }))}
                        className="w-full px-4 py-2.5 rounded-xl border border-slate-200 dark:border-slate-600 bg-white dark:bg-slate-700 text-sm text-slate-900 dark:text-white focus:outline-none focus:ring-2 focus:ring-primary-500/50 focus:border-primary-400 transition-shadow">
                        <option value="REALTIME_WS">Realtime WebSocket（服务端断句，实时字幕）</option>
                        <option value="HTTP_TRANSCRIPTION">HTTP 整段转写（本地断句，仅定稿字幕）</option>
                      </select>
                    </div>
                    <div>
                      <label className="block text-sm font-medium text-slate-700 dark:text-slate-300 mb-1.5">{asrFormIsHttp ? '接口 Base URL' : 'WebSocket URL'}</label>
                      <input type="text" value={asrForm.url || ''} onChange={(e) => setAsrForm(f => ({ ...f, url: e.target.value }))}
                        placeholder={asrFormIsHttp ? 'https://api.siliconflow.cn/v1' : 'wss://api.openai.com/v1/realtime'}
                        className="w-full px-4 py-2.5 rounded-xl border border-slate-200 dark:border-slate-600 bg-white dark:bg-slate-700 text-sm text-slate-900 dark:text-white focus:outline-none focus:ring-2 focus:ring-primary-500/50 focus:border-primary-400 transition-shadow" />
                      {asrFormIsHttp && (
                        <p className="mt-1 text-xs text-slate-500 dark:text-slate-400">填到 /v1 的 Base URL 即可，将请求其 /audio/transcriptions；也可直接填完整的转写地址</p>
                      )}
                    </div>
                    <div className="grid grid-cols-2 gap-3">
                      <div>
                        <label className="block text-sm font-medium text-slate-700 dark:text-slate-300 mb-1.5">Model</label>
                        <input type="text" value={asrForm.model || ''} onChange={(e) => setAsrForm(f => ({ ...f, model: e.target.value }))}
                          placeholder={asrFormIsHttp ? 'FunAudioLLM/SenseVoiceSmall' : undefined}
                          className="w-full px-4 py-2.5 rounded-xl border border-slate-200 dark:border-slate-600 bg-white dark:bg-slate-700 text-sm text-slate-900 dark:text-white focus:outline-none focus:ring-2 focus:ring-primary-500/50 focus:border-primary-400 transition-shadow" />
                      </div>
                      <div>
                        <label className="block text-sm font-medium text-slate-700 dark:text-slate-300 mb-1.5">API Key <span className="text-slate-400 font-normal">(留空不改)</span></label>
                        <input type="password" value={asrForm.apiKey || ''} onChange={(e) => setAsrForm(f => ({ ...f, apiKey: e.target.value }))}
                          placeholder="留空则保持原值"
                          className="w-full px-4 py-2.5 rounded-xl border border-slate-200 dark:border-slate-600 bg-white dark:bg-slate-700 text-sm text-slate-900 dark:text-white focus:outline-none focus:ring-2 focus:ring-primary-500/50 focus:border-primary-400 transition-shadow" />
                        {asrFormIsHttp && (
                          <p className="mt-1 text-xs text-slate-500 dark:text-slate-400">独立保存，不会覆盖 TTS / 全双工的密钥</p>
                        )}
                      </div>
                    </div>
                    <div>
                      <label className="block text-sm font-medium text-slate-700 dark:text-slate-300 mb-1.5">Language</label>
                      <input type="text" value={asrForm.language || ''} onChange={(e) => setAsrForm(f => ({ ...f, language: e.target.value }))}
                        className="w-full px-4 py-2.5 rounded-xl border border-slate-200 dark:border-slate-600 bg-white dark:bg-slate-700 text-sm text-slate-900 dark:text-white focus:outline-none focus:ring-2 focus:ring-primary-500/50 focus:border-primary-400 transition-shadow" />
                      {asrFormIsHttp && (
                        <p className="mt-1 text-xs text-slate-500 dark:text-slate-400">SenseVoiceSmall 等模型自动识别语言，可留空</p>
                      )}
                    </div>

                    <p className="text-xs font-semibold text-slate-500 dark:text-slate-400 uppercase tracking-wider pt-2">音频参数</p>
                    <div className="grid grid-cols-2 gap-3">
                      {!asrFormIsHttp && (
                        <div>
                          <label className="block text-sm font-medium text-slate-700 dark:text-slate-300 mb-1.5">Format</label>
                          <input type="text" value={asrForm.format || ''} onChange={(e) => setAsrForm(f => ({ ...f, format: e.target.value }))}
                            className="w-full px-4 py-2.5 rounded-xl border border-slate-200 dark:border-slate-600 bg-white dark:bg-slate-700 text-sm text-slate-900 dark:text-white focus:outline-none focus:ring-2 focus:ring-primary-500/50 focus:border-primary-400 transition-shadow" />
                        </div>
                      )}
                      <div>
                        <label className="block text-sm font-medium text-slate-700 dark:text-slate-300 mb-1.5">Sample Rate</label>
                        <input type="number" value={asrForm.sampleRate || 0} onChange={(e) => setAsrForm(f => ({ ...f, sampleRate: Number(e.target.value) }))}
                          className="w-full px-4 py-2.5 rounded-xl border border-slate-200 dark:border-slate-600 bg-white dark:bg-slate-700 text-sm text-slate-900 dark:text-white focus:outline-none focus:ring-2 focus:ring-primary-500/50 focus:border-primary-400 transition-shadow" />
                      </div>
                    </div>

                    {asrFormIsHttp ? (
                      <>
                        <p className="text-xs font-semibold text-slate-500 dark:text-slate-400 uppercase tracking-wider pt-2">本地断句参数</p>
                        <div className="grid grid-cols-2 gap-3">
                          <div>
                            <label className="block text-sm font-medium text-slate-700 dark:text-slate-300 mb-1.5">Silence Duration (ms)</label>
                            <input type="number" value={asrForm.turnDetectionSilenceDurationMs || 0} onChange={(e) => setAsrForm(f => ({ ...f, turnDetectionSilenceDurationMs: Number(e.target.value) }))}
                              className="w-full px-4 py-2.5 rounded-xl border border-slate-200 dark:border-slate-600 bg-white dark:bg-slate-700 text-sm text-slate-900 dark:text-white focus:outline-none focus:ring-2 focus:ring-primary-500/50 focus:border-primary-400 transition-shadow" />
                          </div>
                          <div>
                            <label className="block text-sm font-medium text-slate-700 dark:text-slate-300 mb-1.5">能量阈值 (0~1)</label>
                            <input type="number" step="0.001" min="0" max="1" value={asrForm.vadEnergyThreshold || 0} onChange={(e) => setAsrForm(f => ({ ...f, vadEnergyThreshold: Number(e.target.value) }))}
                              className="w-full px-4 py-2.5 rounded-xl border border-slate-200 dark:border-slate-600 bg-white dark:bg-slate-700 text-sm text-slate-900 dark:text-white focus:outline-none focus:ring-2 focus:ring-primary-500/50 focus:border-primary-400 transition-shadow" />
                          </div>
                        </div>
                        <div className="grid grid-cols-2 gap-3">
                          <div>
                            <label className="block text-sm font-medium text-slate-700 dark:text-slate-300 mb-1.5">最短有效语音 (ms)</label>
                            <input type="number" value={asrForm.vadMinSpeechMs || 0} onChange={(e) => setAsrForm(f => ({ ...f, vadMinSpeechMs: Number(e.target.value) }))}
                              className="w-full px-4 py-2.5 rounded-xl border border-slate-200 dark:border-slate-600 bg-white dark:bg-slate-700 text-sm text-slate-900 dark:text-white focus:outline-none focus:ring-2 focus:ring-primary-500/50 focus:border-primary-400 transition-shadow" />
                          </div>
                          <div>
                            <label className="block text-sm font-medium text-slate-700 dark:text-slate-300 mb-1.5">单段最长 (ms)</label>
                            <input type="number" value={asrForm.vadMaxSegmentMs || 0} onChange={(e) => setAsrForm(f => ({ ...f, vadMaxSegmentMs: Number(e.target.value) }))}
                              className="w-full px-4 py-2.5 rounded-xl border border-slate-200 dark:border-slate-600 bg-white dark:bg-slate-700 text-sm text-slate-900 dark:text-white focus:outline-none focus:ring-2 focus:ring-primary-500/50 focus:border-primary-400 transition-shadow" />
                          </div>
                        </div>
                        <p className="text-xs text-slate-500 dark:text-slate-400">
                          静音多久判为一段结束；能量阈值越小越灵敏，环境噪音大误触发时调大。该协议只有定稿字幕：说完一段后才显示识别结果，没有实时增量。
                        </p>
                      </>
                    ) : (
                      <>
                        <p className="text-xs font-semibold text-slate-500 dark:text-slate-400 uppercase tracking-wider pt-2">VAD 参数</p>
                        <div className="grid grid-cols-2 gap-3">
                          <div>
                            <label className="block text-sm font-medium text-slate-700 dark:text-slate-300 mb-1.5">Turn Detection</label>
                            <select value={asrForm.enableTurnDetection ? 'true' : 'false'} onChange={(e) => setAsrForm(f => ({ ...f, enableTurnDetection: e.target.value === 'true' }))}
                              className="w-full px-4 py-2.5 rounded-xl border border-slate-200 dark:border-slate-600 bg-white dark:bg-slate-700 text-sm text-slate-900 dark:text-white focus:outline-none focus:ring-2 focus:ring-primary-500/50 focus:border-primary-400 transition-shadow">
                              <option value="true">Enabled</option>
                              <option value="false">Disabled</option>
                            </select>
                          </div>
                          <div>
                            <label className="block text-sm font-medium text-slate-700 dark:text-slate-300 mb-1.5">Detection Type</label>
                            <input type="text" value={asrForm.turnDetectionType || ''} onChange={(e) => setAsrForm(f => ({ ...f, turnDetectionType: e.target.value }))}
                              className="w-full px-4 py-2.5 rounded-xl border border-slate-200 dark:border-slate-600 bg-white dark:bg-slate-700 text-sm text-slate-900 dark:text-white focus:outline-none focus:ring-2 focus:ring-primary-500/50 focus:border-primary-400 transition-shadow" />
                          </div>
                        </div>
                        <div className="grid grid-cols-2 gap-3">
                          <div>
                            <label className="block text-sm font-medium text-slate-700 dark:text-slate-300 mb-1.5">Threshold</label>
                            <input type="number" step="0.1" value={asrForm.turnDetectionThreshold || 0} onChange={(e) => setAsrForm(f => ({ ...f, turnDetectionThreshold: Number(e.target.value) }))}
                              className="w-full px-4 py-2.5 rounded-xl border border-slate-200 dark:border-slate-600 bg-white dark:bg-slate-700 text-sm text-slate-900 dark:text-white focus:outline-none focus:ring-2 focus:ring-primary-500/50 focus:border-primary-400 transition-shadow" />
                          </div>
                          <div>
                            <label className="block text-sm font-medium text-slate-700 dark:text-slate-300 mb-1.5">Silence Duration (ms)</label>
                            <input type="number" value={asrForm.turnDetectionSilenceDurationMs || 0} onChange={(e) => setAsrForm(f => ({ ...f, turnDetectionSilenceDurationMs: Number(e.target.value) }))}
                              className="w-full px-4 py-2.5 rounded-xl border border-slate-200 dark:border-slate-600 bg-white dark:bg-slate-700 text-sm text-slate-900 dark:text-white focus:outline-none focus:ring-2 focus:ring-primary-500/50 focus:border-primary-400 transition-shadow" />
                          </div>
                        </div>
                      </>
                    )}
                  </div>
                ) : showVoiceModal === 'tts' ? (
                  <div className="space-y-4">
                    <p className="text-xs font-semibold text-slate-500 dark:text-slate-400 uppercase tracking-wider">连接配置</p>
                    <div>
                      <label className="block text-sm font-medium text-slate-700 dark:text-slate-300 mb-1.5">接入协议</label>
                      <select value={ttsForm.protocol ?? 'OPENAI'} onChange={(e) => switchTtsProtocol(e.target.value as TtsProtocol)}
                        className={INPUT_CLASS}>
                        <option value="OPENAI">OpenAI 兼容端点（/audio/speech）</option>
                        <option value="EDGE_TTS">微软 Edge 在线合成（免 API Key）</option>
                      </select>
                    </div>
                    {!ttsFormIsEdge && (
                      <div className="grid grid-cols-2 gap-3">
                        <div>
                          <label className="block text-sm font-medium text-slate-700 dark:text-slate-300 mb-1.5">Model</label>
                          <input type="text" value={ttsForm.model || ''} onChange={(e) => setTtsForm(f => ({ ...f, model: e.target.value }))}
                            className={INPUT_CLASS} />
                        </div>
                        <div>
                          <label className="block text-sm font-medium text-slate-700 dark:text-slate-300 mb-1.5">API Key <span className="text-slate-400 font-normal">(留空不改)</span></label>
                          <input type="password" value={ttsForm.apiKey || ''} onChange={(e) => setTtsForm(f => ({ ...f, apiKey: e.target.value }))}
                            placeholder="留空则保持原值"
                            className={INPUT_CLASS} />
                        </div>
                      </div>
                    )}

                    <p className="text-xs font-semibold text-slate-500 dark:text-slate-400 uppercase tracking-wider pt-2">语音参数</p>
                    {ttsFormIsEdge && (
                      <div>
                        <label className="block text-sm font-medium text-slate-700 dark:text-slate-300 mb-1.5">音色语言</label>
                        <select value={edgeVoiceLanguage} onChange={(e) => setEdgeVoiceLanguageOverride(e.target.value)} className={INPUT_CLASS}>
                          {(edgeVoiceLanguages.length > 0 ? edgeVoiceLanguages : [edgeVoiceLanguage]).map(language => (
                            <option key={language} value={language}>{languageDisplayName(language)}（{language}）</option>
                          ))}
                        </select>
                      </div>
                    )}
                    <div className="grid grid-cols-2 gap-3">
                      <div>
                        <label className="block text-sm font-medium text-slate-700 dark:text-slate-300 mb-1.5">Voice</label>
                        {ttsFormIsEdge && visibleEdgeVoices.length > 0 ? (
                          <select value={ttsForm.voice || ''} onChange={(e) => setTtsForm(f => ({ ...f, voice: e.target.value }))}
                            className={INPUT_CLASS}>
                            {!visibleEdgeVoices.some(voice => voice.shortName === ttsForm.voice) && (
                              <option value={ttsForm.voice || DEFAULT_EDGE_VOICE}>{ttsForm.voice || DEFAULT_EDGE_VOICE}</option>
                            )}
                            {visibleEdgeVoices.map(voice => (
                              <option key={voice.shortName} value={voice.shortName}>
                                {voice.friendlyName || voice.shortName} · {genderLabel(voice.gender)}
                                {voice.status !== 'GA' ? '（预览）' : ''}
                              </option>
                            ))}
                          </select>
                        ) : (
                          <input type="text" value={ttsForm.voice || ''} onChange={(e) => setTtsForm(f => ({ ...f, voice: e.target.value }))}
                            placeholder={ttsFormIsEdge ? DEFAULT_EDGE_VOICE : undefined}
                            className={INPUT_CLASS} />
                        )}
                        {ttsFormIsEdge && (
                          <p className="mt-1 text-xs text-slate-400 dark:text-slate-500">
                            {edgeVoicesLoading
                              ? '正在加载音色列表…'
                              : selectedEdgeVoice
                                ? `${selectedEdgeVoice.shortName}${selectedEdgeVoice.personalityTags.length > 0 ? ` · ${selectedEdgeVoice.personalityTags.join(' / ')}` : ''}`
                                : edgeVoices
                                  ? '该语言下没有可用音色，可直接手输音色名'
                                  : '音色列表暂不可用，可直接手输音色名'}
                          </p>
                        )}
                      </div>
                      <div>
                        <label className="block text-sm font-medium text-slate-700 dark:text-slate-300 mb-1.5">Speed</label>
                        <input type="number" step="0.1" value={ttsForm.speed || 0} onChange={(e) => setTtsForm(f => ({ ...f, speed: Number(e.target.value) }))}
                          className={INPUT_CLASS} />
                      </div>
                    </div>
                    <p className="text-xs text-slate-400 dark:text-slate-500">输出为 PCM 24 kHz 16 位单声道</p>
                  </div>
                ) : (
                  <div className="space-y-4">
                    <p className="text-xs font-semibold text-slate-500 dark:text-slate-400 uppercase tracking-wider">连接配置</p>
                    <div>
                      <label className="block text-sm font-medium text-slate-700 dark:text-slate-300 mb-1.5">Base URL</label>
                      <input type="text" value={realtimeForm.baseUrl || ''} onChange={(e) => setRealtimeForm(f => ({ ...f, baseUrl: e.target.value }))}
                        placeholder="https://api.openai.com"
                        className="w-full px-4 py-2.5 rounded-xl border border-slate-200 dark:border-slate-600 bg-white dark:bg-slate-700 text-sm text-slate-900 dark:text-white focus:outline-none focus:ring-2 focus:ring-primary-500/50 focus:border-primary-400 transition-shadow" />
                    </div>
                    <div className="grid grid-cols-2 gap-3">
                      <div>
                        <label className="block text-sm font-medium text-slate-700 dark:text-slate-300 mb-1.5">全双工模型</label>
                        <input type="text" value={realtimeForm.model || ''} onChange={(e) => setRealtimeForm(f => ({ ...f, model: e.target.value }))}
                          placeholder="gpt-realtime"
                          className="w-full px-4 py-2.5 rounded-xl border border-slate-200 dark:border-slate-600 bg-white dark:bg-slate-700 text-sm text-slate-900 dark:text-white focus:outline-none focus:ring-2 focus:ring-primary-500/50 focus:border-primary-400 transition-shadow" />
                      </div>
                      <div>
                        <label className="block text-sm font-medium text-slate-700 dark:text-slate-300 mb-1.5">API Key <span className="text-slate-400 font-normal">(留空不改)</span></label>
                        <input type="password" value={realtimeForm.apiKey || ''} onChange={(e) => setRealtimeForm(f => ({ ...f, apiKey: e.target.value }))}
                          placeholder="留空则保持原值"
                          className="w-full px-4 py-2.5 rounded-xl border border-slate-200 dark:border-slate-600 bg-white dark:bg-slate-700 text-sm text-slate-900 dark:text-white focus:outline-none focus:ring-2 focus:ring-primary-500/50 focus:border-primary-400 transition-shadow" />
                      </div>
                    </div>

                    <p className="text-xs font-semibold text-slate-500 dark:text-slate-400 uppercase tracking-wider pt-2">语音参数</p>
                    <div className="grid grid-cols-2 gap-3">
                      <div>
                        <label className="block text-sm font-medium text-slate-700 dark:text-slate-300 mb-1.5">音色 Voice</label>
                        <input type="text" value={realtimeForm.voice || ''} onChange={(e) => setRealtimeForm(f => ({ ...f, voice: e.target.value }))}
                          placeholder="alloy"
                          className="w-full px-4 py-2.5 rounded-xl border border-slate-200 dark:border-slate-600 bg-white dark:bg-slate-700 text-sm text-slate-900 dark:text-white focus:outline-none focus:ring-2 focus:ring-primary-500/50 focus:border-primary-400 transition-shadow" />
                      </div>
                      <div>
                        <label className="block text-sm font-medium text-slate-700 dark:text-slate-300 mb-1.5">转写模型</label>
                        <input type="text" value={realtimeForm.transcriptionModel || ''} onChange={(e) => setRealtimeForm(f => ({ ...f, transcriptionModel: e.target.value }))}
                          placeholder="gpt-4o-transcribe"
                          className="w-full px-4 py-2.5 rounded-xl border border-slate-200 dark:border-slate-600 bg-white dark:bg-slate-700 text-sm text-slate-900 dark:text-white focus:outline-none focus:ring-2 focus:ring-primary-500/50 focus:border-primary-400 transition-shadow" />
                      </div>
                    </div>

                    <p className="text-xs font-semibold text-slate-500 dark:text-slate-400 uppercase tracking-wider pt-2">VAD 与语言</p>
                    <div className="grid grid-cols-2 gap-3">
                      <div>
                        <label className="block text-sm font-medium text-slate-700 dark:text-slate-300 mb-1.5">语言</label>
                        <input type="text" value={realtimeForm.language || ''} onChange={(e) => setRealtimeForm(f => ({ ...f, language: e.target.value }))}
                          placeholder="zh"
                          className="w-full px-4 py-2.5 rounded-xl border border-slate-200 dark:border-slate-600 bg-white dark:bg-slate-700 text-sm text-slate-900 dark:text-white focus:outline-none focus:ring-2 focus:ring-primary-500/50 focus:border-primary-400 transition-shadow" />
                      </div>
                      <div>
                        <label className="block text-sm font-medium text-slate-700 dark:text-slate-300 mb-1.5">Turn Detection Type</label>
                        <input type="text" value={realtimeForm.turnDetectionType || ''} onChange={(e) => setRealtimeForm(f => ({ ...f, turnDetectionType: e.target.value }))}
                          placeholder="server_vad"
                          className="w-full px-4 py-2.5 rounded-xl border border-slate-200 dark:border-slate-600 bg-white dark:bg-slate-700 text-sm text-slate-900 dark:text-white focus:outline-none focus:ring-2 focus:ring-primary-500/50 focus:border-primary-400 transition-shadow" />
                      </div>
                    </div>
                    <div className="grid grid-cols-2 gap-3">
                      <div>
                        <label className="block text-sm font-medium text-slate-700 dark:text-slate-300 mb-1.5">VAD Threshold</label>
                        <input type="number" step="0.1" value={realtimeForm.turnDetectionThreshold ?? 0} onChange={(e) => setRealtimeForm(f => ({ ...f, turnDetectionThreshold: Number(e.target.value) }))}
                          className="w-full px-4 py-2.5 rounded-xl border border-slate-200 dark:border-slate-600 bg-white dark:bg-slate-700 text-sm text-slate-900 dark:text-white focus:outline-none focus:ring-2 focus:ring-primary-500/50 focus:border-primary-400 transition-shadow" />
                      </div>
                      <div>
                        <label className="block text-sm font-medium text-slate-700 dark:text-slate-300 mb-1.5">静音判定 (ms)</label>
                        <input type="number" value={realtimeForm.turnDetectionSilenceDurationMs ?? 0} onChange={(e) => setRealtimeForm(f => ({ ...f, turnDetectionSilenceDurationMs: Number(e.target.value) }))}
                          className="w-full px-4 py-2.5 rounded-xl border border-slate-200 dark:border-slate-600 bg-white dark:bg-slate-700 text-sm text-slate-900 dark:text-white focus:outline-none focus:ring-2 focus:ring-primary-500/50 focus:border-primary-400 transition-shadow" />
                      </div>
                    </div>
                    <label className="flex items-center gap-2 text-sm text-slate-700 dark:text-slate-300">
                      <input type="checkbox" checked={realtimeForm.enabled ?? false} onChange={(e) => setRealtimeForm(f => ({ ...f, enabled: e.target.checked }))} />
                      启用全双工语音模式
                    </label>
                    <p className="text-xs text-slate-400 dark:text-slate-500">Base URL 为 OpenAI API 根地址（可带 /v1）；临时凭证经服务端签发，浏览器通过 WebRTC 直连上游。</p>
                  </div>
                )}

                {/* Modal actions */}
                <div className="flex gap-3 justify-end mt-6">
                  <motion.button
                    onClick={() => setShowVoiceModal(null)}
                    disabled={voiceSaving}
                    className="px-5 py-2.5 border border-slate-200 dark:border-slate-600 text-slate-600 dark:text-slate-300 rounded-xl font-medium text-sm hover:bg-slate-50 dark:hover:bg-slate-700 transition-all disabled:opacity-50 disabled:cursor-not-allowed"
                    whileHover={{ scale: 1.02 }}
                    whileTap={{ scale: 0.98 }}
                  >
                    取消
                  </motion.button>
                  <motion.button
                    onClick={showVoiceModal === 'asr'
                      ? handleSaveAsr
                      : showVoiceModal === 'tts'
                        ? handleSaveTts
                        : handleSaveRealtime}
                    disabled={voiceSaving}
                    className="px-5 py-2.5 text-white rounded-xl font-semibold text-sm bg-gradient-to-r from-primary-500 to-primary-600 shadow-lg shadow-primary-500/25 hover:from-primary-600 hover:to-primary-700 transition-all disabled:opacity-50 disabled:cursor-not-allowed"
                    whileHover={{ scale: 1.02 }}
                    whileTap={{ scale: 0.98 }}
                  >
                    {voiceSaving ? (
                      <span className="flex items-center gap-2">
                        <Loader2 className="w-4 h-4 animate-spin" />
                        保存中...
                      </span>
                    ) : (
                      '保存'
                    )}
                  </motion.button>
                </div>
              </motion.div>
            </div>
          </>
        )}
      </AnimatePresence>

      <ConfirmDialog
        open={pendingDefaultProviderId !== null}
        title="设为默认聊天服务"
        message={`确定要将 "${pendingDefaultProviderId ?? ''}" 设为默认聊天服务吗？该操作不会改变知识库使用的向量模型。`}
        confirmText="确认设置"
        cancelText="取消"
        loading={settingDefault}
        onConfirm={handleConfirmSetDefault}
        onCancel={() => {
          if (!settingDefault) {
            setPendingDefaultProviderId(null);
          }
        }}
      />

      <ConfirmDialog
        open={pendingDefaultEmbeddingProviderId !== null}
        title="设为默认向量服务"
        message={`确定要将 "${pendingDefaultEmbeddingProviderId ?? ''}" 的向量模型 "${pendingEmbeddingProvider?.embeddingModel ?? ''}"（${pendingEmbeddingProvider?.embeddingDimensions ?? 1024}维）设为知识库默认向量服务吗？后台将为已有分块生成新向量，全部就绪后自动切换。再次选择原服务可恢复旧索引。`}
        confirmText="确认设置"
        cancelText="取消"
        loading={settingEmbeddingDefault}
        onConfirm={handleConfirmSetEmbeddingDefault}
        onCancel={() => {
          if (!settingEmbeddingDefault) {
            setPendingDefaultEmbeddingProviderId(null);
          }
        }}
      />

      {/* Delete confirmation dialog */}
      <AnimatePresence>
        {deleteConfirmId && (
          <>
            <motion.div
              initial={{ opacity: 0 }}
              animate={{ opacity: 1 }}
              exit={{ opacity: 0 }}
              onClick={() => setDeleteConfirmId(null)}
              className="fixed inset-0 bg-black/50 backdrop-blur-sm z-50"
            />
            <div className="fixed inset-0 z-50 flex items-center justify-center p-4">
              <motion.div
                initial={{ opacity: 0, scale: 0.95, y: 20 }}
                animate={{ opacity: 1, scale: 1, y: 0 }}
                exit={{ opacity: 0, scale: 0.95, y: 20 }}
                onClick={(e) => e.stopPropagation()}
                className="bg-white dark:bg-slate-800 rounded-2xl shadow-2xl max-w-md w-full p-6"
              >
                <h3 className="text-xl font-bold text-slate-900 dark:text-white mb-4">
                  删除 Provider
                </h3>
                <p className="text-slate-600 dark:text-slate-300 mb-6">
                  确定要删除 Provider &ldquo;{deleteConfirmId}&rdquo; 吗？删除后无法恢复。
                  如果有模块正在使用此 Provider，请先切换到其他 Provider。
                </p>
                <div className="flex gap-3 justify-end">
                  <motion.button
                    onClick={() => setDeleteConfirmId(null)}
                    disabled={deleting}
                    className="px-5 py-2.5 border border-slate-200 dark:border-slate-600
                      text-slate-600 dark:text-slate-300 rounded-xl font-medium text-sm
                      hover:bg-slate-50 dark:hover:bg-slate-700 transition-all
                      disabled:opacity-50 disabled:cursor-not-allowed"
                    whileHover={{ scale: 1.02 }}
                    whileTap={{ scale: 0.98 }}
                  >
                    取消
                  </motion.button>
                  <motion.button
                    onClick={handleDelete}
                    disabled={deleting}
                    className="px-5 py-2.5 text-white rounded-xl font-semibold text-sm
                      bg-gradient-to-r from-red-500 to-red-600
                      hover:from-red-600 hover:to-red-700
                      transition-all disabled:opacity-50 disabled:cursor-not-allowed"
                    whileHover={{ scale: 1.02 }}
                    whileTap={{ scale: 0.98 }}
                  >
                    {deleting ? (
                      <span className="flex items-center gap-2">
                        <Loader2 className="w-4 h-4 animate-spin" />
                        删除中...
                      </span>
                    ) : (
                      '确定删除'
                    )}
                  </motion.button>
                </div>
              </motion.div>
            </div>
          </>
        )}
      </AnimatePresence>

      {/* Toast notification */}
      <AnimatePresence>
        {toast && (
          <motion.div
            initial={{ opacity: 0, y: 50, x: '-50%' }}
            animate={{ opacity: 1, y: 0, x: '-50%' }}
            exit={{ opacity: 0, y: 50, x: '-50%' }}
            className={`fixed bottom-6 left-1/2 px-5 py-3 rounded-xl shadow-lg text-sm font-medium
              flex items-center gap-2 z-[60] ${
                toast.type === 'success'
                  ? 'bg-emerald-600 text-white'
                  : 'bg-red-600 text-white'
              }`}
          >
            {toast.type === 'success'
              ? <CheckCircle className="w-4 h-4" />
              : <XCircle className="w-4 h-4" />
            }
            {toast.message}
          </motion.div>
        )}
      </AnimatePresence>
    </div>
  );
}
