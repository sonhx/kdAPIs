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
class KpiG209CalculationServiceTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private kpiExtend kpiExtendService;

    @Mock
    private SurveySyncScheduler surveySyncScheduler;

    @Mock
    private KpiQ704CalculationService kpiQ704CalculationService;

    private KpiG209CalculationService service;

    @BeforeEach
    void setup() {
        service = spy(new KpiG209CalculationService());
        ReflectionTestUtils.setField(service, "jdbcTemplate", jdbcTemplate);
        ReflectionTestUtils.setField(service, "kpiExtendService", kpiExtendService);
        ReflectionTestUtils.setField(service, "surveySyncScheduler", surveySyncScheduler);
        ReflectionTestUtils.setField(service, "kpiQ704CalculationService", kpiQ704CalculationService);
        ReflectionTestUtils.setField(service, "surveyPrefix", "Phiếu khảo sát giảng viên về CTĐT và điều kiện đảm bảo chất lượng");
        ReflectionTestUtils.setField(service, "questionKeyword", "Điều kiện đảm bảo chất lượng giảng dạy");
    }

    private void stubKpiDefAndSurveys(List<Map<String, Object>> campaigns) {
        Map<String, Object> def = new LinkedHashMap<>();
        def.put("kpi_id", 209);
        def.put("cycle_id", 6);
        def.put("target", 3.5);
        when(jdbcTemplate.queryForList(contains("FROM kpi_definitions"), eq("G2.09")))
                .thenReturn(List.of(def));

        Map<String, Object> survey = new LinkedHashMap<>();
        survey.put("id", "survey-1");
        survey.put("title", "Phiếu khảo sát giảng viên về CTĐT và điều kiện đảm bảo chất lượng");
        survey.put("is_active", false);
        when(jdbcTemplate.queryForList(contains("FROM dbo.surveys"), anyString()))
                .thenReturn(List.of(survey));

        when(jdbcTemplate.queryForList(contains("FROM dbo.survey_campaigns"), eq("survey-1")))
                .thenReturn(campaigns);
    }

    private Map<String, Object> campaignRow(String id, String title, String semCode) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("survey_id", "survey-1");
        row.put("title", title);
        row.put("semester_code", semCode);
        row.put("semester_name", title);
        row.put("start_time", Timestamp.from(Instant.parse("2025-03-01T00:00:00Z")));
        row.put("end_time", Timestamp.from(Instant.parse("2025-05-01T00:00:00Z")));
        row.put("is_active", false);
        return row;
    }

    @Test
    void targetedBackfillSyncOnlyCalculatesRequestedCycleAndAsksConfirmationWhenLocked() {
        Map<String, Object> prevCycleCamp = campaignRow("camp-prev", "Đợt KS HK2 2024-2025", "20242");
        Map<String, Object> currCycleCamp = campaignRow("camp-curr", "Đợt KS HK1 2025-2026", "20251");
        stubKpiDefAndSurveys(List.of(currCycleCamp, prevCycleCamp));

        Map<String, Object> pRow = new LinkedHashMap<>();
        pRow.put("period_id", 42);
        pRow.put("period_code", "TERM_2024-2025_HK2");
        when(jdbcTemplate.queryForList(contains("FROM dbo.period_instances"), eq(6), eq("TERM_2024-2025_HK2")))
                .thenReturn(List.of(pRow));

        doReturn(new KpiG209CalculationService.PeriodResolution(42, "TERM_2024-2025_HK2"))
                .when(service).resolvePeriodForCampaign(eq(prevCycleCamp), eq(6), any());
        doReturn(new KpiG209CalculationService.PeriodResolution(50, "TERM_2025-2026_HK1"))
                .when(service).resolvePeriodForCampaign(eq(currCycleCamp), eq(6), any());

        KpiG209CalculationService.QuestionMeta qMeta = new KpiG209CalculationService.QuestionMeta(
                "q-1", "GridSingleChoice", "Điều kiện đảm bảo chất lượng giảng dạy", Map.of(), Map.of());
        doReturn(qMeta).when(service).findTargetQuestion("survey-1");
        doReturn(new KpiG209CalculationService.LikertCalculationResult(120, 600, 4.35, Map.of()))
                .when(service).calculateCampaignLikertScores("survey-1", "camp-prev", qMeta);

        Map<String, Object> lockedDp = new LinkedHashMap<>();
        lockedDp.put("data_id", 901);
        lockedDp.put("actual_value", 4.10);
        lockedDp.put("is_auto_locked", 1);
        lockedDp.put("is_approved", 0);
        lockedDp.put("entry_source", "MANUAL_DIRECT");
        when(jdbcTemplate.queryForList(contains("FROM kpi_data_points"), eq(209), eq(42)))
                .thenReturn(List.of(lockedDp));

        // 1) First call without overwriteLocked -> returns CONFIRM_OVERWRITE_LOCKED and does not overwrite
        JSONObject res = service.calculateAndSaveG209(null, false, "TERM_2024-2025_HK2", null, false);
        assertEquals("CONFIRM_OVERWRITE_LOCKED", res.getString("status"));
        assertTrue(res.getBoolean("requires_confirmation"));
        assertEquals("TERM_2024-2025_HK2", res.getString("period_code"));
        assertEquals(4.10, res.getDouble("existing_value"), 0.001);
        assertEquals(4.35, res.getDouble("calculated_value"), 0.001);

        // Ensure current cycle campaign was never calculated, local DB avoided redundant S-Link sync, and Q7.04 was not triggered
        verify(service, never()).calculateCampaignLikertScores(eq("survey-1"), eq("camp-curr"), any());
        verify(surveySyncScheduler, never()).syncSurveyDetailsById(anyString(), anyBoolean());
        verify(kpiQ704CalculationService, never()).calculateAndSaveQ704(any(), anyBoolean());
        verify(jdbcTemplate, never()).update(contains("UPDATE kpi_data_points"), any(), any(), any(), any());

        // 2) Confirmed call with overwriteLocked=true -> overwrites & unlocks
        when(jdbcTemplate.queryForList(contains("SELECT DISTINCT department_id FROM kpi_assignments"), eq(String.class), eq(209)))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForObject(contains("FROM dbo.kpi_g209_survey_details"), eq(Integer.class), eq(42), eq("camp-prev")))
                .thenReturn(0);

        JSONObject confirmed = service.calculateAndSaveG209(null, false, "TERM_2024-2025_HK2", null, true);
        assertEquals("SUCCESS", confirmed.getString("status"));
        assertEquals("TERM_2024-2025_HK2", confirmed.getString("period_code"));
        assertEquals(4.35, confirmed.getDouble("actual_value"), 0.001);
        verify(jdbcTemplate).update(contains("is_auto_locked = 0, locked_at = NULL"), eq(4.35), eq(5), any(), eq(901));
    }

    @Test
    void targetedBackfillSyncReturnsWarningWhenTargetCycleHasNoCampaigns() {
        Map<String, Object> currCycleCamp = campaignRow("camp-curr", "Đợt KS HK1 2025-2026", "20251");
        stubKpiDefAndSurveys(List.of(currCycleCamp));

        Map<String, Object> pRow = new LinkedHashMap<>();
        pRow.put("period_id", 30);
        pRow.put("period_code", "TERM_2023-2024_HK1");
        when(jdbcTemplate.queryForList(contains("FROM dbo.period_instances"), eq(6), eq("TERM_2023-2024_HK1")))
                .thenReturn(List.of(pRow));

        doReturn(new KpiG209CalculationService.PeriodResolution(50, "TERM_2025-2026_HK1"))
                .when(service).resolvePeriodForCampaign(eq(currCycleCamp), eq(6), any());

        JSONObject res = service.calculateAndSaveG209(null, false, "TERM_2023-2024_HK1", null, false);
        assertEquals("WARNING", res.getString("status"));
        assertEquals(0, res.getInt("total_periods_updated"));
        assertEquals("TERM_2023-2024_HK1", res.getString("period_code"));
        verify(surveySyncScheduler, never()).syncSurveyDetailsById(anyString(), anyBoolean());
    }
}
