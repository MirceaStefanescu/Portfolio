package com.example.realtimechat.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.example.realtimechat.controller.UserController;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration;
import org.springframework.boot.autoconfigure.websocket.servlet.WebSocketServletAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.simp.broker.SimpleBrokerMessageHandler;
import org.springframework.messaging.simp.stomp.StompHeaders;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.stomp.StompSessionHandlerAdapter;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;
import org.springframework.web.socket.sockjs.client.SockJsClient;
import org.springframework.web.socket.sockjs.client.WebSocketTransport;

@SpringBootTest(classes = WebSocketSessionLifecycleTest.Config.class,
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "app.demo-auth=false")
class WebSocketSessionLifecycleTest {
  private static final String ROOM = "/topic/rooms/lifecycle";
  private final HttpClient http = HttpClient.newHttpClient();
  private final ObjectMapper json = new ObjectMapper();
  private final WebSocketStompClient client = new WebSocketStompClient(
      new SockJsClient(List.of(new WebSocketTransport(new StandardWebSocketClient()))));

  @LocalServerPort int port;
  @Autowired SimpleBrokerMessageHandler broker;

  @AfterEach
  void stopClient() {
    client.stop();
  }

  @Test
  void logoutClosesEverySocketForThatSessionAndRemovesItsSubscriptions() throws Exception {
    var session = login(300);
    var otherSession = login(300);
    var first = subscribe(session);
    var second = subscribe(session);
    var other = subscribe(otherSession);
    await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(subscriberCount()).isEqualTo(3));

    var logout = http.send(request("/logout").header(HttpHeaders.COOKIE, session.cookie())
        .header(session.csrfHeader(), session.csrfToken())
        .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.discarding());
    assertThat(logout.statusCode()).isEqualTo(302);
    first.closed().get(5, TimeUnit.SECONDS);
    second.closed().get(5, TimeUnit.SECONDS);
    await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(subscriberCount()).isEqualTo(1));
    assertThat(other.session().isConnected()).isTrue();
    other.session().disconnect();
    await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(subscriberCount()).isZero());
  }

  @Test
  void idleSessionExpiryClosesTheSocketAndRemovesItsSubscription() throws Exception {
    var socket = subscribe(login(4));
    await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> assertThat(subscriberCount()).isEqualTo(1));

    socket.closed().get(12, TimeUnit.SECONDS);
    await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(subscriberCount()).isZero());
  }

  private Login login(int timeout) throws Exception {
    var login = http.send(request("/login/fixture?timeout=" + timeout).GET().build(),
        HttpResponse.BodyHandlers.discarding());
    assertThat(login.statusCode()).isEqualTo(200);
    String cookie = login.headers().firstValue(HttpHeaders.SET_COOKIE).orElseThrow().split(";", 2)[0];
    var csrf = http.send(request("/api/csrf").header(HttpHeaders.COOKIE, cookie).GET().build(),
        HttpResponse.BodyHandlers.ofString());
    assertThat(csrf.statusCode()).isEqualTo(200);
    var body = json.readTree(csrf.body());
    return new Login(cookie, body.get("headerName").asText(), body.get("token").asText());
  }

  private Connection subscribe(Login login) throws Exception {
    var httpHeaders = new WebSocketHttpHeaders();
    httpHeaders.add(HttpHeaders.COOKIE, login.cookie());
    var connectHeaders = new StompHeaders();
    connectHeaders.add(login.csrfHeader(), login.csrfToken());
    var closed = new CompletableFuture<Void>();
    var session = client.connectAsync("ws://localhost:" + port + "/ws", httpHeaders, connectHeaders,
        new StompSessionHandlerAdapter() {
          @Override
          public void handleTransportError(StompSession session, Throwable failure) {
            closed.complete(null);
          }
        }).get(5, TimeUnit.SECONDS);
    session.subscribe(ROOM, new StompSessionHandlerAdapter() {});
    return new Connection(session, closed);
  }

  private int subscriberCount() {
    var headers = SimpMessageHeaderAccessor.create(SimpMessageType.MESSAGE);
    headers.setDestination(ROOM);
    return broker.getSubscriptionRegistry()
        .findSubscriptions(MessageBuilder.createMessage(new byte[0], headers.getMessageHeaders())).size();
  }

  private HttpRequest.Builder request(String path) {
    return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).timeout(Duration.ofSeconds(5));
  }

  private record Login(String cookie, String csrfHeader, String csrfToken) {}
  private record Connection(StompSession session, CompletableFuture<Void> closed) {}

  @Configuration
  @TestComponent
  @ImportAutoConfiguration({PropertyPlaceholderAutoConfiguration.class, DispatcherServletAutoConfiguration.class,
      ServletWebServerFactoryAutoConfiguration.class, WebSocketServletAutoConfiguration.class})
  @Import({ChatSecurityTest.TestConfig.class, SecurityConfig.class,
      WebSocketConfig.class, WebSocketSecurityConfig.class, UserController.class, LoginFixture.class})
  static class Config {
    @Bean
    TomcatServletWebServerFactory webServer() {
      var factory = new TomcatServletWebServerFactory();
      factory.setBackgroundProcessorDelay(1);
      factory.addContextCustomizers(context -> {
        var manager = new org.apache.catalina.session.StandardManager();
        manager.setProcessExpiresFrequency(1);
        context.setManager(manager);
      });
      return factory;
    }
  }

  @RestController
  @TestComponent
  static class LoginFixture {
    @GetMapping("/login/fixture")
    void login(HttpServletRequest request, @RequestParam int timeout) {
      var security = SecurityContextHolder.createEmptyContext();
      security.setAuthentication(new UsernamePasswordAuthenticationToken("alice", "unused",
          AuthorityUtils.createAuthorityList("ROLE_USER")));
      var session = request.getSession();
      session.setMaxInactiveInterval(timeout);
      session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, security);
    }
  }
}
