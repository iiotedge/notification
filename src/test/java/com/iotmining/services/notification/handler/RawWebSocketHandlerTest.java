package com.iotmining.services.notification.handler;

import com.iotmining.services.notification.push.support.Tokens;
import com.iotmining.services.notification.utils.JwtUtil;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RawWebSocketHandlerTest {

    private static final String SECRET = Tokens.newSecret();
    private static final Tokens TOKENS = new Tokens(SECRET);

    private final RawWebSocketHandler handler = new RawWebSocketHandler(new JwtUtil(SECRET));

    private static WebSocketSession session(String token) {
        WebSocketSession session = mock(WebSocketSession.class);
        when(session.getId()).thenReturn("s-1");
        when(session.isOpen()).thenReturn(true);
        when(session.getUri()).thenReturn(URI.create("ws://localhost/ws/notifications?token=" + token));
        return session;
    }

    private static String withUserId(Object userId) {
        return TOKENS.sign(Tokens.builder().claim("tenantId", UUID.randomUUID().toString()).claim("userId", userId));
    }

    /** @return what the handler wrote to standard error */
    private String connect(WebSocketSession session) {
        PrintStream original = System.err;
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        System.setErr(new PrintStream(errors, true, StandardCharsets.UTF_8));
        try {
            handler.afterConnectionEstablished(session);
        } finally {
            System.setErr(original);
        }
        return errors.toString(StandardCharsets.UTF_8);
    }

    @Test
    void aTokenWithoutAUserIdIsNotAcceptable() throws Exception {
        WebSocketSession session = session(TOKENS.sign(Tokens.builder()));

        connect(session);

        verify(session).close(CloseStatus.NOT_ACCEPTABLE);
    }

    @Test
    void aUserIdThatIsNoUuidIsNotAcceptableAndNotShown() throws Exception {
        WebSocketSession text = session(withUserId("value-from-the-token"));
        WebSocketSession number = session(withUserId(42));

        String shown = connect(text) + connect(number);

        verify(text).close(CloseStatus.NOT_ACCEPTABLE);
        verify(number).close(CloseStatus.NOT_ACCEPTABLE);
        assertThat(shown).doesNotContain("value-from-the-token");
    }

    @Test
    void aUserTokenOpensTheSessionOfItsUser() throws Exception {
        UUID user = UUID.randomUUID();
        WebSocketSession session = session(TOKENS.user(user, UUID.randomUUID()));

        connect(session);
        handler.sendToUser(user, "hello");

        verify(session, never()).close(any());
        verify(session).sendMessage(new TextMessage("hello"));
    }
}
