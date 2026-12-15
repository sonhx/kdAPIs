package com.capa;

import static org.junit.jupiter.api.Assertions.assertEquals;
import org.junit.jupiter.api.Test;

public class CapaTriggerEvaluationServiceTest {

    @Test
    void evaluatesHigherIsBetterPctOfTarget() {
        assertEquals("OK", CapaTriggerEvaluationService.evaluateMetricSeverity(
                90.0, 100.0, "PCT_OF_TARGET", "HIGHER_IS_BETTER", 85.0, 70.0));
        assertEquals("WARNING", CapaTriggerEvaluationService.evaluateMetricSeverity(
                80.0, 100.0, "PCT_OF_TARGET", "HIGHER_IS_BETTER", 85.0, 70.0));
        assertEquals("CRITICAL", CapaTriggerEvaluationService.evaluateMetricSeverity(
                65.0, 100.0, "PCT_OF_TARGET", "HIGHER_IS_BETTER", 85.0, 70.0));
    }

    @Test
    void evaluatesInverseKpiAbsoluteThresholds() {
        // e.g. T1.05 dropout rate: warning >= 5%, critical >= 8%
        assertEquals("OK", CapaTriggerEvaluationService.evaluateMetricSeverity(
                3.2, 5.0, "ABSOLUTE", "LOWER_IS_BETTER", 5.0, 8.0));
        assertEquals("WARNING", CapaTriggerEvaluationService.evaluateMetricSeverity(
                5.5, 5.0, "ABSOLUTE", "LOWER_IS_BETTER", 5.0, 8.0));
        assertEquals("CRITICAL", CapaTriggerEvaluationService.evaluateMetricSeverity(
                9.1, 5.0, "ABSOLUTE", "LOWER_IS_BETTER", 5.0, 8.0));
    }

    @Test
    void resolvesAdminConfiguredActionPerSeverity() {
        assertEquals("CREATE_RQ", CapaTriggerEvaluationService.resolveActionForSeverity("WARNING", "CREATE_RQ", "AUTO_CAPA"));
        assertEquals("AUTO_CAPA", CapaTriggerEvaluationService.resolveActionForSeverity("CRITICAL", "CREATE_RQ", "AUTO_CAPA"));
        assertEquals("NOTIFY_ONLY", CapaTriggerEvaluationService.resolveActionForSeverity("WARNING", "NOTIFY_ONLY", "CREATE_RQ"));
        assertEquals("NONE", CapaTriggerEvaluationService.resolveActionForSeverity("OK", "CREATE_RQ", "AUTO_CAPA"));
    }

    @Test
    void evaluatesCourseRiskEscalationAndSampleGuard() {
        // Small sample (n=5 < 10) must not escalate
        assertEquals("OK", CapaTriggerEvaluationService.evaluateCourseRiskSeverity(
                2.7, 76.6, 5, 10, 88.0, 80.0, 15.0, 25.0));
        // Sufficient sample (n=51) with satisfaction 86.9 (< 88) escalates to WARNING
        assertEquals("WARNING", CapaTriggerEvaluationService.evaluateCourseRiskSeverity(
                1.3, 86.9, 51, 10, 88.0, 80.0, 15.0, 25.0));
        // Sufficient sample with satisfaction 75 (< 80) escalates to CRITICAL
        assertEquals("CRITICAL", CapaTriggerEvaluationService.evaluateCourseRiskSeverity(
                4.0, 75.0, 25, 10, 88.0, 80.0, 15.0, 25.0));
        // High failRate (35.5% >= 25%) remains CRITICAL even with 95% satisfaction
        assertEquals("CRITICAL", CapaTriggerEvaluationService.evaluateCourseRiskSeverity(
                35.5, 95.0, 200, 10, 88.0, 80.0, 15.0, 25.0));
    }
}
