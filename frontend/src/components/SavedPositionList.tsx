import { X } from 'lucide-react';
import type { CustomPositionDTO } from '../api/customPosition';

interface SavedPositionListProps {
  positions: CustomPositionDTO[];
  selectedId?: number;
  onSelect: (position: CustomPositionDTO) => void;
  /** 提供时在职位项右上角显示删除入口（列表管理页使用） */
  onDelete?: (position: CustomPositionDTO) => void;
}

/** 已保存自定义职位的选择列表（chips），用于面试方向区域下方复用 */
export default function SavedPositionList({
  positions,
  selectedId,
  onSelect,
  onDelete,
}: SavedPositionListProps) {
  if (positions.length === 0) return null;

  return (
    <div className="mt-3">
      <p className="text-xs text-slate-400 dark:text-slate-500 mb-2">我的职位（保存后可直接复用）</p>
      <div className="flex flex-wrap gap-2">
        {positions.map(pos => {
          const selected = selectedId === pos.id;
          return (
            <div key={pos.id} className="relative group">
              <button
                onClick={() => onSelect(pos)}
                title={pos.jdText}
                className={`pl-3 pr-3 py-1.5 rounded-full border text-xs font-medium transition-all duration-200 max-w-[220px]
                  ${selected
                    ? 'border-primary-500 bg-primary-50/80 dark:bg-primary-900/20 text-primary-700 dark:text-primary-300'
                    : 'border-slate-200 dark:border-slate-700 bg-white dark:bg-slate-800 text-slate-600 dark:text-slate-300 hover:border-primary-300 dark:hover:border-primary-600'
                  }`}
              >
                <span className="block truncate">{pos.name}</span>
              </button>
              {onDelete && (
                <button
                  onClick={() => onDelete(pos)}
                  title={`删除「${pos.name}」`}
                  className="absolute -top-1.5 -right-1.5 w-4 h-4 rounded-full bg-slate-200 dark:bg-slate-600
                    text-slate-500 dark:text-slate-300 items-center justify-center hidden group-hover:flex
                    hover:bg-red-100 dark:hover:bg-red-900/50 hover:text-red-500 transition-colors"
                >
                  <X className="w-2.5 h-2.5" />
                </button>
              )}
            </div>
          );
        })}
      </div>
    </div>
  );
}
