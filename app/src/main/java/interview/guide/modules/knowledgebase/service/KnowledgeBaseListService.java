package interview.guide.modules.knowledgebase.service;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.infrastructure.file.FileStorageService;
import interview.guide.infrastructure.mapper.KnowledgeBaseMapper;
import interview.guide.modules.knowledgebase.model.KnowledgeBaseEntity;
import interview.guide.modules.knowledgebase.model.KnowledgeBaseListItemDTO;
import interview.guide.modules.knowledgebase.model.KnowledgeBaseNameDTO;
import interview.guide.modules.knowledgebase.model.KnowledgeBaseStatsDTO;
import interview.guide.modules.knowledgebase.model.KnowledgeBaseStatsSummaryDTO;
import interview.guide.modules.knowledgebase.model.RagChatMessageEntity.MessageType;
import interview.guide.modules.knowledgebase.model.VectorStatus;
import interview.guide.modules.knowledgebase.repository.KnowledgeBaseRepository;
import interview.guide.modules.knowledgebase.repository.RagChatMessageRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 知识库查询服务
 * 负责当前用户知识库列表和详情的查询
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KnowledgeBaseListService {

    private final KnowledgeBaseRepository knowledgeBaseRepository;
    private final RagChatMessageRepository ragChatMessageRepository;
    private final KnowledgeBaseMapper knowledgeBaseMapper;
    private final FileStorageService fileStorageService;

    /**
     * 获取当前用户的知识库列表（支持状态过滤和排序）
     *
     * @param userId 当前登录用户ID
     * @param vectorStatus 向量化状态，null 表示不过滤
     * @param sortBy 排序字段，null 或 "time" 表示按时间排序
     * @return 知识库列表
     */
    public List<KnowledgeBaseListItemDTO> listKnowledgeBases(Long userId, VectorStatus vectorStatus, String sortBy) {
        List<KnowledgeBaseEntity> entities;

        // 如果指定了状态，按状态过滤
        if (vectorStatus != null) {
            entities = knowledgeBaseRepository.findByUserIdAndVectorStatusOrderByUploadedAtDesc(userId, vectorStatus);
        } else {
            // 否则获取当前用户的所有知识库
            entities = knowledgeBaseRepository.findByUserIdOrderByUploadedAtDesc(userId);
        }

        // 如果指定了排序字段，在内存中排序
        if (sortBy != null && !sortBy.isBlank() && !sortBy.equalsIgnoreCase("time")) {
            entities = sortEntities(entities, sortBy);
        }

        return knowledgeBaseMapper.toListItemDTOList(entities);
    }

    /**
     * 根据ID和所属用户获取知识库详情
     */
    public Optional<KnowledgeBaseListItemDTO> getKnowledgeBase(Long userId, Long id) {
        return knowledgeBaseRepository.findByIdAndUserId(id, userId)
            .map(knowledgeBaseMapper::toListItemDTO);
    }

    /**
     * 根据ID和所属用户获取知识库实体（用于删除等操作）
     */
    public Optional<KnowledgeBaseEntity> getKnowledgeBaseEntity(Long userId, Long id) {
        return knowledgeBaseRepository.findByIdAndUserId(id, userId);
    }

    /**
     * 根据ID和所属用户获取知识库实体，不存在时抛出业务异常
     */
    public KnowledgeBaseEntity requireOwnedKnowledgeBase(Long userId, Long id) {
        return knowledgeBaseRepository.findByIdAndUserId(id, userId)
            .orElseThrow(() -> new BusinessException(ErrorCode.KNOWLEDGE_BASE_NOT_FOUND, "知识库不存在"));
    }

    /**
     * 校验知识库 ID 列表全部属于当前用户（批量单次查询），任一不存在或越权时抛出异常。
     */
    public void requireAllOwned(Long userId, List<Long> knowledgeBaseIds) {
        if (knowledgeBaseIds == null || knowledgeBaseIds.isEmpty()) {
            throw new BusinessException(ErrorCode.KNOWLEDGE_BASE_NOT_FOUND, "知识库不存在");
        }
        List<Long> distinctIds = knowledgeBaseIds.stream().filter(Objects::nonNull).distinct().toList();
        if (distinctIds.isEmpty()
            || distinctIds.size() != knowledgeBaseRepository.countByIdInAndUserId(distinctIds, userId)) {
            throw new BusinessException(ErrorCode.KNOWLEDGE_BASE_NOT_FOUND, "知识库不存在");
        }
    }

    /**
     * 根据ID列表获取知识库名称列表
     * 按去重后的ID做一次批量查询，再按原输入顺序还原：重复ID重复返回，查不到或为null的ID以"未知知识库"占位
     */
    public List<String> getKnowledgeBaseNames(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        List<Long> distinctIds = ids.stream().filter(Objects::nonNull).distinct().toList();
        if (distinctIds.isEmpty()) {
            return Collections.nCopies(ids.size(), "未知知识库");
        }
        Map<Long, String> namesById = new HashMap<>();
        for (KnowledgeBaseNameDTO row : knowledgeBaseRepository.findNamesByIdIn(distinctIds)) {
            namesById.put(row.id(), row.name());
        }
        return ids.stream()
            .map(id -> namesById.getOrDefault(id, "未知知识库"))
            .toList();
    }

    // ========== 分类管理 ==========

    /**
     * 获取当前用户的所有分类
     */
    public List<String> getAllCategories(Long userId) {
        return knowledgeBaseRepository.findAllCategories(userId);
    }

    /**
     * 根据分类获取当前用户的知识库列表
     */
    public List<KnowledgeBaseListItemDTO> listByCategory(Long userId, String category) {
        List<KnowledgeBaseEntity> entities;
        if (category == null || category.isBlank()) {
            entities = knowledgeBaseRepository.findByUserIdAndCategoryIsNullOrderByUploadedAtDesc(userId);
        } else {
            entities = knowledgeBaseRepository.findByUserIdAndCategoryOrderByUploadedAtDesc(userId, category);
        }
        return knowledgeBaseMapper.toListItemDTOList(entities);
    }

    /**
     * 更新当前用户的知识库分类
     */
    @Transactional
    public void updateCategory(Long userId, Long id, String category) {
        KnowledgeBaseEntity entity = requireOwnedKnowledgeBase(userId, id);
        entity.setCategory(category != null && !category.isBlank() ? category : null);
        knowledgeBaseRepository.save(entity);
        log.info("更新知识库分类: id={}, category={}", id, category);
    }

    // ========== 搜索功能 ==========

    /**
     * 按关键词搜索当前用户的知识库
     */
    public List<KnowledgeBaseListItemDTO> search(Long userId, String keyword) {
        if (keyword == null || keyword.isBlank()) {
            return listKnowledgeBases(userId, null, null);
        }
        return knowledgeBaseMapper.toListItemDTOList(
            knowledgeBaseRepository.searchByKeyword(userId, keyword.trim())
        );
    }

    // ========== 排序功能 ==========

    /**
     * 在内存中对实体列表排序
     */
    private List<KnowledgeBaseEntity> sortEntities(List<KnowledgeBaseEntity> entities, String sortBy) {
        return switch (sortBy.toLowerCase()) {
            case "size" -> entities.stream()
                .sorted((a, b) -> Long.compare(b.getFileSize(), a.getFileSize()))
                .toList();
            case "access" -> entities.stream()
                .sorted((a, b) -> Integer.compare(b.getAccessCount(), a.getAccessCount()))
                .toList();
            case "question" -> entities.stream()
                .sorted((a, b) -> Integer.compare(b.getQuestionCount(), a.getQuestionCount()))
                .toList();
            default -> entities; // time 已经在数据库层面排序了
        };
    }

    // ========== 统计功能 ==========

    /**
     * 获取当前用户的知识库统计信息
     * 知识库侧指标由一条聚合查询取出；总提问次数从当前用户消息数统计，确保多知识库提问只算一次
     */
    public KnowledgeBaseStatsDTO getStatistics(Long userId) {
        KnowledgeBaseStatsSummaryDTO summary = knowledgeBaseRepository.aggregateStatistics(userId);
        return new KnowledgeBaseStatsDTO(
            summary.totalCount(),
            ragChatMessageRepository.countByTypeAndUserId(MessageType.USER, userId),  // 真正的提问次数
            summary.totalAccessCount(),
            summary.completedCount(),
            summary.processingCount()
        );
    }

    // ========== 下载功能 ==========

    /**
     * 下载当前用户的知识库文件
     */
    public byte[] downloadFile(Long userId, Long id) {
        KnowledgeBaseEntity entity = requireOwnedKnowledgeBase(userId, id);

        String storageKey = entity.getStorageKey();
        if (storageKey == null || storageKey.isBlank()) {
            throw new BusinessException(ErrorCode.STORAGE_DOWNLOAD_FAILED, "文件存储信息不存在");
        }

        log.info("下载知识库文件: id={}, filename={}", id, entity.getOriginalFilename());
        return fileStorageService.downloadFile(storageKey);
    }

    /**
     * 获取当前用户的知识库文件信息（用于下载）
     */
    public KnowledgeBaseEntity getEntityForDownload(Long userId, Long id) {
        return requireOwnedKnowledgeBase(userId, id);
    }
}
