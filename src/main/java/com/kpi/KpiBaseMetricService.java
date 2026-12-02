package com.kpi;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.sql.Types;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * KpiBaseMetricService - Shared lookup service for approved Institutional Base Metrics
 * (dbo.kpi_base_metric_definitions + dbo.kpi_base_metric_values).
 *
 * Used by KPI controllers and auto-calculation services so dependent KPIs read
 * official TTKT-approved denominators with smart period fallback and zero breaking changes.
 */
@Service
public class KpiBaseMetricService {

    private static final Logger log = LoggerFactory.getLogger(KpiBaseMetricService.class);

    @Autowired
    private JdbcTemplate jdbcTemplate;

    public static class ApprovedBaseMetric {
        private final String metricCode;
        private final String metricName;
        private final String periodCode;
        private final BigDecimal value;
        private final boolean allowDeptOverride;
        private final String unit;

        public ApprovedBaseMetric(String metricCode, String metricName, String periodCode,
                                  BigDecimal value, boolean allowDeptOverride, String unit) {
            this.metricCode = metricCode;
            this.metricName = metricName;
            this.periodCode = periodCode;
            this.value = value;
            this.allowDeptOverride = allowDeptOverride;
            this.unit = unit;
        }

        public String getMetricCode() { return metricCode; }
        public String getMetricName() { return metricName; }
        public String getPeriodCode() { return periodCode; }
        public BigDecimal getValue() { return value; }
        public int intValue() { return value != null ? value.intValue() : 0; }
        public double doubleValue() { return value != null ? value.doubleValue() : 0.0; }
        public boolean isAllowDeptOverride() { return allowDeptOverride; }
        public String getUnit() { return unit; }
    }

    private Object toNVarChar(String val) {
        return val == null ? null : new SqlParameterValue(Types.NVARCHAR, val);
    }

    public String extractSchoolYear(String periodCode) {
        if (periodCode == null) return null;
        Matcher m = Pattern.compile("(\\d{4})\\s*[-_–]\\s*(\\d{4})").matcher(periodCode);
        return m.find() ? (m.group(1) + "-" + m.group(2)) : null;
    }

    public String resolveSchoolYearFromDate(Date refDate) {
        Calendar cal = Calendar.getInstance();
        if (refDate != null) cal.setTime(refDate);
        int year = cal.get(Calendar.YEAR);
        int month = cal.get(Calendar.MONTH) + 1; // 1-12
        if (month >= 9) {
            return year + "-" + (year + 1);
        } else {
            return (year - 1) + "-" + year;
        }
    }

    /**
     * Look up an APPROVED base metric value for a period, with automatic fallback from
     * TERM_YYYY-YYYY_HKx (or raw YYYY-YYYY) to SCHOOLYEAR_YYYY-YYYY.
     */
    public Optional<ApprovedBaseMetric> getApprovedMetric(String metricCode, String periodCode) {
        if (metricCode == null || metricCode.trim().isEmpty()) return Optional.empty();
        String code = metricCode.trim().toUpperCase();

        try {
            List<String> candidates = new ArrayList<>();
            if (periodCode != null && !periodCode.trim().isEmpty()) {
                candidates.add(periodCode.trim());
                String sy = extractSchoolYear(periodCode);
                if (sy != null) {
                    String syCode = "SCHOOLYEAR_" + sy;
                    if (!candidates.contains(syCode)) candidates.add(syCode);
                }
            }

            String sql =
                "SELECT TOP 1 d.metric_code, d.metric_name, d.unit, d.allow_dept_override, " +
                "v.period_code, v.metric_value " +
                "FROM dbo.kpi_base_metric_values v " +
                "JOIN dbo.kpi_base_metric_definitions d ON d.id = v.metric_id " +
                "WHERE d.metric_code = ? AND d.is_active = 1 " +
                "AND v.period_code = ? AND v.status = 'APPROVED' AND v.metric_value IS NOT NULL";

            for (String candidate : candidates) {
                List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, code, toNVarChar(candidate));
                if (!rows.isEmpty()) {
                    Map<String, Object> r = rows.get(0);
                    BigDecimal val = new BigDecimal(r.get("metric_value").toString());
                    Object ov = r.get("allow_dept_override");
                    boolean allowOverride = ov instanceof Boolean ? (Boolean) ov : (ov instanceof Number && ((Number) ov).intValue() == 1);
                    return Optional.of(new ApprovedBaseMetric(
                        code,
                        r.get("metric_name") != null ? String.valueOf(r.get("metric_name")) : code,
                        String.valueOf(r.get("period_code")),
                        val,
                        allowOverride,
                        r.get("unit") != null ? String.valueOf(r.get("unit")) : ""
                    ));
                }
            }
        } catch (Exception e) {
            // Safe fallback if V65 tables are not yet migrated
            log.debug("Base metric lookup skipped for {} / {}: {}", code, periodCode, e.getMessage());
        }
        return Optional.empty();
    }

    /**
     * Convenience lookup for monthly/date-based automated KPI services (e.g. G2.01, G2.05, N3.03, N3.06).
     */
    public Optional<ApprovedBaseMetric> getApprovedMetricForDate(String metricCode, Date refDate) {
        String sy = resolveSchoolYearFromDate(refDate);
        return getApprovedMetric(metricCode, "SCHOOLYEAR_" + sy);
    }

    /**
     * Resolve effective denominator for a KPI submission:
     * - If an APPROVED base metric exists and allowDeptOverride == false: enforce base metric value.
     * - If an APPROVED base metric exists and allowDeptOverride == true: use submittedValue if > 0, else default to base metric.
     * - If no APPROVED base metric exists: return submittedValue unchanged.
     */
    public Integer resolveDenominator(String metricCode, String periodCode, Integer submittedValue) {
        Optional<ApprovedBaseMetric> opt = getApprovedMetric(metricCode, periodCode);
        if (opt.isEmpty()) {
            return submittedValue;
        }
        ApprovedBaseMetric bm = opt.get();
        int baseVal = bm.intValue();
        if (baseVal <= 0) {
            return submittedValue;
        }
        if (!bm.isAllowDeptOverride()) {
            return baseVal;
        }
        return (submittedValue != null && submittedValue > 0) ? submittedValue : baseVal;
    }
}
