package com.example.realtimechat.config;

import jakarta.servlet.http.HttpSessionListener;
import java.util.Arrays;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketTransportRegistration;

@Configuration
@EnableWebSocketMessageBroker
public class WebSocketConfig implements WebSocketMessageBrokerConfigurer {
  private final String allowedOrigins;
  private final WebSocketSessionLifecycle sessionLifecycle;

  public WebSocketConfig(
      @Value("${app.cors-allowed-origins}") String allowedOrigins,
      @Value("${app.demo-auth:false}") boolean demoAuthEnabled) {
    this.allowedOrigins = allowedOrigins;
    this.sessionLifecycle = new WebSocketSessionLifecycle(demoAuthEnabled);
  }

  @Bean
  public HttpSessionListener webSocketSessionListener() {
    return sessionLifecycle;
  }

  @Override
  public void configureWebSocketTransport(WebSocketTransportRegistration registration) {
    registration.addDecoratorFactory(sessionLifecycle::decorate);
  }

  @Override
  public void configureMessageBroker(MessageBrokerRegistry config) {
    config.enableSimpleBroker("/topic", "/queue");
    config.setPreservePublishOrder(true);
    config.setApplicationDestinationPrefixes("/app");
  }

  @Override
  public void registerStompEndpoints(StompEndpointRegistry registry) {
    registry.addEndpoint("/ws")
        .setAllowedOriginPatterns(splitOrigins())
        .addInterceptors(sessionLifecycle)
        .withSockJS();
  }

  private String[] splitOrigins() {
    return Arrays.stream(allowedOrigins.split(","))
        .map(String::trim)
        .filter(origin -> !origin.isEmpty())
        .toArray(String[]::new);
  }
}
