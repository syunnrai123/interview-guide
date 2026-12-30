package interview.guide.modules.auth;

import interview.guide.modules.interview.model.InterviewSessionEntity;
import interview.guide.modules.interview.repository.InterviewSessionRepository;
import interview.guide.modules.interviewschedule.model.InterviewScheduleEntity;
import interview.guide.modules.interviewschedule.model.InterviewStatus;
import interview.guide.modules.interviewschedule.repository.InterviewScheduleRepository;
import interview.guide.modules.knowledgebase.model.KnowledgeBaseEntity;
import interview.guide.modules.knowledgebase.model.RagChatSessionEntity;
import interview.guide.modules.knowledgebase.repository.KnowledgeBaseRepository;
import interview.guide.modules.knowledgebase.repository.RagChatSessionRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import java.time.LocalDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 用户数据隔离持久化验证（H2 实际执行 SQL）。
 * 覆盖四个业务模块：普通用户只能查询到自己的数据，越权按不存在处理；
 * 全局资源（如知识库文件去重）在同一账号内生效、跨账号互不干扰。
 */
@SpringBootTest(classes = UserDataIsolationPersistenceTest.Config.class,
    properties = "spring.datasource.url=jdbc:h2:mem:user-isolation;DB_CLOSE_DELAY=-1")
@ActiveProfiles("test")
@DisplayName("用户数据隔离（H2 实际执行 SQL）")
class UserDataIsolationPersistenceTest {
  @ImportAutoConfiguration({DataSourceAutoConfiguration.class, HibernateJpaAutoConfiguration.class})
  @EnableTransactionManagement
  @EntityScan(basePackageClasses = {
      InterviewSessionEntity.class,
      interview.guide.modules.resume.model.ResumeEntity.class,
      KnowledgeBaseEntity.class,
      RagChatSessionEntity.class,
      InterviewScheduleEntity.class
  })
  @EnableJpaRepositories(basePackageClasses = {
      InterviewSessionRepository.class,
      KnowledgeBaseRepository.class,
      RagChatSessionRepository.class,
      InterviewScheduleRepository.class
  })
  static class Config {
  }

  private static final long ALICE = 1L;
  private static final long BOB = 2L;

  @Autowired private InterviewSessionRepository interviewSessions;
  @Autowired private KnowledgeBaseRepository knowledgeBases;
  @Autowired private RagChatSessionRepository ragChatSessions;
  @Autowired private InterviewScheduleRepository schedules;

  @Nested
  @DisplayName("面试会话隔离")
  class InterviewSessionIsolation {

    @Test
    @DisplayName("越权按 sessionId 查询他人会话时结果为空，本人可查到")
    void findBySessionIdRespectsOwnership() {
      String aliceSessionId = newSessionId();
      saveInterviewSession(ALICE, aliceSessionId);
      String bobSessionId = newSessionId();
      saveInterviewSession(BOB, bobSessionId);

      assertThat(interviewSessions.findBySessionIdAndUserId(aliceSessionId, ALICE)).isPresent();
      assertThat(interviewSessions.findBySessionIdAndUserId(aliceSessionId, BOB)).isEmpty();
      assertThat(interviewSessions.findBySessionIdAndUserId(bobSessionId, ALICE)).isEmpty();
    }

    @Test
    @DisplayName("会话列表只返回当前用户的会话")
    void listItemsOnlyContainOwnSessions() {
      saveInterviewSession(ALICE, newSessionId());
      saveInterviewSession(BOB, newSessionId());

      assertThat(interviewSessions.findAllListItems(ALICE)).hasSize(1);
      assertThat(interviewSessions.findAllListItems(BOB)).hasSize(1);
    }

    private void saveInterviewSession(long userId, String sessionId) {
      InterviewSessionEntity session = new InterviewSessionEntity();
      session.setUserId(userId);
      session.setSessionId(sessionId);
      session.setStatus(InterviewSessionEntity.SessionStatus.CREATED);
      interviewSessions.save(session);
    }
  }

  @Nested
  @DisplayName("知识库隔离")
  class KnowledgeBaseIsolation {

    @Test
    @DisplayName("越权按 id 查询、删除他人知识库时结果为空")
    void findByIdRespectsOwnership() {
      KnowledgeBaseEntity aliceKb = saveKnowledgeBase(ALICE, "alice-hash");

      assertThat(knowledgeBases.findByIdAndUserId(aliceKb.getId(), ALICE)).isPresent();
      assertThat(knowledgeBases.findByIdAndUserId(aliceKb.getId(), BOB)).isEmpty();
    }

