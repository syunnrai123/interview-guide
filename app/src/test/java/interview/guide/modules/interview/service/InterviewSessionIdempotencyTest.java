package interview.guide.modules.interview.service;

import interview.guide.common.ai.LlmProviderRegistry;
import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.infrastructure.redis.InterviewSessionCache;
import interview.guide.infrastructure.redis.InterviewSessionCache.CachedSession;
import interview.guide.infrastructure.redis.RedisService;
import interview.guide.modules.interview.listener.EvaluateStreamProducer;
import interview.guide.modules.interview.model.CreateInterviewRequest;
import interview.guide.modules.interview.model.InterviewQuestionDTO;
import interview.guide.modules.interview.model.InterviewSessionDTO;
import interview.guide.modules.interview.model.InterviewSessionDTO.SessionStatus;
import interview.guide.modules.interview.model.InterviewSessionEntity;
import interview.guide.modules.interview.model.SubmitAnswerRequest;
import interview.guide.modules.interview.position.service.CustomPositionService;
import interview.guide.modules.interview.skill.InterviewSkillService.CategoryDTO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("文字面试的创建与进度一致性")
class InterviewSessionIdempotencyTest {

  @Mock
  private InterviewQuestionService questionService;
  @Mock
  private AnswerEvaluationService evaluationService;
  @Mock
  private InterviewPersistenceService persistenceService;
  @Mock
  private CustomPositionService customPositionService;
  @Mock
  private InterviewSessionCache sessionCache;
  @Mock
  private EvaluateStreamProducer evaluateStreamProducer;
  @Mock
  private LlmProviderRegistry llmProviderRegistry;
  @Mock
  private RedisService redisService;

  private ObjectMapper objectMapper;
  private InterviewSessionService service;

  @BeforeEach
  void setUp() {
    objectMapper = new ObjectMapper();
    service = new InterviewSessionService(
        questionService,
        evaluationService,
        persistenceService,
        customPositionService,
        sessionCache,
        objectMapper,
        evaluateStreamProducer,
        llmProviderRegistry,
        redisService
    );
  }

  private void executeLockedOperation() {
    when(redisService.executeWithLock(anyString(), anyLong(), anyLong(), any(), any()))
        .thenAnswer(invocation -> {
          RedisService.LockedOperation<?> operation = invocation.getArgument(4);
          return operation.execute();
        });
  }

  @Test
  @DisplayName("Redis 结果映射丢失后应从数据库恢复同一会话，不再次调用 LLM")
  void restoresExistingSessionFromDatabaseWhenRedisMappingIsMissing() {
    executeLockedOperation();
    String requestId = "request-20260803";
    String existingSessionId = "existing-session";
    InterviewQuestionDTO question = InterviewQuestionDTO.create(0, "什么是 JVM？", "JVM", "JVM");
    InterviewSessionEntity entity = new InterviewSessionEntity();
    entity.setSessionId(existingSessionId);
    entity.setRequestId(requestId);
    when(redisService.get("interview:create:result:" + requestId)).thenReturn(null);
    when(persistenceService.findByRequestId(1L, requestId)).thenReturn(Optional.of(entity));
    CachedSession cached = new CachedSession(
        existingSessionId,
        1L,
        "",
        null,
        null,
        null,
        List.of(question),
        0,
        SessionStatus.CREATED,
        objectMapper
    );
    when(sessionCache.getSession(existingSessionId)).thenReturn(Optional.of(cached));
    CreateInterviewRequest request = new CreateInterviewRequest(
        "",
        8,
        null,
        true,
        "glm",
        "java-backend",
        "mid",
        null,
        null,
        null,
        requestId
    );

    InterviewSessionDTO result = service.createSession(request, 1L);

    assertThat(result.sessionId()).isEqualTo(existingSessionId);
    verify(questionService, never()).generateQuestionsBySkill(
        any(), anyString(), anyString(), any(), anyInt(), any(), any(), any());
  }

  @Test
  @DisplayName("网页直接提交第一题时，缓存一次写入正式回答、下一题号和进行中状态")
  void submitsFirstAnswerWithoutReadingOrSavingDraft() {
    executeLockedOperation();
    var first = InterviewQuestionDTO.create(0, "什么是 JVM？", "Java", "Java");
    var second = InterviewQuestionDTO.create(1, "什么是 JIT？", "Java", "Java");
    var session = new CachedSession("sid", 1L, "", null, null, null, List.of(first, second),
        0, SessionStatus.CREATED, objectMapper);
    when(sessionCache.getSession("sid")).thenReturn(Optional.of(session));
    var request = new SubmitAnswerRequest("sid", 0, "正式回答");

    var response = service.submitAnswer(request, 1L);

    assertThat(response.currentIndex()).isEqualTo(1);
    var writes = inOrder(sessionCache, persistenceService);
    writes.verify(sessionCache).invalidateProgress("sid");
    writes.verify(persistenceService).submitAnswer(request, first, 1, false, 1L);
    writes.verify(sessionCache).saveProgress(session, List.of(first.withAnswer("正式回答"), second),
        1, SessionStatus.IN_PROGRESS);
    verifyNoInteractions(evaluateStreamProducer);
  }

