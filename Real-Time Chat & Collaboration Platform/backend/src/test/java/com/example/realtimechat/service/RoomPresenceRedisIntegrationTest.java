package com.example.realtimechat.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import com.example.realtimechat.controller.ChatWebSocketController;
import com.example.realtimechat.repository.ChatRoomRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.messaging.simp.SimpMessagingTemplate;

@EnabledIfEnvironmentVariable(named = "CHAT_TEST_REDIS_PORT", matches = "\\d+")
class RoomPresenceRedisIntegrationTest {
  private static LettuceConnectionFactory connection;
  private final UUID room = UUID.randomUUID();
  private final ChatRoomRepository rooms = mock(ChatRoomRepository.class);
  private final SimpMessagingTemplate messages = mock(SimpMessagingTemplate.class);
  private final ObjectMapper mapper = new ObjectMapper();
  private StringRedisTemplate redis;
  private RoomPresence presence;

  @BeforeAll
  static void connect() {
    connection = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("CHAT_TEST_REDIS_PORT")));
    connection.afterPropertiesSet();
  }

  @AfterAll
  static void disconnect() { connection.destroy(); }

  @BeforeEach
  void setUp() {
    redis = new StringRedisTemplate(connection);
    when(rooms.existsById(room)).thenReturn(true);
    presence = new RoomPresence(redis, messages, rooms, mapper);
  }

  @AfterEach
  void stopSnapshots() { presence.stopSnapshots(); }

  @Test
  void sharesTheUpdateBudgetAcrossAuthenticatedConnections() {
    String account = "account-" + room;
    redis.opsForValue().set("chat:rate:presence:principal:" + account, "119", java.time.Duration.ofMinutes(1));
    var controller = new ChatWebSocketController(null, presence);
    var activity = new ChatWebSocketController.Activity("ignored", false, false);
    controller.activity(room, activity, () -> account, room + "-first");
    assertThatIllegalArgumentException()
        .isThrownBy(() -> controller.activity(room, activity, () -> account, room + "-second"))
        .withMessageContaining("Rate limit");
    controller.activity(room, activity, () -> "other-" + room, room + "-third");
  }

  @Test
  void sharesAdmissionAcrossBackendsAndReleasesSlotsOnLeave() {
    RoomPresence other = new RoomPresence(redis, messages, rooms, mapper);
    try {
      String account = "account-" + room;
      for (int i = 0; i < 4; i++) presence.update(room, room + "-" + i, account, account, false, false);
      other.update(room, room + "-0", account, account, true, false);
      assertThatIllegalArgumentException()
          .isThrownBy(() -> other.update(room, room + "-4", account, account, false, false))
          .withMessageContaining("capacity");
      presence.update(room, room + "-0", account, account, false, true);
      other.update(room, room + "-4", account, account, false, false);
    } finally {
      other.stopSnapshots();
    }
  }

  @Test
  void capsRoomMembershipAndReclaimsExpiredSlots() {
    String key = "chat:presence:v2:room:" + room;
    for (int i = 0; i < 128; i++) {
      String account = room + "-account-" + i;
      presence.update(room, account, account, account, false, false);
    }
    String newcomer = room + "-new";
    assertThatIllegalArgumentException()
        .isThrownBy(() -> presence.update(room, newcomer, newcomer, newcomer, false, false))
        .withMessageContaining("capacity");

    redis.opsForHash().put(key, room + "-account-0", """
        {"owner":"expired","member":{"expiresAt":1}}
        """);
    presence.update(room, newcomer, newcomer, newcomer, false, false);
    assertThat(redis.opsForHash().size(key)).isEqualTo(128);
    assertThat(redis.opsForHash().hasKey(key, room + "-account-0")).isFalse();
  }

  @Test
  void publishesCurrentStateAfterCoalescingRoomChanges() throws Exception {
    var events = presence.presenceEvents(connection);
    events.afterPropertiesSet();
    try {
      events.start();
      String session = room + "-session";
      presence.update(room, session, null, "Demo", false, false);
      presence.update(room, session, null, "Demo", true, false);

      var destination = "/topic/rooms/" + room + "/presence";
      var payload = ArgumentCaptor.forClass(Object.class);
      verify(messages, timeout(5000)).convertAndSend(eq(destination), payload.capture());
      var snapshot = (Map<?, ?>) payload.getValue();
      assertThat((List<?>) snapshot.get("members")).hasSize(1);
      var member = (RoomPresence.Member) ((List<?>) snapshot.get("members")).getFirst();
      assertThat(member.sessionId()).isEqualTo(session);
      assertThat(member.typingUntil()).isPositive();

      presence.update(room, session, null, "Demo", false, true);
      verify(messages, timeout(5000).times(2)).convertAndSend(eq(destination), payload.capture());
      assertThat(((Map<?, ?>) payload.getValue()).get("members")).isEqualTo(List.of());
    } finally {
      events.destroy();
    }
  }
}
