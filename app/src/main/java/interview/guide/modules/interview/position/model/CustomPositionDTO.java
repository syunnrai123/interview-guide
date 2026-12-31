package interview.guide.modules.interview.position.model;

import interview.guide.modules.interview.skill.InterviewSkillService.CategoryDTO;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 自定义职位 DTO（返回给前端）
 */
public record CustomPositionDTO(
    Long id,
    String name,
    String jdText,
    List<CategoryDTO> categories,
    LocalDateTime createdAt
) {
    public static CustomPositionDTO from(CustomPositionEntity entity, List<CategoryDTO> categories) {
        return new CustomPositionDTO(
            entity.getId(),
            entity.getName(),
            entity.getJdText(),
            categories,
            entity.getCreatedAt()
        );
    }
}
