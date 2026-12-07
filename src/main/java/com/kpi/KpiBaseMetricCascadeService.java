package com.kpi;

import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.sql.Types;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * KpiBaseMetricCascadeService - Automatically recalculates dependent KPIs
 * whenever TTKT approves/updates an institutional base metric, syncs updated
 * values to dbo.kpi_data_points, and logs every affected KPI into
 * dbo.kpi_base_metric_cascade_logs.
 */
@Service
public class KpiBaseMetricCascadeService {

    private static final Logger log = LoggerFactory.getLogger(KpiBaseMetricCascadeService.class);

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private kpiExtend kpiExtendService;

    @Autowired(required = false)
    private KpiG201CalculationService kpiG201Service;

    @Autowired(required = false)
    private KpiG205CalculationService kpiG205Service;

    @Autowired(required = false)
    private KpiN306CalculationService kpiN306Service;

    @Autowired(required = false)
    private KpiQ701CalculationService kpiQ701Service;

    private Object toNVarChar(String val) {
        return val == null ? null : new SqlParameterValue(Types.NVARCHAR, val);
    }

    private String extractSchoolYear(String periodCode) {
        if (periodCode == null) return null;
        Matcher m = Pattern.compile("(\\d{4})\\s*[-_–]\\s*(\\d{4})").matcher(periodCode);
        return m.find() ? (m.group(1) + "-" + m.group(2)) : null;
    }

    private double round2(double v) {
        return BigDecimal.valueOf(v).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }

    private boolean isTermPeriod(String periodCode) {
        return periodCode != null && periodCode.toUpperCase().startsWith("TERM_");
    }

