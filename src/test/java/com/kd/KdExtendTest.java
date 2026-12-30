package com.kd;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import com.common.LookupCacheService;

class KdExtendTest {

    private JdbcTemplate coreJdbcTemplate;
    private JdbcTemplate evidenceJdbcTemplate;
    private LookupCacheService lookupCacheService;
    private KdExtend kdExtend;

    @BeforeEach
    void setUp() {
        coreJdbcTemplate = mock(JdbcTemplate.class);
        evidenceJdbcTemplate = mock(JdbcTemplate.class);
        lookupCacheService = mock(LookupCacheService.class);

        kdExtend = new KdExtend();
        ReflectionTestUtils.setField(kdExtend, "jdbcTemplate", coreJdbcTemplate);
        ReflectionTestUtils.setField(kdExtend, "evidenceJdbcTemplate", evidenceJdbcTemplate);
        ReflectionTestUtils.setField(kdExtend, "lookupCacheService", lookupCacheService);

        when(lookupCacheService.getPersonnelNames(any(Set.class))).thenReturn(Map.of("10", "Admin User"));
    }

    private static Map<String, Object> kdRow(int id, int ctId, String creatorId) {
        Map<String, Object> row = new HashMap<>();
        row.put("ID", id);
        row.put("ghi_chu", "note-" + id);
        row.put("FromYear", 2021);
        row.put("ToYear", 2026);
        row.put("cycle", 1);
        row.put("CreatedTime", "2026-01-01");
        row.put("CreatedBy", creatorId);
        row.put("CT_ID", ctId);
        row.put("ten_ct", "Program " + ctId);
        row.put("loai_hinh", "Trong nuoc");
        row.put("loai_hinh_id", 0);
        row.put("standard_id", 5);
        row.put("standard", "MOET");
        return row;
    }

    private static Map<String, Object> ctRow(int kdId, int id, String ten, String abbr) {
        Map<String, Object> row = new HashMap<>();
        row.put("KD_ID", kdId);
        row.put("ID", id);
        row.put("ten", ten);
        row.put("abbr", abbr);
        return row;
    }

    @Test
    void listKdBatchesCtLookupsIntoTwoQueriesTotal() {
        when(evidenceJdbcTemplate.queryForList(anyString(), any(Object[].class)))
                .thenReturn(List.of(
                        kdRow(1, 100, "10"),
                        kdRow(2, 101, "10"),
                        kdRow(3, 102, "99")
                ))
                .thenReturn(List.of(
                        ctRow(1, 100, "CSGD", "cs"),
                        ctRow(2, 101, "CNTT", "cntt"),
                        ctRow(2, 103, "ATTT", "attt")
                ));

        JSONArray result = kdExtend.listKd(-1, null);

        assertEquals(3, result.length());

        JSONObject kd1 = result.getJSONObject(0);
        assertEquals(1, kd1.getInt("id"));
        assertEquals("Admin User", kd1.getString("creator"));
        assertEquals(1, kd1.getJSONArray("progs").length());
        assertEquals("cs", kd1.getJSONArray("progs").getJSONObject(0).getString("abbr"));

        JSONObject kd2 = result.getJSONObject(1);
        assertEquals(2, kd2.getJSONArray("progs").length());

        JSONObject kd3 = result.getJSONObject(2);
        assertEquals(0, kd3.getJSONArray("progs").length());
        assertEquals("", kd3.getString("creator"));

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> paramsCaptor = ArgumentCaptor.forClass(Object[].class);
        verify(evidenceJdbcTemplate, times(2)).queryForList(sqlCaptor.capture(), paramsCaptor.capture());

        String kdSql = sqlCaptor.getAllValues().get(0);
        assertFalse(kdSql.contains("IN (SELECT DISTINCT"));
        assertEquals(0, paramsCaptor.getAllValues().get(0).length);

        String ctSql = sqlCaptor.getAllValues().get(1);
        assertTrue(ctSql.contains("IN (?,?,?)"));
        assertEquals(1, paramsCaptor.getAllValues().get(1)[0]);
        assertEquals(2, paramsCaptor.getAllValues().get(1)[1]);
        assertEquals(3, paramsCaptor.getAllValues().get(1)[2]);
    }

    @Test
    void listKdUsesDirectTypeAndScopePredicates() {
        when(evidenceJdbcTemplate.queryForList(anyString(), any(Object[].class)))
                .thenReturn(List.of());

        kdExtend.listKd(0, "cs");
        kdExtend.listKd(1, "ct");
        kdExtend.listKd(2, "cntt");

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> paramsCaptor = ArgumentCaptor.forClass(Object[].class);
        verify(evidenceJdbcTemplate, times(3)).queryForList(sqlCaptor.capture(), paramsCaptor.capture());

        assertTrue(sqlCaptor.getAllValues().get(0).contains("f.abbr = 'cs'"));
        assertEquals(1, paramsCaptor.getAllValues().get(0).length);
        assertEquals(0, paramsCaptor.getAllValues().get(0)[0]);

        assertTrue(sqlCaptor.getAllValues().get(1).contains("f.abbr <> 'cs'"));
        assertEquals(1, paramsCaptor.getAllValues().get(1).length);
        assertEquals(1, paramsCaptor.getAllValues().get(1)[0]);

        assertTrue(sqlCaptor.getAllValues().get(2).contains("f.abbr = ?"));
        assertEquals(2, paramsCaptor.getAllValues().get(2).length);
        assertEquals("cntt", paramsCaptor.getAllValues().get(2)[0]);
        assertEquals(2, paramsCaptor.getAllValues().get(2)[1]);
    }
}
