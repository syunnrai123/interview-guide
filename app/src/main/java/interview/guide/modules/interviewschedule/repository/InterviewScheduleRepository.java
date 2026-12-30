package interview.guide.modules.interviewschedule.repository;

import interview.guide.modules.interviewschedule.model.InterviewScheduleEntity;
import interview.guide.modules.interviewschedule.model.InterviewStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Repository
public interface InterviewScheduleRepository extends JpaRepository<InterviewScheduleEntity, Long> {

    List<InterviewScheduleEntity> findByStatusAndInterviewTimeBefore(InterviewStatus status, LocalDateTime time);

    List<InterviewScheduleEntity> findByStatus(InterviewStatus status);

    List<InterviewScheduleEntity> findByInterviewTimeBetween(LocalDateTime start, LocalDateTime end);

    /**
     * 按状态查找当前用户的面试记录
     */
    List<InterviewScheduleEntity> findByUserIdAndStatus(Long userId, InterviewStatus status);

    /**
     * 按时间区间查找当前用户的面试记录
     */
    List<InterviewScheduleEntity> findByUserIdAndInterviewTimeBetween(
        Long userId, LocalDateTime start, LocalDateTime end);

    /**
     * 查找当前用户的所有面试记录
     */
    List<InterviewScheduleEntity> findByUserIdOrderByIdDesc(Long userId);

    /**
     * 根据ID和所属用户查找面试记录（用户请求链路必须使用，防止越权访问他人日程）
     */
    Optional<InterviewScheduleEntity> findByIdAndUserId(Long id, Long userId);

    @Modifying
    @Query("UPDATE InterviewScheduleEntity e SET e.status = :newStatus WHERE e.status = :oldStatus AND e.interviewTime < :cutoff")
    int updateStatusByStatusAndInterviewTimeBefore(
        @Param("newStatus") InterviewStatus newStatus,
        @Param("oldStatus") InterviewStatus oldStatus,
        @Param("cutoff") LocalDateTime cutoff);
}