    /**
     * Entry point called by KpiBaseMetricsController when a base metric is APPROVED.
     */
    public List<Map<String, Object>> recalculateDependentKpis(
        Long baseLogId,
        String metricCode,
        String basePeriodCode,
        BigDecimal oldBaseValue,
        BigDecimal newBaseValue,
        boolean allowDeptOverride,
        Integer actorId,
        String actorName
    ) {
        List<Map<String, Object>> results = new ArrayList<>();
        if (metricCode == null || newBaseValue == null || newBaseValue.doubleValue() <= 0) {
            return results;
        }

        String code = metricCode.trim().toUpperCase();
        String schoolYear = extractSchoolYear(basePeriodCode);
        int newBaseInt = newBaseValue.intValue();
        Integer oldBaseInt = oldBaseValue != null ? oldBaseValue.intValue() : null;

        if ("TOTAL_LECTURERS".equals(code)) {
            cascadeSingleRateTable(
                results, baseLogId, code, basePeriodCode, schoolYear, oldBaseInt, newBaseInt, allowDeptOverride, actorId, actorName,
                "G2.03", "dbo.kpi_g203_qa_obe_training", "total_lecturers", "trained_lecturers", "trained_rate", 7, false
            );
            cascadeSingleRateTable(
                results, baseLogId, code, basePeriodCode, schoolYear, oldBaseInt, newBaseInt, allowDeptOverride, actorId, actorName,
                "G2.06", "dbo.kpi_g206_intl_conference_summary", "total_lecturers", "participating_lecturers", "participation_rate", 7, false
            );
            cascadeSingleRateTable(
                results, baseLogId, code, basePeriodCode, schoolYear, oldBaseInt, newBaseInt, allowDeptOverride, actorId, actorName,
                "G2.08", "dbo.kpi_g208_digital_cert_summary", "total_lecturers", "certified_lecturers", "certified_rate", 7, false
            );
            cascadeDualRateTable(
                results, baseLogId, code, basePeriodCode, schoolYear, oldBaseInt, newBaseInt, allowDeptOverride, actorId, actorName,
                "G2.02", "G2.07", "dbo.kpi_g202_g207_summary", "total_lecturers",
                "nvsp_certified_lecturers", "nvsp_rate", "fl_certified_lecturers", "fl_rate", 7, false
            );
            cascadeSingleRateTable(
                results, baseLogId, code, basePeriodCode, schoolYear, oldBaseInt, newBaseInt, allowDeptOverride, actorId, actorName,
                "D8.02", "dbo.kpi_d802_d803_lms_usage", "total_lecturers", "active_lecturers", "lecturer_rate", 6, true
            );
            cascadeSingleRateTable(
                results, baseLogId, code, basePeriodCode, schoolYear, oldBaseInt, newBaseInt, allowDeptOverride, actorId, actorName,
                "Q7.05", "dbo.kpi_q705_teaching_load_summary", "total_lecturers", "qualified_lecturers", "qualified_rate", 7, false
            );
            cascadeSingleRateTable(
                results, baseLogId, code, basePeriodCode, schoolYear, oldBaseInt, newBaseInt, allowDeptOverride, actorId, actorName,
                "N3.06", "dbo.kpi_n306_cited_lecturers_summary", "total_lecturers", "cited_lecturers", "cited_rate", 7, false
            );
        } else if ("TOTAL_STUDENTS".equals(code)) {
            cascadeSingleRateTable(
                results, baseLogId, code, basePeriodCode, schoolYear, oldBaseInt, newBaseInt, allowDeptOverride, actorId, actorName,
                "D8.03", "dbo.kpi_d802_d803_lms_usage", "total_students", "active_students", "student_rate", 6, true
            );
            cascadeDualRateTable(
                results, baseLogId, code, basePeriodCode, schoolYear, oldBaseInt, newBaseInt, allowDeptOverride, actorId, actorName,
                "H4.01", "H4.06", "dbo.kpi_h401_h406_student_support", "total_students",
                "advising_students", "advising_rate", "club_students", "club_rate", 6, true
            );
            cascadeSingleRateTable(
                results, baseLogId, code, basePeriodCode, schoolYear, oldBaseInt, newBaseInt, allowDeptOverride, actorId, actorName,
                "H4.07", "dbo.kpi_h407_community_activities", "total_students", "community_students", "community_rate", 7, false
            );
            cascadeSingleRateTable(
                results, baseLogId, code, basePeriodCode, schoolYear, oldBaseInt, newBaseInt, allowDeptOverride, actorId, actorName,
                "N3.05", "dbo.kpi_n305_student_research_summary", "total_students", "research_students", "research_rate", 7, false
            );
            cascadeSingleRateTable(
                results, baseLogId, code, basePeriodCode, schoolYear, oldBaseInt, newBaseInt, allowDeptOverride, actorId, actorName,
                "T1.09", "dbo.kpi_t109_student_research_summary", "total_students", "research_students", "research_rate", 7, false
            );
            cascadeSingleRateTable(
                results, baseLogId, code, basePeriodCode, schoolYear, oldBaseInt, newBaseInt, allowDeptOverride, actorId, actorName,
                "T1.10", "dbo.kpi_t110_award_summary", "total_students", "award_winning_students", "award_rate", 7, false
            );
            cascadeQ701Composite(results, baseLogId, code, basePeriodCode, oldBaseValue, newBaseValue, actorId, actorName);
        } else if ("FULLTIME_LECTURERS".equals(code)) {
            cascadeSingleRatioTable(
                results, baseLogId, code, basePeriodCode, schoolYear, oldBaseInt, newBaseInt, allowDeptOverride, actorId, actorName,
                "G2.05", "dbo.kpi_g205_avg_papers_summary", "total_fulltime_lecturers", "total_papers", "avg_papers_per_lecturer", 7, false, "bài/GV"
            );
            cascadeAutoCalculationServices(results, baseLogId, code, basePeriodCode, oldBaseValue, newBaseValue, actorId, actorName);
            cascadeQ701Composite(results, baseLogId, code, basePeriodCode, oldBaseValue, newBaseValue, actorId, actorName);
        } else if ("TOTAL_EMPLOYEES".equals(code)) {
            cascadeSingleRateTable(
                results, baseLogId, code, basePeriodCode, schoolYear, oldBaseInt, newBaseInt, allowDeptOverride, actorId, actorName,
                "Q7.06", "dbo.kpi_q706_task_completion_summary", "total_employees", "completed_employees", "completion_rate", 7, false
            );
        }

        boolean anyUpdated = results.stream().anyMatch(r -> "UPDATED".equals(r.get("outcome")));
        if (anyUpdated && kpiExtendService != null) {
            try {
                kpiExtendService.invalidateKpisWithAssignmentsCache();
            } catch (Exception ignore) {}
        }

        return results;
    }

