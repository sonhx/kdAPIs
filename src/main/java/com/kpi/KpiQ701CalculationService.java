package com.kpi;

import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Types;
import java.text.DecimalFormat;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * KpiQ701CalculationService - Pure Composite Base-Metric Auto-Calculation for KPI Q7.01:
 *   "Tỷ lệ GV cơ hữu/ SV (FTE)" = FTE GV / FTE SV (raw decimal, 4 decimal places)
 *
 * Reuses institutional base metrics:
 *   - Numerator  : FULLTIME_LECTURERS (Tổng số giảng viên cơ hữu)
 *   - Denominator: TOTAL_STUDENTS     (Tổng số sinh viên toàn Học viện)
 *
 * Triggered automatically via KpiBaseMetricCascadeService whenever either base metric
 * is APPROVED, or manually via KpiQ701Controller (/api/kpi/calculate/q701).
 */
@Service
public class KpiQ701CalculationService {

    private static final Logger log = LoggerFactory.getLogger(KpiQ701CalculationService.class);

    public static final String KPI_CODE = "Q7.01";
    public static final String NUMERATOR_METRIC = "FULLTIME_LECTURERS";
    public static final String DENOMINATOR_METRIC = "TOTAL_STUDENTS";
    private static final int DEFAULT_CYCLE_ID = 7; // School Year (Năm học)

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private KpiBaseMetricService kpiBaseMetricService;

    @Autowired(required = false)
    private kpiExtend kpiExtendService;

    private Object toNVarChar(String val) {
        return val == null ? null : new SqlParameterValue(Types.NVARCHAR, val);
    }

    private String extractSchoolYear(String periodCode) {
        if (periodCode == null) return null;
        Matcher m = Pattern.compile("(\\d{4})\\s*[-_–]\\s*(\\d{4})").matcher(periodCode);
        return m.find() ? (m.group(1) + "-" + m.group(2)) : null;
    }

    private String normalizeSchoolYearPeriod(String periodCode) {
        if (periodCode == null || periodCode.trim().isEmpty()) {
            String sy = kpiBaseMetricService != null
                ? kpiBaseMetricService.resolveSchoolYearFromDate(new Date())
                : resolveFallbackSchoolYear();
            return "SCHOOLYEAR_" + sy;
        }
        String trimmed = periodCode.trim();
        String sy = extractSchoolYear(trimmed);
        if (sy != null) {
            return "SCHOOLYEAR_" + sy;
        }
        return trimmed;
    }

    private String resolveFallbackSchoolYear() {
        Calendar cal = Calendar.getInstance();
        int year = cal.get(Calendar.YEAR);
        int month = cal.get(Calendar.MONTH) + 1;
        return month >= 9 ? (year + "-" + (year + 1)) : ((year - 1) + "-" + year);
    }

    private String formatNumber(BigDecimal val) {
        if (val == null) return "0";
        BigDecimal stripped = val.stripTrailingZeros();
        if (stripped.scale() <= 0) {
            return new DecimalFormat("#,##0").format(val);
        }
        return new DecimalFormat("#,##0.##").format(val);
    }

