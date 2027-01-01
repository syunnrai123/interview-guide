package interview.guide.modules.voiceinterview.service;

import com.openai.errors.OpenAIServiceException;
import interview.guide.modules.voiceinterview.config.VoiceInterviewProperties;
import interview.guide.modules.voiceinterview.model.AsrProtocol;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("HTTP 整段转写 ASR 服务")
class HttpTranscriptionAsrServiceTest {

  private static final int SAMPLE_RATE = 16000;
  private static final int FRAME_BYTES = SAMPLE_RATE * 2 * EnergyVadSegmenter.FRAME_MS / 1000;

  private final List<String> finals = new ArrayList<>();
  private final List<Throwable> errors = new ArrayList<>();
  private final List<byte[]> transcribed = new ArrayList<>();
  private final AtomicBoolean failNext = new AtomicBoolean();
  private final AtomicReference<String> result = new AtomicReference<>("你好，面试官");
  private final AtomicBoolean ready = new AtomicBoolean();

  private HttpTranscriptionAsrService service;

  @BeforeEach
  void setUp() {
    service = newService(configuredProperties());
  }

  private static VoiceInterviewProperties configuredProperties() {
    VoiceInterviewProperties properties = new VoiceInterviewProperties();
    VoiceInterviewProperties.AsrConfig asr = properties.getAsr();
    asr.setProtocol(AsrProtocol.HTTP_TRANSCRIPTION);
    asr.setUrl("https://asr.invalid/v1");
    asr.setModel("FunAudioLLM/SenseVoiceSmall");
    asr.setApiKey("test-api-key");
    // 静音 200ms 判为一段结束
    asr.setTurnDetectionSilenceDurationMs(200);
    return properties;
  }

  /** 同步执行器让转写在提交线程内完成，便于断言；上游用 lambda 替换 */
  private HttpTranscriptionAsrService newService(VoiceInterviewProperties properties) {
    return new HttpTranscriptionAsrService(properties, Runnable::run, wav -> {
      transcribed.add(wav);
      if (failNext.getAndSet(false)) {
        throw new IOException("upstream 500");
      }
      return result.get();
    });
  }

  private static byte[] silence(int frames) {
    return new byte[frames * FRAME_BYTES];
  }

  /** 恒定幅度的方波，RMS 约为 0.2 */
  private static byte[] speech(int frames) {
    byte[] pcm = new byte[frames * FRAME_BYTES];
    short amplitude = (short) (32767 * 0.2);
    for (int i = 0; i < pcm.length / 2; i++) {
      short value = (short) ((i / 8 % 2 == 0) ? amplitude : -amplitude);
      pcm[2 * i] = (byte) (value & 0xFF);
      pcm[2 * i + 1] = (byte) ((value >> 8) & 0xFF);
    }
    return pcm;
  }

  private static byte[] concat(byte[]... parts) {
    int length = 0;
    for (byte[] part : parts) {
      length += part.length;
    }
    byte[] result = new byte[length];
    int offset = 0;
    for (byte[] part : parts) {
      System.arraycopy(part, 0, result, offset, part.length);
      offset += part.length;
    }
    return result;
  }

  private static int readIntLE(byte[] buf, int pos) {
    return (buf[pos] & 0xFF) | ((buf[pos + 1] & 0xFF) << 8)
        | ((buf[pos + 2] & 0xFF) << 16) | ((buf[pos + 3] & 0xFF) << 24);
  }

  private static String ascii(byte[] buf, int offset, int length) {
    return new String(buf, offset, length, StandardCharsets.US_ASCII);
  }

  @Test
  @DisplayName("缺少 API Key 时通过 onError 上报且不创建会话")
  void missingKeyReportsError() {
    VoiceInterviewProperties properties = configuredProperties();
    properties.getAsr().setApiKey("");
    HttpTranscriptionAsrService unconfigured = newService(properties);

    unconfigured.startTranscription("s1", finals::add, null, null, errors::add);

    assertThat(errors).singleElement()
        .isInstanceOf(InterviewSpeechRecognizer.MissingApiKeyException.class);
    assertThat(unconfigured.isReady("s1")).isFalse();
    assertThat(assertThrows(IllegalStateException.class,
        () -> unconfigured.sendAudio("s1", speech(1)))).hasMessageContaining("No active session");
  }

  @Test
  @DisplayName("启动后立即可接收音频并触发一次 onReady")
  void becomesReadyImmediately() {
    service.startTranscription("s1", finals::add, null, () -> ready.set(true), errors::add);

    assertThat(service.isReady("s1")).isTrue();
    assertThat(ready).isTrue();
    assertThat(errors).isEmpty();

    service.stopTranscription("s1");

    assertThat(service.isReady("s1")).isFalse();
  }

