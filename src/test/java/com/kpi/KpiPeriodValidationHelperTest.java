package com.kpi;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class KpiPeriodValidationHelperTest {

    @Test
    void matchesEquivalentAnnualYearFormats() {
        assertNull(KpiPeriodValidationHelper.validateSingleCycle("ANNUAL_2025", List.of("2025")));
        assertNull(KpiPeriodValidationHelper.validateSingleCycle("YEAR_2026", List.of("ANNUAL_2026")));
        assertNull(KpiPeriodValidationHelper.validateSingleCycle("2026", List.of("YEAR_2026")));
    }

    @Test
    void matchesEquivalentSchoolYearFormats() {
        assertNull(KpiPeriodValidationHelper.validateSingleCycle("SCHOOLYEAR_2025-2026", List.of("2025-2026")));
        assertNull(KpiPeriodValidationHelper.validateSingleCycle("2025-2026", List.of("SCHOOLYEAR_2025-2026", "SCHOOLYEAR_2025-2026")));
    }

    @Test
    void matchesEquivalentTermFormats() {
        assertNull(KpiPeriodValidationHelper.validateSingleCycle("TERM_2025-2026_HK1", List.of("SEMESTER_1_2025-2026")));
        assertNull(KpiPeriodValidationHelper.validateSingleCycle("HK2 2025-2026", List.of("TERM_2025-2026_HK2")));
        assertNull(KpiPeriodValidationHelper.validateSingleCycle("TERM_2025-2026_HK3", List.of("Học kỳ 3 2025-2026")));
    }

    @Test
    void rejectsSingleCycleMismatchWithClearVietnameseMessage() {
        String err = KpiPeriodValidationHelper.validateSingleCycle("SCHOOLYEAR_2025-2026", List.of("SCHOOLYEAR_2024-2025"));
        assertNotNull(err);
        assertTrue(err.contains("Năm học 2024-2025"));
        assertTrue(err.contains("Năm học 2025-2026"));
        assertTrue(err.contains("không khớp"));
    }

    @Test
    void rejectsMultiCycleFileEvenWhenSelectedPeriodIsIncluded() {
        String err = KpiPeriodValidationHelper.validateSingleCycle(
                "SCHOOLYEAR_2025-2026",
                List.of("SCHOOLYEAR_2024-2025", "SCHOOLYEAR_2025-2026")
        );
        assertNotNull(err);
        assertTrue(err.contains("nhiều kỳ"));
        assertTrue(err.contains("Năm học 2024-2025"));
        assertTrue(err.contains("Năm học 2025-2026"));
    }

    @Test
    void rejectsMultiCycleFileWhenExpectedPeriodIsBlank() {
        String err = KpiPeriodValidationHelper.validateSingleCycle(null, List.of("ANNUAL_2025", "ANNUAL_2026"));
        assertNotNull(err);
        assertTrue(err.contains("nhiều kỳ"));
        assertTrue(err.contains("Năm 2025"));
        assertTrue(err.contains("Năm 2026"));
    }

    @Test
    void rejectsCrossTypeMismatchSchoolYearVsAnnual() {
        String err = KpiPeriodValidationHelper.validateSingleCycle("SCHOOLYEAR_2025-2026", List.of("ANNUAL_2025"));
        assertNotNull(err);
        assertTrue(err.contains("Năm 2025"));
        assertTrue(err.contains("Năm học 2025-2026"));
    }

    @Test
    void rejectsTermMismatchWithinSameSchoolYear() {
        String err = KpiPeriodValidationHelper.validateSingleCycle("TERM_2025-2026_HK1", List.of("TERM_2025-2026_HK2"));
        assertNotNull(err);
        assertTrue(err.contains("HK2 2025-2026"));
        assertTrue(err.contains("HK1 2025-2026"));
    }
}
