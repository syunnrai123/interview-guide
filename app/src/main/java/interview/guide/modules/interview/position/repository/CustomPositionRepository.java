package interview.guide.modules.interview.position.repository;

import interview.guide.modules.interview.position.model.CustomPositionEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface CustomPositionRepository extends JpaRepository<CustomPositionEntity, Long> {

    /**
     * 查找当前用户的所有自定义职位（最新在前）
     */
    List<CustomPositionEntity> findByUserIdOrderByCreatedAtDesc(Long userId);

    /**
     * 根据ID和所属用户查找（用户请求链路必须使用，防止越权访问他人职位）
     */
    Optional<CustomPositionEntity> findByIdAndUserId(Long id, Long userId);

    /**
     * 统计当前用户的自定义职位数量（数量上限校验）
     */
    long countByUserId(Long userId);
}
