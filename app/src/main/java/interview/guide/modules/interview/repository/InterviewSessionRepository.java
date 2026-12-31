package interview.guide.modules.interview.repository;

import interview.guide.modules.interview.model.InterviewSessionEntity;
import interview.guide.modules.interview.model.InterviewSessionEntity.SessionStatus;
import interview.guide.modules.interview.model.SessionListItemDTO;
import interview.guide.modules.resume.model.ResumeEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * 面试会话Repository
 */
@Repository
public interface InterviewSessionRepository extends JpaRepository<InterviewSessionEntity, Long> {

    /**
     * 根据会话ID查找（异步评估等内部链路使用，消息由服务端产生）
     */
    Optional<InterviewSessionEntity> findBySessionId(String sessionId);

    /**
     * 根据会话ID和所属用户查找（用户请求链路必须使用，防止越权访问他人会话）
     */
    Optional<InterviewSessionEntity> findBySessionIdAndUserId(String sessionId, Long userId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM InterviewSessionEntity s WHERE s.sessionId = :sessionId AND s.userId = :userId")
    Optional<InterviewSessionEntity> findBySessionIdAndUserIdForUpdate(
        @Param("sessionId") String sessionId, @Param("userId") Long userId);

    Optional<InterviewSessionEntity> findByRequestIdAndUserId(String requestId, Long userId);

    /**
     * 根据会话ID和所属用户查找（同时加载关联的简历）
     */
    @Query("SELECT s FROM InterviewSessionEntity s LEFT JOIN FETCH s.resume "
        + "WHERE s.sessionId = :sessionId AND s.userId = :userId")
    Optional<InterviewSessionEntity> findBySessionIdAndUserIdWithResume(
        @Param("sessionId") String sessionId, @Param("userId") Long userId);

    /**
     * 根据会话ID查找（同时加载关联的简历，异步链路使用）
     */
    @Query("SELECT s FROM InterviewSessionEntity s LEFT JOIN FETCH s.resume WHERE s.sessionId = :sessionId")
    Optional<InterviewSessionEntity> findBySessionIdWithResume(@Param("sessionId") String sessionId);

    /**
     * 根据简历查找所有面试记录
     */
    List<InterviewSessionEntity> findByResumeOrderByCreatedAtDesc(ResumeEntity resume);

    /**
     * 根据简历ID查找所有面试记录
     */
    List<InterviewSessionEntity> findByResumeIdOrderByCreatedAtDesc(Long resumeId);

    /**
     * 根据简历ID查找最近的面试记录（用于历史题去重）
     */
    List<InterviewSessionEntity> findTop10ByResumeIdOrderByCreatedAtDesc(Long resumeId);

    /**
     * 查找简历的未完成面试（CREATED或IN_PROGRESS状态）
     */
    Optional<InterviewSessionEntity> findFirstByResumeIdAndStatusInOrderByCreatedAtDesc(
        Long resumeId,
        List<SessionStatus> statuses
    );

    /**
     * 查找当前用户简历的未完成面试（CREATED或IN_PROGRESS状态）
     */
    Optional<InterviewSessionEntity> findFirstByResumeIdAndUserIdAndStatusInOrderByCreatedAtDesc(
        Long resumeId,
        Long userId,
        List<SessionStatus> statuses
    );

    /**
     * 根据简历ID和状态查找会话
     */
    Optional<InterviewSessionEntity> findByResumeIdAndStatusIn(
        Long resumeId,
        List<SessionStatus> statuses
    );

  /**
   * 查询指定用户的面试会话列表项（单条投影查询，不加载实体与题目/反馈等大字段）
   */
  @Query("""
      SELECT new interview.guide.modules.interview.model.SessionListItemDTO(
          s.sessionId,
          s.skillId,
          s.difficulty,
          s.resumeId,
          coalesce(s.totalQuestions, 0),
          s.status,
          s.evaluateStatus,
          s.evaluateError,
          s.overallScore,
          s.sourceType,
          s.knowledgeBaseId,
          s.interviewCategory,
          s.customPositionName,
          s.createdAt,
          s.completedAt)
      FROM InterviewSessionEntity s
      WHERE s.userId = :userId
      ORDER BY s.createdAt DESC, s.id DESC
      """)
  List<SessionListItemDTO> findAllListItems(@Param("userId") Long userId);

    /**
     * 根据 skillId 查找当前用户最近的面试记录（用于通用模式历史题去重）
     */
    List<InterviewSessionEntity> findTop10ByUserIdAndSkillIdOrderByCreatedAtDesc(Long userId, String skillId);

    /**
     * 根据 resumeId + skillId 查找最近的面试记录（精确匹配）
     */
    List<InterviewSessionEntity> findTop10ByResumeIdAndSkillIdOrderByCreatedAtDesc(Long resumeId, String skillId);
}
