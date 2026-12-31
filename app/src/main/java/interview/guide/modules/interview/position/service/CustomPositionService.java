package interview.guide.modules.interview.position.service;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.interview.position.model.CreateCustomPositionRequest;
import interview.guide.modules.interview.position.model.CustomPositionDTO;
import interview.guide.modules.interview.position.model.CustomPositionEntity;
import interview.guide.modules.interview.position.repository.CustomPositionRepository;
import interview.guide.modules.interview.skill.InterviewSkillService.CategoryDTO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

/**
 * 自定义职位管理服务：保存 JD 解析结果，创建面试时直接复用
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CustomPositionService {

    /** 与 JD 解析接口的最小长度限制保持一致 */
    private static final int MIN_JD_LENGTH = 50;
    private static final int MAX_POSITIONS_PER_USER = 30;

    private final CustomPositionRepository customPositionRepository;
    private final ObjectMapper objectMapper;

    /**
     * 创建面试复用职位时的数据视图（已反序列化分类）
     */
    public record CustomPositionData(Long id, String name, String jdText, List<CategoryDTO> categories) {}

    @Transactional(readOnly = true)
    public List<CustomPositionDTO> list(Long userId) {
        return customPositionRepository.findByUserIdOrderByCreatedAtDesc(userId).stream()
            .map(entity -> CustomPositionDTO.from(entity, parseCategories(entity.getCategoriesJson())))
            .toList();
    }

    @Transactional(rollbackFor = Exception.class)
    public CustomPositionDTO create(Long userId, CreateCustomPositionRequest request) {
        if (request.jdText().length() < MIN_JD_LENGTH) {
            throw new BusinessException(ErrorCode.BAD_REQUEST,
                "JD 内容太少（至少 " + MIN_JD_LENGTH + " 字），无法保存");
        }
        if (customPositionRepository.countByUserId(userId) >= MAX_POSITIONS_PER_USER) {
            throw new BusinessException(ErrorCode.CUSTOM_POSITION_LIMIT_EXCEEDED,
                "最多保存 " + MAX_POSITIONS_PER_USER + " 个自定义职位，请先删除不再使用的职位");
        }

        CustomPositionEntity entity = new CustomPositionEntity();
        entity.setUserId(userId);
        entity.setName(request.name().trim());
        entity.setJdText(request.jdText());
        entity.setCategoriesJson(writeCategories(request.categories()));

        CustomPositionEntity saved = customPositionRepository.save(entity);
        log.info("保存自定义职位: id={}, userId={}, name={}, categories={}",
            saved.getId(), userId, saved.getName(), request.categories().size());
        return CustomPositionDTO.from(saved, request.categories());
    }

    @Transactional(rollbackFor = Exception.class)
    public void delete(Long userId, Long id) {
        CustomPositionEntity entity = getOwnedEntity(userId, id);
        customPositionRepository.delete(entity);
        log.info("删除自定义职位: id={}, userId={}", id, userId);
    }

    /**
     * 获取当前用户拥有的自定义职位数据（创建面试复用链路使用）
     */
    @Transactional(readOnly = true)
    public CustomPositionData getOwnedData(Long userId, Long id) {
        CustomPositionEntity entity = getOwnedEntity(userId, id);
        return new CustomPositionData(entity.getId(), entity.getName(),
            entity.getJdText(), parseCategories(entity.getCategoriesJson()));
    }

    private CustomPositionEntity getOwnedEntity(Long userId, Long id) {
        return customPositionRepository.findByIdAndUserId(id, userId)
            .orElseThrow(() -> new BusinessException(ErrorCode.CUSTOM_POSITION_NOT_FOUND,
                "自定义职位不存在或已删除: " + id));
    }

    private List<CategoryDTO> parseCategories(String categoriesJson) {
        try {
            List<CategoryDTO> categories = objectMapper.readValue(
                categoriesJson, new TypeReference<List<CategoryDTO>>() {});
            return categories != null ? categories : List.of();
        } catch (Exception e) {
            log.error("解析自定义职位分类 JSON 失败: {}", e.getMessage(), e);
            return List.of();
        }
    }

    private String writeCategories(List<CategoryDTO> categories) {
        try {
            return objectMapper.writeValueAsString(categories);
        } catch (Exception e) {
            log.error("序列化自定义职位分类失败: {}", e.getMessage(), e);
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "保存自定义职位失败");
        }
    }
}
