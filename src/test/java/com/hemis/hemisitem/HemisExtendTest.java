package com.hemis.hemisitem;

import com.hanhdv.jdbc.ConnectionUtils;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import javax.sql.DataSource;
import java.sql.Connection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class HemisExtendTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private JdbcTemplate evidenceJdbcTemplate;

    @AfterEach
    void tearDown() {
        ConnectionUtils.setEvidenceDataSource(null);
    }

    @Test
    void assignFillingFormUsesCoreIqaJdbcTemplate() {
        HemisExtend hemisExtend = new HemisExtend();
        ReflectionTestUtils.setField(hemisExtend, "jdbcTemplate", jdbcTemplate);
        ReflectionTestUtils.setField(hemisExtend, "evidenceJdbcTemplate", evidenceJdbcTemplate);

        when(jdbcTemplate.update(contains("MERGE INTO TBL_HEMIS_ASSIGNMENT"), eq(10), eq(20), eq(30)))
                .thenReturn(1);

        int updated = hemisExtend.assignFillingForm(10, 20, 30);

        assertEquals(1, updated);
        verify(jdbcTemplate, times(1)).update(contains("MERGE INTO TBL_HEMIS_ASSIGNMENT"), eq(10), eq(20), eq(30));
        verifyNoInteractions(evidenceJdbcTemplate);
    }

    @Test
    void ktxStatsReadsFromEvidenceDbAndResolvesCreatorFromCoreDb() {
        HemisExtend hemisExtend = new HemisExtend();
        ReflectionTestUtils.setField(hemisExtend, "jdbcTemplate", jdbcTemplate);
        ReflectionTestUtils.setField(hemisExtend, "evidenceJdbcTemplate", evidenceJdbcTemplate);

        Map<String, Object> row = new HashMap<>();
        row.put("tong_dien_tich", 5000);
        row.put("soluong_sv", 1200);
        row.put("sv_co_nhu_cau", 800);
        row.put("sv_o_ktx", 600);
        row.put("CreatedTime", "2026-01-01");
        row.put("CreatedBy", 7);

        when(evidenceJdbcTemplate.queryForList(contains("FROM TBL_KTX"), eq(2026)))
                .thenReturn(List.of(row));
        when(jdbcTemplate.queryForList(contains("FROM users WHERE ID = ?"), eq(String.class), eq("7")))
                .thenReturn(List.of("Nguyen Van A"));

        JSONObject stats = hemisExtend.KTXStats(2026);

        assertNotNull(stats);
        assertEquals(2026, stats.getInt("nam"));
        assertEquals(5000, stats.getInt("tong_dien_tich"));
        assertEquals("Nguyen Van A", stats.getString("creator"));
        verify(evidenceJdbcTemplate, times(1)).queryForList(contains("FROM TBL_KTX"), eq(2026));
        verify(jdbcTemplate, times(1)).queryForList(contains("FROM users WHERE ID = ?"), eq(String.class), eq("7"));
    }

    @Test
    @SuppressWarnings("deprecation")
    void connectionUtilsDelegatesToEvidenceDataSourceWhenConfigured() throws Exception {
        DataSource mockDs = mock(DataSource.class);
        Connection mockConn = mock(Connection.class);
        when(mockDs.getConnection()).thenReturn(mockConn);

        ConnectionUtils.setEvidenceDataSource(mockDs);
        Connection conn = ConnectionUtils.getMyConnection();

        assertSame(mockConn, conn);
        verify(mockDs, times(1)).getConnection();
    }
}
