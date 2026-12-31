import type { SkillDTO } from '../api/skill';

export function getTemplateName(skillId: string, skills: SkillDTO[], customPositionName?: string | null): string {
  if (customPositionName && customPositionName.trim()) {
    return customPositionName;
  }
  return skills.find(s => s.id === skillId)?.name || skillId;
}
