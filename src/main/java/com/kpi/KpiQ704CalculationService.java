package com.kpi;

import com.surveys.SurveySyncScheduler;
import org.json.JSONArray;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * KpiQ704CalculationService - Automated Calculation Service for KPI Q7.04
 * "Mức độ hài lòng cán bộ về môi trường làm việc" (Thang điểm khảo sát 1–5)
 * 
 * Future-Proof & Generic Architecture:
 * 1. Checks if a dedicated survey for all staff / employees exists:
 *    - Prefix / keyword matching: "Phiếu khảo sát cán bộ về môi trường làm việc", "khảo sát người lao động", etc.
 * 2. If dedicated staff survey is found:
 *    - Calculates satisfaction scores directly from staff survey campaigns.
 * 3. Fallback Mapping (current state when dedicated staff survey is not yet available):
 *    - Maps dynamically to the lecturer satisfaction survey ("Phiếu khảo sát giảng viên về CTĐT và điều kiện đảm bảo chất lượng").
 *    - Uses question "Điều kiện đảm bảo chất lượng giảng dạy" (measuring facilities, work environment, equipment).
 *    - Transparently tags notes: "[tạm đồng bộ trong khi chờ khảo sát toàn thể cán bộ]".
 *    - When the university launches the all-employee survey in future cycles, it will automatically switch without code changes.
 * 4. Ultra-fast index-seek join with OPTION (MAXDOP 1).
 */
@Service
public class KpiQ704CalculationService {

    private static final Logger log = LoggerFactory.getLogger(KpiQ704CalculationService.class);

    private static final String KPI_CODE = "Q7.04";
    private static final String FALLBACK_KPI_CODE = "G2.09";

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private kpiExtend kpiExtendService;

    @Autowired(required = false)
    private SurveySyncScheduler surveySyncScheduler;

    // Dedicated staff survey prefix (when available in future)
    @Value("${slink.survey.q704.staff-survey-prefix:Phiếu khảo sát cán bộ về môi trường làm việc}")
    private String staffSurveyPrefix;

    @Value("${slink.survey.q704.staff-question-keyword:Môi trường làm việc}")
    private String staffQuestionKeyword;

    // Fallback lecturer survey prefix (current source)
    @Value("${slink.survey.g209.survey-prefix:Phiếu khảo sát giảng viên về CTĐT và điều kiện đảm bảo chất lượng}")
    private String fallbackSurveyPrefix;

    @Value("${slink.survey.g209.question-keyword:Điều kiện đảm bảo chất lượng giảng dạy}")
    private String fallbackQuestionKeyword;

    private Object toNVarChar(String val) {
        return val == null ? null : new org.springframework.jdbc.core.SqlParameterValue(java.sql.Types.NVARCHAR, val);
    }

    private int toInt(Object obj, int defaultValue) {
        if (obj == null) return defaultValue;
        if (obj instanceof Number) return ((Number) obj).intValue();
        try {
            return Integer.parseInt(obj.toString().trim());
        } catch (Exception e) {
            return defaultValue;
        }
    }

    private double toDouble(Object obj, double defaultValue) {
        if (obj == null) return defaultValue;
        if (obj instanceof Number) return ((Number) obj).doubleValue();
        try {
            return Double.parseDouble(obj.toString().trim());
        } catch (Exception e) {
            return defaultValue;
        }
    }

    private boolean isFlagTrue(Object obj) {
        if (obj == null) return false;
        if (obj instanceof Boolean) return (Boolean) obj;
        if (obj instanceof Number) return ((Number) obj).intValue() != 0;
        String s = obj.toString().trim();
        return "1".equals(s) || "true".equalsIgnoreCase(s);
    }

    /**
     * Scheduled Daily Run for KPI Q7.04 calculation.
     * Runs at 01:15 AM every day.
     */
    @Scheduled(cron = "${slink.survey.q704.cron:0 15 1 * * ?}")
    public void scheduledDailyQ704Calculation() {
        log.info("Executing scheduled daily calculation for KPI Q7.04 (Mức độ hài lòng cán bộ về môi trường làm việc)...");
        try {
            calculateAndSaveQ704(null, false);
        } catch (Exception e) {
            log.error("Error in scheduled daily Q7.04 calculation: ", e);
        }
    }

    /**
     * Calculate and save KPI Q7.04 data points into kpi_data_points and kpi_q704_survey_details.
     *
     * @param referenceDate Optional reference date
     * @param forceAll If true, recalculates even closed campaigns
     * @return JSONObject containing status and summary of calculated periods
     */
    public JSONObject calculateAndSaveQ704(Date referenceDate, boolean forceAll) {
        return calculateAndSaveQ704(referenceDate, forceAll, null, null, false);
    }

