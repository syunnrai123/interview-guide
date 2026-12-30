package interview.guide.modules.knowledgebase.service;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.common.transaction.TransactionalExecutor;
import interview.guide.infrastructure.file.FileStorageService;
import interview.guide.modules.knowledgebase.model.KnowledgeBaseEntity;
import interview.guide.modules.knowledgebase.repository.KnowledgeBaseQuestionRepository;
import interview.guide.modules.knowledgebase.repository.KnowledgeBaseRepository;
import interview.guide.modules.knowledgebase.repository.RagChatSessionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

@Slf4j
@Service
@RequiredArgsConstructor
public class KnowledgeBaseDeleteService {

  private final KnowledgeBaseRepository knowledgeBaseRepository;
  private final KnowledgeBaseQuestionRepository questionRepository;
  private final RagChatSessionRepository sessionRepository;
  private final KnowledgeBaseVectorService vectorService;
  private final KnowledgeBaseListService listService;
  private final FileStorageService storageService;
  private final TransactionalExecutor transactionalExecutor;

  public void deleteKnowledgeBase(Long userId, Long id) {
    // 校验知识库归属，越权访问时直接按不存在处理
    listService.requireOwnedKnowledgeBase(userId, id);

    String storageKey = transactionalExecutor.call(() -> deleteKnowledgeBaseRecords(id));

    vectorService.deleteByKnowledgeBaseId(id);
    try {
      storageService.deleteKnowledgeBase(storageKey);
    } catch (Exception e) {
      log.warn("知识库记录已删除，RustFS 文件清理失败: kbId={}, storageKey={}", id, storageKey, e);
    }

    log.info("知识库已删除: id={}, userId={}", id, userId);
  }

  private String deleteKnowledgeBaseRecords(Long id) {
    // 和题目生成完成时锁定同一行，避免清理题库后又有生成结果写入。
    KnowledgeBaseEntity kb = knowledgeBaseRepository.findByIdForUpdate(id)
        .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "知识库不存在"));

    questionRepository.deleteByKnowledgeBaseId(id);
    sessionRepository.deleteKnowledgeBaseLinks(id);
    knowledgeBaseRepository.delete(kb);
    return kb.getStorageKey();
  }
}
