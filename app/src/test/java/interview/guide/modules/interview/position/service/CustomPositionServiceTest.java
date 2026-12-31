package interview.guide.modules.interview.position.service;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.interview.position.model.CreateCustomPositionRequest;
import interview.guide.modules.interview.position.model.CustomPositionDTO;
import interview.guide.modules.interview.position.model.CustomPositionEntity;
import interview.guide.modules.interview.position.repository.CustomPositionRepository;
import interview.guide.modules.interview.skill.InterviewSkillService.CategoryDTO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("自定义职位服务")
class CustomPositionServiceTest {

    private static final Long USER_ID = 1L;
    private static final String VALID_JD = "负责核心业务系统的后端开发与架构设计，要求深入理解 Java 与 Spring 生态，"
        + "熟悉 MySQL、Redis 与消息队列，具备高并发分布式系统实战经验，有良好的代码品味者优先。";

    @Mock
    private CustomPositionRepository repository;

    private CustomPositionService service;

    @BeforeEach
    void setUp() {
        service = new CustomPositionService(repository, JsonMapper.builder().build());
    }

    private CategoryDTO category(String key, String label) {
        return new CategoryDTO(key, label, "CORE", null, true);
    }

    private CustomPositionEntity savedEntity(Long id, String name, String categoriesJson) {
        CustomPositionEntity entity = new CustomPositionEntity();
        entity.setId(id);
        entity.setUserId(USER_ID);
        entity.setName(name);
        entity.setJdText(VALID_JD);
        entity.setCategoriesJson(categoriesJson);
        return entity;
    }

    @Nested
    @DisplayName("保存自定义职位")
    class Create {

        @Test
        @DisplayName("JD 与分类合法时保存成功并返回 DTO")
        void createSuccessfully() {
            when(repository.countByUserId(USER_ID)).thenReturn(0L);
            when(repository.save(any(CustomPositionEntity.class)))
                .thenAnswer(invocation -> {
                    CustomPositionEntity entity = invocation.getArgument(0);
                    entity.setId(10L);
                    return entity;
                });

            CreateCustomPositionRequest request = new CreateCustomPositionRequest(
                "直播后端开发", VALID_JD, List.of(category("JAVA_BACKEND", "Java 基础")));

            CustomPositionDTO dto = service.create(USER_ID, request);

            assertThat(dto.id()).isEqualTo(10L);
            assertThat(dto.name()).isEqualTo("直播后端开发");
            assertThat(dto.jdText()).isEqualTo(VALID_JD);
            assertThat(dto.categories()).hasSize(1);

            ArgumentCaptor<CustomPositionEntity> captor = ArgumentCaptor.forClass(CustomPositionEntity.class);
            verify(repository).save(captor.capture());
            CustomPositionEntity saved = captor.getValue();
            assertThat(saved.getUserId()).isEqualTo(USER_ID);
            assertThat(saved.getName()).isEqualTo("直播后端开发");
            assertThat(saved.getCategoriesJson()).contains("JAVA_BACKEND");
        }

        @Test
        @DisplayName("JD 内容少于 50 字时拒绝保存")
        void rejectShortJd() {
            CreateCustomPositionRequest request = new CreateCustomPositionRequest(
                "名称", "太短的 JD", List.of(category("JAVA_BACKEND", "Java 基础")));

            assertThatThrownBy(() -> service.create(USER_ID, request))
                .isInstanceOfSatisfying(BusinessException.class,
                    e -> assertThat(e.getCode()).isEqualTo(ErrorCode.BAD_REQUEST.getCode()));
        }

        @Test
        @DisplayName("职位数量达到上限时拒绝保存")
        void rejectWhenLimitExceeded() {
            when(repository.countByUserId(USER_ID)).thenReturn(30L);

            CreateCustomPositionRequest request = new CreateCustomPositionRequest(
                "名称", VALID_JD, List.of(category("JAVA_BACKEND", "Java 基础")));

            assertThatThrownBy(() -> service.create(USER_ID, request))
                .isInstanceOfSatisfying(BusinessException.class,
                    e -> assertThat(e.getCode()).isEqualTo(ErrorCode.CUSTOM_POSITION_LIMIT_EXCEEDED.getCode()));
        }
    }

    @Nested
    @DisplayName("查询与删除")
    class ListAndDelete {

        @Test
        @DisplayName("列表返回当前用户的职位并反序列化分类")
        void listDeserializesCategories() {
            CustomPositionEntity entity = savedEntity(5L, "Golang 后端",
                "[{\"key\":\"GOLANG\",\"label\":\"Go 语言\",\"priority\":\"CORE\",\"ref\":null,\"shared\":true}]");
            when(repository.findByUserIdOrderByCreatedAtDesc(USER_ID)).thenReturn(List.of(entity));

            List<CustomPositionDTO> result = service.list(USER_ID);

            assertThat(result).hasSize(1);
            assertThat(result.get(0).id()).isEqualTo(5L);
            assertThat(result.get(0).categories()).hasSize(1);
            assertThat(result.get(0).categories().get(0).key()).isEqualTo("GOLANG");
        }

        @Test
        @DisplayName("删除本人职位成功")
        void deleteOwnedPosition() {
            CustomPositionEntity entity = savedEntity(5L, "Golang 后端", "[]");
            when(repository.findByIdAndUserId(5L, USER_ID)).thenReturn(Optional.of(entity));

            service.delete(USER_ID, 5L);

            verify(repository).delete(entity);
        }

        @Test
        @DisplayName("删除他人职位或不存在时抛出未找到异常")
        void deleteOthersPositionThrows() {
            when(repository.findByIdAndUserId(5L, USER_ID)).thenReturn(Optional.empty());

            assertThatThrownBy(() -> service.delete(USER_ID, 5L))
                .isInstanceOfSatisfying(BusinessException.class,
                    e -> assertThat(e.getCode()).isEqualTo(ErrorCode.CUSTOM_POSITION_NOT_FOUND.getCode()));
        }
    }

    @Nested
    @DisplayName("复用链路数据获取")
    class GetOwnedData {

        @Test
        @DisplayName("创建面试复用时返回职位数据并反序列化分类")
        void returnsDataForSessionCreation() {
            CustomPositionEntity entity = savedEntity(5L, "Golang 后端",
                "[{\"key\":\"GOLANG\",\"label\":\"Go 语言\",\"priority\":\"CORE\",\"ref\":null,\"shared\":true}]");
            when(repository.findByIdAndUserId(5L, USER_ID)).thenReturn(Optional.of(entity));

            CustomPositionService.CustomPositionData data = service.getOwnedData(USER_ID, 5L);

            assertThat(data.id()).isEqualTo(5L);
            assertThat(data.name()).isEqualTo("Golang 后端");
            assertThat(data.jdText()).isEqualTo(VALID_JD);
            assertThat(data.categories()).extracting(CategoryDTO::key).containsExactly("GOLANG");
        }

        @Test
        @DisplayName("职位不存在或越权时抛出未找到异常")
        void throwsWhenNotOwned() {
            when(repository.findByIdAndUserId(5L, USER_ID)).thenReturn(Optional.empty());

            assertThatThrownBy(() -> service.getOwnedData(USER_ID, 5L))
                .isInstanceOfSatisfying(BusinessException.class,
                    e -> assertThat(e.getCode()).isEqualTo(ErrorCode.CUSTOM_POSITION_NOT_FOUND.getCode()));
        }
    }
}
