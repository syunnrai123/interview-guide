package interview.guide.modules.llmprovider;

import interview.guide.modules.llmprovider.service.LlmProviderBootstrapService;
import java.util.Map;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V20261231：一个 Provider 只承担一种功能。存量同时配置了聊天与向量模型的记录要拆成两条，
 * 同时把默认向量服务与已有向量索引的 embedding_profile 指向新记录，避免后续触发无谓的全量重建。
 */
@Testcontainers(disabledWithoutDocker = true)
@DisplayName("拆分存量双模型 Provider 的 Flyway 迁移")
class ProviderPurposeSplitMigrationTest {

  @Container
  static final GenericContainer<?> POSTGRES = new GenericContainer<>("pgvector/pgvector:pg16")
      .withEnv("POSTGRES_PASSWORD", "test-only").withExposedPorts(5432)
      .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2));

  @Test
  @DisplayName("双模型记录拆成两条单用途记录，默认向量服务与索引身份同步到新记录")
  void splitsDualModelProvidersAndKeepsIndexIdentity() {
    DataSource source = new DriverManagerDataSource("jdbc:postgresql://" + POSTGRES.getHost() + ":"
        + POSTGRES.getMappedPort(5432) + "/postgres", "postgres", "test-only");
    Flyway.configure().dataSource(source).target("20261230").load().migrate();
    JdbcTemplate jdbc = new JdbcTemplate(source);

    // 此时 V20261231 尚未执行，model 列仍是 NOT NULL，准备数据必须给每条记录的 model 赋值
    jdbc.update("""
        INSERT INTO llm_provider_config
          (id,base_url,api_key_ciphertext,api_key_nonce,model,embedding_model,embedding_dimensions,
           supports_embedding,enabled,builtin,created_at,updated_at)
        VALUES
          ('dashscope','https://dashscope.example/v1','ct-dash','nonce-dash','qwen3.8-flash',
           'qwen3.7-text-embedding',1024,true,true,true,now(),now()),
          ('kimi','https://kimi.example/v1','ct-kimi','nonce-kimi','kimi-k3.1-pro',NULL,NULL,false,true,true,now(),now()),
          ('dual','https://dual.example/v1','ct-dual','nonce-dual','chat-d','emb-d',1024,true,true,false,now(),now()),
          ('dual-embedding','https://dual.example/v1','ct-other','nonce-other','chat-other',NULL,NULL,false,true,false,now(),now())
        """);
    jdbc.update("""
        INSERT INTO llm_global_setting
          (id,created_at,default_chat_provider_id,default_embedding_provider_id,updated_at,
           embedding_epoch,pending_embedding_provider,embedding_rebuild_failed)
        VALUES (1,now(),'dashscope','dashscope',now(),0,NULL,false)
        """);
    // 写入触发器要求 metadata 里的 profile 与当前默认向量服务一致
    String profile = "{\"provider\":\"dashscope\",\"endpoint\":\"https://dashscope.example/v1\","
        + "\"model\":\"qwen3.7-text-embedding\",\"dimensions\":1024}";
    // metadata 列是 json，字符串参数必须显式 ::json，否则 PG 报 varchar 不能隐式转 json
    jdbc.update("""
        INSERT INTO vector_store(content,metadata,embedding)
        VALUES ('chunk', ?::json, array_fill(0.1::real, array[1024])::vector)
        """, "{\"embedding_profile\":" + profile + "}");
    jdbc.update("""
        INSERT INTO embedding_index_copy(profile,chunk_id,embedding)
        SELECT ?::jsonb, id, embedding FROM vector_store
        """, profile);

    Flyway.configure().dataSource(source).load().migrate();

    Map<String, Object> chat = jdbc.queryForMap(
        "SELECT model, embedding_model, supports_embedding FROM llm_provider_config WHERE id = 'dashscope'");
    assertThat(chat.get("model")).isEqualTo("qwen3.8-flash");
    assertThat(chat.get("embedding_model")).isNull();
    assertThat(chat.get("supports_embedding")).isEqualTo(Boolean.FALSE);

    Map<String, Object> embedding = jdbc.queryForMap("""
        SELECT model, embedding_model, embedding_dimensions, supports_embedding, base_url,
               api_key_ciphertext, builtin FROM llm_provider_config WHERE id = 'dashscope-embedding'
        """);
    assertThat(embedding.get("model")).isNull();
    assertThat(embedding.get("embedding_model")).isEqualTo("qwen3.7-text-embedding");
    assertThat(embedding.get("embedding_dimensions")).isEqualTo(1024);
    assertThat(embedding.get("supports_embedding")).isEqualTo(Boolean.TRUE);
    assertThat(embedding.get("base_url")).isEqualTo("https://dashscope.example/v1");
    assertThat(embedding.get("api_key_ciphertext")).isEqualTo("ct-dash");
    assertThat(embedding.get("builtin")).isEqualTo(Boolean.TRUE);

    // 纯聊天记录不受影响
    assertThat(jdbc.queryForObject(
        "SELECT model FROM llm_provider_config WHERE id = 'kimi'", String.class)).isEqualTo("kimi-k3.1-pro");

    // 目标 ID 已被用户自建记录占用时不拆分：dual 保持原样，dual-embedding 也不会被当作拆分副本改写
    Map<String, Object> dual = jdbc.queryForMap(
        "SELECT model, embedding_model, supports_embedding FROM llm_provider_config WHERE id = 'dual'");
    assertThat(dual.get("model")).isEqualTo("chat-d");
    assertThat(dual.get("embedding_model")).isEqualTo("emb-d");
    assertThat(dual.get("supports_embedding")).isEqualTo(Boolean.TRUE);
    Map<String, Object> occupied = jdbc.queryForMap("""
        SELECT model, embedding_model, supports_embedding, api_key_ciphertext
        FROM llm_provider_config WHERE id = 'dual-embedding'
        """);
    assertThat(occupied.get("model")).isEqualTo("chat-other");
    assertThat(occupied.get("embedding_model")).isNull();
    assertThat(occupied.get("supports_embedding")).isEqualTo(Boolean.FALSE);
    assertThat(occupied.get("api_key_ciphertext")).isEqualTo("ct-other");
    assertThat(jdbc.queryForObject(
        "SELECT count(*) FROM llm_provider_config WHERE id LIKE 'dual%'", Integer.class)).isEqualTo(2);

    assertThat(jdbc.queryForObject(
        "SELECT default_chat_provider_id FROM llm_global_setting WHERE id = 1", String.class)).isEqualTo("dashscope");
    assertThat(jdbc.queryForObject("""
        SELECT default_embedding_provider_id FROM llm_global_setting WHERE id = 1
        """, String.class)).isEqualTo("dashscope-embedding");
    assertThat(jdbc.queryForObject("""
        SELECT metadata::jsonb -> 'embedding_profile' ->> 'provider' FROM vector_store
        """, String.class)).isEqualTo("dashscope-embedding");
    assertThat(jdbc.queryForObject(
        "SELECT profile ->> 'provider' FROM embedding_index_copy", String.class)).isEqualTo("dashscope-embedding");
    assertThat(jdbc.queryForObject(
        "SELECT count(*) FROM embedding_index_copy", Integer.class)).isEqualTo(1);

    // 迁移后向量用途的 Provider 可以不填聊天模型（列已放宽为可空）
    jdbc.update("""
        INSERT INTO llm_provider_config
          (id,base_url,api_key_ciphertext,api_key_nonce,model,embedding_model,embedding_dimensions,
           supports_embedding,enabled,builtin,created_at,updated_at)
        VALUES ('BAAI/bge-m3','https://api.siliconflow.cn/v1','ct','nonce',NULL,'BAAI/bge-m3',1024,
                true,true,false,now(),now())
        """);
    assertThat(jdbc.queryForObject(
        "SELECT model FROM llm_provider_config WHERE id = 'BAAI/bge-m3'", String.class)).isNull();
  }
}