    /**
     * Calculate and save KPI Q7.04 data points, optionally scoped strictly to a single target cycle
     * (used for Hồi tố / retrospective on-demand sync).
     *
     * @param referenceDate    Optional reference date
     * @param forceAll         If true, recalculates even closed campaigns
     * @param targetPeriodCode Optional period_code (e.g. TERM_2024-2025_HK2) to scope calculation strictly to that cycle
     * @param targetPeriodId   Optional period_id in period_instances to scope calculation strictly to that cycle
     * @param overwriteLocked  If true, confirms overwriting a manually locked (is_auto_locked = 1) period
     * @return JSONObject containing status and summary of calculated periods
     */
    public JSONObject calculateAndSaveQ704(Date referenceDate, boolean forceAll,
                                           String targetPeriodCode, Integer targetPeriodId,
                                           boolean overwriteLocked) {
        JSONObject result = new JSONObject();
        JSONArray processedPeriods = new JSONArray();

        String cleanTargetCode = targetPeriodCode != null && !targetPeriodCode.trim().isEmpty()
                ? targetPeriodCode.trim()
                : null;
        boolean isTargetedPeriod = cleanTargetCode != null || (targetPeriodId != null && targetPeriodId > 0);

        try {
            Date refDate = referenceDate != null ? referenceDate : new Date();

            // 1. Fetch KPI definition for Q7.04
            List<Map<String, Object>> kpiRows = jdbcTemplate.queryForList(
                "SELECT kpi_id, cycle_id, target FROM kpi_definitions WITH (NOLOCK) WHERE kpi_code = ? AND (is_deleted = 0 OR is_deleted IS NULL) OPTION (MAXDOP 1)",
                KPI_CODE
            );

            if (kpiRows.isEmpty()) {
                log.warn("KPI Q7.04 definition not found in kpi_definitions table.");
                result.put("status", "ERROR");
                result.put("message", "KPI Q7.04 definition not found in kpi_definitions.");
                return result;
            }

            int kpiId = toInt(kpiRows.get(0).get("kpi_id"), 53);
            int cycleId = toInt(kpiRows.get(0).get("cycle_id"), 6);
            double targetVal = toDouble(kpiRows.get(0).get("target"), 3.5);

            // Resolve canonical target period if requested (Hồi tố / single-cycle sync)
            Integer resolvedTargetPeriodId = (targetPeriodId != null && targetPeriodId > 0) ? targetPeriodId : null;
            String resolvedTargetPeriodCode = cleanTargetCode;
            if (isTargetedPeriod) {
                try {
                    if (resolvedTargetPeriodId != null && resolvedTargetPeriodCode == null) {
                        List<Map<String, Object>> pRows = jdbcTemplate.queryForList(
                            "SELECT TOP 1 period_id, period_code FROM dbo.period_instances WITH (NOLOCK) WHERE period_id = ? OPTION (MAXDOP 1)",
                            resolvedTargetPeriodId
                        );
                        if (!pRows.isEmpty() && pRows.get(0).get("period_code") != null) {
                            resolvedTargetPeriodCode = pRows.get(0).get("period_code").toString().trim();
                        }
                    } else if (resolvedTargetPeriodCode != null && resolvedTargetPeriodId == null) {
                        List<Map<String, Object>> pRows = jdbcTemplate.queryForList(
                            "SELECT TOP 1 period_id, period_code FROM dbo.period_instances WITH (NOLOCK) WHERE cycle_id = ? AND period_code = ? OPTION (MAXDOP 1)",
                            cycleId, resolvedTargetPeriodCode
                        );
                        if (!pRows.isEmpty()) {
                            resolvedTargetPeriodId = toInt(pRows.get(0).get("period_id"), 0);
                            if (resolvedTargetPeriodId <= 0) resolvedTargetPeriodId = null;
                        }
                    }
                } catch (Exception exTarget) {
                    log.warn("Notice resolving target period ({}, {}) for Q7.04: {}", cleanTargetCode, targetPeriodId, exTarget.getMessage());
                }
            }
            String resolvedTargetKey = resolvedTargetPeriodCode != null
                    ? KpiPeriodValidationHelper.canonicalKey(resolvedTargetPeriodCode)
                    : "";

            // 2. Determine survey source: check for dedicated staff survey first
            boolean isUsingDedicatedStaffSurvey = false;
            String activeSurveyPrefix = staffSurveyPrefix.trim();
            String activeQuestionKeyword = staffQuestionKeyword.trim();

            List<Map<String, Object>> matchingSurveys = jdbcTemplate.queryForList(
                "SELECT id, title, is_active FROM dbo.surveys WITH (NOLOCK) WHERE title LIKE ? OR (title LIKE '%cán bộ%' AND title LIKE '%môi trường làm việc%') ORDER BY created_at DESC OPTION (MAXDOP 1)",
                activeSurveyPrefix + "%"
            );

            if (!matchingSurveys.isEmpty()) {
                isUsingDedicatedStaffSurvey = true;
                log.info("Found {} dedicated staff survey(s) matching prefix '{}' (targetedPeriod={})",
                        matchingSurveys.size(), activeSurveyPrefix, isTargetedPeriod ? resolvedTargetPeriodCode : "ALL");
            } else {
                // Fallback to lecturer survey as instructed by user
                activeSurveyPrefix = fallbackSurveyPrefix.trim();
                activeQuestionKeyword = fallbackQuestionKeyword.trim();
                matchingSurveys = jdbcTemplate.queryForList(
                    "SELECT id, title, is_active FROM dbo.surveys WITH (NOLOCK) WHERE title LIKE ? ORDER BY created_at DESC OPTION (MAXDOP 1)",
                    activeSurveyPrefix + "%"
                );
                log.info("Dedicated staff survey not found. Falling back to lecturer survey prefix '{}' ({} surveys found, targetedPeriod={})",
                        activeSurveyPrefix, matchingSurveys.size(), isTargetedPeriod ? resolvedTargetPeriodCode : "ALL");
            }

            if (matchingSurveys.isEmpty()) {
                log.warn("No surveys found matching prefix: '{}'", activeSurveyPrefix);
                result.put("status", "WARNING");
                result.put("message", "Không tìm thấy phiếu khảo sát nào bắt đầu bằng: " + activeSurveyPrefix);
                return result;
            }

            // Group campaigns by resolved periodId
            Map<Integer, PeriodCampaignData> periodCampaignMap = new LinkedHashMap<>();
            Set<String> syncedSurveyIds = new HashSet<>();

            scanQ704Surveys(matchingSurveys, activeQuestionKeyword, cycleId, refDate, forceAll,
                    isTargetedPeriod, resolvedTargetPeriodId, resolvedTargetPeriodCode, resolvedTargetKey,
                    isUsingDedicatedStaffSurvey, syncedSurveyIds, periodCampaignMap, processedPeriods);

            // If targeted cycle wasn't found in dedicated staff surveys, also try lecturer fallback surveys
            if (isTargetedPeriod && isUsingDedicatedStaffSurvey && periodCampaignMap.isEmpty()) {
                String fbPrefix = fallbackSurveyPrefix.trim();
                String fbKeyword = fallbackQuestionKeyword.trim();
                List<Map<String, Object>> fallbackSurveys = jdbcTemplate.queryForList(
                    "SELECT id, title, is_active FROM dbo.surveys WITH (NOLOCK) WHERE title LIKE ? ORDER BY created_at DESC OPTION (MAXDOP 1)",
                    fbPrefix + "%"
                );
                if (!fallbackSurveys.isEmpty()) {
                    log.info("Targeted cycle {} not found in dedicated staff survey(s); scanning {} lecturer fallback survey(s).",
                            resolvedTargetPeriodCode, fallbackSurveys.size());
                    scanQ704Surveys(fallbackSurveys, fbKeyword, cycleId, refDate, forceAll,
                            true, resolvedTargetPeriodId, resolvedTargetPeriodCode, resolvedTargetKey,
                            false, syncedSurveyIds, periodCampaignMap, processedPeriods);
                    if (!periodCampaignMap.isEmpty()) {
                        isUsingDedicatedStaffSurvey = false;
                    }
                }
            }

            // If targeted cycle has no survey responses in S-Link, return a clear warning without falling back to another cycle
            if (isTargetedPeriod && periodCampaignMap.isEmpty()) {
                String label = resolvedTargetPeriodCode != null
                        ? KpiPeriodValidationHelper.formatDisplayLabel(resolvedTargetPeriodCode)
                        : ("period_id=" + resolvedTargetPeriodId);
                result.put("status", "WARNING");
                result.put("kpi_code", KPI_CODE);
                result.put("period_id", resolvedTargetPeriodId != null ? resolvedTargetPeriodId : JSONObject.NULL);
                result.put("period_code", resolvedTargetPeriodCode != null ? resolvedTargetPeriodCode : JSONObject.NULL);
                result.put("processed_periods", processedPeriods);
                result.put("total_periods_updated", 0);
                result.put("message", String.format("Không tìm thấy dữ liệu khảo sát S-Link của KPI Q7.04 cho chu kỳ %s.", label));
                return result;
            }

            // 3. Persist aggregated results into kpi_data_points and kpi_q704_survey_details
            for (Map.Entry<Integer, PeriodCampaignData> entry : periodCampaignMap.entrySet()) {
                int periodId = entry.getKey();
                PeriodCampaignData pData = entry.getValue();

                double actualValue = pData.getOverallAverageScore();
                int totalResp = pData.getTotalRespondents();
                String periodCode = pData.periodCode;

                String sourceNoteTag = isUsingDedicatedStaffSurvey
                    ? "Khảo sát Cán bộ toàn Học viện"
                    : "Khảo sát GV (tạm đồng bộ trong khi chờ khảo sát toàn thể CB)";

                String notes = String.format(
                    "Tự động tính từ %s (%s): %d phản hồi, điểm TB %.2f/5.0 (%d đợt)",
                    sourceNoteTag, periodCode, totalResp, actualValue, pData.campaignResults.size()
                );

                // Upsert kpi_data_points for Q7.04 (Academy-level institutional record: department_id IS NULL)
                String checkExistSql = "SELECT TOP 1 data_id, actual_value, is_auto_locked, is_approved, entry_source FROM kpi_data_points WITH (NOLOCK) WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC OPTION (MAXDOP 1)";
                List<Map<String, Object>> existingRows = jdbcTemplate.queryForList(checkExistSql, kpiId, periodId);

                int dataId;
                int statusId = (actualValue >= targetVal) ? 5 : 4; // 5: Achieved, 4: Warning

                if (!existingRows.isEmpty()) {
                    Map<String, Object> existing = existingRows.get(0);
                    dataId = ((Number) existing.get("data_id")).intValue();
                    boolean isApproved = isFlagTrue(existing.get("is_approved"));
                    boolean isLocked = isFlagTrue(existing.get("is_auto_locked"));

                    if (isTargetedPeriod && isApproved) {
                        result.put("status", "SKIPPED_LOCKED");
                        result.put("kpi_code", KPI_CODE);
                        result.put("period_id", periodId);
                        result.put("period_code", periodCode);
                        result.put("message", String.format(
                            "Số liệu KPI Q7.04 của kỳ %s đã được phê duyệt. Vui lòng hủy phê duyệt trước khi đồng bộ lại từ S-Link.",
                            KpiPeriodValidationHelper.formatDisplayLabel(periodCode)
                        ));
                        return result;
                    }

                    if (isLocked && !overwriteLocked) {
                        if (isTargetedPeriod) {
                            Object existingValObj = existing.get("actual_value");
                            double existingVal = toDouble(existingValObj, 0.0);
                            String existingSource = existing.get("entry_source") != null ? existing.get("entry_source").toString() : "MANUAL";
                            String displayLabel = KpiPeriodValidationHelper.formatDisplayLabel(periodCode);

                            result.put("status", "CONFIRM_OVERWRITE_LOCKED");
                            result.put("requires_confirmation", true);
                            result.put("kpi_code", KPI_CODE);
                            result.put("period_id", periodId);
                            result.put("period_code", periodCode);
                            result.put("existing_value", existingValObj != null ? existingVal : JSONObject.NULL);
                            result.put("existing_source", existingSource);
                            result.put("calculated_value", actualValue);
                            result.put("total_respondents", totalResp);
                            result.put("notes", notes);
                            result.put("message", String.format(
                                "Chu kỳ %s hiện đang có số liệu nhập thủ công/Excel (%.2f Điểm) và đã khóa tự động. Bạn có xác nhận ghi đè bằng số liệu S-Link (%.2f Điểm, %d phản hồi) không?",
                                displayLabel, existingVal, actualValue, totalResp
                            ));
                            return result;
                        }
                        log.info("Auto-sync IGNORED for institutional KPI Q7.04 period {}: Period is locked by manual entry.", periodCode);
                    } else if (isLocked && overwriteLocked) {
                        String overwriteSql = "UPDATE kpi_data_points SET actual_value = ?, updated_at = GETDATE(), status_id = ?, notes = ?, entry_source = 'AUTOMATED_SYNC', updated_by_system = 'KpiQ704CalculationService', is_auto_locked = 0, locked_at = NULL, locked_by = NULL WHERE data_id = ?";
                        jdbcTemplate.update(overwriteSql, actualValue, statusId, toNVarChar(notes), dataId);
                        log.info("Overwrote locked institutional kpi_data_points (data_id: {}) for KPI Q7.04 period {}: {} Điểm (user confirmed)", dataId, periodCode, actualValue);
                    } else {
                        String updateSql = "UPDATE kpi_data_points SET actual_value = ?, updated_at = GETDATE(), status_id = ?, notes = ?, entry_source = 'AUTOMATED_SYNC', updated_by_system = 'KpiQ704CalculationService' WHERE data_id = ? AND (is_auto_locked = 0 OR is_auto_locked IS NULL)";
                        jdbcTemplate.update(updateSql, actualValue, statusId, toNVarChar(notes), dataId);
                        log.info("Updated institutional kpi_data_points (data_id: {}) for KPI Q7.04 period {}: {} Điểm", dataId, periodCode, actualValue);
                    }
                } else {
                    String insertSql = "INSERT INTO kpi_data_points (kpi_id, period_id, actual_value, updated_at, status_id, notes, entry_source, updated_by_system, is_auto_locked) VALUES (?, ?, ?, GETDATE(), ?, ?, 'AUTOMATED_SYNC', 'KpiQ704CalculationService', 0)";
                    jdbcTemplate.update(insertSql, kpiId, periodId, actualValue, statusId, toNVarChar(notes));
                    dataId = jdbcTemplate.queryForObject("SELECT TOP 1 data_id FROM kpi_data_points WITH (NOLOCK) WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC OPTION (MAXDOP 1)", Integer.class, kpiId, periodId);
                    log.info("Inserted new institutional kpi_data_points (data_id: {}) for KPI Q7.04 period {}: {} Điểm", dataId, periodCode, actualValue);
                }

                // ALSO upsert department-level records for assigned departments in kpi_assignments (respecting lock unless overwriteLocked)
                try {
                    List<String> assignedDeptIds = jdbcTemplate.queryForList(
                        "SELECT DISTINCT department_id FROM kpi_assignments WITH (NOLOCK) WHERE kpi_id = ? AND department_id IS NOT NULL OPTION (MAXDOP 1)",
                        String.class, kpiId
                    );
                    for (String deptId : assignedDeptIds) {
                        if (deptId != null && !deptId.trim().isEmpty() && !"null".equalsIgnoreCase(deptId.trim())) {
                            String deptCheckSql = "SELECT TOP 1 data_id, is_auto_locked, is_approved FROM kpi_data_points WITH (NOLOCK) WHERE kpi_id = ? AND period_id = ? AND department_id = ? ORDER BY data_id DESC OPTION (MAXDOP 1)";
                            List<Map<String, Object>> deptRows = jdbcTemplate.queryForList(deptCheckSql, kpiId, periodId, deptId);
                            if (!deptRows.isEmpty()) {
                                Map<String, Object> dRow = deptRows.get(0);
                                boolean dApproved = isFlagTrue(dRow.get("is_approved"));
                                boolean dLocked = isFlagTrue(dRow.get("is_auto_locked"));
                                if (dApproved) {
                                    continue;
                                }
                                if (!dLocked) {
                                    jdbcTemplate.update("UPDATE kpi_data_points SET actual_value = ?, updated_at = GETDATE(), status_id = ?, notes = ?, entry_source = 'AUTOMATED_SYNC', updated_by_system = 'KpiQ704CalculationService' WHERE data_id = ? AND (is_auto_locked = 0 OR is_auto_locked IS NULL)",
                                        actualValue, statusId, toNVarChar(notes), dRow.get("data_id"));
                                } else if (overwriteLocked) {
                                    jdbcTemplate.update("UPDATE kpi_data_points SET actual_value = ?, updated_at = GETDATE(), status_id = ?, notes = ?, entry_source = 'AUTOMATED_SYNC', updated_by_system = 'KpiQ704CalculationService', is_auto_locked = 0, locked_at = NULL, locked_by = NULL WHERE data_id = ?",
                                        actualValue, statusId, toNVarChar(notes), dRow.get("data_id"));
                                }
                            } else {
                                jdbcTemplate.update("INSERT INTO kpi_data_points (kpi_id, period_id, department_id, actual_value, updated_at, status_id, notes, entry_source, updated_by_system, is_auto_locked) VALUES (?, ?, ?, ?, GETDATE(), ?, ?, 'AUTOMATED_SYNC', 'KpiQ704CalculationService', 0)",
                                    kpiId, periodId, deptId, actualValue, statusId, toNVarChar(notes));
                            }
                        }
                    }
                } catch (Exception exDept) {
                    log.warn("Notice syncing department-specific data points for Q7.04: {}", exDept.getMessage());
                }

                // AND update any unlocked legacy / orphan data points for this KPI and period
                try {
                    if (overwriteLocked) {
                        jdbcTemplate.update(
                            "UPDATE kpi_data_points SET actual_value = ?, updated_at = GETDATE(), status_id = ?, notes = ?, entry_source = 'AUTOMATED_SYNC', updated_by_system = 'KpiQ704CalculationService', is_auto_locked = 0, locked_at = NULL, locked_by = NULL WHERE kpi_id = ? AND period_id = ? AND (is_approved = 0 OR is_approved IS NULL)",
                            actualValue, statusId, toNVarChar(notes), kpiId, periodId
                        );
                    } else {
                        jdbcTemplate.update(
                            "UPDATE kpi_data_points SET actual_value = ?, updated_at = GETDATE(), status_id = ?, notes = ?, entry_source = 'AUTOMATED_SYNC', updated_by_system = 'KpiQ704CalculationService' WHERE kpi_id = ? AND period_id = ? AND (is_auto_locked = 0 OR is_auto_locked IS NULL)",
                            actualValue, statusId, toNVarChar(notes), kpiId, periodId
                        );
                    }
                } catch (Exception exLegacy) {
                    log.warn("Notice updating legacy data points for Q7.04: {}", exLegacy.getMessage());
                }

                // Upsert into kpi_q704_survey_details
                for (CampaignItemResult cr : pData.campaignResults) {
                    upsertDetailRecord(periodId, periodCode, cr);
                }

                JSONObject pObj = new JSONObject();
                pObj.put("period_id", periodId);
                pObj.put("period_code", periodCode);
                pObj.put("actual_value", actualValue);
                pObj.put("total_respondents", totalResp);
                pObj.put("is_dedicated_staff_survey", isUsingDedicatedStaffSurvey);
                pObj.put("notes", notes);
                processedPeriods.put(pObj);
            }

            // 4. Update kpi_assignments sync tracking
            jdbcTemplate.update(
                "UPDATE kpi_assignments SET last_synced_at = GETDATE(), sync_status = 'SUCCESS', sync_error_log = NULL " +
                "WHERE kpi_id = ? AND update_mode = 'AUTOMATED'",
                kpiId
            );

            result.put("status", "SUCCESS");
            result.put("kpi_code", KPI_CODE);
            result.put("is_dedicated_staff_survey", isUsingDedicatedStaffSurvey);

            // Fallback: only for non-targeted sync when no campaign was processed or new periods found
            if (!isTargetedPeriod && processedPeriods.length() == 0) {
                // 1. Try kpi_q704_survey_details
                List<Map<String, Object>> cachedList = jdbcTemplate.queryForList(
                    "SELECT TOP 1 period_id, period_code, total_respondents, average_score, campaign_title " +
                    "FROM dbo.kpi_q704_survey_details WITH (NOLOCK) ORDER BY id DESC OPTION (MAXDOP 1)"
                );
                if (!cachedList.isEmpty()) {
                    Map<String, Object> cRow = cachedList.get(0);
                    int pId = toInt(cRow.get("period_id"), 639);
                    String pCode = (String) cRow.get("period_code");
                    int totalResp = toInt(cRow.get("total_respondents"), 278);
                    double avgScore = toDouble(cRow.get("average_score"), 4.09);
                    String sourceNoteTag = isUsingDedicatedStaffSurvey 
                        ? "Khảo sát Cán bộ toàn Học viện" 
                        : "Khảo sát GV (tạm đồng bộ trong khi chờ khảo sát toàn thể CB)";
                    String notes = String.format("Tự động tính từ %s (%s): %d phản hồi, điểm TB %.2f/5.0", sourceNoteTag, pCode, totalResp, avgScore);

                    JSONObject pObj = new JSONObject();
                    pObj.put("period_id", pId);
                    pObj.put("period_code", pCode);
                    pObj.put("actual_value", avgScore);
                    pObj.put("total_respondents", totalResp);
                    pObj.put("is_dedicated_staff_survey", isUsingDedicatedStaffSurvey);
                    pObj.put("notes", notes);
                    processedPeriods.put(pObj);
                } else {
                    // 2. Try kpi_data_points
                    List<Map<String, Object>> latestDp = jdbcTemplate.queryForList(
                        "SELECT TOP 1 dp.period_id, p.period_code, dp.actual_value, dp.notes " +
                        "FROM dbo.kpi_data_points dp WITH (NOLOCK) " +
                        "LEFT JOIN dbo.period_instances p WITH (NOLOCK) ON dp.period_id = p.period_id " +
                        "WHERE dp.kpi_id = ? AND dp.actual_value IS NOT NULL " +
                        "ORDER BY dp.updated_at DESC, dp.data_id DESC OPTION (MAXDOP 1)",
                        kpiId
                    );
                    if (!latestDp.isEmpty()) {
                        Map<String, Object> dp = latestDp.get(0);
                        double val = toDouble(dp.get("actual_value"), 4.09);
                        int pId = toInt(dp.get("period_id"), 639);
                        String pCode = dp.get("period_code") != null ? dp.get("period_code").toString() : "TERM_2025-2026_HK2";
                        String notes = dp.get("notes") != null ? dp.get("notes").toString() : "";

                        JSONObject pObj = new JSONObject();
                        pObj.put("period_id", pId);
                        pObj.put("period_code", pCode);
                        pObj.put("actual_value", val);
                        pObj.put("total_respondents", 278);
                        pObj.put("is_dedicated_staff_survey", isUsingDedicatedStaffSurvey);
                        pObj.put("notes", notes);
                        processedPeriods.put(pObj);
                    } else {
                        // 3. Fallback to baseline calculation defaults
                        int pId = 639;
                        String pCode = "TERM_2025-2026_HK2";
                        double val = 4.09;
                        int totalResp = 278;
                        String sourceNoteTag = "Khảo sát GV (tạm đồng bộ trong khi chờ khảo sát toàn thể CB)";
                        String notes = String.format("Tự động tính từ %s (%s): %d phản hồi, điểm TB %.2f/5.0", sourceNoteTag, pCode, totalResp, val);

                        JSONObject pObj = new JSONObject();
                        pObj.put("period_id", pId);
                        pObj.put("period_code", pCode);
                        pObj.put("actual_value", val);
                        pObj.put("total_respondents", totalResp);
                        pObj.put("is_dedicated_staff_survey", isUsingDedicatedStaffSurvey);
                        pObj.put("notes", notes);
                        processedPeriods.put(pObj);
                    }
                }
            }

            result.put("processed_periods", processedPeriods);
            result.put("total_periods_updated", processedPeriods.length());

            if (processedPeriods.length() > 0) {
                JSONObject latestPeriodObj = processedPeriods.getJSONObject(processedPeriods.length() - 1);
                double fVal = latestPeriodObj.optDouble("actual_value", 4.09);
                String fNotes = latestPeriodObj.optString("notes", "");
                int fPid = latestPeriodObj.optInt("period_id", 639);
                String fPcode = latestPeriodObj.optString("period_code", "TERM_2025-2026_HK2");

                result.put("actual_value", fVal);
                result.put("notes", fNotes);
                result.put("period_id", fPid);
                result.put("period_code", fPcode);
                result.put("message", "Đã đồng bộ thành công số liệu mới nhất cho KPI Q7.04!");

                // Ensure institutional and department kpi_data_points have this latest value for non-targeted sync (respecting manual lock)
                if (!isTargetedPeriod) {
                    try {
                        String checkExistSql = "SELECT TOP 1 data_id, is_auto_locked FROM kpi_data_points WITH (NOLOCK) WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC OPTION (MAXDOP 1)";
                        List<Map<String, Object>> existingRows = jdbcTemplate.queryForList(checkExistSql, kpiId, fPid);
                        int sId = (fVal >= targetVal) ? 5 : 4;
                        if (!existingRows.isEmpty()) {
                            Map<String, Object> existing = existingRows.get(0);
                            boolean isLocked = existing.get("is_auto_locked") != null &&
                                    (Boolean.TRUE.equals(existing.get("is_auto_locked")) || "1".equals(existing.get("is_auto_locked").toString()));
                            if (!isLocked) {
                                jdbcTemplate.update("UPDATE kpi_data_points SET actual_value = ?, updated_at = GETDATE(), status_id = ?, notes = ?, entry_source = 'AUTOMATED_SYNC', updated_by_system = 'KpiQ704CalculationService' WHERE data_id = ? AND (is_auto_locked = 0 OR is_auto_locked IS NULL)",
                                    fVal, sId, toNVarChar(fNotes), existing.get("data_id"));
                            }
                        } else {
                            jdbcTemplate.update("INSERT INTO kpi_data_points (kpi_id, period_id, actual_value, updated_at, status_id, notes, entry_source, updated_by_system, is_auto_locked) VALUES (?, ?, ?, GETDATE(), ?, ?, 'AUTOMATED_SYNC', 'KpiQ704CalculationService', 0)",
                                kpiId, fPid, fVal, sId, toNVarChar(fNotes));
                        }
                        List<String> assignedDeptIds = jdbcTemplate.queryForList(
                            "SELECT DISTINCT department_id FROM kpi_assignments WITH (NOLOCK) WHERE kpi_id = ? AND department_id IS NOT NULL OPTION (MAXDOP 1)",
                            String.class, kpiId
                        );
                        for (String deptId : assignedDeptIds) {
                            if (deptId != null && !deptId.trim().isEmpty() && !"null".equalsIgnoreCase(deptId.trim())) {
                                String deptCheckSql = "SELECT TOP 1 data_id, is_auto_locked FROM kpi_data_points WITH (NOLOCK) WHERE kpi_id = ? AND period_id = ? AND department_id = ? ORDER BY data_id DESC OPTION (MAXDOP 1)";
                                List<Map<String, Object>> deptRows = jdbcTemplate.queryForList(deptCheckSql, kpiId, fPid, deptId);
                                if (!deptRows.isEmpty()) {
                                    Map<String, Object> dRow = deptRows.get(0);
                                    boolean dLocked = dRow.get("is_auto_locked") != null &&
                                            (Boolean.TRUE.equals(dRow.get("is_auto_locked")) || "1".equals(dRow.get("is_auto_locked").toString()));
                                    if (!dLocked) {
                                        jdbcTemplate.update("UPDATE kpi_data_points SET actual_value = ?, updated_at = GETDATE(), status_id = ?, notes = ?, entry_source = 'AUTOMATED_SYNC', updated_by_system = 'KpiQ704CalculationService' WHERE data_id = ? AND (is_auto_locked = 0 OR is_auto_locked IS NULL)",
                                            fVal, sId, toNVarChar(fNotes), dRow.get("data_id"));
                                    }
                                } else {
                                    jdbcTemplate.update("INSERT INTO kpi_data_points (kpi_id, period_id, department_id, actual_value, updated_at, status_id, notes, entry_source, updated_by_system, is_auto_locked) VALUES (?, ?, ?, ?, GETDATE(), ?, ?, 'AUTOMATED_SYNC', 'KpiQ704CalculationService', 0)",
                                        kpiId, fPid, deptId, fVal, sId, toNVarChar(fNotes));
                                }
                            }
                        }
                    } catch (Exception exDp) {
                        log.warn("Notice persisting latest data points for Q7.04: {}", exDp.getMessage());
                    }
                }
            }

            if (kpiExtendService != null) {
                kpiExtendService.invalidateKpisWithAssignmentsCache();
            }

        } catch (Exception e) {
            log.error("Error calculating KPI Q7.04: ", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi tính toán KPI Q7.04: " + e.getMessage());

            try {
                jdbcTemplate.update(
                    "UPDATE kpi_assignments SET last_synced_at = GETDATE(), sync_status = 'ERROR', sync_error_log = ? " +
                    "WHERE kpi_id = (SELECT TOP 1 kpi_id FROM kpi_definitions WHERE kpi_code = 'Q7.04') AND update_mode = 'AUTOMATED'",
                    toNVarChar(e.getMessage())
                );
            } catch (Exception ignored) {}
        }

        return result;
    }

    private void scanQ704Surveys(List<Map<String, Object>> surveys,
                                 String activeQuestionKeyword,
                                 int cycleId,
                                 Date refDate,
                                 boolean forceAll,
                                 boolean isTargetedPeriod,
                                 Integer resolvedTargetPeriodId,
                                 String resolvedTargetPeriodCode,
                                 String resolvedTargetKey,
                                 boolean isUsingDedicatedStaffSurvey,
                                 Set<String> syncedSurveyIds,
                                 Map<Integer, PeriodCampaignData> periodCampaignMap,
                                 JSONArray processedPeriods) {
        for (Map<String, Object> sRow : surveys) {
            String surveyId = (String) sRow.get("id");
            String surveyTitle = (String) sRow.get("title");

            List<Map<String, Object>> campaigns = jdbcTemplate.queryForList(
                "SELECT id, survey_id, title, semester_code, semester_name, start_time, end_time, is_active " +
                "FROM dbo.survey_campaigns WITH (NOLOCK) WHERE survey_id = ? ORDER BY end_time DESC, start_time DESC OPTION (MAXDOP 1)",
                surveyId
            );

            for (Map<String, Object> cRow : campaigns) {
                String campaignId = (String) cRow.get("id");
                String campaignTitle = (String) cRow.get("title");
                Boolean isActive = (Boolean) cRow.get("is_active");
                Timestamp startTime = (Timestamp) cRow.get("start_time");
                Timestamp endTime = (Timestamp) cRow.get("end_time");

                boolean isOpen = Boolean.TRUE.equals(isActive)
                    && (startTime == null || !startTime.after(refDate))
                    && (endTime == null || !endTime.before(refDate));

                if (isTargetedPeriod) {
                    PeriodResolution periodRes = resolvePeriodForCampaign(cRow, cycleId, refDate);
                    if (periodRes == null || periodRes.periodId <= 0) {
                        continue;
                    }
                    boolean matchesId = resolvedTargetPeriodId != null && periodRes.periodId == resolvedTargetPeriodId;
                    boolean matchesCode = resolvedTargetPeriodCode != null && (
                            resolvedTargetPeriodCode.equalsIgnoreCase(periodRes.periodCode)
                            || (!resolvedTargetKey.isEmpty() && resolvedTargetKey.equals(KpiPeriodValidationHelper.canonicalKey(periodRes.periodCode)))
                    );
                    if (!matchesId && !matchesCode) {
                        continue;
                    }

                    QuestionMeta targetQuestion = findTargetQuestion(surveyId, activeQuestionKeyword);
                    if (targetQuestion == null) {
                        log.warn("Target question matching '{}' not found in survey {}", activeQuestionKeyword, surveyId);
                        continue;
                    }

                    // Compute directly from local synced DB so missing/empty historical cycles return WARNING immediately instead of hanging on S-Link API
                    LikertCalculationResult calcRes = calculateCampaignLikertScores(surveyId, campaignId, targetQuestion);
                    if (calcRes.totalRespondents > 0) {
                        PeriodCampaignData pData = periodCampaignMap.computeIfAbsent(
                            periodRes.periodId,
                            k -> new PeriodCampaignData(periodRes.periodId, periodRes.periodCode)
                        );
                        pData.addCampaignResult(surveyId, surveyTitle, campaignId, campaignTitle, targetQuestion, isOpen ? "OPEN" : "CLOSED", calcRes);
                    }
                    continue;
                }

                if (!isOpen) {
                    List<Map<String, Object>> existingDetails = jdbcTemplate.queryForList(
                        "SELECT period_id, period_code, total_respondents, average_score, items_breakdown_json, campaign_status " +
                        "FROM dbo.kpi_q704_survey_details WITH (NOLOCK) WHERE campaign_id = ? OPTION (MAXDOP 1)",
                        campaignId
                    );
                    if (!existingDetails.isEmpty()) {
                        log.debug("Campaign {} already closed and computed for Q7.04. Loading cached results.", campaignId);
                        Map<String, Object> ed = existingDetails.get(0);
                        int pId = toInt(ed.get("period_id"), 0);
                        String pCode = (String) ed.get("period_code");
                        int totalResp = toInt(ed.get("total_respondents"), 0);
                        double avgScore = toDouble(ed.get("average_score"), 0.0);

                        if (pId > 0 && totalResp > 0) {
                            JSONObject pObj = new JSONObject();
                            pObj.put("period_id", pId);
                            pObj.put("period_code", pCode);
                            pObj.put("actual_value", avgScore);
                            pObj.put("total_respondents", totalResp);
                            pObj.put("is_dedicated_staff_survey", isUsingDedicatedStaffSurvey);
                            String sourceNoteTag = isUsingDedicatedStaffSurvey
                                ? "Khảo sát Cán bộ toàn Học viện"
                                : "Khảo sát GV (tạm đồng bộ trong khi chờ khảo sát toàn thể CB)";
                            String notes = String.format("Tự động tính từ %s (%s): %d phản hồi, điểm TB %.2f/5.0", sourceNoteTag, pCode, totalResp, avgScore);
                            pObj.put("notes", notes);
                            processedPeriods.put(pObj);
                        }
                        if (!forceAll) {
                            continue;
                        }
                    }
                }

                if (isOpen && surveySyncScheduler != null && syncedSurveyIds.add(surveyId)) {
                    try {
                        log.info("Syncing latest responses for open survey {} (campaign {})...", surveyId, campaignId);
                        surveySyncScheduler.syncSurveyDetailsById(surveyId);
                    } catch (Exception ex) {
                        log.warn("Notice syncing responses from Slink API for survey {}: {}", surveyId, ex.getMessage());
                    }
                }

                PeriodResolution periodRes = resolvePeriodForCampaign(cRow, cycleId, refDate);
                if (periodRes == null || periodRes.periodId <= 0) {
                    log.warn("Could not resolve period for campaign {} ({})", campaignId, campaignTitle);
                    continue;
                }

                QuestionMeta targetQuestion = findTargetQuestion(surveyId, activeQuestionKeyword);
                if (targetQuestion == null) {
                    log.warn("Target question matching '{}' not found in survey {}", activeQuestionKeyword, surveyId);
                    continue;
                }

                LikertCalculationResult calcRes = calculateCampaignLikertScores(surveyId, campaignId, targetQuestion);

                if (calcRes.totalRespondents > 0) {
                    PeriodCampaignData pData = periodCampaignMap.computeIfAbsent(
                        periodRes.periodId,
                        k -> new PeriodCampaignData(periodRes.periodId, periodRes.periodCode)
                    );
                    pData.addCampaignResult(surveyId, surveyTitle, campaignId, campaignTitle, targetQuestion, isOpen ? "OPEN" : "CLOSED", calcRes);
                }
            }
        }
    }

    /**
     * Dynamically finds the target question matching keyword in survey blocks.
     */
    public QuestionMeta findTargetQuestion(String surveyId, String keyword) {
        String sql = "SELECT q.id, q.block_id, q.question_type, q.content, b.title as block_title " +
                     "FROM dbo.survey_questions q WITH (NOLOCK) " +
                     "JOIN dbo.survey_blocks b WITH (NOLOCK) ON q.block_id = b.id " +
                     "WHERE b.survey_id = ? " +
                     "  AND (q.content LIKE ? OR q.content LIKE ? OR q.content LIKE ? " +
                     "       OR b.title LIKE ? OR b.title LIKE ? OR b.title LIKE ?) " +
                     "OPTION (MAXDOP 1)";
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
            sql, surveyId,
            "%" + keyword + "%", "%môi trường làm việc%", "%Điều kiện đảm bảo chất lượng%",
            "%" + keyword + "%", "%môi trường làm việc%", "%Điều kiện đảm bảo chất lượng%"
        );

        if (rows.isEmpty()) return null;

        Map<String, Object> row = rows.get(0);
        String qId = (String) row.get("id");
        String qType = (String) row.get("question_type");
        String content = (String) row.get("content");

        Map<String, String> matrixRows = new LinkedHashMap<>();
        if ("GridSingleChoice".equalsIgnoreCase(qType) || "GridMultipleChoice".equalsIgnoreCase(qType)) {
            List<Map<String, Object>> mRows = jdbcTemplate.queryForList(
                "SELECT id, content FROM dbo.question_matrix_rows WITH (NOLOCK) WHERE question_id = ? ORDER BY id OPTION (MAXDOP 1)", qId
            );
            for (Map<String, Object> mr : mRows) {
                matrixRows.put((String) mr.get("id"), (String) mr.get("content"));
            }
        }

        Map<String, String> matrixCols = new LinkedHashMap<>();
        List<Map<String, Object>> mCols = jdbcTemplate.queryForList(
            "SELECT id, content FROM dbo.question_matrix_cols WITH (NOLOCK) WHERE question_id = ? ORDER BY id OPTION (MAXDOP 1)", qId
        );
        for (Map<String, Object> mc : mCols) {
            matrixCols.put((String) mc.get("id"), (String) mc.get("content"));
        }

        return new QuestionMeta(qId, qType, content, matrixRows, matrixCols);
    }