    private Integer resolvePeriodId(int cycleId, String periodCode, String schoolYear) {
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT TOP 1 period_id FROM dbo.period_instances WHERE cycle_id = ? AND (period_code = ? OR period_code = ?)",
                cycleId, toNVarChar(periodCode), toNVarChar(schoolYear != null ? schoolYear : periodCode)
            );
            if (!rows.isEmpty()) {
                return ((Number) rows.get(0).get("period_id")).intValue();
            }
        } catch (Exception e) {
            log.debug("resolvePeriodId lookup failed for {}: {}", periodCode, e.getMessage());
        }

        // Fallback: use kpiExtendService to create/resolve current school-year period
        if (kpiExtendService != null) {
            try {
                return kpiExtendService.getOrCreatePeriodInstance(cycleId, "schoolyear", new Date());
            } catch (Exception e) {
                log.debug("getOrCreatePeriodInstance fallback failed: {}", e.getMessage());
            }
        }
        return null;
    }

    /**
     * Calculate and save Q7.01 for the target school-year period.
     * Both FULLTIME_LECTURERS and TOTAL_STUDENTS must be APPROVED in dbo.kpi_base_metric_values.
     */
    @Transactional
    public JSONObject calculateAndSaveQ701(String periodCode) {
        JSONObject result = new JSONObject();
        result.put("kpiCode", KPI_CODE);

        try {
            String targetPeriodCode = normalizeSchoolYearPeriod(periodCode);
            String schoolYear = extractSchoolYear(targetPeriodCode);
            result.put("period_code", targetPeriodCode);
            if (schoolYear != null) result.put("school_year", schoolYear);

            if (kpiBaseMetricService == null) {
                result.put("status", "ERROR");
                result.put("message", "KpiBaseMetricService chưa sẵn sàng.");
                return result;
            }

            // 1. Lookup both approved base metrics
            Optional<KpiBaseMetricService.ApprovedBaseMetric> numOpt =
                kpiBaseMetricService.getApprovedMetric(NUMERATOR_METRIC, targetPeriodCode);
            Optional<KpiBaseMetricService.ApprovedBaseMetric> denomOpt =
                kpiBaseMetricService.getApprovedMetric(DENOMINATOR_METRIC, targetPeriodCode);

            List<String> missing = new ArrayList<>();
            if (numOpt.isEmpty() || numOpt.get().getValue() == null || numOpt.get().getValue().compareTo(BigDecimal.ZERO) <= 0) {
                missing.add("Tổng số giảng viên cơ hữu (" + NUMERATOR_METRIC + ")");
            }
            if (denomOpt.isEmpty() || denomOpt.get().getValue() == null || denomOpt.get().getValue().compareTo(BigDecimal.ZERO) <= 0) {
                missing.add("Tổng số sinh viên toàn Học viện (" + DENOMINATOR_METRIC + ")");
            }

            if (!missing.isEmpty()) {
                result.put("status", "WAITING_DEPENDENCY");
                result.put("message", "Chờ TTKT duyệt đủ 2 số liệu nền cho kỳ " + targetPeriodCode + ": thiếu " + String.join(" và ", missing) + ".");
                numOpt.ifPresent(m -> result.put("fte_lecturers", m.getValue()));
                denomOpt.ifPresent(m -> result.put("fte_students", m.getValue()));
                return result;
            }

            BigDecimal fteLecturers = numOpt.get().getValue();
            BigDecimal fteStudents = denomOpt.get().getValue();

            // Raw decimal ratio rounded to 4 decimal places (e.g. 618 / 18500 = 0.0334)
            BigDecimal ratio = fteLecturers.divide(fteStudents, 4, RoundingMode.HALF_UP);
            BigDecimal studentsPerLecturer = fteStudents.divide(fteLecturers, 2, RoundingMode.HALF_UP);

            result.put("fte_lecturers", fteLecturers);
            result.put("fte_students", fteStudents);
            result.put("students_per_lecturer", studentsPerLecturer);

            // 2. Lookup Q7.01 KPI definition
            List<Map<String, Object>> kpiRows = jdbcTemplate.queryForList(
                "SELECT TOP 1 kpi_id, cycle_id FROM dbo.kpi_definitions WHERE kpi_code = ? AND (is_deleted = 0 OR is_deleted IS NULL)",
                KPI_CODE
            );
            if (kpiRows.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", "Không tìm thấy định nghĩa KPI Q7.01 trong dbo.kpi_definitions.");
                return result;
            }

            int kpiId = ((Number) kpiRows.get(0).get("kpi_id")).intValue();
            int cycleId = kpiRows.get(0).get("cycle_id") != null
                ? ((Number) kpiRows.get(0).get("cycle_id")).intValue()
                : DEFAULT_CYCLE_ID;

            Integer periodId = resolvePeriodId(cycleId, targetPeriodCode, schoolYear);
            if (periodId == null) {
                result.put("status", "ERROR");
                result.put("message", "Không tìm thấy kỳ đánh giá (" + targetPeriodCode + ") trong dbo.period_instances.");
                return result;
            }
            result.put("period_id", periodId);

            // 3. Check existing kpi_data_points and respect V49 manual lock (is_auto_locked = 1)
            List<Map<String, Object>> existing = jdbcTemplate.queryForList(
                "SELECT TOP 1 data_id, actual_value, ISNULL(is_auto_locked, 0) AS is_auto_locked " +
                "FROM dbo.kpi_data_points " +
                "WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC",
                kpiId, periodId
            );

            BigDecimal oldActualValue = null;
            if (!existing.isEmpty()) {
                Object oldObj = existing.get(0).get("actual_value");
                if (oldObj != null) {
                    oldActualValue = new BigDecimal(oldObj.toString());
                    result.put("oldActualValue", oldActualValue);
                }
                int locked = ((Number) existing.get(0).get("is_auto_locked")).intValue();
                if (locked == 1) {
                    result.put("status", "SKIPPED_LOCKED");
                    result.put("actual_value", oldActualValue != null ? oldActualValue.doubleValue() : null);
                    result.put("actualValue", oldActualValue != null ? oldActualValue.doubleValue() : null);
                    result.put("message", "KPI Q7.01 kỳ " + targetPeriodCode + " đang bị khóa sổ (is_auto_locked = 1).");
                    return result;
                }
            }

            String notes = String.format(
                "[Tự động tính từ Số liệu nền]: GV cơ hữu (%s) = %s / Tổng SV (%s) = %s → %.4f (≈ 1 GV : %s SV).",
                NUMERATOR_METRIC, formatNumber(fteLecturers),
                DENOMINATOR_METRIC, formatNumber(fteStudents),
                ratio.doubleValue(), formatNumber(studentsPerLecturer)
            );

            // 4. Upsert dbo.kpi_data_points
            if (!existing.isEmpty()) {
                Long dataId = ((Number) existing.get(0).get("data_id")).longValue();
                jdbcTemplate.update(
                    "UPDATE dbo.kpi_data_points SET actual_value = ?, notes = ?, updated_at = GETDATE() WHERE data_id = ?",
                    ratio.doubleValue(), toNVarChar(notes), dataId
                );
            } else {
                jdbcTemplate.update(
                    "INSERT INTO dbo.kpi_data_points (kpi_id, period_id, department_id, actual_value, notes, status, created_at, updated_at) " +
                    "VALUES (?, ?, NULL, ?, ?, 'APPROVED', GETDATE(), GETDATE())",
                    kpiId, periodId, ratio.doubleValue(), toNVarChar(notes)
                );
            }

            // Update sync_status metadata on kpi_assignments (best-effort)
            try {
                jdbcTemplate.update(
                    "UPDATE dbo.kpi_assignments SET sync_status = 'SUCCESS', last_sync_at = GETDATE() WHERE kpi_id = ? AND role = 'A'",
                    kpiId
                );
            } catch (Exception ignore) {}

            if (kpiExtendService != null) {
                try {
                    kpiExtendService.invalidateKpisWithAssignmentsCache();
                } catch (Exception ignore) {}
            }

            result.put("status", "SUCCESS");
            result.put("actual_value", ratio.doubleValue());
            result.put("actualValue", ratio.doubleValue());
            result.put("notes", notes);
            result.put("message", String.format("Đã tính Q7.01 = %.4f (%s / %s).", ratio.doubleValue(), formatNumber(fteLecturers), formatNumber(fteStudents)));
            return result;
        } catch (Exception e) {
            log.error("Error calculating KPI Q7.01: {}", e.getMessage(), e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi tính toán KPI Q7.01: " + e.getMessage());
            return result;
        }
    }

    /**
     * Returns live status of both component base metrics and current Q7.01 value for UI breakdown.
     */
    public JSONObject getBreakdown(String periodCode) {
        JSONObject resp = new JSONObject();
        String targetPeriodCode = normalizeSchoolYearPeriod(periodCode);
        String schoolYear = extractSchoolYear(targetPeriodCode);
        resp.put("kpiCode", KPI_CODE);
        resp.put("period_code", targetPeriodCode);
        if (schoolYear != null) resp.put("school_year", schoolYear);

        try {
            JSONObject numInfo = fetchMetricStatus(NUMERATOR_METRIC, targetPeriodCode);
            JSONObject denomInfo = fetchMetricStatus(DENOMINATOR_METRIC, targetPeriodCode);
            resp.put("numerator", numInfo);
            resp.put("denominator", denomInfo);

            boolean bothApproved = "APPROVED".equals(numInfo.optString("status"))
                && "APPROVED".equals(denomInfo.optString("status"))
                && numInfo.optDouble("value", 0) > 0
                && denomInfo.optDouble("value", 0) > 0;
            resp.put("ready", bothApproved);

            if (bothApproved) {
                BigDecimal n = BigDecimal.valueOf(numInfo.getDouble("value"));
                BigDecimal d = BigDecimal.valueOf(denomInfo.getDouble("value"));
                BigDecimal ratio = n.divide(d, 4, RoundingMode.HALF_UP);
                BigDecimal svPerGv = d.divide(n, 2, RoundingMode.HALF_UP);
                resp.put("computed_ratio", ratio.doubleValue());
                resp.put("students_per_lecturer", svPerGv.doubleValue());
            }

            // Current saved data point
            List<Map<String, Object>> dpRows = jdbcTemplate.queryForList(
                "SELECT TOP 1 dp.actual_value, dp.notes, ISNULL(dp.is_auto_locked, 0) AS is_auto_locked, dp.updated_at " +
                "FROM dbo.kpi_data_points dp " +
                "JOIN dbo.kpi_definitions k ON k.kpi_id = dp.kpi_id " +
                "JOIN dbo.period_instances p ON p.period_id = dp.period_id " +
                "WHERE k.kpi_code = ? AND dp.department_id IS NULL AND (p.period_code = ? OR p.period_code = ?) " +
                "ORDER BY dp.data_id DESC",
                KPI_CODE, toNVarChar(targetPeriodCode), toNVarChar(schoolYear != null ? schoolYear : targetPeriodCode)
            );
            if (!dpRows.isEmpty()) {
                Map<String, Object> dp = dpRows.get(0);
                resp.put("saved_value", dp.get("actual_value"));
                resp.put("saved_notes", dp.get("notes"));
                resp.put("is_auto_locked", ((Number) dp.get("is_auto_locked")).intValue() == 1);
            }

            resp.put("status", "SUCCESS");
        } catch (Exception e) {
            log.warn("Error fetching Q7.01 breakdown for {}: {}", targetPeriodCode, e.getMessage());
            resp.put("status", "ERROR");
            resp.put("message", e.getMessage());
        }
        return resp;
    }

    private JSONObject fetchMetricStatus(String metricCode, String periodCode) {
        JSONObject obj = new JSONObject();
        obj.put("metricCode", metricCode);
        obj.put("status", "EMPTY");
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT TOP 1 d.metric_name, d.unit, d.owner_unit_name, " +
                "v.metric_value, v.status, v.period_code, v.approved_at, v.updated_at " +
                "FROM dbo.kpi_base_metric_definitions d " +
                "LEFT JOIN dbo.kpi_base_metric_values v ON v.metric_id = d.id AND v.period_code = ? " +
                "WHERE d.metric_code = ? AND d.is_active = 1",
                toNVarChar(periodCode), metricCode
            );
            if (!rows.isEmpty()) {
                Map<String, Object> r = rows.get(0);
                obj.put("metricName", r.get("metric_name"));
                obj.put("unit", r.get("unit"));
                obj.put("ownerUnit", r.get("owner_unit_name"));
                obj.put("status", r.get("status") != null ? String.valueOf(r.get("status")) : "EMPTY");
                if (r.get("metric_value") != null) {
                    obj.put("value", new BigDecimal(r.get("metric_value").toString()).doubleValue());
                }
            }
        } catch (Exception e) {
            log.debug("fetchMetricStatus failed for {}: {}", metricCode, e.getMessage());
        }
        return obj;
    }
}
