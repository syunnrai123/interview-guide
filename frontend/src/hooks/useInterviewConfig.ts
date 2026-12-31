import { useState, useEffect } from 'react';
import { skillApi, type SkillDTO, type CategoryDTO } from '../api/skill';
import { customPositionApi, type CustomPositionDTO } from '../api/customPosition';
import { historyApi, type ResumeListItem } from '../api/history';
import { getSkillIcon } from '../utils/skillIcons';
import type { VoiceInterviewMode } from '../api/voiceInterview';

export type InterviewMode = 'text' | 'voice';
export type Difficulty = 'junior' | 'mid' | 'senior';

export const DIFFICULTY_OPTIONS: { value: Difficulty; label: string; desc: string }[] = [
  { value: 'junior', label: '校招', desc: '0-1 年' },
  { value: 'mid', label: '中级', desc: '1-3 年' },
  { value: 'senior', label: '高级', desc: '3 年+' },
];

export const CUSTOM_SKILL_ID = 'custom';
export const DEFAULT_SKILL_ID = 'java-backend';
export const DEFAULT_LLM_PROVIDER = '';
export const MIN_JD_LENGTH = 50;

export interface InterviewConfigState {
  mode: InterviewMode;
  /** 语音面试交互模式：PIPELINE=半双工（手动提交），FULL_DUPLEX=全双工（实时打断） */
  voiceMode: VoiceInterviewMode;
  skillId: string;
  difficulty: Difficulty;
  skills: SkillDTO[];
  loadingSkills: boolean;
  showMore: boolean;
  resumeId: number | undefined;
  resumes: ResumeListItem[];
  llmProvider: string;
  questionCount: number;
  plannedDuration: number;
  customJdText: string;
  parsedCustomJdText: string;
  customCategories: CategoryDTO[];
  parsingJd: boolean;
  jdNeedsReparse: boolean;
  isCustomStartDisabled: boolean;
  savedPositions: CustomPositionDTO[];
  selectedSavedPositionId: number | undefined;
  savedPositionName: string;
  savingPosition: boolean;
}

