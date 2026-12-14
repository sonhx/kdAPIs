package com.course;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Manages precomputed per-course, per-semester student satisfaction aggregates
 * stored in dbo.course_survey_satisfaction.
 *
 * Past/closed semesters are locked (is_locked = 1) so incremental refresh only
 * recomputes unlocked courses in the active semester whose response watermark changed.
 */
@Service
public class CourseSurveySatisfactionService {

    private static final Logger log = LoggerFactory.getLogger(CourseSurveySatisfactionService.class);

    private static final Pattern COMPACT_SEM_PATTERN = Pattern.compile("^(\\d{4})([1-3])$");
    private static final Pattern HK_AND_RANGE_PATTERN = Pattern.compile("(?i)(?:HK|Học\\s*kỳ|Kỳ)\\s*([1-3]).*?(\\d{4})\\s*[-–/]\\s*(\\d{4})");
    private static final Pattern RANGE_AND_HK_PATTERN = Pattern.compile("(?i)(\\d{4})\\s*[-–/]\\s*(\\d{4}).*?(?:HK|Học\\s*kỳ|Kỳ)\\s*([1-3])");
    private static final Pattern YEAR_AND_HK_PATTERN = Pattern.compile("(?i)(\\d{4})\\s*[-–/_ ]\\s*(?:HK|Học\\s*kỳ|Kỳ)\\s*([1-3])");
    private static final Pattern HK_AND_YEAR_PATTERN = Pattern.compile("(?i)(?:HK|Học\\s*kỳ|Kỳ)\\s*([1-3])\\s*(?:năm(?:\\s*học)?\\s*)?(\\d{4})");

    @Autowired
    private JdbcTemplate jdbcTemplate;

    public static class CourseSatisfactionMetric {
        public final String courseCode;
        public final String semesterCode;
        public final String semesterLabel;
        public final int surveyCount;
        public final int responseCount;
        public final int ratedItemCount;
        public final Double avgLikertScore;
        public final Double satisfactionPct;
        public final boolean locked;
        public final String computedAt;

        public CourseSatisfactionMetric(
                String courseCode,
                String semesterCode,
                String semesterLabel,
                int surveyCount,
                int responseCount,
                int ratedItemCount,
                Double avgLikertScore,
                Double satisfactionPct,
                boolean locked,
                String computedAt) {
            this.courseCode = courseCode;
            this.semesterCode = semesterCode;
            this.semesterLabel = semesterLabel;
            this.surveyCount = surveyCount;
            this.responseCount = responseCount;
            this.ratedItemCount = ratedItemCount;
            this.avgLikertScore = avgLikertScore;
            this.satisfactionPct = satisfactionPct;
            this.locked = locked;
            this.computedAt = computedAt;
        }
    }

    /**
     * Normalizes human-readable or coded semester labels into the 5-digit S-Link term code (YYYY[1|2|3]).
     * Examples:
     *   "HK2 2025-2026"       -> "20252"
     *   "TERM_2025-2026_HK1"  -> "20251"
     *   "20252"               -> "20252"
     *   "Khóa 2022-2025"      -> null (no semester index)
     */
    public static String normalizeToSemesterCode(String rawSemester) {
        if (rawSemester == null) return null;
        String s = rawSemester.trim();
        if (s.isEmpty() || "ALL".equalsIgnoreCase(s)) return null;

        Matcher m = COMPACT_SEM_PATTERN.matcher(s);
        if (m.matches()) {
            return m.group(1) + m.group(2);
        }

        m = HK_AND_RANGE_PATTERN.matcher(s);
        if (m.find()) {
            return m.group(2) + m.group(1);
        }

        m = RANGE_AND_HK_PATTERN.matcher(s);
        if (m.find()) {
            return m.group(1) + m.group(3);
        }

        m = YEAR_AND_HK_PATTERN.matcher(s);
        if (m.find()) {
            return m.group(1) + m.group(2);
        }

        m = HK_AND_YEAR_PATTERN.matcher(s);
        if (m.find()) {
            return m.group(2) + m.group(1);
        }

        return null;
    }