  @Test
  @DisplayName("同一会话重复启动抛出异常")
  void rejectsDuplicateStart() {
    service.startTranscription("s1", finals::add, null, null, errors::add);

    assertThat(assertThrows(IllegalStateException.class,
        () -> service.startTranscription("s1", finals::add, null, null, errors::add)))
        .hasMessageContaining("Session already exists");
    service.stopTranscription("s1");
  }

  @Test
  @DisplayName("会话不存在时送入音频抛出 No active session，供上层按既有逻辑重连")
  void sendAudioWithoutSession() {
    assertThat(assertThrows(IllegalStateException.class, () -> service.sendAudio("none", speech(1))))
        .hasMessageContaining("No active session");
  }

  @Test
  @DisplayName("语音段切出后封装 WAV 转写，定稿文本通过 onFinal 返回")
  void transcribesSegment() {
    service.startTranscription("s1", finals::add, null, null, errors::add);

    service.sendAudio("s1", concat(speech(20), silence(10)));

    assertThat(transcribed).hasSize(1);
    assertThat(finals).containsExactly("你好，面试官");
    assertThat(errors).isEmpty();
    service.stopTranscription("s1");
  }

  @Test
  @DisplayName("送入转写的是带 WAV 头的 PCM，采样率与数据长度取自配置与分段结果")
  void uploadsWavWithConfiguredSampleRate() {
    service.startTranscription("s1", finals::add, null, null, errors::add);
    service.sendAudio("s1", concat(speech(20), silence(10)));

    byte[] wav = transcribed.getFirst();
    // 15 帧段首静音 + 20 帧语音 + 10 帧尾部静音（静音阈值 200ms）
    int expectedPcm = 45 * FRAME_BYTES;
    assertThat(ascii(wav, 0, 4)).isEqualTo("RIFF");
    assertThat(ascii(wav, 8, 4)).isEqualTo("WAVE");
    assertThat(wav).hasSize(44 + expectedPcm);
    assertThat(readIntLE(wav, 4)).isEqualTo(36 + expectedPcm);
    assertThat(readIntLE(wav, 24)).isEqualTo(SAMPLE_RATE);
    assertThat(readIntLE(wav, 40)).isEqualTo(expectedPcm);
    service.stopTranscription("s1");
  }

  @Test
  @DisplayName("上游转写失败通过 onError 上报，后续段仍按顺序继续")
  void reportsTranscriptionFailure() {
    service.startTranscription("s1", finals::add, null, null, errors::add);
    failNext.set(true);

    service.sendAudio("s1", concat(speech(20), silence(10), speech(20), silence(10)));

    assertThat(errors).hasSize(1);
    assertThat(errors.getFirst())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("ASR 转写失败");
    assertThat(transcribed).hasSize(2);
    assertThat(finals).containsExactly("你好，面试官");
    service.stopTranscription("s1");
  }

  @Test
  @DisplayName("空白转写结果不触发 onFinal")
  void ignoresBlankTranscript() {
    result.set("   ");
    service.startTranscription("s1", finals::add, null, null, errors::add);

    service.sendAudio("s1", concat(speech(20), silence(10)));

    assertThat(transcribed).hasSize(1);
    assertThat(finals).isEmpty();
    service.stopTranscription("s1");
  }

  @Test
  @DisplayName("停止后不再接受音频，也不再触发转写")
  void noAudioAfterStop() {
    service.startTranscription("s1", finals::add, null, null, errors::add);
    service.stopTranscription("s1");

    assertThat(assertThrows(IllegalStateException.class,
        () -> service.sendAudio("s1", speech(20)))).hasMessageContaining("No active session");
    assertThat(transcribed).isEmpty();
    assertThat(finals).isEmpty();
  }

  @Test
  @DisplayName("restartTranscription 重建会话，旧会话进行中的语音段被丢弃")
  void restartRebuildsSession() {
    service.startTranscription("s1", finals::add, null, null, errors::add);
    service.sendAudio("s1", speech(10));
    service.restartTranscription("s1", finals::add, null, () -> ready.set(true), errors::add);

    assertThat(service.isReady("s1")).isTrue();
    assertThat(ready).isTrue();
    service.sendAudio("s1", concat(speech(20), silence(10)));

    // 只转写了重启后的那一段
    assertThat(transcribed).hasSize(1);
    assertThat(transcribed.getFirst()).hasSize(44 + 45 * FRAME_BYTES);
    assertThat(finals).hasSize(1);
    service.stopTranscription("s1");
  }

  @Test
  @DisplayName("热加载后新会话使用新的分段参数")
  void reloadAppliesToNewSessions() {
    service.startTranscription("s1", finals::add, null, null, errors::add);
    service.stopTranscription("s1");

    VoiceInterviewProperties reloaded = configuredProperties();
    reloaded.getAsr().setVadMaxSegmentMs(200);
    service.reload(reloaded);
    service.startTranscription("s2", finals::add, null, null, errors::add);

    // 单段上限 200ms（10 帧）：持续说话 15 帧会在第 10 帧被强制截断，剩余 5 帧留待后续；
    // 段首补零不计入上限，段内为 15 帧静音 + 10 帧语音
    service.sendAudio("s2", speech(15));

    assertThat(transcribed).hasSize(1);
    assertThat(transcribed.getFirst()).hasSize(44 + 25 * FRAME_BYTES);
    service.stopTranscription("s2");
  }