    // -------------------------------------------------------------------------
    // Generic handler for 1-KPI summary tables
    // -------------------------------------------------------------------------
    private void cascadeSingleRateTable(
        List<Map<String, Object>> results,
        Long baseLogId,
        String metricCode,
        String basePeriodCode,
        String schoolYear,
        Integer oldBaseInt,
        int newBaseInt,
        boolean allowDeptOverride,
        Integer actorId,
        String actorName,
        String kpiCode,
        String tableName,
        String denomCol,
        String numCol,
        String rateCol,
        int cycleId,
        boolean isTermTable
    ) {
        try {
            List<Map<String, Object>> rows = queryMatchingSummaryRows(tableName, basePeriodCode, schoolYear, isTermTable, denomCol, numCol, rateCol);
            for (Map<String, Object> row : rows) {
                Long rowId = ((Number) row.get("id")).longValue();
                String kpiPeriodCode = String.valueOf(row.get("period_code"));
                String rowSchoolYear = row.get("school_year") != null ? String.valueOf(row.get("school_year")) : schoolYear;
                Integer rowDenom = row.get(denomCol) != null ? ((Number) row.get(denomCol)).intValue() : null;
                Integer rowNum = row.get(numCol) != null ? ((Number) row.get(numCol)).intValue() : null;
                Double oldRate = row.get(rateCol) != null ? ((Number) row.get(rateCol)).doubleValue() : null;

                if (rowNum == null) continue;

                // Respect department override if allowed and department entered a different custom denominator
                if (allowDeptOverride && oldBaseInt != null && rowDenom != null
                    && !rowDenom.equals(oldBaseInt) && !rowDenom.equals(newBaseInt)) {
                    recordCascade(results, baseLogId, metricCode, basePeriodCode, kpiCode, kpiPeriodCode,
                        rowDenom != null ? BigDecimal.valueOf(rowDenom) : null, BigDecimal.valueOf(newBaseInt),
                        oldRate != null ? BigDecimal.valueOf(oldRate) : null, oldRate != null ? BigDecimal.valueOf(oldRate) : null,
                        "SKIPPED_OVERRIDE",
                        String.format("Đơn vị đang dùng mẫu số riêng (%,d), không tự động ghi đè.", rowDenom),
                        actorId, actorName);
                    continue;
                }

                // Respect manual lock on kpi_data_points
                if (isKpiDataPointLocked(kpiCode, kpiPeriodCode, rowSchoolYear, cycleId)) {
                    recordCascade(results, baseLogId, metricCode, basePeriodCode, kpiCode, kpiPeriodCode,
                        rowDenom != null ? BigDecimal.valueOf(rowDenom) : null, BigDecimal.valueOf(newBaseInt),
                        oldRate != null ? BigDecimal.valueOf(oldRate) : null, oldRate != null ? BigDecimal.valueOf(oldRate) : null,
                        "SKIPPED_LOCKED",
                        "KPI kỳ này đang bị khóa sổ (is_auto_locked = 1).",
                        actorId, actorName);
                    continue;
                }

                double newRate = round2(((double) rowNum / newBaseInt) * 100.0);
                jdbcTemplate.update(
                    "UPDATE " + tableName + " SET " + denomCol + " = ?, " + rateCol + " = ?, updated_at = SYSDATETIME() WHERE id = ?",
                    newBaseInt, BigDecimal.valueOf(newRate), rowId
                );

                String syncNote = String.format(
                    "[Tự động tính lại từ số liệu nền %s = %,d]: %,d / %,d → %.2f%%.",
                    metricCode, newBaseInt, rowNum, newBaseInt, newRate
                );
                syncKpiDataPoint(kpiCode, kpiPeriodCode, rowSchoolYear, cycleId, newRate, syncNote);

                recordCascade(results, baseLogId, metricCode, basePeriodCode, kpiCode, kpiPeriodCode,
                    rowDenom != null ? BigDecimal.valueOf(rowDenom) : null, BigDecimal.valueOf(newBaseInt),
                    oldRate != null ? BigDecimal.valueOf(oldRate) : null, BigDecimal.valueOf(newRate),
                    "UPDATED",
                    String.format("Cập nhật mẫu số %,d → %,d; %s: %.2f%% → %.2f%%.",
                        rowDenom != null ? rowDenom : 0, newBaseInt, kpiCode, oldRate != null ? oldRate : 0.0, newRate),
                    actorId, actorName);
            }
        } catch (Exception e) {
            log.warn("Cascade skipped/error for {} ({}): {}", kpiCode, tableName, e.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // Generic handler for 1-KPI ratio summary tables (e.g. G2.05: numerator / denominator, rounded to 1 decimal)
    // -------------------------------------------------------------------------
    private void cascadeSingleRatioTable(
        List<Map<String, Object>> results,
        Long baseLogId,
        String metricCode,
        String basePeriodCode,
        String schoolYear,
        Integer oldBaseInt,
        int newBaseInt,
        boolean allowDeptOverride,
        Integer actorId,
        String actorName,
        String kpiCode,
        String tableName,
        String denomCol,
        String numCol,
        String ratioCol,
        int cycleId,
        boolean isTermTable,
        String unitLabel
    ) {
        try {
            List<Map<String, Object>> rows = queryMatchingSummaryRows(tableName, basePeriodCode, schoolYear, isTermTable, denomCol, numCol, ratioCol);
            for (Map<String, Object> row : rows) {
                Long rowId = ((Number) row.get("id")).longValue();
                String kpiPeriodCode = String.valueOf(row.get("period_code"));
                String rowSchoolYear = row.get("school_year") != null ? String.valueOf(row.get("school_year")) : schoolYear;
                Integer rowDenom = row.get(denomCol) != null ? ((Number) row.get(denomCol)).intValue() : null;
                Integer rowNum = row.get(numCol) != null ? ((Number) row.get(numCol)).intValue() : null;
                Double oldRatio = row.get(ratioCol) != null ? ((Number) row.get(ratioCol)).doubleValue() : null;

                if (rowNum == null) continue;

                // Respect department override if allowed and department entered a different custom denominator
                if (allowDeptOverride && oldBaseInt != null && rowDenom != null
                    && !rowDenom.equals(oldBaseInt) && !rowDenom.equals(newBaseInt)) {
                    recordCascade(results, baseLogId, metricCode, basePeriodCode, kpiCode, kpiPeriodCode,
                        BigDecimal.valueOf(rowDenom), BigDecimal.valueOf(newBaseInt),
                        oldRatio != null ? BigDecimal.valueOf(oldRatio) : null, oldRatio != null ? BigDecimal.valueOf(oldRatio) : null,
                        "SKIPPED_OVERRIDE",
                        String.format("Đơn vị đang dùng mẫu số riêng (%,d), không tự động ghi đè.", rowDenom),
                        actorId, actorName);
                    continue;
                }

                // Respect manual lock on kpi_data_points
                if (isKpiDataPointLocked(kpiCode, kpiPeriodCode, rowSchoolYear, cycleId)) {
                    recordCascade(results, baseLogId, metricCode, basePeriodCode, kpiCode, kpiPeriodCode,
                        rowDenom != null ? BigDecimal.valueOf(rowDenom) : null, BigDecimal.valueOf(newBaseInt),
                        oldRatio != null ? BigDecimal.valueOf(oldRatio) : null, oldRatio != null ? BigDecimal.valueOf(oldRatio) : null,
                        "SKIPPED_LOCKED",
                        "KPI kỳ này đang bị khóa sổ (is_auto_locked = 1).",
                        actorId, actorName);
                    continue;
                }

                double newRatio = Math.round(((double) rowNum / newBaseInt) * 10.0) / 10.0;
                jdbcTemplate.update(
                    "UPDATE " + tableName + " SET " + denomCol + " = ?, " + ratioCol + " = ?, updated_at = SYSDATETIME() WHERE id = ?",
                    newBaseInt, BigDecimal.valueOf(newRatio), rowId
                );

                String syncNote = String.format(
                    "[Tự động tính lại từ số liệu nền %s = %d]: %d/%d → %.1f %s.",
                    metricCode, newBaseInt, rowNum, newBaseInt, newRatio, unitLabel
                );
                syncKpiDataPoint(kpiCode, kpiPeriodCode, rowSchoolYear, cycleId, newRatio, syncNote);

                recordCascade(results, baseLogId, metricCode, basePeriodCode, kpiCode, kpiPeriodCode,
                    rowDenom != null ? BigDecimal.valueOf(rowDenom) : null, BigDecimal.valueOf(newBaseInt),
                    oldRatio != null ? BigDecimal.valueOf(oldRatio) : null, BigDecimal.valueOf(newRatio),
                    "UPDATED",
                    String.format("Cập nhật mẫu số %,d → %,d; %s: %.1f → %.1f %s.",
                        rowDenom != null ? rowDenom : 0, newBaseInt, kpiCode, oldRatio != null ? oldRatio : 0.0, newRatio, unitLabel),
                    actorId, actorName);
            }
        } catch (Exception e) {
            log.warn("Cascade skipped/error for {} ({}): {}", kpiCode, tableName, e.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // Generic handler for 2-KPI shared summary tables (G2.02+G2.07, H4.01+H4.06)
    // -------------------------------------------------------------------------
    private void cascadeDualRateTable(
        List<Map<String, Object>> results,
        Long baseLogId,
        String metricCode,
        String basePeriodCode,
        String schoolYear,
        Integer oldBaseInt,
        int newBaseInt,
        boolean allowDeptOverride,
        Integer actorId,
        String actorName,
        String kpiCode1,
        String kpiCode2,
        String tableName,
        String denomCol,
        String numCol1,
        String rateCol1,
        String numCol2,
        String rateCol2,
        int cycleId,
        boolean isTermTable
    ) {
        try {
            List<Map<String, Object>> rows = queryMatchingSummaryRows(tableName, basePeriodCode, schoolYear, isTermTable, denomCol, numCol1, rateCol1, numCol2, rateCol2);
            for (Map<String, Object> row : rows) {
                Long rowId = ((Number) row.get("id")).longValue();
                String kpiPeriodCode = String.valueOf(row.get("period_code"));
                String rowSchoolYear = row.get("school_year") != null ? String.valueOf(row.get("school_year")) : schoolYear;
                Integer rowDenom = row.get(denomCol) != null ? ((Number) row.get(denomCol)).intValue() : null;
                Integer num1 = row.get(numCol1) != null ? ((Number) row.get(numCol1)).intValue() : null;
                Double oldRate1 = row.get(rateCol1) != null ? ((Number) row.get(rateCol1)).doubleValue() : null;
                Integer num2 = row.get(numCol2) != null ? ((Number) row.get(numCol2)).intValue() : null;
                Double oldRate2 = row.get(rateCol2) != null ? ((Number) row.get(rateCol2)).doubleValue() : null;

                if (allowDeptOverride && oldBaseInt != null && rowDenom != null
                    && !rowDenom.equals(oldBaseInt) && !rowDenom.equals(newBaseInt)) {
                    for (String kc : new String[]{kpiCode1, kpiCode2}) {
                        Double oldR = kc.equals(kpiCode1) ? oldRate1 : oldRate2;
                        recordCascade(results, baseLogId, metricCode, basePeriodCode, kc, kpiPeriodCode,
                            BigDecimal.valueOf(rowDenom), BigDecimal.valueOf(newBaseInt),
                            oldR != null ? BigDecimal.valueOf(oldR) : null, oldR != null ? BigDecimal.valueOf(oldR) : null,
                            "SKIPPED_OVERRIDE",
                            String.format("Đơn vị đang dùng mẫu số riêng (%,d), không tự động ghi đè.", rowDenom),
                            actorId, actorName);
                    }
                    continue;
                }

                boolean lock1 = isKpiDataPointLocked(kpiCode1, kpiPeriodCode, rowSchoolYear, cycleId);
                boolean lock2 = isKpiDataPointLocked(kpiCode2, kpiPeriodCode, rowSchoolYear, cycleId);

                Double newRate1 = (num1 != null && !lock1) ? round2(((double) num1 / newBaseInt) * 100.0) : oldRate1;
                Double newRate2 = (num2 != null && !lock2) ? round2(((double) num2 / newBaseInt) * 100.0) : oldRate2;

                if (!lock1 || !lock2) {
                    jdbcTemplate.update(
                        "UPDATE " + tableName + " SET " + denomCol + " = ?, " + rateCol1 + " = ?, " + rateCol2 + " = ?, updated_at = SYSDATETIME() WHERE id = ?",
                        newBaseInt,
                        newRate1 != null ? BigDecimal.valueOf(newRate1) : null,
                        newRate2 != null ? BigDecimal.valueOf(newRate2) : null,
                        rowId
                    );
                }

                handleDualOutcome(results, baseLogId, metricCode, basePeriodCode, kpiCode1, kpiPeriodCode, rowSchoolYear, cycleId,
                    rowDenom, newBaseInt, num1, oldRate1, newRate1, lock1, actorId, actorName);
                handleDualOutcome(results, baseLogId, metricCode, basePeriodCode, kpiCode2, kpiPeriodCode, rowSchoolYear, cycleId,
                    rowDenom, newBaseInt, num2, oldRate2, newRate2, lock2, actorId, actorName);
            }
        } catch (Exception e) {
            log.warn("Cascade skipped/error for {}/{} ({}): {}", kpiCode1, kpiCode2, tableName, e.getMessage());
        }
    }

    private void handleDualOutcome(
        List<Map<String, Object>> results, Long baseLogId, String metricCode, String basePeriodCode,
        String kpiCode, String kpiPeriodCode, String rowSchoolYear, int cycleId,
        Integer rowDenom, int newBaseInt, Integer num, Double oldRate, Double newRate, boolean locked,
        Integer actorId, String actorName
    ) {
        if (num == null) return;
        if (locked) {
            recordCascade(results, baseLogId, metricCode, basePeriodCode, kpiCode, kpiPeriodCode,
                rowDenom != null ? BigDecimal.valueOf(rowDenom) : null, BigDecimal.valueOf(newBaseInt),
                oldRate != null ? BigDecimal.valueOf(oldRate) : null, oldRate != null ? BigDecimal.valueOf(oldRate) : null,
                "SKIPPED_LOCKED", "KPI kỳ này đang bị khóa sổ (is_auto_locked = 1).", actorId, actorName);
            return;
        }
        if (newRate != null) {
            String note = String.format("[Tự động tính lại từ số liệu nền %s = %,d]: %,d / %,d → %.2f%%.",
                metricCode, newBaseInt, num, newBaseInt, newRate);
            syncKpiDataPoint(kpiCode, kpiPeriodCode, rowSchoolYear, cycleId, newRate, note);
            recordCascade(results, baseLogId, metricCode, basePeriodCode, kpiCode, kpiPeriodCode,
                rowDenom != null ? BigDecimal.valueOf(rowDenom) : null, BigDecimal.valueOf(newBaseInt),
                oldRate != null ? BigDecimal.valueOf(oldRate) : null, BigDecimal.valueOf(newRate),
                "UPDATED",
                String.format("Cập nhật mẫu số %,d → %,d; %s: %.2f%% → %.2f%%.",
                    rowDenom != null ? rowDenom : 0, newBaseInt, kpiCode, oldRate != null ? oldRate : 0.0, newRate),
                actorId, actorName);
        }
    }

    // -------------------------------------------------------------------------
    // Auto-calculation services (FULLTIME_LECTURERS -> G2.01, G2.05, N3.03, N3.06)
    // -------------------------------------------------------------------------
    private void cascadeAutoCalculationServices(
        List<Map<String, Object>> results, Long baseLogId, String metricCode, String basePeriodCode,
        BigDecimal oldBaseValue, BigDecimal newBaseValue, Integer actorId, String actorName
    ) {
        triggerAutoService("G2.01", () -> kpiG201Service != null ? kpiG201Service.calculateAndSaveG201(null) : null,
            results, baseLogId, metricCode, basePeriodCode, oldBaseValue, newBaseValue, actorId, actorName);
        triggerAutoService("G2.05", () -> kpiG205Service != null ? kpiG205Service.calculateAndSaveG205(null) : null,
            results, baseLogId, metricCode, basePeriodCode, oldBaseValue, newBaseValue, actorId, actorName);
        triggerAutoService("N3.06", () -> kpiN306Service != null ? kpiN306Service.calculateAndSaveN306(null) : null,
            results, baseLogId, metricCode, basePeriodCode, oldBaseValue, newBaseValue, actorId, actorName);
    }

    @FunctionalInterface
    private interface AutoCalcRunner {
        JSONObject run();
    }

    private void triggerAutoService(
        String kpiCode, AutoCalcRunner runner,
        List<Map<String, Object>> results, Long baseLogId, String metricCode, String basePeriodCode,
        BigDecimal oldBaseValue, BigDecimal newBaseValue, Integer actorId, String actorName
    ) {
        try {
            JSONObject res = runner.run();
            if (res == null) return;
            String st = res.optString("status", "");
            if ("SUCCESS".equalsIgnoreCase(st) || "OK".equalsIgnoreCase(st)) {
                Double actual = res.has("actualValue") && !res.isNull("actualValue") ? res.optDouble("actualValue") : null;
                recordCascade(results, baseLogId, metricCode, basePeriodCode, kpiCode, basePeriodCode,
                    oldBaseValue, newBaseValue, null, actual != null ? BigDecimal.valueOf(actual) : null,
                    "UPDATED", "Đã tự động tính lại " + kpiCode + (actual != null ? String.format(" (%.2f)", actual) : ""),
                    actorId, actorName);
            }
        } catch (Exception e) {
            log.warn("Auto-service cascade failed for {}: {}", kpiCode, e.getMessage());
            recordCascade(results, baseLogId, metricCode, basePeriodCode, kpiCode, basePeriodCode,
                oldBaseValue, newBaseValue, null, null, "ERROR", "Lỗi tính lại tự động: " + e.getMessage(), actorId, actorName);
        }
    }

    // -------------------------------------------------------------------------
    // Composite Base-Metric KPI: Q7.01 = FULLTIME_LECTURERS / TOTAL_STUDENTS (raw decimal)
    // -------------------------------------------------------------------------
    private void cascadeQ701Composite(
        List<Map<String, Object>> results, Long baseLogId, String metricCode, String basePeriodCode,
        BigDecimal oldBaseValue, BigDecimal newBaseValue, Integer actorId, String actorName
    ) {
        if (kpiQ701Service == null) return;
        try {
            JSONObject res = kpiQ701Service.calculateAndSaveQ701(basePeriodCode);
            if (res == null) return;
            String st = res.optString("status", "");
            String kpiPeriodCode = res.optString("period_code", basePeriodCode);
            BigDecimal oldKpi = res.has("oldActualValue") && !res.isNull("oldActualValue")
                ? new BigDecimal(res.get("oldActualValue").toString()) : null;
            BigDecimal newKpi = res.has("actual_value") && !res.isNull("actual_value")
                ? new BigDecimal(res.get("actual_value").toString()) : null;
            String msg = res.optString("message", "");

            if ("SUCCESS".equalsIgnoreCase(st)) {
                recordCascade(results, baseLogId, metricCode, basePeriodCode, "Q7.01", kpiPeriodCode,
                    oldBaseValue, newBaseValue, oldKpi, newKpi, "UPDATED",
                    msg.isEmpty() ? ("Đã tự động tính lại Q7.01" + (newKpi != null ? String.format(" (%.4f)", newKpi.doubleValue()) : "")) : msg,
                    actorId, actorName);
            } else if ("SKIPPED_LOCKED".equalsIgnoreCase(st)) {
                recordCascade(results, baseLogId, metricCode, basePeriodCode, "Q7.01", kpiPeriodCode,
                    oldBaseValue, newBaseValue, oldKpi, oldKpi, "SKIPPED_LOCKED",
                    msg.isEmpty() ? "KPI Q7.01 kỳ này đang bị khóa sổ (is_auto_locked = 1)." : msg,
                    actorId, actorName);
            } else if ("WAITING_DEPENDENCY".equalsIgnoreCase(st)) {
                recordCascade(results, baseLogId, metricCode, basePeriodCode, "Q7.01", kpiPeriodCode,
                    oldBaseValue, newBaseValue, oldKpi, oldKpi, "SKIPPED_WAITING",
                    msg.isEmpty() ? "Đang chờ TTKT duyệt đủ 2 số liệu nền (FULLTIME_LECTURERS và TOTAL_STUDENTS)." : msg,
                    actorId, actorName);
            } else if ("ERROR".equalsIgnoreCase(st)) {
                recordCascade(results, baseLogId, metricCode, basePeriodCode, "Q7.01", kpiPeriodCode,
                    oldBaseValue, newBaseValue, oldKpi, null, "ERROR",
                    msg.isEmpty() ? "Lỗi tính lại tự động Q7.01." : msg,
                    actorId, actorName);
            }
        } catch (Exception e) {
            log.warn("Composite cascade failed for Q7.01: {}", e.getMessage());
            recordCascade(results, baseLogId, metricCode, basePeriodCode, "Q7.01", basePeriodCode,
                oldBaseValue, newBaseValue, null, null, "ERROR", "Lỗi tính lại tự động Q7.01: " + e.getMessage(),
                actorId, actorName);
        }
    }

    // -------------------------------------------------------------------------
    // DB Helpers
    // -------------------------------------------------------------------------
    private List<Map<String, Object>> queryMatchingSummaryRows(
        String tableName, String basePeriodCode, String schoolYear, boolean isTermTable, String... cols
    ) {
        String colList = String.join(", ", cols);
        if (isTermTable && isTermPeriod(basePeriodCode)) {
            return jdbcTemplate.queryForList(
                "SELECT id, period_code, school_year, " + colList + " FROM " + tableName + " WHERE period_code = ?",
                toNVarChar(basePeriodCode)
            );
        }
        if (schoolYear != null && !schoolYear.isEmpty()) {
            return jdbcTemplate.queryForList(
                "SELECT id, period_code, school_year, " + colList + " FROM " + tableName + " WHERE period_code = ? OR school_year = ?",
                toNVarChar(basePeriodCode), toNVarChar(schoolYear)
            );
        }
        return jdbcTemplate.queryForList(
            "SELECT id, period_code, school_year, " + colList + " FROM " + tableName + " WHERE period_code = ?",
            toNVarChar(basePeriodCode)
        );
    }

    private Integer resolveKpiId(String kpiCode) {
        try {
            return jdbcTemplate.queryForObject(
                "SELECT TOP 1 kpi_id FROM dbo.kpi_definitions WHERE kpi_code = ? AND (is_deleted = 0 OR is_deleted IS NULL)",
                Integer.class, kpiCode
            );
        } catch (Exception e) {
            return null;
        }
    }

    private Integer resolvePeriodId(String periodCode, String schoolYear, int cycleId) {
        try {
            return jdbcTemplate.queryForObject(
                "SELECT TOP 1 period_id FROM dbo.period_instances WHERE cycle_id = ? AND (period_code = ? OR period_code = ?)",
                Integer.class, cycleId, toNVarChar(periodCode), toNVarChar(schoolYear != null ? schoolYear : periodCode)
            );
        } catch (Exception e) {
            return null;
        }
    }

    private boolean isKpiDataPointLocked(String kpiCode, String periodCode, String schoolYear, int cycleId) {
        Integer kpiId = resolveKpiId(kpiCode);
        Integer periodId = resolvePeriodId(periodCode, schoolYear, cycleId);
        if (kpiId == null || periodId == null) return false;
        try {
            Integer locked = jdbcTemplate.queryForObject(
                "SELECT TOP 1 ISNULL(is_auto_locked, 0) FROM dbo.kpi_data_points WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC",
                Integer.class, kpiId, periodId
            );
            return locked != null && locked == 1;
        } catch (Exception e) {
            return false;
        }
    }

    private void syncKpiDataPoint(String kpiCode, String periodCode, String schoolYear, int cycleId, double actualValue, String notes) {
        Integer kpiId = resolveKpiId(kpiCode);
        Integer periodId = resolvePeriodId(periodCode, schoolYear, cycleId);
        if (kpiId == null || periodId == null) return;
        try {
            List<Map<String, Object>> existing = jdbcTemplate.queryForList(
                "SELECT TOP 1 data_id, ISNULL(is_auto_locked, 0) AS is_auto_locked FROM dbo.kpi_data_points " +
                "WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC",
                kpiId, periodId
            );
            if (!existing.isEmpty()) {
                int locked = ((Number) existing.get(0).get("is_auto_locked")).intValue();
                if (locked == 1) return;
                Long dataId = ((Number) existing.get(0).get("data_id")).longValue();
                jdbcTemplate.update(
                    "UPDATE dbo.kpi_data_points SET actual_value = ?, notes = ?, updated_at = GETDATE() WHERE data_id = ?",
                    actualValue, toNVarChar(notes), dataId
                );
            } else {
                jdbcTemplate.update(
                    "INSERT INTO dbo.kpi_data_points (kpi_id, period_id, department_id, actual_value, notes, status, created_at, updated_at) " +
                    "VALUES (?, ?, NULL, ?, ?, 'APPROVED', GETDATE(), GETDATE())",
                    kpiId, periodId, actualValue, toNVarChar(notes)
                );
            }
        } catch (Exception e) {
            log.warn("Could not sync kpi_data_points for {} ({}): {}", kpiCode, periodCode, e.getMessage());
        }
    }

    private void recordCascade(
        List<Map<String, Object>> results, Long baseLogId, String metricCode, String basePeriodCode,
        String kpiCode, String kpiPeriodCode, BigDecimal oldBase, BigDecimal newBase,
        BigDecimal oldKpi, BigDecimal newKpi, String outcome, String message,
        Integer actorId, String actorName
    ) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("kpiCode", kpiCode);
        item.put("kpiPeriodCode", kpiPeriodCode);
        item.put("oldBaseValue", oldBase);
        item.put("newBaseValue", newBase);
        item.put("oldKpiValue", oldKpi);
        item.put("newKpiValue", newKpi);
        item.put("outcome", outcome);
        item.put("message", message);
        results.add(item);

        try {
            jdbcTemplate.update(
                "INSERT INTO dbo.kpi_base_metric_cascade_logs " +
                "(base_log_id, metric_code, base_period_code, kpi_code, kpi_period_code, " +
                "old_base_value, new_base_value, old_kpi_value, new_kpi_value, outcome, message, acted_by, acted_by_name) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                baseLogId, metricCode, toNVarChar(basePeriodCode), kpiCode, toNVarChar(kpiPeriodCode),
                oldBase, newBase, oldKpi, newKpi, outcome, toNVarChar(message), actorId, toNVarChar(actorName)
            );
        } catch (Exception e) {
            log.debug("Could not insert cascade log (V66 may not be migrated yet): {}", e.getMessage());
        }
    }

    public List<Map<String, Object>> getCascadeLogs(String metricCode, String basePeriodCode) {
        List<Map<String, Object>> out = new ArrayList<>();
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT kpi_code, kpi_period_code, old_base_value, new_base_value, old_kpi_value, new_kpi_value, " +
                "outcome, message, acted_by_name, acted_at " +
                "FROM dbo.kpi_base_metric_cascade_logs " +
                "WHERE metric_code = ? AND base_period_code = ? " +
                "ORDER BY acted_at DESC, id DESC",
                metricCode.trim(), toNVarChar(basePeriodCode.trim())
            );
            SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm");
            for (Map<String, Object> r : rows) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("kpiCode", r.get("kpi_code"));
                m.put("kpiPeriodCode", r.get("kpi_period_code"));
                m.put("oldBaseValue", r.get("old_base_value"));
                m.put("newBaseValue", r.get("new_base_value"));
                m.put("oldKpiValue", r.get("old_kpi_value"));
                m.put("newKpiValue", r.get("new_kpi_value"));
                m.put("outcome", r.get("outcome"));
                m.put("message", r.get("message"));
                m.put("actedBy", r.get("acted_by_name"));
                Object ts = r.get("acted_at");
                m.put("actedAt", ts instanceof Timestamp ? fmt.format(new Date(((Timestamp) ts).getTime())) : (ts != null ? ts.toString() : ""));
                out.add(m);
            }
        } catch (Exception e) {
            log.debug("Cascade logs query skipped: {}", e.getMessage());
        }
        return out;
    }
}