    @Test
    @DisplayName("知识库列表只返回当前用户的库")
    void listOnlyContainsOwnKnowledgeBases() {
      saveKnowledgeBase(ALICE, "alice-hash-2");
      saveKnowledgeBase(BOB, "bob-hash-2");

      assertThat(knowledgeBases.findByUserIdOrderByUploadedAtDesc(ALICE))
          .allSatisfy(kb -> assertThat(kb.getUserId()).isEqualTo(ALICE));
      assertThat(knowledgeBases.findByUserIdOrderByUploadedAtDesc(BOB))
          .allSatisfy(kb -> assertThat(kb.getUserId()).isEqualTo(BOB));
    }

    @Test
    @DisplayName("同一文件内容在不同账号内各自去重，互不影响")
    void fileHashDeduplicationIsScopedPerUser() {
      KnowledgeBaseEntity aliceKb = saveKnowledgeBase(ALICE, "shared-hash");

      assertThat(knowledgeBases.findByUserIdAndFileHash(ALICE, "shared-hash")).isPresent();
      assertThat(knowledgeBases.findByUserIdAndFileHash(BOB, "shared-hash")).isEmpty();
      assertThat(knowledgeBases.findByFileHash("shared-hash")).isPresent();
      assertThat(knowledgeBases.findByFileHash("shared-hash").orElseThrow().getUserId()).isEqualTo(ALICE);
    }

    private KnowledgeBaseEntity saveKnowledgeBase(long userId, String fileHash) {
      KnowledgeBaseEntity kb = new KnowledgeBaseEntity();
      kb.setUserId(userId);
      kb.setFileHash(fileHash);
      kb.setName("kb-" + fileHash);
      kb.setOriginalFilename(fileHash + ".txt");
      return knowledgeBases.save(kb);
    }
  }

  @Nested
  @DisplayName("RAG 对话会话隔离")
  class RagChatSessionIsolation {

    @Test
    @DisplayName("越权按 id 查询、更新、删除他人会话时结果为空")
    void findByIdRespectsOwnership() {
      RagChatSessionEntity aliceChat = new RagChatSessionEntity();
      aliceChat.setUserId(ALICE);
      aliceChat.setTitle("alice-chat");
      aliceChat = ragChatSessions.save(aliceChat);

      RagChatSessionEntity bobChat = new RagChatSessionEntity();
      bobChat.setUserId(BOB);
      bobChat.setTitle("bob-chat");
      bobChat = ragChatSessions.save(bobChat);

      assertThat(ragChatSessions.findByIdAndUserId(aliceChat.getId(), ALICE)).isPresent();
      assertThat(ragChatSessions.findByIdAndUserId(aliceChat.getId(), BOB)).isEmpty();
      assertThat(ragChatSessions.findByIdAndUserId(bobChat.getId(), ALICE)).isEmpty();
    }
  }

  @Nested
  @DisplayName("面试日程隔离")
  class InterviewScheduleIsolation {

    @Test
    @DisplayName("越权按 id 查询、更新、删除他人日程时结果为空，列表只含自己的日程")
    void findByIdRespectsOwnership() {
      InterviewScheduleEntity aliceSchedule = new InterviewScheduleEntity();
      aliceSchedule.setUserId(ALICE);
      aliceSchedule.setCompanyName("Alice 公司");
      aliceSchedule.setPosition("Java");
      aliceSchedule.setInterviewTime(LocalDateTime.now().plusDays(1));
      aliceSchedule.setStatus(InterviewStatus.PENDING);
      aliceSchedule = schedules.save(aliceSchedule);

      InterviewScheduleEntity bobSchedule = new InterviewScheduleEntity();
      bobSchedule.setUserId(BOB);
      bobSchedule.setCompanyName("Bob 公司");
      bobSchedule.setPosition("Java");
      bobSchedule.setInterviewTime(LocalDateTime.now().plusDays(2));
      bobSchedule.setStatus(InterviewStatus.PENDING);
      bobSchedule = schedules.save(bobSchedule);

      assertThat(schedules.findByIdAndUserId(aliceSchedule.getId(), ALICE)).isPresent();
      assertThat(schedules.findByIdAndUserId(aliceSchedule.getId(), BOB)).isEmpty();
      assertThat(schedules.findByIdAndUserId(bobSchedule.getId(), ALICE)).isEmpty();
      assertThat(schedules.findByUserIdOrderByIdDesc(ALICE)).hasSize(1);
      assertThat(schedules.findByUserIdOrderByIdDesc(BOB)).hasSize(1);
    }
  }

  private String newSessionId() {
    return UUID.randomUUID().toString().replace("-", "").substring(0, 16);
  }
}
