package com.example.realtimechat.service;

import com.example.realtimechat.repository.ChatRoomRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.socket.messaging.SessionDisconnectEvent;

@Service
public class RoomPresence {
  public record Member(String sessionId, String name, long expiresAt, long typingUntil) {}
  private static final DefaultRedisScript<Long> LIMIT = new DefaultRedisScript<>(
      "local n=redis.call('INCR',KEYS[1]); if n==1 then redis.call('EXPIRE',KEYS[1],60) end; return n", Long.class);
  private static final String EVENTS = "chat:presence:v2:events";
  private static final int ROOM_CAPACITY = 128;
  private static final int PRINCIPAL_CAPACITY = 4;
  private static final Logger log = LoggerFactory.getLogger(RoomPresence.class);
  private record StoredMember(String owner, Member member) {}

  // Only new sessions need an admission scan. Prune and admit atomically across replicas.
  private static final DefaultRedisScript<Long> UPSERT = new DefaultRedisScript<>("""
      local existing = redis.call('HGET', KEYS[1], ARGV[1])
      local now = tonumber(ARGV[4])
      if not existing or cjson.decode(existing).member.expiresAt <= now then
        local entries = redis.call('HGETALL', KEYS[1])
        local total = 0
        local owned = 0
        for i = 1, #entries, 2 do
          local entry = cjson.decode(entries[i + 1])
          if entry.member.expiresAt <= now then
            redis.call('HDEL', KEYS[1], entries[i])
          else
            total = total + 1
            if entry.owner == ARGV[2] then owned = owned + 1 end
          end
        end
        if total >= tonumber(ARGV[5]) or owned >= tonumber(ARGV[6]) then return 0 end
      end
      redis.call('HSET', KEYS[1], ARGV[1], ARGV[3])
      redis.call('EXPIRE', KEYS[1], 90)
      return 1
      """, Long.class);
  private final Set<UUID> pendingSnapshots = ConcurrentHashMap.newKeySet();
  private final ScheduledExecutorService snapshots = Executors.newSingleThreadScheduledExecutor();
  private final StringRedisTemplate redis;
  private final SimpMessagingTemplate messages;
  private final ChatRoomRepository rooms;
  private final ObjectMapper mapper;
  public RoomPresence(StringRedisTemplate redis, SimpMessagingTemplate messages, ChatRoomRepository rooms, ObjectMapper mapper) {
    this.redis = redis; this.messages = messages; this.rooms = rooms; this.mapper = mapper;
  }

  public void rateLimit(String identity, String operation, int maximum) {
    Long count = redis.execute(LIMIT, List.of("chat:rate:" + operation + ":" + identity));
    if (count == null || count > maximum) throw new IllegalArgumentException("Rate limit exceeded; retry in a minute");
  }

  public void update(UUID room, String session, String principal, String name, boolean typing, boolean leave) {
    if (name == null || name.isBlank() || name.length() > 120) throw new IllegalArgumentException("Invalid display name");
    String owner = principal != null ? "principal:" + principal : "session:" + session;
    rateLimit(owner, "presence", 120);
    if (!rooms.existsById(room)) throw new IllegalArgumentException("Room not found");
    String sessionKey = sessionKey(session);
    String previous = redis.opsForValue().get(sessionKey);
    if (leave) {
      remove(room, session);
      if (room.toString().equals(previous)) redis.delete(sessionKey);
      return;
    }

    long now = System.currentTimeMillis();
    String value;
    try {
      value = mapper.writeValueAsString(new StoredMember(owner,
          new Member(session, name, now + 45000, typing ? now + 3000 : 0)));
    } catch (com.fasterxml.jackson.core.JsonProcessingException exception) {
      throw new IllegalStateException("Presence encoding failed", exception);
    }
    Long admitted = redis.execute(UPSERT, List.of(roomKey(room)), session, owner, value, Long.toString(now),
        Integer.toString(ROOM_CAPACITY), Integer.toString(PRINCIPAL_CAPACITY));
    if (!Long.valueOf(1).equals(admitted)) throw new IllegalArgumentException("Presence capacity reached");

    if (previous != null && !previous.equals(room.toString())) remove(UUID.fromString(previous), session);
    redis.opsForValue().set(sessionKey, room.toString(), Duration.ofSeconds(90));
    broadcast(room);
  }

  // Version these keys because the hash values and admission rules changed.
  private static String roomKey(UUID room) { return "chat:presence:v2:room:" + room; }
  private static String sessionKey(String session) { return "chat:presence:v2:session:" + session; }

  private void remove(UUID room, String session) {
    if (Long.valueOf(1).equals(redis.opsForHash().delete(roomKey(room), session))) broadcast(room);
  }

  private void broadcast(UUID room) {
    redis.convertAndSend(EVENTS, room.toString());
  }

  private void queueSnapshot(UUID room) {
    if (!pendingSnapshots.add(room)) return;
    snapshots.schedule(() -> {
      // Updates arriving during delivery can schedule one follow-up snapshot.
      pendingSnapshots.remove(room);
      try {
        deliverSnapshot(room);
      } catch (RuntimeException exception) {
        log.warn("Could not deliver presence for room {}", room, exception);
      }
    }, 250, TimeUnit.MILLISECONDS);
  }

  @PreDestroy
  void stopSnapshots() { snapshots.shutdownNow(); }

  private void deliverSnapshot(UUID room) {
    long now = System.currentTimeMillis();
    var members = new ArrayList<Member>();
    for (var value : redis.opsForHash().values(roomKey(room))) {
      try {
        Member member = mapper.readValue(value.toString(), StoredMember.class).member();
        if (member.expiresAt() > now) members.add(member);
      } catch (com.fasterxml.jackson.core.JsonProcessingException exception) {
        throw new IllegalStateException("Invalid stored presence", exception);
      }
    }
    members.sort(Comparator.comparing(Member::name).thenComparing(Member::sessionId));
    messages.convertAndSend("/topic/rooms/" + room + "/presence", Map.of("members", members, "serverTime", now));
  }

  @org.springframework.context.annotation.Bean
  @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name = "app.presence-enabled", havingValue = "true", matchIfMissing = true)
  org.springframework.data.redis.listener.RedisMessageListenerContainer presenceEvents(
      org.springframework.data.redis.connection.RedisConnectionFactory connection) {
    var container = new org.springframework.data.redis.listener.RedisMessageListenerContainer();
    container.setConnectionFactory(connection);
    container.addMessageListener((message, pattern) -> queueSnapshot(UUID.fromString(
        new String(message.getBody(), java.nio.charset.StandardCharsets.UTF_8))),
        new org.springframework.data.redis.listener.ChannelTopic(EVENTS));
    return container;
  }

  @EventListener
  public void disconnected(SessionDisconnectEvent event) {
    String room = redis.opsForValue().getAndDelete(sessionKey(event.getSessionId()));
    if (room != null) remove(UUID.fromString(room), event.getSessionId());
  }
}