  @Test
  @DisplayName("恢复已有会话遇到锁超时时，返回原错误并保留原题单")
  void propagatesLockFailureWhenResumingExistingInterview() {
    var existing = new InterviewSessionEntity();
    existing.setSessionId("sid");
    when(persistenceService.findUnfinishedSession(1L, 7L)).thenReturn(Optional.of(existing));
    var failure = new BusinessException(ErrorCode.INTERNAL_ERROR, "获取锁失败");
    when(redisService.executeWithLock(anyString(), anyLong(), anyLong(), any(), any()))
        .thenThrow(failure);
    var request = new CreateInterviewRequest("", 3, 7L, false, "glm", "java-backend", "mid",
        null, null, null, null);

    assertThatThrownBy(() -> service.createSession(request, 1L)).isSameAs(failure);
    verifyNoInteractions(questionService);
  }

  @Test
  @DisplayName("未传请求编号时，题单写库失败也不能创建仅存在于缓存的面试")
  void requiresDurableQuestionsWithoutRequestId() {
    var request = new CreateInterviewRequest("", 2, null, true, "glm", "java-backend", "mid",
        null, null, null, null);
    when(persistenceService.saveSession(any(), anyString(), any(), anyInt(), any(), any(), any(), any(),
        any(), any()))
        .thenThrow(new IllegalStateException("模拟写库失败"));

    assertThatThrownBy(() -> service.createSession(request, 1L)).isInstanceOf(BusinessException.class);
    verifyNoInteractions(sessionCache);
  }

  @Test
  @DisplayName("传入已保存自定义职位 ID 时，以服务端存储的 JD 与分类出题并落职位快照")
  void resolvesSavedCustomPositionWhenCreatingSession() {
    List<InterviewQuestionDTO> questions = List.of(InterviewQuestionDTO.create(0, "JD 相关问题", "Java", "Java"));
    when(questionService.generateQuestionsBySkill(any(), anyString(), anyString(), any(), anyInt(),
        any(), any(), any())).thenReturn(questions);
    when(persistenceService.saveSession(any(), anyString(), any(), anyInt(), any(), any(), any(), any(),
        any(), any())).thenReturn(new InterviewSessionEntity());
    var positionData = new CustomPositionService.CustomPositionData(
        5L, "直播后端开发",
        "负责直播业务后端开发，要求熟悉 Java 高并发。",
        List.of(new CategoryDTO("JAVA_BACKEND", "Java 基础", "CORE", null, true)));
    when(customPositionService.getOwnedData(1L, 5L)).thenReturn(positionData);
    var request = new CreateInterviewRequest("", 2, null, true, "glm", "custom", "mid",
        List.of(new CategoryDTO("STALE", "过期分类", "CORE", null, true)), "过期 JD", 5L, null);

    var result = service.createSession(request, 1L);

    assertThat(result.sessionId()).isNotBlank();
    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<CategoryDTO>> categoriesCaptor = ArgumentCaptor.forClass(List.class);
    ArgumentCaptor<String> jdCaptor = ArgumentCaptor.forClass(String.class);
    verify(questionService).generateQuestionsBySkill(any(), anyString(), anyString(), any(), anyInt(),
        any(), categoriesCaptor.capture(), jdCaptor.capture());
    assertThat(categoriesCaptor.getValue()).extracting(CategoryDTO::key).containsExactly("JAVA_BACKEND");
    assertThat(jdCaptor.getValue()).contains("直播业务后端开发");

    ArgumentCaptor<Long> positionIdCaptor = ArgumentCaptor.forClass(Long.class);
    ArgumentCaptor<String> positionNameCaptor = ArgumentCaptor.forClass(String.class);
    verify(persistenceService).saveSession(any(), anyString(), any(), anyInt(), any(), any(), any(), any(),
        positionIdCaptor.capture(), positionNameCaptor.capture());
    assertThat(positionIdCaptor.getValue()).isEqualTo(5L);
    assertThat(positionNameCaptor.getValue()).isEqualTo("直播后端开发");
  }
}
