package interview.guide.modules.interview.position.model;

import interview.guide.modules.interview.skill.InterviewSkillService.CategoryDTO;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * 保存自定义职位请求（JD 原文 + 解析出的分类）
 */
public record CreateCustomPositionRequest(

    @NotBlank(message = "职位名称不能为空")
    @Size(max = 128, message = "职位名称最长 128 字")
    String name,

    @NotBlank(message = "JD 内容不能为空")
    String jdText,

    @Valid
    @NotEmpty(message = "面试方向分类不能为空")
    List<CategoryDTO> categories
) {}