    /**
     * Returns precomputed satisfaction metrics keyed by UPPER(course_code) for a specific semester.
     */
    public Map<String, CourseSatisfactionMetric> getSatisfactionMapForSemester(String rawSemester) {
        String semCode = normalizeToSemesterCode(rawSemester);
        if (semCode == null) {
            return Collections.emptyMap();
        }
        try {
            String sql = "SELECT course_code, semester_code, semester_label, survey_count, response_count, " +
                    "rated_item_count, avg_likert_score, satisfaction_pct, is_locked, computed_at " +
                    "FROM dbo.course_survey_satisfaction WITH (NOLOCK) " +
                    "WHERE semester_code = ? AND satisfaction_pct IS NOT NULL AND response_count > 0";
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, semCode);
            Map<String, CourseSatisfactionMetric> map = new HashMap<>(rows.size() * 2);
            for (Map<String, Object> row : rows) {
                CourseSatisfactionMetric metric = toMetric(row);
                if (metric.courseCode != null) {
                    map.put(metric.courseCode.toUpperCase(Locale.ROOT), metric);
                }
            }
            return map;
        } catch (Exception e) {
            log.warn("Could not load course_survey_satisfaction for semester '{}': {}", rawSemester, e.getMessage());
            return Collections.emptyMap();
        }
    }

    /**
     * Returns all precomputed satisfaction metrics keyed by "UPPER(course_code)|semester_code".
     */
    public Map<String, CourseSatisfactionMetric> getAllSatisfactionByCourseAndSemester() {
        try {
            String sql = "SELECT course_code, semester_code, semester_label, survey_count, response_count, " +
                    "rated_item_count, avg_likert_score, satisfaction_pct, is_locked, computed_at " +
                    "FROM dbo.course_survey_satisfaction WITH (NOLOCK) " +
                    "WHERE satisfaction_pct IS NOT NULL AND response_count > 0";
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql);
            Map<String, CourseSatisfactionMetric> map = new HashMap<>(rows.size() * 2);
            for (Map<String, Object> row : rows) {
                CourseSatisfactionMetric metric = toMetric(row);
                if (metric.courseCode != null && metric.semesterCode != null) {
                    map.put(metric.courseCode.toUpperCase(Locale.ROOT) + "|" + metric.semesterCode, metric);
                }
            }
            return map;
        } catch (Exception e) {
            log.warn("Could not load all course_survey_satisfaction rows: {}", e.getMessage());
            return Collections.emptyMap();
        }
    }

    /**
     * Detects the latest active 5-digit semester code present in course evaluation surveys (e.g. "20261").
     * All strictly earlier semesters are treated as past/closed terms and auto-locked.
     */
    public String detectLatestSurveySemesterCode() {
        try {
            String sql =
                    "SELECT MAX(LTRIM(RTRIM(SUBSTRING(course_semester_code, CHARINDEX('|', course_semester_code) + 1, 20)))) " +
                    "FROM dbo.surveys WITH (NOLOCK) " +
                    "WHERE title LIKE N'Biểu mẫu đánh giá hình thức mục tiêu học phần đề cương%' " +
                    "  AND course_semester_code IS NOT NULL " +
                    "  AND CHARINDEX('|', course_semester_code) > 1 " +
                    "  AND LTRIM(RTRIM(SUBSTRING(course_semester_code, CHARINDEX('|', course_semester_code) + 1, 20))) LIKE '[0-9][0-9][0-9][0-9][1-3]'";
            return jdbcTemplate.queryForObject(sql, String.class);
        } catch (Exception e) {
            log.warn("Could not detect latest survey semester code: {}", e.getMessage());
            return null;
        }
    }

    /**
     * Runs dbo.sp_refresh_course_survey_satisfaction incrementally (or with forceRecompute=true).
     * Automatically locks past semesters strictly before the latest active survey semester.
     */
    public Map<String, Object> refreshSatisfaction(String rawSemester, boolean forceRecompute) {
        String targetSemCode = (rawSemester != null && !rawSemester.trim().isEmpty() && !"ALL".equalsIgnoreCase(rawSemester.trim()))
                ? normalizeToSemesterCode(rawSemester)
                : null;
        String latestSemCode = detectLatestSurveySemesterCode();

        log.info("Refreshing course_survey_satisfaction (targetSemester={}, force={}, autoLockBefore={})...",
                targetSemCode != null ? targetSemCode : "ALL", forceRecompute, latestSemCode);

        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "EXEC dbo.sp_refresh_course_survey_satisfaction @target_semester_code = ?, @force_recompute = ?, @auto_lock_before_semester = ?",
                targetSemCode,
                forceRecompute ? 1 : 0,
                latestSemCode
        );

        Map<String, Object> summary = new LinkedHashMap<>();
        int dirtyPairs = 0;
        int updatedRows = 0;
        int newlyLockedRows = 0;
        if (!rows.isEmpty()) {
            Map<String, Object> r = rows.get(0);
            dirtyPairs = toInt(r.get("dirty_pairs"));
            updatedRows = toInt(r.get("updated_rows"));
            newlyLockedRows = toInt(r.get("newly_locked_rows"));
        }

        summary.put("targetSemester", targetSemCode != null ? targetSemCode : "ALL");
        summary.put("autoLockBeforeSemester", latestSemCode);
        summary.put("forceRecompute", forceRecompute);
        summary.put("dirtyPairs", dirtyPairs);
        summary.put("updatedRows", updatedRows);
        summary.put("newlyLockedRows", newlyLockedRows);

        log.info("Finished refreshing course_survey_satisfaction: dirtyPairs={}, updatedRows={}, newlyLockedRows={}",
                dirtyPairs, updatedRows, newlyLockedRows);
        return summary;
    }

    /**
     * Locks or unlocks all rows for a specific semester code.
     */
    public int setSemesterLocked(String rawSemester, boolean locked) {
        String semCode = normalizeToSemesterCode(rawSemester);
        if (semCode == null) return 0;
        return jdbcTemplate.update(
                "UPDATE dbo.course_survey_satisfaction SET is_locked = ? WHERE semester_code = ?",
                locked ? 1 : 0,
                semCode
        );
    }

    private CourseSatisfactionMetric toMetric(Map<String, Object> row) {
        String code = row.get("course_code") != null ? row.get("course_code").toString().trim() : null;
        String semCode = row.get("semester_code") != null ? row.get("semester_code").toString().trim() : null;
        String semLabel = row.get("semester_label") != null ? row.get("semester_label").toString().trim() : null;
        int surveyCount = toInt(row.get("survey_count"));
        int responseCount = toInt(row.get("response_count"));
        int ratedItemCount = toInt(row.get("rated_item_count"));
        Double avgLikert = toDoubleNullable(row.get("avg_likert_score"));
        Double satPct = toDoubleNullable(row.get("satisfaction_pct"));
        boolean locked = toBool(row.get("is_locked"));
        String computedAt = null;
        Object compObj = row.get("computed_at");
        if (compObj instanceof Timestamp) {
            computedAt = ((Timestamp) compObj).toLocalDateTime().toString();
        } else if (compObj != null) {
            computedAt = compObj.toString();
        }
        return new CourseSatisfactionMetric(
                code, semCode, semLabel, surveyCount, responseCount, ratedItemCount,
                avgLikert, satPct, locked, computedAt
        );
    }

    private static int toInt(Object obj) {
        if (obj == null) return 0;
        if (obj instanceof Number) return ((Number) obj).intValue();
        try {
            return Integer.parseInt(obj.toString().trim());
        } catch (Exception e) {
            return 0;
        }
    }

    private static Double toDoubleNullable(Object obj) {
        if (obj == null) return null;
        if (obj instanceof Number) return ((Number) obj).doubleValue();
        try {
            return Double.parseDouble(obj.toString().trim());
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean toBool(Object obj) {
        if (obj == null) return false;
        if (obj instanceof Boolean) return (Boolean) obj;
        if (obj instanceof Number) return ((Number) obj).intValue() != 0;
        return "1".equals(obj.toString().trim()) || "true".equalsIgnoreCase(obj.toString().trim());
    }
}
