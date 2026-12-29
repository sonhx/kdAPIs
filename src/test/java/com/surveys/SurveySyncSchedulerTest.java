package com.surveys;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.web.client.RestTemplate;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class SurveySyncSchedulerTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private RestTemplate restTemplate;

    @Mock
    private PlatformTransactionManager transactionManager;

    @InjectMocks
    private SurveySyncScheduler scheduler;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(scheduler, "slinkApiKey", "test-key");
        ReflectionTestUtils.setField(scheduler, "detailsSyncPageSize", 200);
        ReflectionTestUtils.setField(scheduler, "endedLookbackDays", 7);
        ReflectionTestUtils.setField(scheduler, "noCampaignLookbackDays", 14);
        ReflectionTestUtils.setField(scheduler, "detailsSyncPageDelayMs", 0L);
    }

    private ResponseEntity<byte[]> buildApiResponse(int total, JSONArray items) {
        JSONObject data = new JSONObject();
        data.put("total", total);
        data.put("result", items);
        JSONObject root = new JSONObject();
        root.put("success", true);
        root.put("data", data);
        return new ResponseEntity<>(root.toString().getBytes(StandardCharsets.UTF_8), HttpStatus.OK);
    }

    private JSONObject buildResponseItem(String id, String surveyId, String updatedAtIso, JSONArray answers) {
        JSONObject item = new JSONObject();
        item.put("_id", id);
        item.put("idKhaoSat", surveyId);
        item.put("hoTen", "Nguyen Van A");
        item.put("userCode", "SV001");
        item.put("vaiTro", "SINH_VIEN");
        item.put("maLop", "D22CQCN01");
        item.put("idDot", "camp-1");
        item.put("answered", true);
        item.put("startedAt", updatedAtIso);
        item.put("createdAt", updatedAtIso);
        item.put("updatedAt", updatedAtIso);
        if (answers != null) {
            item.put("danhSachTraLoi", answers);
        }
        return item;
    }

    private JSONObject buildAnswer(String ansId, String questionId, String text) {
        JSONObject ans = new JSONObject();
        ans.put("_id", ansId);
        ans.put("idCauHoi", questionId);
        ans.put("traLoiText", text);
        return ans;
    }

    private void stubExistingUpdatedAt(String surveyId, List<Map.Entry<String, Timestamp>> rows) {
        doAnswer(invocation -> {
            RowCallbackHandler handler = invocation.getArgument(1);
            for (Map.Entry<String, Timestamp> entry : rows) {
                ResultSet rs = mock(ResultSet.class);
                when(rs.getString("id")).thenReturn(entry.getKey());
                when(rs.getTimestamp("updated_at")).thenReturn(entry.getValue());
                handler.processRow(rs);
            }
            return null;
        }).when(jdbcTemplate).query(
            eq("SELECT id, updated_at FROM dbo.survey_responses WHERE survey_id = ?"),
            any(RowCallbackHandler.class),
            eq(surveyId)
        );
    }

    @Test
    void emptySurveyReturnsZeroWithNoDbQueriesOrTransactions() {
        when(restTemplate.exchange(anyString(), eq(HttpMethod.GET), any(HttpEntity.class), eq(byte[].class)))
            .thenReturn(buildApiResponse(0, new JSONArray()));

        int result = scheduler.syncSurveyDetailsById("survey-empty", false);

        assertEquals(0, result);
        verifyNoInteractions(jdbcTemplate);
        verifyNoInteractions(transactionManager);
    }

    @Test
    void unchangedResponsesSkipTransactionsAndQuestionTypeQuery() {
        String tsIso = "2026-12-20T10:00:00Z";
        Timestamp ts = Timestamp.from(Instant.parse(tsIso));
        JSONArray items = new JSONArray()
            .put(buildResponseItem("r1", "s1", tsIso, new JSONArray().put(buildAnswer("a1", "q1", "good"))));

        when(restTemplate.exchange(anyString(), eq(HttpMethod.GET), any(HttpEntity.class), eq(byte[].class)))
            .thenReturn(buildApiResponse(1, items));
        stubExistingUpdatedAt("s1", List.of(Map.entry("r1", ts)));

        int result = scheduler.syncSurveyDetailsById("s1", false);

        assertEquals(1, result);
        verify(jdbcTemplate, times(1)).query(anyString(), any(RowCallbackHandler.class), eq("s1"));
        verify(jdbcTemplate, never()).queryForList(contains("survey_questions"), eq("s1"));
        verifyNoInteractions(transactionManager);
    }

    @Test
    void batchWritesNewAndUpdatedResponsesInSingleTransactionWithSingleQuestionLookup() {
        String oldTsIso = "2026-12-20T10:00:00Z";
        String newTsIso = "2026-12-21T10:00:00Z";
        Timestamp oldTs = Timestamp.from(Instant.parse(oldTsIso));

        JSONArray items = new JSONArray()
            // New response
            .put(buildResponseItem("r-new", "s1", newTsIso, new JSONArray().put(buildAnswer("a-new", "q1", "hello"))))
            // Updated response
            .put(buildResponseItem("r-upd", "s1", newTsIso, new JSONArray().put(buildAnswer("a-upd", "q1", "world"))))
            // Unchanged response
            .put(buildResponseItem("r-same", "s1", oldTsIso, new JSONArray().put(buildAnswer("a-same", "q1", "same"))));

        when(restTemplate.exchange(anyString(), eq(HttpMethod.GET), any(HttpEntity.class), eq(byte[].class)))
            .thenReturn(buildApiResponse(3, items));
        stubExistingUpdatedAt("s1", List.of(
            Map.entry("r-upd", oldTs),
            Map.entry("r-same", oldTs)
        ));
        when(jdbcTemplate.queryForList(contains("survey_questions"), eq("s1")))
            .thenReturn(List.of());
        when(transactionManager.getTransaction(any())).thenReturn(mock(TransactionStatus.class));

        int result = scheduler.syncSurveyDetailsById("s1", false);

        assertEquals(3, result);
        // Question types queried exactly once for the whole survey (not per response)
        verify(jdbcTemplate, times(1)).queryForList(contains("survey_questions"), eq("s1"));
        // Single transaction for the entire page
        verify(transactionManager, times(1)).getTransaction(any());
        verify(transactionManager, times(1)).commit(any());

        ArgumentCaptor<BatchPreparedStatementSetter> insertCaptor = ArgumentCaptor.forClass(BatchPreparedStatementSetter.class);
        verify(jdbcTemplate, times(1)).batchUpdate(startsWith("INSERT INTO survey_responses "), insertCaptor.capture());
        assertEquals(1, insertCaptor.getValue().getBatchSize());

        ArgumentCaptor<BatchPreparedStatementSetter> updateCaptor = ArgumentCaptor.forClass(BatchPreparedStatementSetter.class);
        verify(jdbcTemplate, times(1)).batchUpdate(startsWith("UPDATE survey_responses "), updateCaptor.capture());
        assertEquals(1, updateCaptor.getValue().getBatchSize());

        ArgumentCaptor<BatchPreparedStatementSetter> deleteCaptor = ArgumentCaptor.forClass(BatchPreparedStatementSetter.class);
        verify(jdbcTemplate, times(1)).batchUpdate(startsWith("DELETE FROM survey_response_answers "), deleteCaptor.capture());
        assertEquals(1, deleteCaptor.getValue().getBatchSize());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Object[]>> ansCaptor = ArgumentCaptor.forClass(List.class);
        verify(jdbcTemplate, times(1)).batchUpdate(startsWith("INSERT INTO survey_response_answers "), ansCaptor.capture());
        assertEquals(2, ansCaptor.getValue().size());
    }

    @Test
    void closedSurveyFastSkipsAfterPageOneWhenFullySynced() {
        ReflectionTestUtils.setField(scheduler, "detailsSyncPageSize", 1);

        String tsIso = "2026-12-20T10:00:00Z";
        Timestamp ts = Timestamp.from(Instant.parse(tsIso));
        JSONArray page1Items = new JSONArray()
            .put(buildResponseItem("r1", "s-closed", tsIso, new JSONArray()));

        when(restTemplate.exchange(anyString(), eq(HttpMethod.GET), any(HttpEntity.class), eq(byte[].class)))
            .thenReturn(buildApiResponse(5, page1Items));
        stubExistingUpdatedAt("s-closed", List.of(
            Map.entry("r1", ts),
            Map.entry("r2", ts),
            Map.entry("r3", ts),
            Map.entry("r4", ts),
            Map.entry("r5", ts)
        ));

        int result = scheduler.syncSurveyDetailsById("s-closed", true);

        assertEquals(5, result);
        verify(restTemplate, times(1)).exchange(contains("page=1&limit=1"), eq(HttpMethod.GET), any(HttpEntity.class), eq(byte[].class));
        verifyNoInteractions(transactionManager);
    }

    @Test
    void syncOngoingSurveyDetailsUsesCampaignWindowWithoutFilteringIgnoredAndPassesFastSkipFlag() {
        SurveySyncScheduler spyScheduler = spy(scheduler);
        doReturn(0).when(spyScheduler).syncSurveyDetailsById(anyString(), anyBoolean());

        when(jdbcTemplate.queryForList(anyString(), eq(7), eq(7), eq(14))).thenReturn(List.of(
            Map.of("id", "s-open", "has_campaigns", 1, "has_open_campaign", 1),
            Map.of("id", "s-ended", "has_campaigns", 1, "has_open_campaign", 0),
            Map.of("id", "s-nocamp", "has_campaigns", 0, "has_open_campaign", 0)
        ));

        spyScheduler.syncOngoingSurveyDetails(true);

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(jdbcTemplate).queryForList(sqlCaptor.capture(), eq(7), eq(7), eq(14));
        String sql = sqlCaptor.getValue();
        assertFalse(sql.toLowerCase().contains("is_ignored"), "Eligible sync SQL must NOT filter out is_ignored surveys");
        assertTrue(sql.contains("'MANUAL_EXCEL'"));
        assertTrue(sql.contains("'EXCEL'"));
        assertTrue(sql.contains("'EXCEL_SUMMARY'"));

        verify(spyScheduler).syncSurveyDetailsById("s-open", false);
        verify(spyScheduler).syncSurveyDetailsById("s-ended", true);
        verify(spyScheduler).syncSurveyDetailsById("s-nocamp", false);
    }
}
