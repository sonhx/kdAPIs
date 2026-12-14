package com.course;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class CourseRiskSatisfactionTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private CourseSurveySatisfactionService satisfactionService;

    @InjectMocks
    private CourseTestResultService service;

    @BeforeEach
    void setUp() {
        service.invalidateRiskStatsCache();
    }

    @Test
    void normalizeToSemesterCode_parsesAllSupportedFormats() {
        assertEquals("20252", CourseSurveySatisfactionService.normalizeToSemesterCode("HK2 2025-2026"));
        assertEquals("20251", CourseSurveySatisfactionService.normalizeToSemesterCode("HK1 2025-2026"));
        assertEquals("20253", CourseSurveySatisfactionService.normalizeToSemesterCode("Học kỳ 3 năm học 2025-2026"));
        assertEquals("20252", CourseSurveySatisfactionService.normalizeToSemesterCode("TERM_2025-2026_HK2"));
        assertEquals("20261", CourseSurveySatisfactionService.normalizeToSemesterCode("20261"));
        assertNull(CourseSurveySatisfactionService.normalizeToSemesterCode("Khóa 2022-2025"));
        assertNull(CourseSurveySatisfactionService.normalizeToSemesterCode("ALL"));
        assertNull(CourseSurveySatisfactionService.normalizeToSemesterCode(null));
    }

    @Test
    void getCourseRiskStats_handlesRealSatisfactionNaLowSampleAndEscalationOnly() {
        List<Map<String, Object>> dbRows = Arrays.asList(
                makeRow(1, "INT1340", "CTDL", "HK2 2025-2026", 30.0, 4.9, 200),
                makeRow(2, "INT1341", "AI", "HK2 2025-2026", 5.0, 7.5, 100),
                makeRow(3, "ELE1322", "DSP", "HK2 2025-2026", 5.0, 7.2, 80),
                makeRow(4, "MAT1093", "TCC3", "HK2 2025-2026", 6.0, 7.0, 50),
                makeRow(5, "BAS1150", "Triet", "HK2 2025-2026", 8.0, 7.1, 150)
        );

        when(jdbcTemplate.queryForList(anyString(), any(Object[].class))).thenReturn(dbRows);

        Map<String, CourseSurveySatisfactionService.CourseSatisfactionMetric> satMap = new HashMap<>();
        // 1. High fail + High satisfaction -> must stay HIGH (no dilution)
        satMap.put("INT1340", new CourseSurveySatisfactionService.CourseSatisfactionMetric(
                "INT1340", "20252", "HK2 2025-2026", 1, 200, 4400, 4.80, 96.0, true, "2026-12-13T10:00:00"));
        // 2. Low fail + Very low satisfaction (n >= 10) -> escalated to HIGH
        satMap.put("INT1341", new CourseSurveySatisfactionService.CourseSatisfactionMetric(
                "INT1341", "20252", "HK2 2025-2026", 1, 25, 550, 3.75, 75.0, true, "2026-12-13T10:00:00"));
        // 3. Low fail + Moderate-low satisfaction (n >= 10) -> escalated to MEDIUM
        satMap.put("ELE1322", new CourseSurveySatisfactionService.CourseSatisfactionMetric(
                "ELE1322", "20252", "HK2 2025-2026", 1, 30, 660, 4.25, 85.0, true, "2026-12-13T10:00:00"));
        // 4. Low fail + Very low satisfaction BUT low sample (n = 3 < 10) -> stays LOW, flagged lowSample
        satMap.put("MAT1093", new CourseSurveySatisfactionService.CourseSatisfactionMetric(
                "MAT1093", "20252", "HK2 2025-2026", 1, 3, 66, 3.50, 70.0, true, "2026-12-13T10:00:00"));
        // 5. BAS1150 absent -> N/A (satisfaction = null)

        when(satisfactionService.getSatisfactionMapForSemester("HK2 2025-2026")).thenReturn(satMap);

        List<Map<String, Object>> stats = service.getCourseRiskStats("HK2 2025-2026");
        assertEquals(5, stats.size());

        // Row 1: INT1340
        Map<String, Object> r1 = stats.get(0);
        assertEquals(96.0, r1.get("satisfaction"));
        assertEquals(200, r1.get("satisfactionResponses"));
        assertEquals("high", r1.get("severity"));
        assertEquals(false, r1.get("riskEscalatedBySatisfaction"));
        assertEquals("fail_rate", r1.get("riskReason"));

        // Row 2: INT1341
        Map<String, Object> r2 = stats.get(1);
        assertEquals(75.0, r2.get("satisfaction"));
        assertEquals("high", r2.get("severity"));
        assertEquals("low", r2.get("baseSeverity"));
        assertEquals(true, r2.get("riskEscalatedBySatisfaction"));
        assertEquals("low_satisfaction", r2.get("riskReason"));

        // Row 3: ELE1322
        Map<String, Object> r3 = stats.get(2);
        assertEquals(85.0, r3.get("satisfaction"));
        assertEquals("medium", r3.get("severity"));
        assertEquals(true, r3.get("riskEscalatedBySatisfaction"));

        // Row 4: MAT1093 (low sample n=3)
        Map<String, Object> r4 = stats.get(3);
        assertEquals(70.0, r4.get("satisfaction"));
        assertEquals(3, r4.get("satisfactionResponses"));
        assertEquals(true, r4.get("satisfactionLowSample"));
        assertEquals("low", r4.get("severity"));
        assertEquals(false, r4.get("riskEscalatedBySatisfaction"));

        // Row 5: BAS1150 (N/A)
        Map<String, Object> r5 = stats.get(4);
        assertNull(r5.get("satisfaction"));
        assertEquals(0, r5.get("satisfactionResponses"));
        assertEquals(false, r5.get("satisfactionLowSample"));
        assertEquals("low", r5.get("severity"));
        assertEquals("no_survey_data", r5.get("riskReason"));
    }

    private Map<String, Object> makeRow(int id, String code, String name, String sem, double failRate, double avgScore, int students) {
        Map<String, Object> row = new HashMap<>();
        row.put("id", id);
        row.put("course_code", code);
        row.put("course_name", name);
        row.put("semester", sem);
        row.put("fail_rate", failRate);
        row.put("avg_score", avgScore);
        row.put("total_students", students);
        row.put("credits", 3);
        row.put("graded_students", students);
        return row;
    }
}
