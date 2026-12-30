package com.kpi;

import com.kpi.StudentSurveyKpiSupport.CriterionStats;
import com.kpi.StudentSurveyKpiSupport.PeriodResolution;
import com.kpi.StudentSurveyKpiSupport.QuestionMeta;
import com.surveys.SurveySyncScheduler;
import org.json.JSONArray;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCreator;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * KpiT107CalculationService - Automated Calculation Service for KPI T1.07
 * "Mức độ hài lòng SV về CTĐT" (Thang điểm khảo sát 1–5).
 *
 * Matches S-Link surveys strictly by title prefix
 * ("Phiếu khảo sát sinh viên về chương trình đào tạo") and excludes
 * MANUAL_EXCEL / ignored surveys.
 *
 * Option C: Averages ALL Likert 1–5 matrix questions (GridSingleChoice / GridMultipleChoice)
 * in each matching survey, counting distinct respondents (response_id) once per campaign
 * and reconciling raw Mongo idHang against MD5-hashed question_matrix_rows.id by textHang.
 */
@Service
public class KpiT107CalculationService {

    private static final Logger log = LoggerFactory.getLogger(KpiT107CalculationService.class);
    private static final String KPI_CODE = "T1.07";
    private static final String DETAIL_TABLE = "dbo.kpi_t107_survey_details";
    private static final int DEFAULT_KPI_ID = 10;
    private static final int DEFAULT_CYCLE_ID = 6;
    private static final double DEFAULT_TARGET = 3.5;

    private static final Pattern EXPLICIT_TERM_CODE_PATTERN = Pattern.compile("(?i)^TERM_(\\d{4})-(\\d{4})_HK([1-3])$");
    private static final Pattern COMPACT_SEM_CODE_PATTERN = Pattern.compile("^(\\d{4})([1-3])$");
    private static final Pattern SEMESTER_TEXT_PATTERN = Pattern.compile("(?i)(?:Học\\s*kỳ|Kỳ|HK)\\s*([1-3])");
    private static final Pattern YEAR_RANGE_TEXT_PATTERN = Pattern.compile("(\\d{4})\\s*[-–/]\\s*(\\d{4})");

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private StudentSurveyKpiSupport support;

    @Autowired(required = false)
    private kpiExtend kpiExtendService;

    @Autowired(required = false)
    private SurveySyncScheduler surveySyncScheduler;

    @Value("${slink.survey.t107.survey-prefix:Phiếu khảo sát sinh viên về chương trình đào tạo}")
    private String surveyPrefix;

    /**
     * Scheduled Daily Run for KPI T1.07 calculation (01:40 AM daily).
     */
    @Scheduled(cron = "${slink.survey.t107.cron:0 40 1 * * ?}")
    public void scheduledDailyT107Calculation() {
        log.info("Executing scheduled daily calculation for KPI T1.07 (Mức độ hài lòng SV về CTĐT)...");
        try {
            calculateAndSaveT107(null, false);
        } catch (Exception e) {
            log.error("Error in scheduled daily T1.07 calculation: ", e);
        }
    }

    /**
     * Calculate and save KPI T1.07 data points into kpi_data_points and kpi_t107_survey_details.
     */
    public JSONObject calculateAndSaveT107(Date referenceDate, boolean forceAll) {
        return calculateAndSaveT107(referenceDate, forceAll, null, null, false);
    }

