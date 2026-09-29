package com.dacon.core.config;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.web.client.RestClient;

/** kill-switch가 켜졌을 때만 OpenRouter 챗 클라이언트를 만든다. ChatModel 빈은 노출하지 않는다. */
@Configuration
public class ChatRagConfig {
  @Bean
  @ConditionalOnProperty(name = "app.chat-rag-enabled", havingValue = "true")
  ChatClient ragChatClient(
      @Value("${app.chat-rag-provider:openrouter}") String provider,
      @Value("${app.chat-rag-base-url:https://openrouter.ai/api}") String baseUrl,
      @Value("${app.openrouter-api-key}") String apiKey,
      @Value("${app.chat-rag-model:anthropic/claude-sonnet-4.6}") String model,
      @Value("${app.chat-rag-timeout:8s}") Duration timeout) {
    return create(
        Provider.valueOf(provider.toUpperCase(java.util.Locale.ROOT)),
        baseUrl,
        apiKey,
        model,
        timeout);
  }

  /** OpenAI 호환 API 두 곳만 지원한다. 요청 본문에 붙는 provider 전용 필드만 다르다. */
  public enum Provider {
    // 학습·보관하는 provider로 라우팅하지 않는다(docs/evals/chat-rag.md 데이터 경계).
    OPENROUTER(Map.of("provider", Map.of("data_collection", "deny"))),
    // qwen3 계열 thinking을 끈다. 켜 두면 추론 토큰으로 deadline을 넘긴다.
    OLLAMA(Map.of("reasoning_effort", "none"));

    private final Map<String, Object> extraBody;

    Provider(Map<String, Object> extraBody) {
      this.extraBody = extraBody;
    }
  }

  public static ChatClient create(
      Provider provider, String baseUrl, String apiKey, String model, Duration timeout) {
    if (provider == Provider.OPENROUTER && (apiKey == null || apiKey.isBlank())) {
      throw new IllegalStateException(
          "app.chat-rag-provider=openrouter requires OPENROUTER_API_KEY");
    }
    JdkClientHttpRequestFactory factory =
        new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(timeout).build());
    factory.setReadTimeout(timeout);
    OpenAiApi api =
        OpenAiApi.builder()
            .baseUrl(baseUrl)
            .apiKey(apiKey == null || apiKey.isBlank() ? "ollama" : apiKey)
            .restClientBuilder(RestClient.builder().requestFactory(factory))
            .build();
    OpenAiChatOptions options =
        OpenAiChatOptions.builder()
            .model(model)
            .maxTokens(800)
            .temperature(0.2)
            .extraBody(provider.extraBody)
            .build();
    OpenAiChatModel chatModel =
        OpenAiChatModel.builder()
            .openAiApi(api)
            .defaultOptions(options)
            .retryTemplate(RetryTemplate.builder().maxAttempts(1).build())
            .build();
    return ChatClient.create(chatModel);
  }
}