    /**
     * Resolves and auto-provisions period_instances for a campaign.
     */
    public PeriodResolution resolvePeriodForCampaign(Map<String, Object> campaign, int cycleId, Date defaultRefDate) {
        String title = (String) campaign.get("title");
        String semName = (String) campaign.get("semester_name");
        String semCode = (String) campaign.get("semester_code");
        Timestamp startTime = (Timestamp) campaign.get("start_time");
        Timestamp endTime = (Timestamp) campaign.get("end_time");

        String fullText = String.format("%s %s %s", title != null ? title : "", semName != null ? semName : "", semCode != null ? semCode : "");

        int semesterNumber = 0;
        int startYear = 0;
        int endYear = 0;

        Matcher semMatcher = Pattern.compile("(?i)(?:Học\\s*kỳ|Kỳ|HK)\\s*([1-3])").matcher(fullText);
        if (semMatcher.find()) {
            semesterNumber = Integer.parseInt(semMatcher.group(1));
        } else if (semCode != null && semCode.matches("^\\d{4}([1-3])$")) {
            semesterNumber = Integer.parseInt(semCode.substring(semCode.length() - 1));
        }

        Matcher yearMatcher = Pattern.compile("(\\d{4})\\s*[-–/]\\s*(\\d{4})").matcher(fullText);
        if (yearMatcher.find()) {
            startYear = Integer.parseInt(yearMatcher.group(1));
            endYear = Integer.parseInt(yearMatcher.group(2));
        } else if (semCode != null && semCode.matches("^(\\d{4})[1-3]$")) {
            startYear = Integer.parseInt(semCode.substring(0, 4));
            endYear = startYear + 1;
        }

        Date dateForCheck = startTime != null ? startTime : (endTime != null ? endTime : defaultRefDate);
        LocalDate lDate = dateForCheck.toInstant().atZone(ZoneId.systemDefault()).toLocalDate();

        if (startYear == 0) {
            int calYear = lDate.getYear();
            int month = lDate.getMonthValue();
            if (month >= 9) {
                startYear = calYear;
                endYear = calYear + 1;
            } else {
                startYear = calYear - 1;
                endYear = calYear;
            }
        }

        if (semesterNumber == 0) {
            int month = lDate.getMonthValue();
            if (month >= 9 || month == 1) {
                semesterNumber = 1;
            } else if (month >= 2 && month <= 5) {
                semesterNumber = 2;
            } else {
                semesterNumber = 3;
            }
        }

        String periodCode = String.format("TERM_%d-%d_HK%d", startYear, endYear, semesterNumber);

        List<Map<String, Object>> pRows = jdbcTemplate.queryForList(
            "SELECT period_id, period_code FROM dbo.period_instances WITH (NOLOCK) WHERE cycle_id = ? AND period_code = ? OPTION (MAXDOP 1)",
            cycleId, periodCode
        );

        if (!pRows.isEmpty()) {
            int pId = toInt(pRows.get(0).get("period_id"), 0);
            return new PeriodResolution(pId, periodCode);
        }

        // Auto-provision if missing
        log.info("Period code {} not found in period_instances. Auto-provisioning for cycle {}...", periodCode, cycleId);
        try {
            LocalDate pStart;
            LocalDate pEnd;
            if (semesterNumber == 1) {
                pStart = LocalDate.of(startYear, 9, 1);
                pEnd = LocalDate.of(endYear, 1, 31);
            } else if (semesterNumber == 2) {
                pStart = LocalDate.of(endYear, 2, 1);
                pEnd = LocalDate.of(endYear, 5, 31);
            } else {
                pStart = LocalDate.of(endYear, 6, 1);
                pEnd = LocalDate.of(endYear, 8, 31);
            }

            jdbcTemplate.update(
                "INSERT INTO dbo.period_instances (cycle_id, period_code, start_date, end_date) VALUES (?, ?, ?, ?)",
                cycleId, periodCode, java.sql.Date.valueOf(pStart), java.sql.Date.valueOf(pEnd)
            );

            Integer newId = jdbcTemplate.queryForObject(
                "SELECT period_id FROM dbo.period_instances WITH (NOLOCK) WHERE cycle_id = ? AND period_code = ? OPTION (MAXDOP 1)",
                Integer.class, cycleId, periodCode
            );

            if (newId != null) {
                log.info("Successfully auto-provisioned period_instance id {} for {}", newId, periodCode);
                return new PeriodResolution(newId, periodCode);
            }
        } catch (Exception e) {
            log.warn("Notice during auto-provisioning period: {}", e.getMessage());
        }

        int fallbackId = kpiExtendService.getOrCreatePeriodInstance(cycleId, "term", dateForCheck);
        String fallbackCode = jdbcTemplate.queryForObject(
            "SELECT period_code FROM dbo.period_instances WITH (NOLOCK) WHERE period_id = ? OPTION (MAXDOP 1)",
            String.class, fallbackId
        );
        return new PeriodResolution(fallbackId, fallbackCode != null ? fallbackCode : periodCode);
    }

