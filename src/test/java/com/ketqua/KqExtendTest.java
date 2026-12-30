package com.ketqua;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import com.config.Config;
import com.kd.KdExtend;

class KqExtendTest {

    private JdbcTemplate evidenceJdbcTemplate;
    private KdExtend kdExtend;
    private KqExtend kqExtend;

    @BeforeEach
    void setUp() {
        evidenceJdbcTemplate = mock(JdbcTemplate.class);
        kdExtend = mock(KdExtend.class);

        kqExtend = new KqExtend();
        ReflectionTestUtils.setField(kqExtend, "jdbcTemplate", evidenceJdbcTemplate);
        ReflectionTestUtils.setField(kqExtend, "kdExtend", kdExtend);
    }

    private static Map<String, Object> kqRow(int kdId, int kqId, String abbr, String tenCt) {
        Map<String, Object> row = new HashMap<>();
        row.put("KD_ID", kdId);
        row.put("kq_id", kqId);
        row.put("abbr", abbr);
        row.put("ten_ct", tenCt);
        row.put("ten", "KQ " + kqId);
        row.put("ghi_chu", "note-" + kqId);
        row.put("CreatedTime", "2026-01-01");
        return row;
    }

    private static Map<String, Object> docRow(int id, int kqId, String loai, String so, String ten, String path, String expiryDate) {
        Map<String, Object> row = new HashMap<>();
        row.put("ID", id);
        row.put("kq_id", kqId);
        row.put("ten_ct", "CT");
        row.put("ten", ten);
        row.put("so", so);
        row.put("loai", loai);
        row.put("ghi_chu", "");
        row.put("CreatedTime", "2026-01-01");
        row.put("IssueDate", "2025-01-01");
        row.put("ExpiryDate", expiryDate);
        row.put("path", path);
        return row;
    }

    @Test
    void listKqBulkLoadsKetquaAndDocsInTwoQueries() {
        JSONArray kds = new JSONArray()
                .put(new JSONObject().put("id", 1).put("ten", "KD 1"))
                .put(new JSONObject().put("id", 2).put("ten", "KD 2"));
        when(kdExtend.listKd(-1, null)).thenReturn(kds);

        // Return rows already ordered with 'cs' before non-'cs' (matching ORDER BY CASE)
        when(evidenceJdbcTemplate.queryForList(anyString(), any(Object[].class)))
                .thenReturn(List.of(
                        kqRow(1, 10, "cs", "Co so giao duc"),
                        kqRow(1, 11, "cntt", "Cong nghe thong tin"),
                        kqRow(2, 20, "attt", "An toan thong tin")
                ))
                .thenReturn(List.of(
                        docRow(100, 10, "nq", "NQ-01", "nq.pdf", "/docs/nq.pdf", null),
                        docRow(101, 10, "qd", "QD-01", "qd.pdf", "/docs/qd.pdf", null),
                        docRow(102, 10, "gcn", "GCN-01", "gcn.pdf", "/docs/gcn.pdf", "2030-06-15"),
                        docRow(103, 11, "gcn", "GCN-02", "gcn2.pdf", null, "15/06/2031")
                ));

        JSONArray result = kqExtend.listKq(-1);

        assertEquals(2, result.length());

        JSONArray kd1Cts = result.getJSONObject(0).getJSONArray("cts");
        assertEquals(2, kd1Cts.length());
        assertEquals("cs", kd1Cts.getJSONObject(0).getString("abbr"));
        assertEquals("cntt", kd1Cts.getJSONObject(1).getString("abbr"));

        JSONObject ct10 = kd1Cts.getJSONObject(0);
        assertEquals(10, ct10.getInt("id"));
        assertEquals("NQ-01", ct10.getString("nq_so"));
        assertEquals(Config.host + "/docs/nq.pdf", ct10.getString("nq_path"));
        assertEquals("QD-01", ct10.getString("qd_so"));
        assertEquals(Config.host + "/docs/qd.pdf", ct10.getString("qd_path"));
        assertEquals("GCN-01", ct10.getString("gcn_so"));
        assertEquals(Config.host + "/docs/gcn.pdf", ct10.getString("gcn_path"));
        assertEquals("15/06/2030", ct10.getString("gcn_thoihan"));
        assertEquals("2030-06-15", ct10.getString("gcn_th"));
        assertEquals("15/09/2029", ct10.getString("tdg_next"));
        assertEquals("15/12/2027", ct10.getString("bcrs_next"));

        JSONObject ct11 = kd1Cts.getJSONObject(1);
        assertEquals("GCN-02", ct11.getString("gcn_so"));
        assertEquals("", ct11.getString("gcn_path"));
        assertEquals("15/06/2031", ct11.getString("gcn_thoihan"));
        assertEquals("2031-06-15", ct11.getString("gcn_th"));

        JSONArray kd2Cts = result.getJSONObject(1).getJSONArray("cts");
        assertEquals(1, kd2Cts.length());
        assertEquals("", kd2Cts.getJSONObject(0).getString("nq_so"));

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> paramsCaptor = ArgumentCaptor.forClass(Object[].class);
        verify(evidenceJdbcTemplate, times(2)).queryForList(sqlCaptor.capture(), paramsCaptor.capture());

        String kqSql = sqlCaptor.getAllValues().get(0);
        assertFalse(kqSql.contains("UNION ALL"));
        assertTrue(kqSql.contains("ORDER BY CASE WHEN a.abbr = 'cs' THEN 0 ELSE 1 END"));
        assertTrue(kqSql.contains("b.KD_ID IN (?,?)"));
        assertEquals(2, paramsCaptor.getAllValues().get(0).length);

        String docSql = sqlCaptor.getAllValues().get(1);
        assertTrue(docSql.contains("SELECT * FROM TBL_KETQUA_DOC"));
        assertTrue(docSql.contains("kq_id IN (?,?,?)"));
        assertEquals(3, paramsCaptor.getAllValues().get(1).length);
    }

    @Test
    void listKqBindsScopeParameterWhenProvided() {
        when(kdExtend.listKd(anyInt(), any())).thenReturn(new JSONArray().put(new JSONObject().put("id", 5)));
        when(evidenceJdbcTemplate.queryForList(anyString(), any(Object[].class))).thenReturn(List.of());

        kqExtend.listKq(1);

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> paramsCaptor = ArgumentCaptor.forClass(Object[].class);
        verify(evidenceJdbcTemplate, times(1)).queryForList(sqlCaptor.capture(), paramsCaptor.capture());

        assertTrue(sqlCaptor.getValue().contains("AND b.scope = ?"));
        assertEquals(2, paramsCaptor.getValue().length);
        assertEquals(5, paramsCaptor.getValue()[0]);
        assertEquals(1, paramsCaptor.getValue()[1]);
    }
}
