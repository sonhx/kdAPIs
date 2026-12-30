package com.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import com.github.benmanes.caffeine.cache.Cache;

class LookupCacheServiceTest {

    @Test
    void concurrentColdCacheMissesExecuteSingleQuery() throws Exception {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        LookupCacheService service = new LookupCacheService();
        ReflectionTestUtils.setField(service, "jdbcTemplate", jdbcTemplate);

        AtomicInteger queryCalls = new AtomicInteger(0);
        when(jdbcTemplate.queryForList(anyString())).thenAnswer(invocation -> {
            queryCalls.incrementAndGet();
            Thread.sleep(100);
            return List.of(
                    Map.of("id", 1, "fullname", "Nguyen Van A"),
                    Map.of("id", 2, "fullname", "Tran Thi B")
            );
        });

        int threads = 8;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Map<String, String>>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                Callable<Map<String, String>> task = () -> {
                    start.await();
                    return service.getPersonnelNames(Set.of("1", "2"));
                };
                futures.add(executor.submit(task));
            }
            start.countDown();
            for (Future<Map<String, String>> f : futures) {
                Map<String, String> result = f.get(5, TimeUnit.SECONDS);
                assertEquals("Nguyen Van A", result.get("1"));
                assertEquals("Tran Thi B", result.get("2"));
            }
        } finally {
            executor.shutdownNow();
        }

        assertEquals(1, queryCalls.get());
        verify(jdbcTemplate, times(1)).queryForList("SELECT id, fullname FROM personnel WHERE isDeleted = 0");
    }

    @Test
    @SuppressWarnings("unchecked")
    void dbFailureReturnsStaleSnapshotAndDoesNotCacheFailure() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        LookupCacheService service = new LookupCacheService();
        ReflectionTestUtils.setField(service, "jdbcTemplate", jdbcTemplate);

        when(jdbcTemplate.queryForList("SELECT id, fullname FROM personnel WHERE isDeleted = 0"))
                .thenReturn(List.of(Map.of("id", 1, "fullname", "Nguyen Van A")))
                .thenThrow(new RuntimeException("DB temporarily unavailable"))
                .thenReturn(List.of(Map.of("id", 1, "fullname", "Nguyen Van A Updated")));

        // Initial load succeeds and populates both cache and lastKnownPersonnelNames
        Map<String, String> initial = service.getPersonnelNames(Set.of("1"));
        assertEquals("Nguyen Van A", initial.get("1"));

        // Simulate cache TTL expiry without explicit eviction
        Cache<String, Map<String, String>> cache =
                (Cache<String, Map<String, String>>) ReflectionTestUtils.getField(service, "personnelNameCache");
        cache.invalidateAll();

        // DB failure falls back to stale snapshot instead of empty map
        Map<String, String> fallback = service.getPersonnelNames(Set.of("1"));
        assertEquals("Nguyen Van A", fallback.get("1"));

        // Next call retries DB because the failure was NOT cached
        Map<String, String> recovered = service.getPersonnelNames(Set.of("1"));
        assertEquals("Nguyen Van A Updated", recovered.get("1"));
        verify(jdbcTemplate, times(3)).queryForList("SELECT id, fullname FROM personnel WHERE isDeleted = 0");

        // Explicit eviction clears stale snapshot too
        service.evictPersonnelNames();
        when(jdbcTemplate.queryForList("SELECT id, fullname FROM personnel WHERE isDeleted = 0"))
                .thenThrow(new RuntimeException("DB down"));
        assertTrue(service.getPersonnelNames(Set.of("1")).isEmpty());
    }
}
