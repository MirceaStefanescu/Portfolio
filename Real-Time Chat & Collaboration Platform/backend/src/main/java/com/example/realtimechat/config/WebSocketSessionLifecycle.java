package com.example.realtimechat.config;

import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpSessionEvent;
import jakarta.servlet.http.HttpSessionListener;
import java.io.IOException;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.WebSocketHandlerDecorator;
import org.springframework.web.socket.server.HandshakeInterceptor;

final class WebSocketSessionLifecycle implements HttpSessionListener, HandshakeInterceptor {
  private static final Logger log = LoggerFactory.getLogger(WebSocketSessionLifecycle.class);
  private static final String ATTRIBUTE = WebSocketSessionLifecycle.class.getName();
  private static final CloseStatus SESSION_ENDED = CloseStatus.POLICY_VIOLATION.withReason("HTTP session ended");

  private final boolean demoAuthEnabled;

  WebSocketSessionLifecycle(boolean demoAuthEnabled) {
    this.demoAuthEnabled = demoAuthEnabled;
  }

  @Override
  public void sessionCreated(HttpSessionEvent event) {
    event.getSession().setAttribute(ATTRIBUTE, new Connections());
  }

  @Override
  public void sessionDestroyed(HttpSessionEvent event) {
    if (event.getSession().getAttribute(ATTRIBUTE) instanceof Connections connections) {
      connections.revoke();
    }
  }

  @Override
  public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                 WebSocketHandler handler, Map<String, Object> attributes) {
    if (request instanceof ServletServerHttpRequest servletRequest) {
      HttpSession session = servletRequest.getServletRequest().getSession(false);
      if (session != null) {
        try {
          if (session.getAttribute(ATTRIBUTE) instanceof Connections connections && !connections.revoked) {
            attributes.put(ATTRIBUTE, connections);
            return true;
          }
        } catch (IllegalStateException expired) {
          // The container invalidated the session during this handshake.
        }
        return false;
      }
    }
    return demoAuthEnabled;
  }

  @Override
  public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                             WebSocketHandler handler, Exception failure) {
  }

  static boolean isRevoked(Map<String, Object> attributes) {
    return attributes != null && attributes.get(ATTRIBUTE) instanceof Connections connections && connections.revoked;
  }

  WebSocketHandler decorate(WebSocketHandler handler) {
    return new WebSocketHandlerDecorator(handler) {
      @Override
      public void afterConnectionEstablished(WebSocketSession socket) throws Exception {
        Connections connections = (Connections) socket.getAttributes().get(ATTRIBUTE);
        if (connections != null && connections.revoked) {
          socket.close(SESSION_ENDED);
          return;
        }
        super.afterConnectionEstablished(socket);
        if (connections != null && !connections.add(socket)) {
          socket.close(SESSION_ENDED);
        }
      }

      @Override
      public void afterConnectionClosed(WebSocketSession socket, CloseStatus status) throws Exception {
        Connections connections = (Connections) socket.getAttributes().get(ATTRIBUTE);
        if (connections != null) {
          connections.remove(socket);
        }
        super.afterConnectionClosed(socket, status);
      }
    };
  }

  // Handshakes retain this object so a connection finishing after logout cannot escape revocation.
  private static final class Connections {
    private final Set<WebSocketSession> sockets = new HashSet<>();
    private volatile boolean revoked;

    synchronized boolean add(WebSocketSession socket) {
      if (revoked) {
        return false;
      }
      if (socket.isOpen()) {
        sockets.add(socket);
      }
      return true;
    }

    synchronized void remove(WebSocketSession socket) {
      sockets.remove(socket);
    }

    void revoke() {
      Set<WebSocketSession> closing;
      synchronized (this) {
        revoked = true;
        closing = Set.copyOf(sockets);
        sockets.clear();
      }
      for (WebSocketSession socket : closing) {
        try {
          socket.close(SESSION_ENDED);
        } catch (IOException | RuntimeException failure) {
          log.warn("Could not close a WebSocket after HTTP session destruction", failure);
        }
      }
    }
  }
}