export function useInterviewConfig(options?: {
  defaultMode?: InterviewMode;
  defaultResumeId?: number;
  autoLoad?: boolean;
}) {
  const { defaultMode = 'text', defaultResumeId, autoLoad = true } = options ?? {};

  const [mode, setMode] = useState<InterviewMode>(defaultMode);
  const [voiceMode, setVoiceMode] = useState<VoiceInterviewMode>('PIPELINE');
  const [skillId, setSkillId] = useState(DEFAULT_SKILL_ID);
  const [difficulty, setDifficulty] = useState<Difficulty>('mid');
  const [skills, setSkills] = useState<SkillDTO[]>([]);
  const [loadingSkills, setLoadingSkills] = useState(false);
  const [showMore, setShowMore] = useState(false);
  const [resumeId, setResumeId] = useState<number | undefined>(undefined);
  const [resumes, setResumes] = useState<ResumeListItem[]>([]);
  const [questionCount, setQuestionCount] = useState<number>(6);
  const [plannedDuration, setPlannedDuration] = useState(30);
  const [llmProvider, setLlmProvider] = useState(DEFAULT_LLM_PROVIDER);
  const [customJdText, setCustomJdText] = useState('');
  const [parsedCustomJdText, setParsedCustomJdText] = useState('');
  const [customCategories, setCustomCategories] = useState<CategoryDTO[]>([]);
  const [parsingJd, setParsingJd] = useState(false);
  const [savedPositions, setSavedPositions] = useState<CustomPositionDTO[]>([]);
  const [selectedSavedPositionId, setSelectedSavedPositionId] = useState<number | undefined>(undefined);
  const [savedPositionName, setSavedPositionName] = useState('');
  const [savingPosition, setSavingPosition] = useState(false);

  const isCustomSkill = skillId === CUSTOM_SKILL_ID;
  const jdNeedsReparse = parsedCustomJdText.length > 0 && customJdText !== parsedCustomJdText;
  const isCustomStartDisabled = isCustomSkill
    && (customCategories.length === 0 || jdNeedsReparse || parsingJd);

  const loadSkills = async () => {
    setLoadingSkills(true);
    try {
      const data = await skillApi.listSkills();
      setSkills(data);
      return data;
    } catch (err) {
      console.error('Failed to load skills:', err);
      return [];
    } finally {
      setLoadingSkills(false);
    }
  };

  const loadResumes = async () => {
    try {
      const data = await historyApi.getResumes();
      setResumes(data);
    } catch (err) {
      console.error('Failed to load resumes:', err);
    }
  };

  const loadSavedPositions = async () => {
    try {
      const data = await customPositionApi.list();
      setSavedPositions(data);
    } catch (err) {
      console.error('Failed to load custom positions:', err);
    }
  };

  /** 切换面试方向：预设方向或空白自定义入口时，清除已保存职位的选中态 */
  const selectSkill = (id: string) => {
    setSkillId(id);
    setSelectedSavedPositionId(undefined);
  };

  /** 选中已保存的自定义职位：直接填充 JD 与分类，无需重新解析 */
  const selectSavedPosition = (position: CustomPositionDTO) => {
    setSkillId(CUSTOM_SKILL_ID);
    setSelectedSavedPositionId(position.id);
    setCustomJdText(position.jdText);
    setParsedCustomJdText(position.jdText);
    setCustomCategories(position.categories);
  };

  /** 从 JD 提取默认职位名：取首个非空行并截断 */
  const deriveDefaultPositionName = (jd: string): string => {
    const firstLine = jd.split('\n').map(l => l.trim()).find(Boolean) ?? '';
    return firstLine.length > 40 ? `${firstLine.slice(0, 40)}...` : firstLine;
  };

  const handleParseJd = async () => {
    if (!customJdText || customJdText.length < MIN_JD_LENGTH) {
      alert(`JD 内容太少（至少 ${MIN_JD_LENGTH} 字），请补充后重试`);
      return;
    }
    setParsingJd(true);
    try {
      const categories = await skillApi.parseJd(customJdText);
      setCustomCategories(categories);
      setParsedCustomJdText(customJdText);
      // 新解析的是临时 JD，脱离已保存职位的选中态；预填默认名称便于保存
      setSelectedSavedPositionId(undefined);
      setSavedPositionName(deriveDefaultPositionName(customJdText));
    } catch {
      alert('JD 解析失败，请重试或选择预设主题');
    } finally {
      setParsingJd(false);
    }
  };

  /** 保存当前解析结果为自定义职位，保存成功后直接选中以便复用 */
  const handleSavePosition = async () => {
    if (!parsedCustomJdText || customCategories.length === 0) {
      return;
    }
    setSavingPosition(true);
    try {
      const name = savedPositionName.trim() || deriveDefaultPositionName(parsedCustomJdText);
      const created = await customPositionApi.create({
        name,
        jdText: parsedCustomJdText,
        categories: customCategories,
      });
      setSavedPositions(prev => [created, ...prev]);
      setSelectedSavedPositionId(created.id);
      setSavedPositionName('');
    } catch {
      alert('保存职位失败，请稍后重试');
    } finally {
      setSavingPosition(false);
    }
  };

  const handleDeleteSavedPosition = async (position: CustomPositionDTO) => {
    try {
      await customPositionApi.remove(position.id);
      setSavedPositions(prev => prev.filter(p => p.id !== position.id));
      if (selectedSavedPositionId === position.id) {
        setSelectedSavedPositionId(undefined);
      }
    } catch {
      alert('删除职位失败，请稍后重试');
    }
  };

  useEffect(() => {
    if (autoLoad) {
      setMode(defaultMode);
      if (defaultResumeId != null) {
        setResumeId(defaultResumeId);
        setShowMore(true);
      }
      loadSkills();
      loadResumes();
      loadSavedPositions();
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [autoLoad, defaultMode, defaultResumeId]);

  return {
    // State
    mode, setMode,
    voiceMode, setVoiceMode,
    skillId, setSkillId,
    selectSkill,
    difficulty, setDifficulty,
    skills, setSkills,
    loadingSkills,
    showMore, setShowMore,
    resumeId, setResumeId,
    resumes,
    questionCount, setQuestionCount,
    plannedDuration, setPlannedDuration,
    llmProvider, setLlmProvider,
    customJdText, setCustomJdText,
    parsedCustomJdText,
    customCategories,
    parsingJd,
    jdNeedsReparse,
    isCustomStartDisabled,
    isCustomSkill,
    savedPositions,
    selectedSavedPositionId,
    savedPositionName, setSavedPositionName,
    savingPosition,
    // Actions
    loadSkills,
    loadResumes,
    loadSavedPositions,
    handleParseJd,
    handleSavePosition,
    handleDeleteSavedPosition,
    selectSavedPosition,
    // Helpers
    getSkillIcon,
    get selectedSkill() { return skills.find(s => s.id === skillId); },
  };
}
