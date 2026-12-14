package com.session;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class SessionServiceCacheTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    private SessionService sessionService;

    @BeforeEach
    void setUp() {
        sessionService = new SessionService();
        ReflectionTestUtils.setField(sessionService, "jdbcTemplate", jdbcTemplate);
    }

    private struct_session makeSession(String userIdStr, int userId) {
        struct_session s = new struct_session();
        s.sUserId = userIdStr;
        s.UserID = userId;
        s.State = 0;
        return s;
    }

    @Test
    @SuppressWarnings("unchecked")
    void cachesValidSessionAndReturnsDefensiveCopy() {
        when(jdbcTemplate.query(anyString(), any(RowMapper.class), eq("tok-1")))
                .thenReturn(List.of(makeSession("42", 42)));

        struct_session first = sessionService.getSessionInfo("tok-1");
        assertNotNull(first);
        assertEquals(42, first.UserID);

        // Mutate the returned object — must NOT pollute cached copy
        first.UserID = 999;
        first.OrgID = 777;

        struct_session second = sessionService.getSessionInfo("tok-1");
        assertNotNull(second);
        assertEquals(42, second.UserID);
        assertEquals(0, second.OrgID);

        verify(jdbcTemplate, times(1)).query(anyString(), any(RowMapper.class), eq("tok-1"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void doesNotCacheMissingSessions() {
        when(jdbcTemplate.query(anyString(), any(RowMapper.class), eq("missing")))
                .thenReturn(Collections.emptyList());

        assertNull(sessionService.getSessionInfo("missing"));
        assertNull(sessionService.getSessionInfo("missing"));

        verify(jdbcTemplate, times(2)).query(anyString(), any(RowMapper.class), eq("missing"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void invalidateSessionForcesReloadOnNextLookup() {
        when(jdbcTemplate.query(anyString(), any(RowMapper.class), eq("tok-2")))
                .thenReturn(List.of(makeSession("7", 7)))
                .thenReturn(Collections.emptyList());

        assertNotNull(sessionService.getSessionInfo("tok-2"));
        sessionService.invalidateSession("tok-2");
        assertNull(sessionService.getSessionInfo("tok-2"));

        verify(jdbcTemplate, times(2)).query(anyString(), any(RowMapper.class), eq("tok-2"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void createSessionEvictsOnlyThatUsersCachedSessions() {
        when(jdbcTemplate.query(anyString(), any(RowMapper.class), eq("u1-old")))
                .thenReturn(List.of(makeSession("1", 1)))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.query(anyString(), any(RowMapper.class), eq("u2-tok")))
                .thenReturn(List.of(makeSession("2", 2)));

        // Populate cache for user 1 and user 2
        assertNotNull(sessionService.getSessionInfo("u1-old"));
        assertNotNull(sessionService.getSessionInfo("u2-tok"));

        // User 1 logs in again -> evicts u1-old, keeps u2-tok cached
        String newTok = sessionService.createSession(1);
        assertNotNull(newTok);

        assertNull(sessionService.getSessionInfo("u1-old"));
        assertNotNull(sessionService.getSessionInfo("u2-tok"));

        verify(jdbcTemplate, times(2)).query(anyString(), any(RowMapper.class), eq("u1-old"));
        verify(jdbcTemplate, times(1)).query(anyString(), any(RowMapper.class), eq("u2-tok"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void demoSessionBypassIsDisabledByDefaultAndRequiresExplicitOptIn() {
        when(jdbcTemplate.query(anyString(), any(RowMapper.class), eq("demo-session")))
                .thenReturn(Collections.emptyList());

        assertNull(sessionService.getSessionInfo("demo-session"));
        verify(jdbcTemplate, times(1)).query(anyString(), any(RowMapper.class), eq("demo-session"));

        ReflectionTestUtils.setField(sessionService, "demoSessionEnabled", true);
        struct_session demo = sessionService.getSessionInfo("demo-session");
        assertNotNull(demo);
        assertEquals(1, demo.UserID);
    }
}
