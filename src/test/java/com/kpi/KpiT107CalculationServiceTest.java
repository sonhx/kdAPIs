package com.kpi;

import com.kpi.StudentSurveyKpiSupport.PeriodResolution;
import com.kpi.StudentSurveyKpiSupport.QuestionMeta;
import com.surveys.SurveySyncScheduler;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class KpiT107CalculationServiceTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private StudentSurveyKpiSupport support;

    @Mock
    private kpiExtend kpiExtendService;

    @Mock
    private SurveySyncScheduler surveySyncScheduler;

    @InjectMocks
    private KpiT107CalculationService service;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(service, "surveyPrefix", "Phiếu khảo sát sinh viên về chương trình đào tạo");
    }

    @Test
    void findMatchingSurveysUsesStrictPrefixAndExcludesManualExcelAndIgnored() {
        when(jdbcTemplate.queryForList(anyString(), any(SqlParameterValue.class)))
            .thenReturn(List.of(Map.of(
                "id", "69e7a7963275a607e9687d48",
                "title", "Phiếu khảo sát sinh viên về chương trình đào tạo vào cuối năm học 2026",
                "is_active", false,
                "input_method", ""
            )));

        List<Map<String, Object>> surveys = service.findMatchingSurveys();
        assertEquals(1, surveys.size());
        assertEquals("69e7a7963275a607e9687d48", surveys.get(0).get("id"));

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<SqlParameterValue> paramCaptor = ArgumentCaptor.forClass(SqlParameterValue.class);
        verify(jdbcTemplate).queryForList(sqlCaptor.capture(), paramCaptor.capture());

        String sql = sqlCaptor.getValue();
        assertTrue(sql.contains("WHERE title LIKE ?"));
        assertTrue(sql.contains("<> 'MANUAL_EXCEL'"));
        assertTrue(sql.contains("is_ignored = 0 OR is_ignored IS NULL"));
        assertFalse(sql.contains("id = 'T1.07'"));
        assertEquals("Phiếu khảo sát sinh viên về chương trình đào tạo%", paramCaptor.getValue().getValue());
    }

    @Test
    void findMatchingSurveysDecodesMojibakePrefix() {
        String original = "Phiếu khảo sát sinh viên về chương trình đào tạo";
        String mojibake = new String(original.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
        ReflectionTestUtils.setField(service, "surveyPrefix", mojibake);

        when(jdbcTemplate.queryForList(anyString(), any(SqlParameterValue.class)))
            .thenReturn(Collections.emptyList());

        service.findMatchingSurveys();

        ArgumentCaptor<SqlParameterValue> paramCaptor = ArgumentCaptor.forClass(SqlParameterValue.class);
        verify(jdbcTemplate).queryForList(anyString(), paramCaptor.capture());
        assertEquals(original + "%", paramCaptor.getValue().getValue());
    }

    @Test
    void findTargetQuestionsLoadsAllMatrixQuestions() {
        List<Map<String, Object>> rawRows = List.of(
            Map.of("id", "Q1", "block_id", "B1", "question_type", "GridSingleChoice", "content", "Chuẩn đầu ra chương trình đào tạo"),
            Map.of("id", "Q2", "block_id", "B1", "question_type", "GridSingleChoice", "content", "Tầm nhìn – Sứ mạng – Giá trị cốt lõi")
        );
        when(jdbcTemplate.queryForList(contains("GridSingleChoice"), eq("S1"))).thenReturn(rawRows);
        List<QuestionMeta> expected = List.of(
            new QuestionMeta("Q1", "GridSingleChoice", "Chuẩn đầu ra chương trình đào tạo", Collections.emptyMap(), Collections.emptyMap()),
            new QuestionMeta("Q2", "GridSingleChoice", "Tầm nhìn – Sứ mạng – Giá trị cốt lõi", Collections.emptyMap(), Collections.emptyMap())
        );
        when(support.loadQuestionMetaList(rawRows)).thenReturn(expected);

        List<QuestionMeta> result = service.findTargetQuestions("S1");
        assertEquals(2, result.size());
        verify(jdbcTemplate).queryForList(
            argThat((String sql) -> sql.contains("'GridSingleChoice', 'GridMultipleChoice'")),
            eq("S1")
        );
    }

    @Test
    void calculateCampaignAllLikertScoresDeduplicatesRespondentsAndReconcilesRowIds() {
        QuestionMeta q1 = new QuestionMeta(
            "Q1", "GridSingleChoice", "Đánh giá tổng thể CTĐT",
            Map.of("MD5_ROW_1", "Tôi hài lòng với chất lượng tổng thể của CTĐT"),
            Collections.emptyMap()
        );
        QuestionMeta q2 = new QuestionMeta(
            "Q2", "GridSingleChoice", "Tầm nhìn – Sứ mạng",
            Map.of("MD5_ROW_2", "Sứ mạng phản ánh đúng vai trò"),
            Collections.emptyMap()
        );

        String q1Resp1 = new JSONArray(List.of(
            Map.of("idHang", "MONGO_RAW_1", "textHang", "Tôi hài lòng với chất lượng tổng thể của CTĐT", "textCot", "5 = Rất đồng ý")
        )).toString();
        String q2Resp1 = new JSONArray(List.of(
            Map.of("idHang", "MONGO_RAW_2", "textHang", "Sứ mạng phản ánh đúng vai trò", "textCot", "4 = Hài lòng")
        )).toString();
        String q1Resp2 = new JSONArray(List.of(
            Map.of("idHang", "MONGO_RAW_1", "textHang", "  Tôi hài lòng với chất lượng tổng thể của CTĐT  ", "textCot", "3 = Bình thường")
        )).toString();

        when(jdbcTemplate.queryForList(contains("r.id AS response_id"), eq("S1"), eq("C1"), eq("Q1"), eq("Q2")))
            .thenReturn(List.of(
                Map.of("response_id", "RESP_1", "question_id", "Q1", "choices", q1Resp1),
                Map.of("response_id", "RESP_1", "question_id", "Q2", "choices", q2Resp1),
                Map.of("response_id", "RESP_2", "question_id", "Q1", "choices", q1Resp2)
            ));

        KpiT107CalculationService.CampaignCalculationResult calc =
            service.calculateCampaignAllLikertScores("S1", "C1", List.of(q1, q2));

        // 2 distinct respondents (RESP_1 answered both Q1 and Q2 -> counted ONCE)
        assertEquals(2, calc.totalRespondents);
        assertEquals(3, calc.totalItemRatings);
        // (5 + 4 + 3) / 3 = 4.00
        assertEquals(4.00, calc.overallAverage, 0.001);
        assertEquals(12.0, calc.overallSum, 0.001);
        // Reconciled into the 2 MD5 matrix rows (no duplicates from MONGO_RAW_1 / whitespace variant)
        assertEquals(2, calc.criteriaBreakdown.size());
        assertEquals("MD5_ROW_1", calc.criteriaBreakdown.get(0).stats.id);
        assertEquals(2, calc.criteriaBreakdown.get(0).stats.count);
        assertEquals(4.00, calc.criteriaBreakdown.get(0).stats.getAverage(), 0.001);
        assertEquals("MD5_ROW_2", calc.criteriaBreakdown.get(1).stats.id);
        assertEquals(1, calc.criteriaBreakdown.get(1).stats.count);
        assertEquals(4.00, calc.criteriaBreakdown.get(1).stats.getAverage(), 0.001);
    }

    @Test
    void calculateAndSaveT107UpsertsInstitutionalDeptAndSingleDetailRow() {
        when(jdbcTemplate.queryForList(contains("FROM kpi_definitions"), eq("T1.07")))
            .thenReturn(List.of(Map.of("kpi_id", 10, "cycle_id", 6, "target", 3.5)));
        when(jdbcTemplate.queryForList(contains("WHERE title LIKE ?"), any(SqlParameterValue.class)))
            .thenReturn(List.of(Map.of("id", "S1", "title", "Phiếu khảo sát sinh viên về chương trình đào tạo vào cuối năm học 2026", "is_active", false, "input_method", "")));

        List<Map<String, Object>> qRows = List.of(
            Map.of("id", "Q1", "block_id", "B1", "question_type", "GridSingleChoice", "content", "Đánh giá tổng thể")
        );
        when(jdbcTemplate.queryForList(contains("GridSingleChoice"), eq("S1"))).thenReturn(qRows);
        when(support.loadQuestionMetaList(qRows)).thenReturn(List.of(
            new QuestionMeta("Q1", "GridSingleChoice", "Đánh giá tổng thể",
                Map.of("R1", "Tôi hài lòng với chất lượng tổng thể của CTĐT"), Collections.emptyMap())
        ));

        Map<String, Object> camp = new HashMap<>();
        camp.put("id", "C1");
        camp.put("survey_id", "S1");
        camp.put("title", "Đợt 2026");
        camp.put("semester_code", "20261");
        camp.put("semester_name", "Học kỳ 1 Năm học 2026 - 2027");
        camp.put("start_time", null);
        camp.put("end_time", null);
        camp.put("is_active", Boolean.FALSE);
        when(jdbcTemplate.queryForList(contains("FROM dbo.survey_campaigns WITH (NOLOCK)"), eq("S1")))
            .thenReturn(List.of(camp));
        when(support.resolvePeriodForCampaign(eq(camp), eq(6), any(Date.class), eq("T1.07")))
            .thenReturn(new PeriodResolution(713, "TERM_2026-2027_HK1"));

        String choices = new JSONArray(List.of(
            Map.of("idHang", "RAW1", "textHang", "Tôi hài lòng với chất lượng tổng thể của CTĐT", "textCot", "4 = Đồng ý")
        )).toString();
        when(jdbcTemplate.queryForList(contains("r.id AS response_id"), eq("S1"), eq("C1"), eq("Q1")))
            .thenReturn(List.of(Map.of("response_id", "RESP_1", "question_id", "Q1", "choices", choices)));

        when(jdbcTemplate.queryForList(contains("FROM kpi_data_points WITH (NOLOCK) WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL"), eq(10), eq(713)))
            .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForObject(contains("SELECT TOP 1 data_id FROM kpi_data_points"), eq(Integer.class), eq(10), eq(713)))
            .thenReturn(901);
        when(jdbcTemplate.queryForList(contains("FROM kpi_assignments WITH (NOLOCK) WHERE kpi_id = ? AND department_id IS NOT NULL"), eq(String.class), eq(10)))
            .thenReturn(List.of("DEPT_QA"));
        when(jdbcTemplate.queryForList(contains("AND department_id = ? ORDER BY data_id DESC"), eq(10), eq(713), eq("DEPT_QA")))
            .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForObject(contains("FROM dbo.kpi_t107_survey_details"), eq(Integer.class), eq(713), eq("C1")))
            .thenReturn(0);

        JSONObject res = service.calculateAndSaveT107(new Date(), true);

        assertEquals("SUCCESS", res.getString("status"));
        assertEquals("T1.07", res.getString("kpi_code"));
        assertEquals(713, res.getInt("period_id"));
        assertEquals("TERM_2026-2027_HK1", res.getString("period_code"));
        assertEquals(4.00, res.getDouble("actual_value"), 0.001);
        assertEquals(1, res.getInt("total_periods_updated"));

        verify(jdbcTemplate).update(
            contains("INSERT INTO kpi_data_points (kpi_id, period_id, actual_value"),
            eq(10), eq(713), eq(4.0), eq(5), any(SqlParameterValue.class)
        );
        verify(jdbcTemplate).update(
            contains("INSERT INTO kpi_data_points (kpi_id, period_id, department_id, actual_value"),
            eq(10), eq(713), eq("DEPT_QA"), eq(4.0), eq(5), any(SqlParameterValue.class)
        );
        verify(jdbcTemplate).update(
            contains("INSERT INTO dbo.kpi_t107_survey_details"),
            eq(713), eq("TERM_2026-2027_HK1"), eq("S1"), any(), eq("C1"), any(),
            eq("ALL_LIKERT_MATRIX"), any(), eq(1), eq(4.0), any(), eq("CLOSED")
        );
        verify(surveySyncScheduler, never()).syncSurveyDetailsById(anyString());
        verify(kpiExtendService).invalidateKpisWithAssignmentsCache();
    }

    @Test
    void calculateAndSaveT107TargetedBackfillHandlesLockOverwriteApprovedAndWarning() {
        when(jdbcTemplate.queryForList(contains("FROM kpi_definitions"), eq("T1.07")))
            .thenReturn(List.of(Map.of("kpi_id", 10, "cycle_id", 6, "target", 3.5)));
        when(jdbcTemplate.queryForList(contains("FROM dbo.period_instances WITH (NOLOCK) WHERE cycle_id = ? AND period_code = ?"), eq(6), eq("TERM_2026-2027_HK1")))
            .thenReturn(List.of(Map.of("period_id", 713, "period_code", "TERM_2026-2027_HK1")));
        when(jdbcTemplate.queryForList(contains("WHERE title LIKE ?"), any(SqlParameterValue.class)))
            .thenReturn(List.of(Map.of("id", "S1", "title", "Phiếu khảo sát sinh viên về chương trình đào tạo 2026", "is_active", false, "input_method", "")));

        List<Map<String, Object>> qRows = List.of(
            Map.of("id", "Q1", "block_id", "B1", "question_type", "GridSingleChoice", "content", "Đánh giá tổng thể")
        );
        when(jdbcTemplate.queryForList(contains("GridSingleChoice"), eq("S1"))).thenReturn(qRows);
        when(support.loadQuestionMetaList(qRows)).thenReturn(List.of(
            new QuestionMeta("Q1", "GridSingleChoice", "Đánh giá tổng thể",
                Map.of("R1", "Tổng thể"), Collections.emptyMap())
        ));

        Map<String, Object> camp = new HashMap<>();
        camp.put("id", "C1");
        camp.put("survey_id", "S1");
        camp.put("title", "Đợt 2026");
        camp.put("semester_code", "20261");
        camp.put("semester_name", "Học kỳ 1 Năm học 2026 - 2027");
        camp.put("start_time", null);
        camp.put("end_time", null);
        camp.put("is_active", Boolean.FALSE);
        when(jdbcTemplate.queryForList(contains("FROM dbo.survey_campaigns WITH (NOLOCK)"), eq("S1")))
            .thenReturn(List.of(camp));
        when(support.resolvePeriodForCampaign(eq(camp), eq(6), any(Date.class), eq("T1.07")))
            .thenReturn(new PeriodResolution(713, "TERM_2026-2027_HK1"));

        String choices = new JSONArray(List.of(
            Map.of("idHang", "RAW1", "textHang", "Tổng thể", "textCot", "4 = Hài lòng")
        )).toString();
        when(jdbcTemplate.queryForList(contains("r.id AS response_id"), eq("S1"), eq("C1"), eq("Q1")))
            .thenReturn(List.of(Map.of("response_id", "RESP_1", "question_id", "Q1", "choices", choices)));

        Map<String, Object> lockedDp = new LinkedHashMap<>();
        lockedDp.put("data_id", 555);
        lockedDp.put("actual_value", 3.80);
        lockedDp.put("is_auto_locked", 1);
        lockedDp.put("is_approved", 0);
        lockedDp.put("entry_source", "MANUAL_DIRECT");
        when(jdbcTemplate.queryForList(contains("FROM kpi_data_points WITH (NOLOCK) WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL"), eq(10), eq(713)))
            .thenReturn(List.of(lockedDp));

        // 1) Locked period without confirmation -> CONFIRM_OVERWRITE_LOCKED
        JSONObject confirm = service.calculateAndSaveT107(new Date(), false, "TERM_2026-2027_HK1", null, false);
        assertEquals("CONFIRM_OVERWRITE_LOCKED", confirm.getString("status"));
        assertTrue(confirm.getBoolean("requires_confirmation"));
        assertEquals(3.80, confirm.getDouble("existing_value"), 0.001);
        assertEquals(4.00, confirm.getDouble("calculated_value"), 0.001);

        // 2) Confirmed overwrite -> SUCCESS & unlocks
        when(jdbcTemplate.queryForObject(contains("FROM dbo.kpi_t107_survey_details"), eq(Integer.class), eq(713), eq("C1")))
            .thenReturn(0);
        when(jdbcTemplate.queryForList(contains("FROM kpi_assignments WITH (NOLOCK) WHERE kpi_id = ? AND department_id IS NOT NULL"), eq(String.class), eq(10)))
            .thenReturn(Collections.emptyList());

        JSONObject overwritten = service.calculateAndSaveT107(new Date(), false, "TERM_2026-2027_HK1", null, true);
        assertEquals("SUCCESS", overwritten.getString("status"));
        assertEquals(4.00, overwritten.getDouble("actual_value"), 0.001);
        verify(jdbcTemplate).update(
            contains("is_auto_locked = 0, locked_at = NULL, locked_by = NULL"),
            eq(4.0), eq(5), any(SqlParameterValue.class), eq(555)
        );

        // 3) Approved period -> SKIPPED_LOCKED even when overwriteLocked=true
        lockedDp.put("is_approved", 1);
        JSONObject skipped = service.calculateAndSaveT107(new Date(), false, "TERM_2026-2027_HK1", null, true);
        assertEquals("SKIPPED_LOCKED", skipped.getString("status"));

        // 4) Missing cycle -> WARNING
        when(jdbcTemplate.queryForList(contains("FROM dbo.period_instances WITH (NOLOCK) WHERE cycle_id = ? AND period_code = ?"), eq(6), eq("TERM_2022-2023_HK1")))
            .thenReturn(List.of(Map.of("period_id", 10, "period_code", "TERM_2022-2023_HK1")));
        JSONObject warn = service.calculateAndSaveT107(new Date(), false, "TERM_2022-2023_HK1", null, false);
        assertEquals("WARNING", warn.getString("status"));
        assertEquals(0, warn.getInt("total_periods_updated"));
    }
}
