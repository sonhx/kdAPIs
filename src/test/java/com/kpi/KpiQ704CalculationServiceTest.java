package com.kpi;

import com.surveys.SurveySyncScheduler;
import org.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class KpiQ704CalculationServiceTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private kpiExtend kpiExtendService;

    @Mock
    private SurveySyncScheduler surveySyncScheduler;

    private KpiQ704CalculationService service;

    @BeforeEach
    void setup() {
        service = spy(new KpiQ704CalculationService());
        ReflectionTestUtils.setField(service, "jdbcTemplate", jdbcTemplate);
        ReflectionTestUtils.setField(service, "kpiExtendService", kpiExtendService);
        ReflectionTestUtils.setField(service, "surveySyncScheduler", surveySyncScheduler);
        ReflectionTestUtils.setField(service, "staffSurveyPrefix", "Phiếu khảo sát cán bộ về môi trường làm việc");
        ReflectionTestUtils.setField(service, "staffQuestionKeyword", "môi trường làm việc");
        ReflectionTestUtils.setField(service, "fallbackSurveyPrefix", "Phiếu khảo sát giảng viên về CTĐT");
        ReflectionTestUtils.setField(service, "fallbackQuestionKeyword", "Điều kiện đảm bảo chất lượng giảng dạy");
    }

    private void stubKpiDef() {
        Map<String, Object> def = new LinkedHashMap<>();
        def.put("kpi_id", 53);
        def.put("cycle_id", 6);
        def.put("target", 3.5);
        when(jdbcTemplate.queryForList(contains("FROM kpi_definitions"), eq("Q7.04")))
                .thenReturn(List.of(def));
    }

    private Map<String, Object> campaignRow(String id, String surveyId, String title, String semCode) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("survey_id", surveyId);
        row.put("title", title);
        row.put("semester_code", semCode);
        row.put("semester_name", title);
        row.put("start_time", Timestamp.from(Instant.parse("2025-03-01T00:00:00Z")));
        row.put("end_time", Timestamp.from(Instant.parse("2025-05-01T00:00:00Z")));
        row.put("is_active", false);
        return row;
    }

    @Test
    void targetedBackfillSyncFallsBackToLecturerSurveyAndAsksConfirmationWhenLocked() {
        stubKpiDef();

        Map<String, Object> staffSurvey = new LinkedHashMap<>();
        staffSurvey.put("id", "staff-s1");
        staffSurvey.put("title", "Phiếu khảo sát cán bộ về môi trường làm việc 2025-2026");
        staffSurvey.put("is_active", true);
        when(jdbcTemplate.queryForList(contains("môi trường làm việc"), anyString()))
                .thenReturn(List.of(staffSurvey));

        Map<String, Object> staffCampCurr = campaignRow("camp-staff-curr", "staff-s1", "Đợt KS HK1 2025-2026", "20251");
        when(jdbcTemplate.queryForList(contains("FROM dbo.survey_campaigns"), eq("staff-s1")))
                .thenReturn(List.of(staffCampCurr));

        Map<String, Object> lecturerSurvey = new LinkedHashMap<>();
        lecturerSurvey.put("id", "lect-s1");
        lecturerSurvey.put("title", "Phiếu khảo sát giảng viên về CTĐT 2024-2025");
        lecturerSurvey.put("is_active", false);
        when(jdbcTemplate.queryForList(contains("FROM dbo.surveys WITH (NOLOCK) WHERE title LIKE ? ORDER BY"), eq("Phiếu khảo sát giảng viên về CTĐT%")))
                .thenReturn(List.of(lecturerSurvey));

        Map<String, Object> lectCampPrev = campaignRow("camp-lect-prev", "lect-s1", "Đợt KS HK2 2024-2025", "20242");
        when(jdbcTemplate.queryForList(contains("FROM dbo.survey_campaigns"), eq("lect-s1")))
                .thenReturn(List.of(lectCampPrev));

        Map<String, Object> pRow = new LinkedHashMap<>();
        pRow.put("period_id", 42);
        pRow.put("period_code", "TERM_2024-2025_HK2");
        when(jdbcTemplate.queryForList(contains("FROM dbo.period_instances"), eq(6), eq("TERM_2024-2025_HK2")))
                .thenReturn(List.of(pRow));

        doReturn(new KpiQ704CalculationService.PeriodResolution(50, "TERM_2025-2026_HK1"))
                .when(service).resolvePeriodForCampaign(eq(staffCampCurr), eq(6), any());
        doReturn(new KpiQ704CalculationService.PeriodResolution(42, "TERM_2024-2025_HK2"))
                .when(service).resolvePeriodForCampaign(eq(lectCampPrev), eq(6), any());

        KpiQ704CalculationService.QuestionMeta qMeta = new KpiQ704CalculationService.QuestionMeta(
                "q-fb", "GridSingleChoice", "Điều kiện đảm bảo chất lượng giảng dạy", Map.of(), Map.of());
        doReturn(qMeta).when(service).findTargetQuestion("lect-s1", "Điều kiện đảm bảo chất lượng giảng dạy");
        doReturn(new KpiQ704CalculationService.LikertCalculationResult(95, 475, 4.28, Map.of()))
                .when(service).calculateCampaignLikertScores("lect-s1", "camp-lect-prev", qMeta);

        Map<String, Object> lockedDp = new LinkedHashMap<>();
        lockedDp.put("data_id", 801);
        lockedDp.put("actual_value", 3.90);
        lockedDp.put("is_auto_locked", 1);
        lockedDp.put("is_approved", 0);
        lockedDp.put("entry_source", "MANUAL_DIRECT");
        when(jdbcTemplate.queryForList(contains("FROM kpi_data_points"), eq(53), eq(42)))
                .thenReturn(List.of(lockedDp));

        // 1) First call -> CONFIRM_OVERWRITE_LOCKED
        JSONObject confirm = service.calculateAndSaveQ704(null, false, "TERM_2024-2025_HK2", null, false);
        assertEquals("CONFIRM_OVERWRITE_LOCKED", confirm.getString("status"));
        assertTrue(confirm.getBoolean("requires_confirmation"));
        assertEquals("TERM_2024-2025_HK2", confirm.getString("period_code"));
        assertEquals(3.90, confirm.getDouble("existing_value"), 0.001);
        assertEquals(4.28, confirm.getDouble("calculated_value"), 0.001);
        verify(surveySyncScheduler, never()).syncSurveyDetailsById(anyString(), anyBoolean());

        // 2) Confirmed call -> overwrites & unlocks
        when(jdbcTemplate.queryForList(contains("SELECT DISTINCT department_id FROM kpi_assignments"), eq(String.class), eq(53)))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForObject(contains("FROM dbo.kpi_q704_survey_details"), eq(Integer.class), eq(42), eq("camp-lect-prev")))
                .thenReturn(0);

        JSONObject success = service.calculateAndSaveQ704(null, false, "TERM_2024-2025_HK2", null, true);
        assertEquals("SUCCESS", success.getString("status"));
        assertEquals("TERM_2024-2025_HK2", success.getString("period_code"));
        assertEquals(4.28, success.getDouble("actual_value"), 0.001);
        assertFalse(success.getBoolean("is_dedicated_staff_survey"));
        verify(jdbcTemplate).update(contains("is_auto_locked = 0, locked_at = NULL"), eq(4.28), eq(5), any(), eq(801));
    }

    @Test
    void targetedBackfillSyncSkipsApprovedAndWarnsWhenNoData() {
        stubKpiDef();

        Map<String, Object> staffSurvey = Map.of("id", "staff-s1", "title", "Phiếu KS CB", "is_active", true);
        when(jdbcTemplate.queryForList(contains("môi trường làm việc"), anyString()))
                .thenReturn(List.of(staffSurvey));
        Map<String, Object> camp = campaignRow("camp-prev", "staff-s1", "Đợt KS HK2 2024-2025", "20242");
        when(jdbcTemplate.queryForList(contains("FROM dbo.survey_campaigns"), eq("staff-s1")))
                .thenReturn(List.of(camp));
        when(jdbcTemplate.queryForList(contains("FROM dbo.period_instances"), eq(6), eq("TERM_2024-2025_HK2")))
                .thenReturn(List.of(Map.of("period_id", 42, "period_code", "TERM_2024-2025_HK2")));
        doReturn(new KpiQ704CalculationService.PeriodResolution(42, "TERM_2024-2025_HK2"))
                .when(service).resolvePeriodForCampaign(eq(camp), eq(6), any());

        KpiQ704CalculationService.QuestionMeta qMeta = new KpiQ704CalculationService.QuestionMeta(
                "q-1", "GridSingleChoice", "môi trường làm việc", Map.of(), Map.of());
        doReturn(qMeta).when(service).findTargetQuestion("staff-s1", "môi trường làm việc");
        doReturn(new KpiQ704CalculationService.LikertCalculationResult(80, 400, 4.12, Map.of()))
                .when(service).calculateCampaignLikertScores("staff-s1", "camp-prev", qMeta);

        Map<String, Object> approvedDp = new LinkedHashMap<>();
        approvedDp.put("data_id", 802);
        approvedDp.put("actual_value", 4.00);
        approvedDp.put("is_auto_locked", 1);
        approvedDp.put("is_approved", 1);
        approvedDp.put("entry_source", "MANUAL_DIRECT");
        when(jdbcTemplate.queryForList(contains("FROM kpi_data_points"), eq(53), eq(42)))
                .thenReturn(List.of(approvedDp));

        JSONObject skipped = service.calculateAndSaveQ704(null, false, "TERM_2024-2025_HK2", null, true);
        assertEquals("SKIPPED_LOCKED", skipped.getString("status"));
        verify(jdbcTemplate, never()).update(contains("is_auto_locked = 0"), any(), any(), any(), eq(802));

        // Missing cycle returns WARNING (no fallback to cached/other periods)
        when(jdbcTemplate.queryForList(contains("FROM dbo.period_instances"), eq(6), eq("TERM_2022-2023_HK1")))
                .thenReturn(List.of(Map.of("period_id", 10, "period_code", "TERM_2022-2023_HK1")));
        when(jdbcTemplate.queryForList(contains("FROM dbo.surveys WITH (NOLOCK) WHERE title LIKE ? ORDER BY"), eq("Phiếu khảo sát giảng viên về CTĐT%")))
                .thenReturn(Collections.emptyList());
        JSONObject warn = service.calculateAndSaveQ704(null, false, "TERM_2022-2023_HK1", null, false);
        assertEquals("WARNING", warn.getString("status"));
        assertEquals(0, warn.getInt("total_periods_updated"));
        assertEquals("TERM_2022-2023_HK1", warn.getString("period_code"));
    }
}