  @Test
  @DisplayName("允许填写完整的转写地址，自动规整为 Base URL")
  void normalizesBaseUrl() {
    assertThat(HttpTranscriptionAsrService.normalizeBaseUrl(
        "https://api.siliconflow.cn/v1/audio/transcriptions"))
        .isEqualTo("https://api.siliconflow.cn/v1");
    assertThat(HttpTranscriptionAsrService.normalizeBaseUrl("https://api.siliconflow.cn/v1/"))
        .isEqualTo("https://api.siliconflow.cn/v1");
    assertThat(HttpTranscriptionAsrService.normalizeBaseUrl("  https://api.openai.com/v1 "))
        .isEqualTo("https://api.openai.com/v1");
    assertThat(HttpTranscriptionAsrService.normalizeBaseUrl(null)).isNull();
    assertThat(HttpTranscriptionAsrService.normalizeBaseUrl("")).isEmpty();
  }

  @Test
  @DisplayName("连接测试探针是合法 WAV，时长 500ms 且有能量")
  void buildsProbeWav() {
    byte[] wav = HttpTranscriptionAsrService.buildProbeWav(SAMPLE_RATE);

    int expectedPcm = SAMPLE_RATE / 2 * 2;
    assertThat(wav).hasSize(44 + expectedPcm);
    assertThat(ascii(wav, 0, 4)).isEqualTo("RIFF");
    assertThat(readIntLE(wav, 24)).isEqualTo(SAMPLE_RATE);
    assertThat(readIntLE(wav, 40)).isEqualTo(expectedPcm);
    assertThat(EnergyVadSegmenter.frameEnergy(Arrays.copyOfRange(wav, 44, 44 + FRAME_BYTES)))
        .isGreaterThan(0f)
        .isLessThan(0.1f);
  }

  @Test
  @DisplayName("转写结果兼容纯文本与 JSON 两种返回：兼容端点返回的 JSON 提取 text 字段")
  void extractsTextFromJsonResponse() {
    assertThat(HttpTranscriptionAsrService.extractTranscriptText("你好，面试官"))
        .isEqualTo("你好，面试官");
    assertThat(HttpTranscriptionAsrService.extractTranscriptText(
        "{\"text\":\"我喜欢用 Java 写代码。\",\"language\":\"Chinese\",\"usage\":{\"type\":\"duration\",\"seconds\":3}}"))
        .isEqualTo("我喜欢用 Java 写代码。");
    assertThat(HttpTranscriptionAsrService.extractTranscriptText("{\"text\":\"\", \"language\": null}"))
        .isEmpty();
    assertThat(HttpTranscriptionAsrService.extractTranscriptText(null)).isEmpty();
    // 以 { 开头但不是合法 JSON 的文本原样返回
    assertThat(HttpTranscriptionAsrService.extractTranscriptText("{not json"))
        .isEqualTo("{not json");
    // 合法 JSON 但没有 text 字段也原样返回
    assertThat(HttpTranscriptionAsrService.extractTranscriptText("{\"segments\":[]}"))
        .isEqualTo("{\"segments\":[]}");
  }

  @Test
  @DisplayName("失败原因只保留 HTTP 状态码与结构化错误码，不回显上游 message")
  void describesFailureSafely() {
    OpenAIServiceException upstream = mock(OpenAIServiceException.class);
    when(upstream.statusCode()).thenReturn(401);
    when(upstream.code()).thenReturn(Optional.of("invalid_api_key"));
    when(upstream.getMessage()).thenReturn("Incorrect API key provided: sk-user-secret");

    assertThat(HttpTranscriptionAsrService.describeFailure(new RuntimeException("wrapper", upstream)))
        .isEqualTo("HTTP 401 [invalid_api_key]");
    assertThat(HttpTranscriptionAsrService.describeFailure(new IOException("secret body")))
        .isEqualTo("IOException");
  }

  @Test
  @DisplayName("未配置 Key 时直接转写抛出异常")
  void transcribeWithoutKeyFails() {
    VoiceInterviewProperties properties = configuredProperties();
    properties.getAsr().setApiKey("");
    HttpTranscriptionAsrService unconfigured =
        new HttpTranscriptionAsrService(properties, Runnable::run, null);

    assertThat(assertThrows(IllegalStateException.class,
        () -> unconfigured.transcribe(HttpTranscriptionAsrService.buildProbeWav(SAMPLE_RATE))))
        .hasMessageContaining("未配置");
  }
}