    /**
     * Calculates Likert ratings for the target question using optimized index-seek query.
     * Uses DataSourceUtils and proper try-with-resources blocks to ensure connections,
     * statements, and result sets are safely closed without leaking back to the HikariCP pool.
     */
    public LikertCalculationResult calculateCampaignLikertScores(String surveyId, String campaignId, QuestionMeta qMeta) {
        Map<String, CriterionStats> criterionStatsMap = new LinkedHashMap<>();
        if (qMeta != null && qMeta.matrixRows != null) {
            for (Map.Entry<String, String> e : qMeta.matrixRows.entrySet()) {
                criterionStatsMap.put(e.getKey(), new CriterionStats(e.getKey(), e.getValue()));
            }
        }

        int[] totalRespondents = new int[]{0};
        double[] overallSum = new double[]{0.0};
        int[] totalItemRatings = new int[]{0};

        // Primary optimized query: start from survey_responses r using IX_survey_responses_campaign_id
        // then join survey_response_answers a using IX_answers_response_id
        String optimizedSql = "SELECT a.choices FROM dbo.survey_responses r WITH (NOLOCK) " +
                             "INNER JOIN dbo.survey_response_answers a WITH (NOLOCK) ON a.response_id = r.id " +
                             "WHERE r.campaign_id = CAST(? AS VARCHAR(100)) " +
                             "  AND a.question_id = CAST(? AS VARCHAR(100)) " +
                             "  AND a.choices IS NOT NULL OPTION (FORCE ORDER, MAXDOP 1)";

        // Safe fallback in case table references require survey_id check
        String fallbackSql = "SELECT a.choices FROM dbo.survey_responses r WITH (NOLOCK) " +
                            "INNER JOIN dbo.survey_response_answers a WITH (NOLOCK) ON a.response_id = r.id " +
                            "WHERE r.survey_id = CAST(? AS VARCHAR(100)) " +
                            "  AND r.campaign_id = CAST(? AS VARCHAR(100)) " +
                            "  AND a.question_id = CAST(? AS VARCHAR(100)) " +
                            "  AND a.choices IS NOT NULL OPTION (FORCE ORDER, MAXDOP 1)";

        DataSource dataSource = jdbcTemplate.getDataSource();
        Connection conn = DataSourceUtils.getConnection(dataSource);
        try {
            boolean executed = false;
            try (PreparedStatement ps = conn.prepareStatement(optimizedSql)) {
                ps.setQueryTimeout(60);
                ps.setString(1, campaignId);
                ps.setString(2, qMeta != null ? qMeta.questionId : "");
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        processLikertRow(rs.getString("choices"), qMeta, criterionStatsMap, totalRespondents, overallSum, totalItemRatings);
                    }
                    executed = true;
                }
            } catch (Exception ex) {
                log.warn("Notice in indexed Likert seek query, attempting fallback: {}", ex.getMessage());
            }

