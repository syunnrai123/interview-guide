package interview.guide.modules.knowledgebase.repository;

import interview.guide.modules.knowledgebase.model.RagChatSessionEntity;
import interview.guide.modules.knowledgebase.model.RagChatSessionEntity.SessionStatus;
import interview.guide.modules.knowledgebase.model.RagChatSessionListRowDTO;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/** 
 * RAG聊天会话Repository
 */
@Repository
public interface RagChatSessionRepository extends JpaRepository<RagChatSessionEntity, Long> {

    /**
     * 按更新时间倒序获取当前用户的活跃会话
     */
    List<RagChatSessionEntity> findByUserIdAndStatusOrderByUpdatedAtDesc(Long userId, SessionStatus status);

    /**
     * 获取当前用户的所有会话（按更新时间倒序）
     */
    List<RagChatSessionEntity> findByUserIdOrderByUpdatedAtDesc(Long userId);

    /**
     * 根据ID和所属用户查找会话（用户请求链路必须使用，防止越权访问他人会话）
     */
    Optional<RagChatSessionEntity> findByIdAndUserId(Long id, Long userId);

    /**
     * 获取当前用户的会话列表查询行（单条 JPQL 投影，按置顶状态、更新时间、会话 ID 排序，知识库按 ID 升序）
     */
    @Query("""
        SELECT new interview.guide.modules.knowledgebase.model.RagChatSessionListRowDTO(
            s.id, s.title, s.messageCount, s.updatedAt, coalesce(s.isPinned, false), k.name)
        FROM RagChatSessionEntity s
        LEFT JOIN s.knowledgeBases k
        WHERE s.userId = :userId
        ORDER BY coalesce(s.isPinned, false) DESC, s.updatedAt DESC NULLS LAST, s.id DESC, k.id ASC
        """)
    List<RagChatSessionListRowDTO> findAllSessionListRows(@Param("userId") Long userId);

    /** 删除指定知识库的关联，保留会话、历史消息及其余知识库。 */
    @Modifying
    @Query(value = "DELETE FROM rag_session_knowledge_bases WHERE knowledge_base_id = :kbId",
        nativeQuery = true)
    int deleteKnowledgeBaseLinks(@Param("kbId") Long knowledgeBaseId);

    /**
     * 获取当前用户的会话详情（带消息列表和知识库）
     * 注意：使用 DISTINCT 避免笛卡尔积导致的重复数据
     */
    @Query("SELECT DISTINCT s FROM RagChatSessionEntity s LEFT JOIN FETCH s.knowledgeBases "
        + "WHERE s.id = :id AND s.userId = :userId")
    Optional<RagChatSessionEntity> findByIdAndUserIdWithMessagesAndKnowledgeBases(
        @Param("id") Long id, @Param("userId") Long userId);

    /**
     * 获取当前用户的会话（带知识库，不带消息）
     */
    @Query("SELECT s FROM RagChatSessionEntity s LEFT JOIN FETCH s.knowledgeBases "
        + "WHERE s.id = :id AND s.userId = :userId")
    Optional<RagChatSessionEntity> findByIdAndUserIdWithKnowledgeBases(
        @Param("id") Long id, @Param("userId") Long userId);

    /**
     * 获取会话详情（带消息列表和知识库，异步链路使用）
     * 注意：使用 DISTINCT 避免笛卡尔积导致的重复数据
     */
    @Query("SELECT DISTINCT s FROM RagChatSessionEntity s LEFT JOIN FETCH s.knowledgeBases WHERE s.id = :id")
    Optional<RagChatSessionEntity> findByIdWithMessagesAndKnowledgeBases(@Param("id") Long id);

    /**
     * 获取会话（带知识库，不带消息，异步链路使用）
     */
    @Query("SELECT s FROM RagChatSessionEntity s LEFT JOIN FETCH s.knowledgeBases WHERE s.id = :id")
    Optional<RagChatSessionEntity> findByIdWithKnowledgeBases(@Param("id") Long id);
}
