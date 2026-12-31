package interview.guide.modules.interview.position;

import interview.guide.common.result.Result;
import interview.guide.modules.auth.model.AccountPrincipal;
import interview.guide.modules.interview.position.model.CreateCustomPositionRequest;
import interview.guide.modules.interview.position.model.CustomPositionDTO;
import interview.guide.modules.interview.position.service.CustomPositionService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 自定义职位管理控制器（用户维度，创建面试时复用）
 */
@Slf4j
@RestController
@RequestMapping("/api/interview/custom-positions")
@RequiredArgsConstructor
public class CustomPositionController {

    private final CustomPositionService customPositionService;

    /**
     * 获取当前用户的自定义职位列表
     */
    @GetMapping
    public Result<List<CustomPositionDTO>> list(@AuthenticationPrincipal AccountPrincipal account) {
        return Result.success(customPositionService.list(account.getUserId()));
    }

    /**
     * 保存自定义职位（JD 原文 + 解析出的分类）
     */
    @PostMapping
    public Result<CustomPositionDTO> create(
        @AuthenticationPrincipal AccountPrincipal account,
        @Valid @RequestBody CreateCustomPositionRequest request) {
        log.info("保存自定义职位请求: userId={}, name={}", account.getUserId(), request.name());
        return Result.success(customPositionService.create(account.getUserId(), request));
    }

    /**
     * 删除自定义职位
     */
    @DeleteMapping("/{id}")
    public Result<Void> delete(@AuthenticationPrincipal AccountPrincipal account, @PathVariable Long id) {
        customPositionService.delete(account.getUserId(), id);
        return Result.success(null);
    }
}