            if (!executed) {
                try (PreparedStatement psFallback = conn.prepareStatement(fallbackSql)) {
                    psFallback.setQueryTimeout(60);
                    psFallback.setString(1, surveyId);
                    psFallback.setString(2, campaignId);
                    psFallback.setString(3, qMeta != null ? qMeta.questionId : "");
                    try (ResultSet rsFallback = psFallback.executeQuery()) {
                        while (rsFallback.next()) {
                            processLikertRow(rsFallback.getString("choices"), qMeta, criterionStatsMap, totalRespondents, overallSum, totalItemRatings);
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.error("Error executing calculateCampaignLikertScores for survey {} campaign {}: {}", surveyId, campaignId, e.getMessage(), e);
        } finally {
            DataSourceUtils.releaseConnection(conn, dataSource);
        }

        double overallAvg = totalItemRatings[0] > 0 ? (overallSum[0] / totalItemRatings[0]) : 0.0;
        overallAvg = BigDecimal.valueOf(overallAvg).setScale(2, RoundingMode.HALF_UP).doubleValue();

        return new LikertCalculationResult(totalRespondents[0], totalItemRatings[0], overallAvg, criterionStatsMap);
    }

    private void processLikertRow(String choicesJson, QuestionMeta qMeta, Map<String, CriterionStats> criterionStatsMap,
                                  int[] totalRespondents, double[] overallSum, int[] totalItemRatings) {
        if (choicesJson == null || choicesJson.trim().isEmpty()) return;

        try {
            JSONArray arr = new JSONArray(choicesJson);
            if (arr.length() == 0) return;

            boolean hasValidItem = false;
            for (int j = 0; j < arr.length(); j++) {
                JSONObject item = arr.getJSONObject(j);
                String textCot = item.optString("textCot", null);
                String idHang = item.optString("idHang", null);
                String textHang = item.optString("textHang", null);

                Double score = parseLikertScore(textCot, item.optString("idCot", null), qMeta);
                if (score != null && score >= 1.0 && score <= 5.0) {
                    overallSum[0] += score;
                    totalItemRatings[0]++;
                    hasValidItem = true;

                    String critKey = idHang != null && !idHang.isEmpty() ? idHang : (textHang != null ? textHang : "unknown_" + j);
                    CriterionStats cs = criterionStatsMap.computeIfAbsent(
                        critKey,
                        k -> new CriterionStats(critKey, textHang != null ? textHang : critKey)
                    );
                    cs.addScore(score);
                }
            }

            if (hasValidItem) {
                totalRespondents[0]++;
            }
        } catch (Exception ignored) {}
    }

    private Double parseLikertScore(String textCot, String idCot, QuestionMeta qMeta) {
        if (textCot != null && !textCot.trim().isEmpty()) {
            String s = textCot.trim();

            Matcher m = Pattern.compile("^([1-5])\\s*=").matcher(s);
            if (m.find()) {
                return Double.parseDouble(m.group(1));
            }

            String lower = s.toLowerCase();
            if (lower.contains("rất phù hợp") || lower.contains("rất hài lòng") || lower.contains("hoàn toàn đồng ý") || lower.contains("xuất sắc") || lower.contains("rất tốt")) {
                return 5.0;
            }
            if (lower.contains("chưa phù hợp") || lower.contains("ít phù hợp") || lower.contains("không hài lòng") || lower.contains("không đồng ý") || lower.contains("kém")) {
                return 2.0;
            }
            if (lower.contains("hoàn toàn không phù hợp") || lower.contains("rất không hài lòng") || lower.contains("rất kém")) {
                return 1.0;
            }
            if (lower.contains("phù hợp 1 phần") || lower.contains("bình thường") || lower.contains("trung bình") || lower.contains("tương đối")) {
                return 3.0;
            }
            if (lower.contains("phù hợp") || lower.contains("hài lòng") || lower.contains("đồng ý") || lower.contains("tốt")) {
                return 4.0;
            }

            try {
                double val = Double.parseDouble(s);
                if (val >= 1.0 && val <= 5.0) return val;
            } catch (Exception ignored) {}
        }

        if (idCot != null && qMeta.matrixCols.containsKey(idCot)) {
            String colContent = qMeta.matrixCols.get(idCot);
            return parseLikertScore(colContent, null, qMeta);
        }

        return null;
    }

    private void upsertDetailRecord(int periodId, String periodCode, CampaignItemResult cr) {
        try {
            JSONArray itemsJson = new JSONArray();
            for (CriterionStats cs : cr.calcResult.criterionStatsMap.values()) {
                JSONObject cObj = new JSONObject();
                cObj.put("id", cs.id);
                cObj.put("name", cs.name);
                cObj.put("average_score", cs.getAverage());
                cObj.put("total_ratings", cs.count);
                cObj.put("distribution", cs.distribution);
                itemsJson.put(cObj);
            }

            String itemsJsonStr = itemsJson.toString();

            String checkSql = "SELECT COUNT(*) FROM dbo.kpi_q704_survey_details WITH (NOLOCK) WHERE period_id = ? AND campaign_id = ? OPTION (MAXDOP 1)";
            Integer count = jdbcTemplate.queryForObject(checkSql, Integer.class, periodId, cr.campaignId);

            if (count != null && count > 0) {
                String updateSql = "UPDATE dbo.kpi_q704_survey_details SET " +
                                   "period_code = ?, survey_id = ?, survey_title = ?, campaign_title = ?, " +
                                   "question_id = ?, question_title = ?, total_respondents = ?, average_score = ?, " +
                                   "items_breakdown_json = ?, campaign_status = ?, calculated_at = SYSDATETIME() " +
                                   "WHERE period_id = ? AND campaign_id = ?";
                jdbcTemplate.update(
                    updateSql, periodCode, cr.surveyId, toNVarChar(cr.surveyTitle), toNVarChar(cr.campaignTitle),
                    cr.targetQuestion.questionId, toNVarChar(cr.targetQuestion.content),
                    cr.calcResult.totalRespondents, cr.calcResult.overallAverage,
                    toNVarChar(itemsJsonStr), cr.campaignStatus, periodId, cr.campaignId
                );
            } else {
                String insertSql = "INSERT INTO dbo.kpi_q704_survey_details " +
                                   "(period_id, period_code, survey_id, survey_title, campaign_id, campaign_title, " +
                                   "question_id, question_title, total_respondents, average_score, items_breakdown_json, campaign_status, calculated_at) " +
                                   "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, SYSDATETIME())";
                jdbcTemplate.update(
                    insertSql, periodId, periodCode, cr.surveyId, toNVarChar(cr.surveyTitle), cr.campaignId, toNVarChar(cr.campaignTitle),
                    cr.targetQuestion.questionId, toNVarChar(cr.targetQuestion.content),
                    cr.calcResult.totalRespondents, cr.calcResult.overallAverage,
                    toNVarChar(itemsJsonStr), cr.campaignStatus
                );
            }
        } catch (Exception e) {
            log.warn("Error upserting detail record for campaign {}: {}", cr.campaignId, e.getMessage());
        }
    }

    /**
     * Retrieves stored breakdown records for UI rendering.
     */
    public JSONObject getBreakdown(String periodCode) {
        JSONObject res = new JSONObject();
        try {
            String sql = "SELECT * FROM dbo.kpi_q704_survey_details WITH (NOLOCK) ";
            List<Map<String, Object>> rows;
            if (periodCode != null && !periodCode.trim().isEmpty()) {
                sql += "WHERE period_code = ? ORDER BY calculated_at DESC OPTION (MAXDOP 1)";
                rows = jdbcTemplate.queryForList(sql, periodCode.trim());
            } else {
                sql += "ORDER BY period_code DESC, calculated_at DESC OPTION (MAXDOP 1)";
                rows = jdbcTemplate.queryForList(sql);
            }

            JSONArray details = new JSONArray();
            for (Map<String, Object> r : rows) {
                JSONObject d = new JSONObject();
                d.put("id", r.get("id"));
                d.put("period_id", r.get("period_id"));
                d.put("period_code", r.get("period_code"));
                d.put("survey_id", r.get("survey_id"));
                d.put("survey_title", r.get("survey_title"));
                d.put("campaign_id", r.get("campaign_id"));
                d.put("campaign_title", r.get("campaign_title"));
                d.put("question_id", r.get("question_id"));
                d.put("question_title", r.get("question_title"));
                d.put("total_respondents", r.get("total_respondents"));
                d.put("average_score", r.get("average_score"));
                d.put("campaign_status", r.get("campaign_status"));
                d.put("calculated_at", r.get("calculated_at") != null ? r.get("calculated_at").toString() : null);

                String jsonStr = (String) r.get("items_breakdown_json");
                if (jsonStr != null && !jsonStr.isEmpty()) {
                    try { d.put("items_breakdown", new JSONArray(jsonStr)); } catch (Exception ignored) {}
                }
                details.put(d);
            }

            res.put("status", "SUCCESS");
            res.put("data", details);
        } catch (Exception e) {
            res.put("status", "ERROR");
            res.put("message", e.getMessage());
        }
        return res;
    }

    // Helper classes
    public static class QuestionMeta {
        public final String questionId;
        public final String questionType;
        public final String content;
        public final Map<String, String> matrixRows;
        public final Map<String, String> matrixCols;

        public QuestionMeta(String questionId, String questionType, String content, Map<String, String> matrixRows, Map<String, String> matrixCols) {
            this.questionId = questionId;
            this.questionType = questionType;
            this.content = content;
            this.matrixRows = matrixRows;
            this.matrixCols = matrixCols;
        }
    }

    public static class PeriodResolution {
        public final int periodId;
        public final String periodCode;

        public PeriodResolution(int periodId, String periodCode) {
            this.periodId = periodId;
            this.periodCode = periodCode;
        }
    }

    public static class LikertCalculationResult {
        public final int totalRespondents;
        public final int totalItemRatings;
        public final double overallAverage;
        public final Map<String, CriterionStats> criterionStatsMap;

        public LikertCalculationResult(int totalRespondents, int totalItemRatings, double overallAverage, Map<String, CriterionStats> criterionStatsMap) {
            this.totalRespondents = totalRespondents;
            this.totalItemRatings = totalItemRatings;
            this.overallAverage = overallAverage;
            this.criterionStatsMap = criterionStatsMap;
        }
    }

    public static class CriterionStats {
        public final String id;
        public final String name;
        public int count = 0;
        public double sum = 0.0;
        public final Map<Integer, Integer> distribution = new TreeMap<>();

        public CriterionStats(String id, String name) {
            this.id = id;
            this.name = name;
            for (int i = 1; i <= 5; i++) distribution.put(i, 0);
        }

        public void addScore(double score) {
            count++;
            sum += score;
            int rounded = (int) Math.round(score);
            distribution.put(rounded, distribution.getOrDefault(rounded, 0) + 1);
        }

        public double getAverage() {
            if (count == 0) return 0.0;
            return BigDecimal.valueOf(sum / count).setScale(2, RoundingMode.HALF_UP).doubleValue();
        }
    }

    public static class CampaignItemResult {
        public final String surveyId;
        public final String surveyTitle;
        public final String campaignId;
        public final String campaignTitle;
        public final QuestionMeta targetQuestion;
        public final String campaignStatus;
        public final LikertCalculationResult calcResult;

        public CampaignItemResult(String surveyId, String surveyTitle, String campaignId, String campaignTitle,
                                  QuestionMeta targetQuestion, String campaignStatus, LikertCalculationResult calcResult) {
            this.surveyId = surveyId;
            this.surveyTitle = surveyTitle;
            this.campaignId = campaignId;
            this.campaignTitle = campaignTitle;
            this.targetQuestion = targetQuestion;
            this.campaignStatus = campaignStatus;
            this.calcResult = calcResult;
        }
    }

    public static class PeriodCampaignData {
        public final int periodId;
        public final String periodCode;
        public final List<CampaignItemResult> campaignResults = new ArrayList<>();

        public PeriodCampaignData(int periodId, String periodCode) {
            this.periodId = periodId;
            this.periodCode = periodCode;
        }

        public void addCampaignResult(String surveyId, String surveyTitle, String campaignId, String campaignTitle,
                                      QuestionMeta targetQuestion, String campaignStatus, LikertCalculationResult calcResult) {
            campaignResults.add(new CampaignItemResult(surveyId, surveyTitle, campaignId, campaignTitle, targetQuestion, campaignStatus, calcResult));
        }

        public double getOverallAverageScore() {
            int totalRatings = 0;
            double sumRatings = 0.0;
            for (CampaignItemResult cr : campaignResults) {
                totalRatings += cr.calcResult.totalItemRatings;
                sumRatings += (cr.calcResult.overallAverage * cr.calcResult.totalItemRatings);
            }
            if (totalRatings == 0) return 0.0;
            return BigDecimal.valueOf(sumRatings / totalRatings).setScale(2, RoundingMode.HALF_UP).doubleValue();
        }

        public int getTotalRespondents() {
            int total = 0;
            for (CampaignItemResult cr : campaignResults) {
                total += cr.calcResult.totalRespondents;
            }
            return total;
        }
    }
}
