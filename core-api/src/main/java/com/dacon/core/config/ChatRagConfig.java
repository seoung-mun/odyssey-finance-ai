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
      @Value("${app.openrouter-base-url:https://openrouter.ai/api}") String baseUrl,
      @Value("${app.openrouter-api-key}") String apiKey,
      @Value("${app.chat-rag-model:anthropic/claude-sonnet-4.6}") String model,
      @Value("${app.chat-rag-timeout:8s}") Duration timeout) {
    return create(baseUrl, apiKey, model, timeout);
  }

  public static ChatClient create(String baseUrl, String apiKey, String model, Duration timeout) {
    if (apiKey == null || apiKey.isBlank()) {
      throw new IllegalStateException("app.chat-rag-enabled=true requires OPENROUTER_API_KEY");
    }
    JdkClientHttpRequestFactory factory =
        new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(timeout).build());
    factory.setReadTimeout(timeout);
    OpenAiApi api =
        OpenAiApi.builder()
            .baseUrl(baseUrl)
            .apiKey(apiKey)
            .restClientBuilder(RestClient.builder().requestFactory(factory))
            .build();
    OpenAiChatOptions options =
        OpenAiChatOptions.builder()
            .model(model)
            .maxTokens(800)
            .temperature(0.2)
            // 학습·보관하는 provider로 라우팅하지 않는다(docs/evals/chat-rag.md 데이터 경계).
            .extraBody(Map.of("provider", Map.of("data_collection", "deny")))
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