    /**
     * Calculate and save KPI T1.07 data points, optionally scoped to a single target cycle
     * (used for Hồi tố / retrospective on-demand sync).
     */
    public JSONObject calculateAndSaveT107(Date referenceDate, boolean forceAll,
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

            List<Map<String, Object>> kpiRows = jdbcTemplate.queryForList(
                "SELECT kpi_id, cycle_id, target FROM kpi_definitions WITH (NOLOCK) WHERE kpi_code = ? AND (is_deleted = 0 OR is_deleted IS NULL)",
                KPI_CODE
            );

            if (kpiRows.isEmpty()) {
                log.warn("KPI T1.07 definition not found in kpi_definitions table.");
                result.put("status", "ERROR");
                result.put("message", "KPI T1.07 definition not found in kpi_definitions.");
                return result;
            }

            int kpiId = StudentSurveyKpiSupport.toInt(kpiRows.get(0).get("kpi_id"), DEFAULT_KPI_ID);
            int cycleId = StudentSurveyKpiSupport.toInt(kpiRows.get(0).get("cycle_id"), DEFAULT_CYCLE_ID);
            double targetVal = StudentSurveyKpiSupport.toDouble(kpiRows.get(0).get("target"), DEFAULT_TARGET);

            Integer resolvedTargetPeriodId = (targetPeriodId != null && targetPeriodId > 0) ? targetPeriodId : null;
            String resolvedTargetPeriodCode = cleanTargetCode;
            LocalDate targetStartDate = null;
            LocalDate targetEndDate = null;
            if (isTargetedPeriod) {
                try {
                    if (resolvedTargetPeriodId != null) {
                        List<Map<String, Object>> pRows = jdbcTemplate.queryForList(
                            "SELECT TOP 1 period_id, period_code, start_date, end_date FROM dbo.period_instances WITH (NOLOCK) WHERE period_id = ?",
                            resolvedTargetPeriodId
                        );
                        if (!pRows.isEmpty()) {
                            if (resolvedTargetPeriodCode == null && pRows.get(0).get("period_code") != null) {
                                resolvedTargetPeriodCode = pRows.get(0).get("period_code").toString().trim();
                            }
                            targetStartDate = toLocalDate(pRows.get(0).get("start_date"));
                            targetEndDate = toLocalDate(pRows.get(0).get("end_date"));
                        }
                    } else if (resolvedTargetPeriodCode != null) {
                        List<Map<String, Object>> pRows = jdbcTemplate.queryForList(
                            "SELECT TOP 1 period_id, period_code, start_date, end_date FROM dbo.period_instances WITH (NOLOCK) WHERE cycle_id = ? AND period_code = ?",
                            cycleId, resolvedTargetPeriodCode
                        );
                        if (!pRows.isEmpty()) {
                            resolvedTargetPeriodId = StudentSurveyKpiSupport.toInt(pRows.get(0).get("period_id"), 0);
                            if (resolvedTargetPeriodId <= 0) resolvedTargetPeriodId = null;
                            targetStartDate = toLocalDate(pRows.get(0).get("start_date"));
                            targetEndDate = toLocalDate(pRows.get(0).get("end_date"));
                        }
                    }
                } catch (Exception exTarget) {
                    log.warn("Notice resolving target period ({}, {}) for T1.07: {}", cleanTargetCode, targetPeriodId, exTarget.getMessage());
                }
            }
            String resolvedTargetKey = resolvedTargetPeriodCode != null
                    ? KpiPeriodValidationHelper.canonicalKey(resolvedTargetPeriodCode)
                    : "";

            List<Map<String, Object>> matchingSurveys = findMatchingSurveys();
            if (matchingSurveys.isEmpty()) {
                String cleanPrefix = StudentSurveyKpiSupport.decodePropertyUtf8(surveyPrefix != null ? surveyPrefix.trim() : "");
                log.warn("No surveys found matching prefix for T1.07: '{}'", cleanPrefix);
                result.put("status", "WARNING");
                result.put("message", "Không tìm thấy phiếu khảo sát nào bắt đầu bằng: " + cleanPrefix);
                return result;
            }

            log.info("T1.07: Scanning {} matching survey(s) (targetedPeriod={})",
                    matchingSurveys.size(), isTargetedPeriod ? resolvedTargetPeriodCode : "ALL");

            Map<Integer, PeriodCampaignData> periodCampaignMap = new LinkedHashMap<>();
            Set<String> syncedSurveyIds = new HashSet<>();

            for (Map<String, Object> sRow : matchingSurveys) {
                String surveyId = (String) sRow.get("id");
                String surveyTitle = (String) sRow.get("title");

                List<QuestionMeta> targetQuestions = findTargetQuestions(surveyId);
                if (targetQuestions.isEmpty()) {
                    log.warn("No Likert matrix questions found in survey {} ({})", surveyId, surveyTitle);
                    continue;
                }

                List<Map<String, Object>> campaigns = jdbcTemplate.queryForList(
                    "SELECT id, survey_id, title, semester_code, semester_name, start_time, end_time, is_active " +
                    "FROM dbo.survey_campaigns WITH (NOLOCK) WHERE survey_id = CAST(? AS VARCHAR(100)) ORDER BY end_time DESC, start_time DESC, updated_at DESC",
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
                        PeriodResolution periodRes = resolveCampaignPeriodStrict(
                            cRow, cycleId, targetStartDate, targetEndDate, resolvedTargetPeriodId, resolvedTargetPeriodCode
                        );
                        if (periodRes == null || periodRes.periodId <= 0) {
                            log.debug("T1.07 targeted sync ({}): skipping campaign {} (no valid period match)",
                                    resolvedTargetPeriodCode, campaignId);
                            continue;
                        }
                        boolean matchesId = resolvedTargetPeriodId != null && periodRes.periodId == resolvedTargetPeriodId;
                        boolean matchesCode = resolvedTargetPeriodCode != null && (
                                resolvedTargetPeriodCode.equalsIgnoreCase(periodRes.periodCode)
                                || (!resolvedTargetKey.isEmpty() && resolvedTargetKey.equals(KpiPeriodValidationHelper.canonicalKey(periodRes.periodCode)))
                        );
                        if (!matchesId && !matchesCode) {
                            log.debug("T1.07 targeted sync ({}): skipping campaign {} (belongs to {})",
                                    resolvedTargetPeriodCode, campaignId, periodRes.periodCode);
                            continue;
                        }

                        if (isOpen && surveySyncScheduler != null && syncedSurveyIds.add(surveyId)) {
                            try {
                                log.info("Syncing latest responses for open survey {} (targeted campaign {})...", surveyId, campaignId);
                                surveySyncScheduler.syncSurveyDetailsById(surveyId);
                            } catch (Exception ex) {
                                log.warn("Notice syncing responses from Slink API for survey {}: {}", surveyId, ex.getMessage());
                            }
                        }

                        CampaignCalculationResult calcRes = calculateCampaignAllLikertScores(surveyId, campaignId, targetQuestions);
                        if (calcRes.totalRespondents > 0 && calcRes.totalItemRatings > 0) {
                            PeriodCampaignData pData = periodCampaignMap.computeIfAbsent(
                                periodRes.periodId,
                                k -> new PeriodCampaignData(periodRes.periodId, periodRes.periodCode)
                            );
                            pData.addCampaignResult(surveyId, surveyTitle, campaignId, campaignTitle, targetQuestions.size(), isOpen ? "OPEN" : "CLOSED", calcRes);
                        }
                        continue;
                    }

                    // Non-targeted flow: skip recomputation for already-computed closed campaigns unless forceAll=true
                    if (!forceAll && !isOpen) {
                        List<Map<String, Object>> existingDetails = jdbcTemplate.queryForList(
                            "SELECT period_id, period_code, total_respondents, average_score, campaign_status " +
                            "FROM " + DETAIL_TABLE + " WITH (NOLOCK) WHERE campaign_id = CAST(? AS VARCHAR(100))",
                            campaignId
                        );
                        if (!existingDetails.isEmpty()) {
                            log.debug("Campaign {} already closed and computed for T1.07. Loading cached summary.", campaignId);
                            Map<String, Object> ed = existingDetails.get(0);
                            int pId = StudentSurveyKpiSupport.toInt(ed.get("period_id"), 0);
                            String pCode = (String) ed.get("period_code");
                            int totalResp = StudentSurveyKpiSupport.toInt(ed.get("total_respondents"), 0);
                            double avgScore = StudentSurveyKpiSupport.toDouble(ed.get("average_score"), 0.0);
                            if (pId > 0 && totalResp > 0) {
                                JSONObject pObj = new JSONObject();
                                pObj.put("period_id", pId);
                                pObj.put("period_code", pCode);
                                pObj.put("actual_value", avgScore);
                                pObj.put("total_respondents", totalResp);
                                pObj.put("campaign_count", 1);
                                pObj.put("campaign_ids", new JSONArray(List.of(campaignId)));
                                pObj.put("notes", String.format(
                                    "Tự động tính từ Khảo sát SV về CTĐT (%s): %d phản hồi, điểm TB %.2f/5.0 (1 đợt)",
                                    pCode, totalResp, avgScore
                                ));
                                processedPeriods.put(pObj);
                            }
                            continue;
                        }
                    }

                    PeriodResolution periodRes = resolveCampaignPeriodStrict(cRow, cycleId, null, null, null, null);
                    if (periodRes == null || periodRes.periodId <= 0) {
                        log.warn("Could not resolve valid cycle period for T1.07 campaign {} ({}). Skipping.", campaignId, campaignTitle);
                        continue;
                    }

                    if (isOpen && surveySyncScheduler != null && syncedSurveyIds.add(surveyId)) {
                        try {
                            log.info("Syncing latest responses for open survey {} (campaign {})...", surveyId, campaignId);
                            surveySyncScheduler.syncSurveyDetailsById(surveyId);
                        } catch (Exception ex) {
                            log.warn("Notice syncing responses from Slink API for survey {}: {}", surveyId, ex.getMessage());
                        }
                    }

                    CampaignCalculationResult calcRes = calculateCampaignAllLikertScores(surveyId, campaignId, targetQuestions);
                    if (calcRes.totalRespondents > 0 && calcRes.totalItemRatings > 0) {
                        PeriodCampaignData pData = periodCampaignMap.computeIfAbsent(
                            periodRes.periodId,
                            k -> new PeriodCampaignData(periodRes.periodId, periodRes.periodCode)
                        );
                        pData.addCampaignResult(surveyId, surveyTitle, campaignId, campaignTitle, targetQuestions.size(), isOpen ? "OPEN" : "CLOSED", calcRes);
                    }
                }
            }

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
                result.put("message", String.format("Không tìm thấy đợt khảo sát S-Link hợp lệ của KPI T1.07 cho chu kỳ %s.", label));
                return result;
            }

            for (Map.Entry<Integer, PeriodCampaignData> entry : periodCampaignMap.entrySet()) {
                int periodId = entry.getKey();
                PeriodCampaignData pData = entry.getValue();

                double actualValue = pData.getOverallAverageScore();
                int totalResp = pData.getTotalRespondents();
                String periodCode = pData.periodCode;

                String notes = String.format(
                    "Tự động tính từ Khảo sát SV về CTĐT (%s): %d phản hồi, điểm TB %.2f/5.0 (%d đợt)",
                    periodCode, totalResp, actualValue, pData.campaignResults.size()
                );

                // 1. Upsert institutional kpi_data_points (department_id IS NULL)
                String checkExistSql = "SELECT TOP 1 data_id, actual_value, is_auto_locked, is_approved, entry_source " +
                        "FROM kpi_data_points WITH (NOLOCK) WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC";
                List<Map<String, Object>> existingRows = jdbcTemplate.queryForList(checkExistSql, kpiId, periodId);

                int dataId;
                int statusId = (actualValue >= targetVal) ? 5 : 4;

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
                            "Số liệu KPI T1.07 của kỳ %s đã được phê duyệt. Vui lòng hủy phê duyệt trước khi đồng bộ lại từ S-Link.",
                            KpiPeriodValidationHelper.formatDisplayLabel(periodCode)
                        ));
                        return result;
                    }

                    if (isLocked && !overwriteLocked) {
                        if (isTargetedPeriod) {
                            Object existingValObj = existing.get("actual_value");
                            double existingVal = StudentSurveyKpiSupport.toDouble(existingValObj, 0.0);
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
                        log.info("Auto-sync IGNORED for institutional KPI T1.07 period {}: Period is locked by manual entry.", periodCode);
                    } else if (isLocked && overwriteLocked) {
                        jdbcTemplate.update(
                            "UPDATE kpi_data_points SET actual_value = ?, updated_at = GETDATE(), status_id = ?, notes = ?, " +
                            "entry_source = 'AUTOMATED_SYNC', updated_by_system = 'KpiT107CalculationService', " +
                            "is_auto_locked = 0, locked_at = NULL, locked_by = NULL WHERE data_id = ?",
                            actualValue, statusId, StudentSurveyKpiSupport.toNVarChar(notes), dataId
                        );
                        log.info("Overwrote locked institutional kpi_data_points (data_id: {}) for KPI T1.07 period {}: {} Điểm (user confirmed)", dataId, periodCode, actualValue);
                    } else {
                        jdbcTemplate.update(
                            "UPDATE kpi_data_points SET actual_value = ?, updated_at = GETDATE(), status_id = ?, notes = ?, " +
                            "entry_source = 'AUTOMATED_SYNC', updated_by_system = 'KpiT107CalculationService' " +
                            "WHERE data_id = ? AND (is_auto_locked = 0 OR is_auto_locked IS NULL)",
                            actualValue, statusId, StudentSurveyKpiSupport.toNVarChar(notes), dataId
                        );
                        log.info("Updated institutional kpi_data_points (data_id: {}) for KPI T1.07 period {}: {} Điểm", dataId, periodCode, actualValue);
                    }
                } else {
                    jdbcTemplate.update(
                        "INSERT INTO kpi_data_points (kpi_id, period_id, actual_value, updated_at, status_id, notes, " +
                        "entry_source, updated_by_system, is_auto_locked) VALUES (?, ?, ?, GETDATE(), ?, ?, 'AUTOMATED_SYNC', 'KpiT107CalculationService', 0)",
                        kpiId, periodId, actualValue, statusId, StudentSurveyKpiSupport.toNVarChar(notes)
                    );
                    dataId = jdbcTemplate.queryForObject(
                        "SELECT TOP 1 data_id FROM kpi_data_points WITH (NOLOCK) WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC",
                        Integer.class, kpiId, periodId
                    );
                    log.info("Inserted new institutional kpi_data_points (data_id: {}) for KPI T1.07 period {}: {} Điểm", dataId, periodCode, actualValue);
                }

                // 2. Upsert assigned department kpi_data_points (respecting approval & lock unless overwriteLocked)
                try {
                    List<String> assignedDeptIds = jdbcTemplate.queryForList(
                        "SELECT DISTINCT department_id FROM kpi_assignments WITH (NOLOCK) WHERE kpi_id = ? AND department_id IS NOT NULL OPTION (MAXDOP 1)",
                        String.class, kpiId
                    );
                    for (String deptId : assignedDeptIds) {
                        if (deptId == null || deptId.trim().isEmpty() || "null".equalsIgnoreCase(deptId.trim())) {
                            continue;
                        }
                        List<Map<String, Object>> deptRows = jdbcTemplate.queryForList(
                            "SELECT TOP 1 data_id, is_auto_locked, is_approved FROM kpi_data_points WITH (NOLOCK) " +
                            "WHERE kpi_id = ? AND period_id = ? AND department_id = ? ORDER BY data_id DESC OPTION (MAXDOP 1)",
                            kpiId, periodId, deptId
                        );
                        if (!deptRows.isEmpty()) {
                            Map<String, Object> dRow = deptRows.get(0);
                            if (isFlagTrue(dRow.get("is_approved"))) {
                                continue;
                            }
                            boolean dLocked = isFlagTrue(dRow.get("is_auto_locked"));
                            if (!dLocked) {
                                jdbcTemplate.update(
                                    "UPDATE kpi_data_points SET actual_value = ?, updated_at = GETDATE(), status_id = ?, notes = ?, " +
                                    "entry_source = 'AUTOMATED_SYNC', updated_by_system = 'KpiT107CalculationService' " +
                                    "WHERE data_id = ? AND (is_auto_locked = 0 OR is_auto_locked IS NULL)",
                                    actualValue, statusId, StudentSurveyKpiSupport.toNVarChar(notes), dRow.get("data_id")
                                );
                            } else if (overwriteLocked) {
                                jdbcTemplate.update(
                                    "UPDATE kpi_data_points SET actual_value = ?, updated_at = GETDATE(), status_id = ?, notes = ?, " +
                                    "entry_source = 'AUTOMATED_SYNC', updated_by_system = 'KpiT107CalculationService', " +
                                    "is_auto_locked = 0, locked_at = NULL, locked_by = NULL WHERE data_id = ?",
                                    actualValue, statusId, StudentSurveyKpiSupport.toNVarChar(notes), dRow.get("data_id")
                                );
                            }
                        } else {
                            jdbcTemplate.update(
                                "INSERT INTO kpi_data_points (kpi_id, period_id, department_id, actual_value, updated_at, status_id, notes, " +
                                "entry_source, updated_by_system, is_auto_locked) VALUES (?, ?, ?, ?, GETDATE(), ?, ?, 'AUTOMATED_SYNC', 'KpiT107CalculationService', 0)",
                                kpiId, periodId, deptId, actualValue, statusId, StudentSurveyKpiSupport.toNVarChar(notes)
                            );
                        }
                    }
                } catch (Exception exDept) {
                    log.warn("Notice syncing department-specific data points for T1.07: {}", exDept.getMessage());
                }

                // 3. Upsert ONE detail record per (period_id, campaign_id) into kpi_t107_survey_details
                for (CampaignItemResult cr : pData.campaignResults) {
                    upsertDetailRecord(periodId, periodCode, cr);
                }

                JSONArray campaignIdsArr = new JSONArray();
                for (CampaignItemResult cr : pData.campaignResults) {
                    campaignIdsArr.put(cr.campaignId);
                }

                JSONObject pObj = new JSONObject();
                pObj.put("period_id", periodId);
                pObj.put("period_code", periodCode);
                pObj.put("actual_value", actualValue);
                pObj.put("total_respondents", totalResp);
                pObj.put("campaign_count", pData.campaignResults.size());
                pObj.put("campaign_ids", campaignIdsArr);
                pObj.put("notes", notes);
                processedPeriods.put(pObj);
            }

            jdbcTemplate.update(
                "UPDATE kpi_assignments SET last_synced_at = GETDATE(), sync_status = 'SUCCESS', sync_error_log = NULL " +
                "WHERE kpi_id = ? AND update_mode = 'AUTOMATED'",
                kpiId
            );

            result.put("status", "SUCCESS");
            result.put("kpi_code", KPI_CODE);
            result.put("processed_periods", processedPeriods);
            result.put("total_periods_updated", processedPeriods.length());

            if (processedPeriods.length() > 0) {
                JSONObject latestPeriodObj = processedPeriods.getJSONObject(processedPeriods.length() - 1);
                result.put("actual_value", latestPeriodObj.optDouble("actual_value"));
                result.put("notes", latestPeriodObj.optString("notes"));
                result.put("period_id", latestPeriodObj.optInt("period_id"));
                result.put("period_code", latestPeriodObj.optString("period_code"));
            }

            if (kpiExtendService != null) {
                kpiExtendService.invalidateKpisWithAssignmentsCache();
            }

        } catch (Exception e) {
            log.error("Error calculating KPI T1.07: ", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi tính toán KPI T1.07: " + e.getMessage());

            try {
                jdbcTemplate.update(
                    "UPDATE kpi_assignments SET last_synced_at = GETDATE(), sync_status = 'ERROR', sync_error_log = ? " +
                    "WHERE kpi_id = (SELECT TOP 1 kpi_id FROM kpi_definitions WHERE kpi_code = 'T1.07') AND update_mode = 'AUTOMATED'",
                    StudentSurveyKpiSupport.toNVarChar(e.getMessage())
                );
            } catch (Exception ignored) {}
        }

        return result;
    }

    /**
     * Strictly scans S-Link surveys whose title starts with the configured prefix,
     * excluding MANUAL_EXCEL uploads and ignored surveys.
     */
    public List<Map<String, Object>> findMatchingSurveys() {
        String cleanPrefix = StudentSurveyKpiSupport.decodePropertyUtf8(
            surveyPrefix != null ? surveyPrefix.trim() : ""
        );
        if (cleanPrefix.isEmpty()) {
            return Collections.emptyList();
        }
        String sql = "SELECT id, title, is_active, input_method " +
                     "FROM dbo.surveys WITH (NOLOCK) " +
                     "WHERE title LIKE ? " +
                     "  AND ISNULL(input_method, '') <> 'MANUAL_EXCEL' " +
                     "  AND (is_ignored = 0 OR is_ignored IS NULL) " +
                     "ORDER BY created_at DESC OPTION (MAXDOP 1)";
        return jdbcTemplate.queryForList(sql, StudentSurveyKpiSupport.toNVarChar(cleanPrefix + "%"));
    }

    /**
     * Option C: Bulk-loads ALL Likert matrix questions (GridSingleChoice / GridMultipleChoice)
     * plus their matrix rows and columns in 3 VARCHAR-casted FORCE ORDER queries (no N+1).
     */
    public List<QuestionMeta> findTargetQuestions(String surveyId) {
        String qSql = "SELECT q.id, q.block_id, q.question_type, q.content " +
                      "FROM dbo.survey_blocks b WITH (NOLOCK) " +
                      "INNER JOIN dbo.survey_questions q WITH (NOLOCK) ON q.block_id = b.id " +
                      "WHERE b.survey_id = CAST(? AS VARCHAR(100)) " +
                      "  AND q.question_type IN ('GridSingleChoice', 'GridMultipleChoice') " +
                      "ORDER BY b.id, q.id OPTION (FORCE ORDER, MAXDOP 1)";
        List<Map<String, Object>> qRows = jdbcTemplate.queryForList(qSql, surveyId);
        if (qRows == null || qRows.isEmpty()) {
            return Collections.emptyList();
        }

        String rSql = "SELECT r.question_id, r.id, r.content " +
                      "FROM dbo.survey_blocks b WITH (NOLOCK) " +
                      "INNER JOIN dbo.survey_questions q WITH (NOLOCK) ON q.block_id = b.id " +
                      "INNER JOIN dbo.question_matrix_rows r WITH (NOLOCK) ON r.question_id = q.id " +
                      "WHERE b.survey_id = CAST(? AS VARCHAR(100)) " +
                      "  AND q.question_type IN ('GridSingleChoice', 'GridMultipleChoice') " +
                      "ORDER BY r.question_id, r.id OPTION (FORCE ORDER, MAXDOP 1)";
        List<Map<String, Object>> rRows = jdbcTemplate.queryForList(rSql, surveyId);
        Map<String, Map<String, String>> rowsByQuestion = new HashMap<>();
        if (rRows != null) {
            for (Map<String, Object> mr : rRows) {
                String qId = (String) mr.get("question_id");
                String rId = (String) mr.get("id");
                String rContent = (String) mr.get("content");
                if (qId != null && rId != null) {
                    rowsByQuestion.computeIfAbsent(qId, k -> new LinkedHashMap<>()).put(rId, rContent);
                }
            }
        }

        String cSql = "SELECT c.question_id, c.id, c.content " +
                      "FROM dbo.survey_blocks b WITH (NOLOCK) " +
                      "INNER JOIN dbo.survey_questions q WITH (NOLOCK) ON q.block_id = b.id " +
                      "INNER JOIN dbo.question_matrix_cols c WITH (NOLOCK) ON c.question_id = q.id " +
                      "WHERE b.survey_id = CAST(? AS VARCHAR(100)) " +
                      "  AND q.question_type IN ('GridSingleChoice', 'GridMultipleChoice') " +
                      "ORDER BY c.question_id, c.id OPTION (FORCE ORDER, MAXDOP 1)";
        List<Map<String, Object>> cRows = jdbcTemplate.queryForList(cSql, surveyId);
        Map<String, Map<String, String>> colsByQuestion = new HashMap<>();
        if (cRows != null) {
            for (Map<String, Object> mc : cRows) {
                String qId = (String) mc.get("question_id");
                String cId = (String) mc.get("id");
                String cContent = (String) mc.get("content");
                if (qId != null && cId != null) {
                    colsByQuestion.computeIfAbsent(qId, k -> new LinkedHashMap<>()).put(cId, cContent);
                }
            }
        }

        List<QuestionMeta> results = new ArrayList<>(qRows.size());
        for (Map<String, Object> row : qRows) {
            String qId = (String) row.get("id");
            String qType = (String) row.get("question_type");
            String content = (String) row.get("content");
            results.add(new QuestionMeta(
                qId,
                qType,
                content,
                rowsByQuestion.getOrDefault(qId, new LinkedHashMap<>()),
                colsByQuestion.getOrDefault(qId, new LinkedHashMap<>())
            ));
        }
        return results;
    }

    /**
     * Calculates combined Likert 1–5 ratings across all target matrix questions in a campaign.
     * - Streams answers via forced IX_survey_responses_campaign_id -> IX_answers_response_id seek.
     * - Filters target question IDs in Java (avoids implicit NVARCHAR conversion / bad IN plans).
     * - Deduplicates respondents by response_id across all questions.
     * - Reconciles raw Mongo idHang against MD5-hashed question_matrix_rows.id using normalized textHang.
     */
    public CampaignCalculationResult calculateCampaignAllLikertScores(
            String surveyId, String campaignId, List<QuestionMeta> targetQuestions) {
        if (targetQuestions == null || targetQuestions.isEmpty()) {
            return new CampaignCalculationResult(0, 0, 0.0, 0.0, Collections.emptyList());
        }

        long startMs = System.currentTimeMillis();
        Map<String, QuestionMeta> questionMetaById = new LinkedHashMap<>();
        Map<String, Map<String, String>> rowTextLookupByQuestion = new LinkedHashMap<>();
        Map<String, Map<String, CriterionBreakdownEntry>> criteriaByQuestion = new LinkedHashMap<>();

        for (QuestionMeta qm : targetQuestions) {
            questionMetaById.put(qm.questionId, qm);

            Map<String, String> textToRowId = new HashMap<>();
            Map<String, CriterionBreakdownEntry> critMap = new LinkedHashMap<>();
            if (qm.matrixRows != null) {
                for (Map.Entry<String, String> e : qm.matrixRows.entrySet()) {
                    String rowId = e.getKey();
                    String rowText = e.getValue();
                    String norm = normalizeRowKey(rowText);
                    if (!norm.isEmpty()) {
                        textToRowId.putIfAbsent(norm, rowId);
                    }
                    critMap.put(rowId, new CriterionBreakdownEntry(qm.questionId, qm.content, rowId, rowText));
                }
            }
            rowTextLookupByQuestion.put(qm.questionId, textToRowId);
            criteriaByQuestion.put(qm.questionId, critMap);
        }

        String sql = "SELECT r.id AS response_id, a.question_id, a.choices " +
                     "FROM dbo.survey_responses r WITH (NOLOCK) " +
                     "INNER JOIN dbo.survey_response_answers a WITH (NOLOCK) ON a.response_id = r.id " +
                     "WHERE r.campaign_id = CAST(? AS VARCHAR(100)) " +
                     "  AND a.choices IS NOT NULL " +
                     "  AND LEFT(a.choices, 2) = '[{' " +
                     "OPTION (FORCE ORDER, MAXDOP 1)";

        Set<String> distinctRespondentIds = new HashSet<>();
        double[] overallSum = new double[]{0.0};
        int[] totalItemRatings = new int[]{0};

        PreparedStatementCreator psc = con -> {
            java.sql.PreparedStatement ps = con.prepareStatement(sql);
            ps.setQueryTimeout(60);
            ps.setFetchSize(500);
            ps.setString(1, campaignId);
            return ps;
        };

        ResultSetExtractor<Void> rse = rs -> {
            while (rs.next()) {
                String questionId = rs.getString("question_id");
                if (questionId == null) continue;
                QuestionMeta qMeta = questionMetaById.get(questionId);
                if (qMeta == null) continue;

                String choicesJson = rs.getString("choices");
                if (choicesJson == null || choicesJson.trim().isEmpty()) {
                    continue;
                }
                String responseId = rs.getString("response_id");

                Map<String, String> textToRowId = rowTextLookupByQuestion.get(questionId);
                Map<String, CriterionBreakdownEntry> critMap = criteriaByQuestion.get(questionId);

                try {
                    JSONArray arr = new JSONArray(choicesJson);
                    if (arr.length() == 0) continue;

                    boolean hasValidItem = false;
                    for (int j = 0; j < arr.length(); j++) {
                        JSONObject item = arr.optJSONObject(j);
                        if (item == null) continue;

                        String textCot = item.optString("textCot", null);
                        String idCot = item.optString("idCot", null);
                        String idHang = item.optString("idHang", null);
                        String textHang = item.optString("textHang", null);

                        Double score = StudentSurveyKpiSupport.parseLikertScore(textCot, idCot, qMeta.matrixCols);
                        if (score == null || score < 1.0 || score > 5.0) {
                            continue;
                        }

                        // Reconcile raw Mongo idHang with MD5-hashed question_matrix_rows.id via normalized textHang
                        String critKey;
                        if (idHang != null && !idHang.isEmpty() && qMeta.matrixRows != null && qMeta.matrixRows.containsKey(idHang)) {
                            critKey = idHang;
                        } else if (textHang != null && !textHang.trim().isEmpty()) {
                            String normText = normalizeRowKey(textHang);
                            if (textToRowId != null && textToRowId.containsKey(normText)) {
                                critKey = textToRowId.get(normText);
                            } else {
                                critKey = textHang.trim();
                            }
                        } else if (idHang != null && !idHang.isEmpty()) {
                            critKey = idHang;
                        } else {
                            critKey = "item_" + j;
                        }

                        final String finalCritKey = critKey;
                        final String finalCritName = (textHang != null && !textHang.trim().isEmpty())
                                ? textHang.trim()
                                : finalCritKey;
                        CriterionBreakdownEntry entry = critMap.computeIfAbsent(
                            finalCritKey,
                            k -> new CriterionBreakdownEntry(qMeta.questionId, qMeta.content, finalCritKey, finalCritName)
                        );
                        entry.stats.addScore(score);

                        overallSum[0] += score;
                        totalItemRatings[0]++;
                        hasValidItem = true;
                    }

                    if (hasValidItem && responseId != null && !responseId.isEmpty()) {
                        distinctRespondentIds.add(responseId);
                    }
                } catch (Exception ignored) {}
            }
            return null;
        };

        jdbcTemplate.query(psc, rse);

        List<CriterionBreakdownEntry> breakdownEntries = new ArrayList<>();
        for (Map<String, CriterionBreakdownEntry> critMap : criteriaByQuestion.values()) {
            for (CriterionBreakdownEntry entry : critMap.values()) {
                if (entry.stats.count > 0) {
                    breakdownEntries.add(entry);
                }
            }
        }

        double overallAvg = totalItemRatings[0] > 0
                ? BigDecimal.valueOf(overallSum[0] / totalItemRatings[0]).setScale(2, RoundingMode.HALF_UP).doubleValue()
                : 0.0;

        long elapsedMs = System.currentTimeMillis() - startMs;
        log.info("T1.07 campaign {} calculated in {} ms ({} respondents, {} item ratings, avg={})",
                campaignId, elapsedMs, distinctRespondentIds.size(), totalItemRatings[0], overallAvg);

        return new CampaignCalculationResult(
            distinctRespondentIds.size(), totalItemRatings[0], overallAvg, overallSum[0], breakdownEntries
        );
    }

    public JSONObject getBreakdown(String periodCode) {
        return support.getBreakdown(DETAIL_TABLE, KPI_CODE, periodCode);
    }

    private void upsertDetailRecord(int periodId, String periodCode, CampaignItemResult cr) {
        try {
            JSONArray itemsJson = new JSONArray();
            for (CriterionBreakdownEntry entry : cr.calcResult.criteriaBreakdown) {
                JSONObject cObj = new JSONObject();
                cObj.put("question_id", entry.questionId);
                cObj.put("question_title", entry.questionTitle);
                cObj.put("id", entry.stats.id);
                cObj.put("name", entry.stats.name);
                cObj.put("average_score", entry.stats.getAverage());
                cObj.put("total_ratings", entry.stats.count);
                cObj.put("distribution", entry.stats.distribution);
                itemsJson.put(cObj);
            }

            String itemsJsonStr = itemsJson.toString();
            String combinedQuestionId = "ALL_LIKERT_MATRIX";
            String combinedQuestionTitle = "Tất cả nhóm tiêu chí khảo sát CTĐT (" + cr.questionCount + " nhóm)";

            Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM " + DETAIL_TABLE + " WITH (NOLOCK) WHERE period_id = ? AND campaign_id = CAST(? AS VARCHAR(100))",
                Integer.class, periodId, cr.campaignId
            );

            if (count != null && count > 0) {
                String updateSql = "UPDATE " + DETAIL_TABLE + " SET " +
                        "period_code = ?, survey_id = ?, survey_title = ?, campaign_title = ?, " +
                        "question_id = ?, question_title = ?, total_respondents = ?, average_score = ?, " +
                        "items_breakdown_json = ?, campaign_status = ?, calculated_at = SYSDATETIME() " +
                        "WHERE period_id = ? AND campaign_id = CAST(? AS VARCHAR(100))";
                jdbcTemplate.update(
                    updateSql, periodCode, cr.surveyId,
                    StudentSurveyKpiSupport.toNVarChar(cr.surveyTitle),
                    StudentSurveyKpiSupport.toNVarChar(cr.campaignTitle),
                    combinedQuestionId,
                    StudentSurveyKpiSupport.toNVarChar(combinedQuestionTitle),
                    cr.calcResult.totalRespondents,
                    cr.calcResult.overallAverage,
                    StudentSurveyKpiSupport.toNVarChar(itemsJsonStr),
                    cr.campaignStatus, periodId, cr.campaignId
                );
            } else {
                String insertSql = "INSERT INTO " + DETAIL_TABLE + " " +
                        "(period_id, period_code, survey_id, survey_title, campaign_id, campaign_title, " +
                        "question_id, question_title, total_respondents, average_score, items_breakdown_json, campaign_status, calculated_at) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, SYSDATETIME())";
                jdbcTemplate.update(
                    insertSql, periodId, periodCode, cr.surveyId,
                    StudentSurveyKpiSupport.toNVarChar(cr.surveyTitle),
                    cr.campaignId,
                    StudentSurveyKpiSupport.toNVarChar(cr.campaignTitle),
                    combinedQuestionId,
                    StudentSurveyKpiSupport.toNVarChar(combinedQuestionTitle),
                    cr.calcResult.totalRespondents,
                    cr.calcResult.overallAverage,
                    StudentSurveyKpiSupport.toNVarChar(itemsJsonStr),
                    cr.campaignStatus
                );
            }
        } catch (Exception e) {
            log.warn("Error upserting T1.07 detail record for campaign {}: {}", cr.campaignId, e.getMessage());
        }
    }

    /**
     * Strictly resolves which cycle (TERM_YYYY-YYYY_HKx) a survey campaign ("Đợt") belongs to.
     *
     * Rules (never falls back to current wall-clock date):
     * 1. Explicit semester + academic year metadata (semester_code / semester_name / title):
     *    delegate to StudentSurveyKpiSupport.resolvePeriodForCampaign(..., null, KPI_CODE).
     * 2. No explicit semester metadata, but start_time or end_time present:
     *    - When targeted with [targetStartDate, targetEndDate]: match only if the campaign's
     *      reference date (start_time, or end_time if start_time is null) lies inside
     *      [targetStartDate, targetEndDate].
     *    - Otherwise: lookup dbo.period_instances WHERE cycle_id = ? AND ? BETWEEN start_date AND end_date
     *      using the campaign's own date; if absent, delegate with the campaign's own date.
     * 3. Neither explicit semester metadata nor start_time/end_time: return null and warn
     *    so dateless campaigns are never misattributed to the wrong cycle.
     */
    PeriodResolution resolveCampaignPeriodStrict(Map<String, Object> cRow,
                                                 int cycleId,
                                                 LocalDate targetStartDate,
                                                 LocalDate targetEndDate,
                                                 Integer targetPeriodId,
                                                 String targetPeriodCode) {
        if (cRow == null) return null;
        String campaignId = cRow.get("id") != null ? cRow.get("id").toString() : "";
        String semCode = cRow.get("semester_code") != null ? cRow.get("semester_code").toString().trim() : "";
        String semName = cRow.get("semester_name") != null ? cRow.get("semester_name").toString().trim() : "";
        String title = cRow.get("title") != null ? cRow.get("title").toString().trim() : "";
        Timestamp startTime = (Timestamp) cRow.get("start_time");
        Timestamp endTime = (Timestamp) cRow.get("end_time");

        // Rule 1: Explicit semester + academic year metadata takes precedence
        if (hasExplicitSemesterMetadata(semCode, semName, title)) {
            return support.resolvePeriodForCampaign(cRow, cycleId, null, KPI_CODE);
        }

        // Rule 2: Date-only campaign — must rely strictly on the campaign's own start_time / end_time
        LocalDate campStart = toLocalDate(startTime);
        LocalDate campEnd = toLocalDate(endTime);
        LocalDate campRefDate = campStart != null ? campStart : campEnd;
        if (campRefDate == null) {
            // Rule 3: No explicit semester metadata and no dates -> skip safely
            log.warn("Skipping T1.07 campaign {} ({}) without semester metadata or start/end dates.", campaignId, title);
            return null;
        }

        boolean hasTargetRange = targetStartDate != null && targetEndDate != null;
        if (hasTargetRange) {
            boolean insideTarget = !campRefDate.isBefore(targetStartDate) && !campRefDate.isAfter(targetEndDate);
            if (!insideTarget) {
                return null;
            }
            if (targetPeriodId != null && targetPeriodId > 0 && targetPeriodCode != null) {
                return new PeriodResolution(targetPeriodId, targetPeriodCode);
            }
        }

        // Non-targeted (or targeted without resolved targetId/code): match period_instances by campaign's own date
        try {
            List<Map<String, Object>> pRows = jdbcTemplate.queryForList(
                "SELECT TOP 1 period_id, period_code FROM dbo.period_instances WITH (NOLOCK) " +
                "WHERE cycle_id = ? AND ? BETWEEN start_date AND end_date ORDER BY start_date DESC",
                cycleId, java.sql.Date.valueOf(campRefDate)
            );
            if (!pRows.isEmpty()) {
                int pId = StudentSurveyKpiSupport.toInt(pRows.get(0).get("period_id"), 0);
                String pCode = pRows.get(0).get("period_code") != null ? pRows.get(0).get("period_code").toString().trim() : null;
                if (pId > 0 && pCode != null && !pCode.isEmpty()) {
                    return new PeriodResolution(pId, pCode);
                }
            }
        } catch (Exception ex) {
            log.warn("Notice resolving period_instances by campaign date {} for {}: {}", campRefDate, campaignId, ex.getMessage());
        }

        Date fallbackCampDate = java.util.Date.from(campRefDate.atStartOfDay(ZoneId.systemDefault()).toInstant());
        return support.resolvePeriodForCampaign(cRow, cycleId, fallbackCampDate, KPI_CODE);
    }

    static boolean hasExplicitSemesterMetadata(String semCode, String semName, String title) {
        if (semCode != null && !semCode.isEmpty()) {
            if (EXPLICIT_TERM_CODE_PATTERN.matcher(semCode).matches()
                || COMPACT_SEM_CODE_PATTERN.matcher(semCode).matches()) {
                return true;
            }
        }
        String combined = String.format("%s %s %s",
            title != null ? title : "",
            semName != null ? semName : "",
            semCode != null ? semCode : "");
        return SEMESTER_TEXT_PATTERN.matcher(combined).find()
            && YEAR_RANGE_TEXT_PATTERN.matcher(combined).find();
    }

    private static LocalDate toLocalDate(Object dateObj) {
        if (dateObj == null) return null;
        if (dateObj instanceof LocalDate) return (LocalDate) dateObj;
        if (dateObj instanceof java.sql.Date) return ((java.sql.Date) dateObj).toLocalDate();
        if (dateObj instanceof Timestamp) return ((Timestamp) dateObj).toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
        if (dateObj instanceof Date) return ((Date) dateObj).toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
        try {
            String s = dateObj.toString().trim();
            if (s.length() >= 10) return LocalDate.parse(s.substring(0, 10));
        } catch (Exception ignored) {}
        return null;
    }

    static String normalizeRowKey(String text) {
        if (text == null) return "";
        return text.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    private static boolean isFlagTrue(Object obj) {
        if (obj == null) return false;
        if (obj instanceof Boolean) return (Boolean) obj;
        if (obj instanceof Number) return ((Number) obj).intValue() != 0;
        String s = obj.toString().trim();
        return "1".equals(s) || "true".equalsIgnoreCase(s);
    }

    // --- DTOs ---

    public static class CriterionBreakdownEntry {
        public final String questionId;
        public final String questionTitle;
        public final CriterionStats stats;

        public CriterionBreakdownEntry(String questionId, String questionTitle, String criterionId, String criterionName) {
            this.questionId = questionId;
            this.questionTitle = questionTitle;
            this.stats = new CriterionStats(criterionId, criterionName);
        }
    }

    public static class CampaignCalculationResult {
        public final int totalRespondents;
        public final int totalItemRatings;
        public final double overallAverage;
        public final double overallSum;
        public final List<CriterionBreakdownEntry> criteriaBreakdown;

        public CampaignCalculationResult(int totalRespondents, int totalItemRatings,
                                         double overallAverage, double overallSum,
                                         List<CriterionBreakdownEntry> criteriaBreakdown) {
            this.totalRespondents = totalRespondents;
            this.totalItemRatings = totalItemRatings;
            this.overallAverage = overallAverage;
            this.overallSum = overallSum;
            this.criteriaBreakdown = criteriaBreakdown;
        }
    }

    private static class CampaignItemResult {
        final String surveyId;
        final String surveyTitle;
        final String campaignId;
        final String campaignTitle;
        final int questionCount;
        final String campaignStatus;
        final CampaignCalculationResult calcResult;

        CampaignItemResult(String surveyId, String surveyTitle, String campaignId, String campaignTitle,
                           int questionCount, String campaignStatus, CampaignCalculationResult calcResult) {
            this.surveyId = surveyId;
            this.surveyTitle = surveyTitle;
            this.campaignId = campaignId;
            this.campaignTitle = campaignTitle;
            this.questionCount = questionCount;
            this.campaignStatus = campaignStatus;
            this.calcResult = calcResult;
        }
    }

    private static class PeriodCampaignData {
        final int periodId;
        final String periodCode;
        final List<CampaignItemResult> campaignResults = new ArrayList<>();

        PeriodCampaignData(int periodId, String periodCode) {
            this.periodId = periodId;
            this.periodCode = periodCode;
        }

        void addCampaignResult(String surveyId, String surveyTitle, String campaignId, String campaignTitle,
                               int questionCount, String campaignStatus, CampaignCalculationResult calcResult) {
            campaignResults.add(new CampaignItemResult(surveyId, surveyTitle, campaignId, campaignTitle, questionCount, campaignStatus, calcResult));
        }

        int getTotalRespondents() {
            int sum = 0;
            for (CampaignItemResult cr : campaignResults) sum += cr.calcResult.totalRespondents;
            return sum;
        }

        double getOverallAverageScore() {
            double totalScoreSum = 0.0;
            int totalRatings = 0;
            for (CampaignItemResult cr : campaignResults) {
                totalScoreSum += cr.calcResult.overallSum;
                totalRatings += cr.calcResult.totalItemRatings;
            }
            if (totalRatings == 0) return 0.0;
            return BigDecimal.valueOf(totalScoreSum / totalRatings).setScale(2, RoundingMode.HALF_UP).doubleValue();
        }
    }
}
