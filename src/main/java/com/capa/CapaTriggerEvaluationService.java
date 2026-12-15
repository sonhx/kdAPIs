package com.capa;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import com.capa.dto.CapaDto;
import com.course.CourseTestResultService;
import com.notification.NotificationExtend;
import com.surveycomments.classify.ClassificationResult;
import com.surveycomments.classify.ClassificationResult.ThemeResult;
import com.surveycomments.run.Run;
import com.surveycomments.run.RunRepository;
import com.surveycomments.run.RunStatus;

/**
 * CapaTriggerEvaluationService — Core automated CAPA threshold evaluation engine.
 * Evaluates KPI indicators (with per-KPI overrides), 8-Dimension vertices,
 * Course survey satisfaction & exam fail rates, Survey campaign/block/question stats,
 * and AI survey comment negative clusters, then dispatches per-severity actions
 * (NOTIFY_ONLY | CREATE_RQ | AUTO_CAPA) with deduplication & cooldown protection.
 */
@Service
public class CapaTriggerEvaluationService {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private CapaTriggerConfigService configService;

    @Autowired
    private CapaRequestService capaRequestService;

    @Autowired
    private CapaExtend capaExtend;

    @Autowired(required = false)
    private NotificationExtend notificationExtend;

    @Autowired(required = false)
    private CourseTestResultService courseTestResultService;

    @Autowired(required = false)
    private RunRepository surveyCommentRunRepository;

    private static final Map<String, String[]> THEME_ROUTING = new HashMap<>();
    static {
        THEME_ROUTING.put("curriculum", new String[]{"Phòng Đào tạo", "Đào tạo & Giảng dạy"});
        THEME_ROUTING.put("teaching_methods", new String[]{"Phòng Đào tạo", "Đào tạo & Giảng dạy"});
        THEME_ROUTING.put("grading_assessment", new String[]{"Phòng Khảo thí", "Khảo thí & Điểm số"});
        THEME_ROUTING.put("instructor_attitude", new String[]{"Phòng Đào tạo", "Đào tạo & Giảng dạy"});
        THEME_ROUTING.put("facilities", new String[]{"Phòng Quản trị", "Cơ sở vật chất & Trang thiết bị"});
        THEME_ROUTING.put("equipment_lab", new String[]{"Phòng Quản trị", "Cơ sở vật chất & Trang thiết bị"});
        THEME_ROUTING.put("schedule", new String[]{"Phòng Đào tạo", "Đào tạo & Giảng dạy"});
        THEME_ROUTING.put("it_systems", new String[]{"Trung tâm CNTT", "Hệ thống CNTT & Phần mềm"});
        THEME_ROUTING.put("tuition_fees", new String[]{"Phòng Tài chính Kế toán", "Quy trình & Thủ tục hành chính"});
        THEME_ROUTING.put("admin_services", new String[]{"Phòng Công tác Chính trị & CTSV", "Quy trình & Thủ tục hành chính"});
        THEME_ROUTING.put("campus_life", new String[]{"Phòng Công tác Chính trị & CTSV", "Công tác sinh viên & Ký túc xá"});
        THEME_ROUTING.put("internship_career", new String[]{"Phòng Công tác Chính trị & CTSV", "Công tác sinh viên & Ký túc xá"});
    }

    // =========================================================================
    // PURE EVALUATION HELPERS (UNIT-TESTABLE)
    // =========================================================================

    /**
     * Evaluates a metric value against warning/critical thresholds.
     *
     * @param actual            Actual observed value
     * @param target            Target value (required when comparisonMode == PCT_OF_TARGET)
     * @param comparisonMode    "PCT_OF_TARGET" or "ABSOLUTE"
     * @param direction         "HIGHER_IS_BETTER" or "LOWER_IS_BETTER"
     * @param warningThreshold  Threshold for WARNING severity
     * @param criticalThreshold Threshold for CRITICAL severity
     * @return "CRITICAL", "WARNING", or "OK"
     */
    public static String evaluateMetricSeverity(
            double actual,
            Double target,
            String comparisonMode,
            String direction,
            Double warningThreshold,
            Double criticalThreshold
    ) {
        double metricValue = actual;
        if ("PCT_OF_TARGET".equalsIgnoreCase(comparisonMode)) {
            if (target == null || target <= 0.0) {
                return "OK";
            }
            metricValue = (actual / target) * 100.0;
        }

        boolean lowerIsBetter = "LOWER_IS_BETTER".equalsIgnoreCase(direction);
        if (lowerIsBetter) {
            if (criticalThreshold != null && metricValue >= criticalThreshold) return "CRITICAL";
            if (warningThreshold != null && metricValue >= warningThreshold) return "WARNING";
            return "OK";
        } else {
            if (criticalThreshold != null && metricValue < criticalThreshold) return "CRITICAL";
            if (warningThreshold != null && metricValue < warningThreshold) return "WARNING";
            return "OK";
        }
    }

    /**
     * Resolves the Admin-configured action for a given breach severity.
     */
    public static String resolveActionForSeverity(String severity, String warningAction, String criticalAction) {
        if ("CRITICAL".equalsIgnoreCase(severity)) {
            return CapaTriggerConfigService.normalizeAction(criticalAction);
        }
        if ("WARNING".equalsIgnoreCase(severity)) {
            return CapaTriggerConfigService.normalizeAction(warningAction);
        }
        return "NONE";
    }

    /**
     * Evaluates course risk using Admin-configurable satisfaction & fail-rate thresholds,
     * preserving the Escalation-Only model and minSampleSize statistical guard.
     */
    public static String evaluateCourseRiskSeverity(
            Double failRate,
            Double satisfactionPct,
            int responseCount,
            int minSampleSize,
            Double satWarnThreshold,
            Double satCritThreshold,
            Double failWarnThreshold,
            Double failCritThreshold
    ) {
        String sev = "OK";
        if (failRate != null) {
            if (failCritThreshold != null && failRate >= failCritThreshold) {
                sev = "CRITICAL";
            } else if (failWarnThreshold != null && failRate >= failWarnThreshold) {
                sev = "WARNING";
            }
        }
        if (satisfactionPct != null && responseCount >= minSampleSize) {
            if (satCritThreshold != null && satisfactionPct < satCritThreshold) {
                sev = "CRITICAL";
            } else if (satWarnThreshold != null && satisfactionPct < satWarnThreshold && "OK".equals(sev)) {
                sev = "WARNING";
            }
        }
        return sev;
    }

    // =========================================================================
    // SCHEDULED & ON-DEMAND SCANNER
    // =========================================================================

    @Scheduled(cron = "0 15 */6 * * ?")
    public void scheduledEvaluationScan() {
        try {
            Map<String, JSONObject> configs = configService.getDomainConfigMap();
            JSONObject globalCfg = configs.get("GLOBAL");
            if (globalCfg != null && !globalCfg.optBoolean("is_enabled", true)) {
                System.out.println("[CapaTriggerEvaluationService] Global auto-trigger is OFF. Skipping scheduled scan.");
                return;
            }
            JSONObject summary = runEvaluationScan(false, "SYSTEM_SCHEDULER", "ALL");
            System.out.println("[CapaTriggerEvaluationService] Scheduled scan finished: " + summary.optJSONObject("summary"));
        } catch (Exception e) {
            System.err.println("[CapaTriggerEvaluationService] Scheduled scan error: " + e.getMessage());
        }
    }

    public JSONObject runEvaluationScan(boolean dryRun, String triggeredBy, String domainFilter) {
        Map<String, JSONObject> configs = configService.getDomainConfigMap();
        Map<String, JSONObject> kpiOverrides = configService.getKpiOverrideMap();
        JSONObject globalCfg = configs.get("GLOBAL");
        boolean globalEnabled = globalCfg == null || globalCfg.optBoolean("is_enabled", true);
        int defaultCooldown = globalCfg != null ? globalCfg.optInt("cooldown_days", 7) : 7;

        List<BreachCandidate> candidates = new ArrayList<>();
        String filter = (domainFilter == null || domainFilter.isBlank()) ? "ALL" : domainFilter.trim().toUpperCase();

        if ("ALL".equals(filter) || "KPI".equals(filter)) {
            JSONObject kpiCfg = configs.get("KPI");
            if (kpiCfg != null && kpiCfg.optBoolean("is_enabled", true)) {
                scanKpiBreaches(kpiCfg, kpiOverrides, candidates);
            }
        }
        if ("ALL".equals(filter) || "VERTEX".equals(filter)) {
            JSONObject vertexCfg = configs.get("VERTEX");
            if (vertexCfg != null && vertexCfg.optBoolean("is_enabled", true)) {
                scanVertexBreaches(vertexCfg, candidates);
            }
        }
        if ("ALL".equals(filter) || "COURSE_RISK".equals(filter)) {
            JSONObject courseCfg = configs.get("COURSE_RISK");
            if (courseCfg != null && courseCfg.optBoolean("is_enabled", true)) {
                scanCourseRiskBreaches(courseCfg, candidates);
            }
        }
        if ("ALL".equals(filter) || "SURVEY_STATS".equals(filter)) {
            JSONObject surveyCfg = configs.get("SURVEY_STATS");
            if (surveyCfg != null && surveyCfg.optBoolean("is_enabled", true)) {
                scanSurveyStatsBreaches(surveyCfg, candidates);
            }
        }
        if ("ALL".equals(filter) || "SURVEY_AI_COMMENTS".equals(filter)) {
            JSONObject aiCfg = configs.get("SURVEY_AI_COMMENTS");
            if (aiCfg != null && aiCfg.optBoolean("is_enabled", true)) {
                scanAiCommentBreaches(aiCfg, candidates);
            }
        }

        int createdRq = 0;
        int createdCapa = 0;
        int notifyOnly = 0;
        int skippedDedup = 0;
        JSONArray items = new JSONArray();

        for (BreachCandidate c : candidates) {
            int cooldown = c.cooldownDays > 0 ? c.cooldownDays : defaultCooldown;
            String existingRq = capaRequestService.findOpenRequestCodeBySourceRef(c.triggerKey);
            String existingCapa = capaExtend.findOpenCapaCodeBySourceRef(c.triggerKey);
            boolean inCooldown = configService.isInCooldown(c.triggerKey, cooldown);
            boolean isDuplicate = (existingRq != null || existingCapa != null || inCooldown);

            JSONObject row = new JSONObject();
            row.put("trigger_key", c.triggerKey);
            row.put("source_type", c.sourceType);
            row.put("metric_code", c.metricCode);
            row.put("metric_name", c.metricName);
            row.put("period_code", c.periodCode != null ? c.periodCode : "");
            row.put("department_name", c.departmentName);
            row.put("actual_value", c.actualValue);
            row.put("threshold_value", c.thresholdValue);
            row.put("target_value", c.targetValue != null ? c.targetValue : JSONObject.NULL);
            row.put("unit", c.unit != null ? c.unit : "");
            row.put("sample_size", c.sampleSize != null ? c.sampleSize : JSONObject.NULL);
            row.put("severity", c.severity);
            row.put("planned_action", c.action);
            row.put("is_duplicate", isDuplicate);
            row.put("existing_ref", existingCapa != null ? existingCapa : (existingRq != null ? existingRq : JSONObject.NULL));
            row.put("title", c.title);

            if (isDuplicate) {
                skippedDedup++;
                row.put("execution_status", "SKIPPED_DEDUP");
                items.put(row);
                continue;
            }

            if (dryRun) {
                row.put("execution_status", "DRY_RUN_PREVIEW");
                if ("CREATE_RQ".equals(c.action)) createdRq++;
                else if ("AUTO_CAPA".equals(c.action)) createdCapa++;
                else notifyOnly++;
                items.put(row);
                continue;
            }

            String createdRqCode = null;
            String createdCapaCode = null;
            String execStatus = c.action;

            if ("CREATE_RQ".equals(c.action)) {
                JSONObject rq = capaRequestService.createRequest(
                    c.title,
                    c.categoryName,
                    "CRITICAL".equals(c.severity) ? "CRITICAL" : "HIGH",
                    c.departmentName,
                    c.description,
                    c.suggestion,
                    c.sourceType,
                    c.triggerKey,
                    "Hệ thống ĐBCL Tự động (QA-IMS Engine)",
                    "system@ptit.edu.vn",
                    "Hệ thống tự động",
                    c.historyNote
                );
                if (rq != null) {
                    createdRqCode = rq.optString("request_code", null);
                    createdRq++;
                }
            } else if ("AUTO_CAPA".equals(c.action)) {
                String dueDate = LocalDate.now().plusDays(c.dueDays).toString();
                String capaType = "CRITICAL".equals(c.severity) ? "Khắc phục" : "Phòng ngừa";
                String priorityLabel = "CRITICAL".equals(c.severity) ? "Critical" : "High";
                int newCapaId = capaExtend.createCapa(
                    c.title,
                    c.description,
                    capaType,
                    LocalDate.now().toString(),
                    dueDate,
                    c.departmentName,
                    c.departmentId,
                    priorityLabel,
                    c.capaSourceLabel,
                    c.triggerKey,
                    c.rootCauseHint,
                    c.suggestion,
                    null,
                    triggeredBy != null ? triggeredBy : "SYSTEM_AUTO_TRIGGER"
                );
                if (newCapaId > 0) {
                    CapaDto dto = capaExtend.getCapaById(newCapaId);
                    createdCapaCode = dto != null ? dto.getCapaCode() : ("CAPA-" + newCapaId);
                    createdCapa++;
                }
            } else {
                // NOTIFY_ONLY
                notifyOnly++;
                try {
                    if (notificationExtend != null) {
                        notificationExtend.dispatchNotification(
                            "CAPA_THRESHOLD_ALERT",
                            "KPI",
                            "CRITICAL".equals(c.severity) ? "danger" : "warning",
                            c.title,
                            c.description,
                            "TRUONG_DON_VI",
                            c.departmentId,
                            c.sourceType,
                            c.metricCode,
                            "/capa?tab=dept_inbox",
                            triggeredBy != null ? triggeredBy : "SYSTEM",
                            null
                        );
                    }
                } catch (Exception ignored) {}
            }

            configService.insertTriggerLog(
                c.triggerKey, c.sourceType, c.severity, execStatus,
                c.metricCode, c.metricName, c.periodCode,
                c.departmentId, c.departmentName,
                c.actualValue, c.thresholdValue, c.targetValue, c.sampleSize,
                createdRqCode, createdCapaCode, triggeredBy, c.description
            );

            row.put("execution_status", execStatus);
            row.put("request_code", createdRqCode != null ? createdRqCode : JSONObject.NULL);
            row.put("capa_code", createdCapaCode != null ? createdCapaCode : JSONObject.NULL);
            items.put(row);
        }

        JSONObject summary = new JSONObject();
        summary.put("global_enabled", globalEnabled);
        summary.put("dry_run", dryRun);
        summary.put("total_breaches", candidates.size());
        summary.put("create_rq_count", createdRq);
        summary.put("auto_capa_count", createdCapa);
        summary.put("notify_only_count", notifyOnly);
        summary.put("skipped_dedup_count", skippedDedup);

        JSONObject out = new JSONObject();
        out.put("summary", summary);
        out.put("items", items);
        return out;
    }

    // =========================================================================
    // DOMAIN SCANNERS
    // =========================================================================

    private void scanKpiBreaches(JSONObject kpiCfg, Map<String, JSONObject> overrides, List<BreachCandidate> out) {
        try {
            String sql =
                "WITH ranked AS ( " +
                "  SELECT dp.data_id, dp.kpi_id, k.kpi_code, k.name AS kpi_name, k.category, k.unit, k.target, " +
                "         dp.actual_value, dp.period_id, COALESCE(pi.period_code, CAST(dp.period_id AS NVARCHAR(50))) AS period_code, " +
                "         dp.department_id, COALESCE(o.ten, N'Ban ĐBCL & TTKT') AS dept_name, dp.is_approved, " +
                "         ROW_NUMBER() OVER (PARTITION BY dp.kpi_id, COALESCE(dp.department_id, '') ORDER BY dp.period_id DESC, dp.data_id DESC) AS rn " +
                "  FROM dbo.kpi_data_points dp WITH (NOLOCK) " +
                "  JOIN dbo.kpi_definitions k WITH (NOLOCK) ON k.kpi_id = dp.kpi_id " +
                "  LEFT JOIN dbo.period_instances pi WITH (NOLOCK) ON pi.period_id = dp.period_id " +
                "  LEFT JOIN dbo.orgs o WITH (NOLOCK) ON CAST(o.id AS VARCHAR(100)) = CAST(dp.department_id AS VARCHAR(100)) " +
                "  WHERE dp.actual_value IS NOT NULL AND (k.is_deleted = 0 OR k.is_deleted IS NULL) " +
                ") SELECT * FROM ranked WHERE rn = 1";

            List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql);
            double globalWarn = kpiCfg.optDouble("warning_threshold", 85.0);
            double globalCrit = kpiCfg.optDouble("critical_threshold", 70.0);
            String globalWarnAct = kpiCfg.optString("warning_action", "CREATE_RQ");
            String globalCritAct = kpiCfg.optString("critical_action", "AUTO_CAPA");
            int cooldown = kpiCfg.optInt("cooldown_days", 7);
            int dueWarn = kpiCfg.optInt("due_days_warning", 30);
            int dueCrit = kpiCfg.optInt("due_days_critical", 15);

            for (Map<String, Object> r : rows) {
                String kpiCode = String.valueOf(r.get("kpi_code")).trim().toUpperCase();
                JSONObject ov = overrides.get(kpiCode);
                if (ov != null && !ov.optBoolean("is_enabled", true)) {
                    continue; // Explicitly disabled for this KPI
                }

                boolean reqApproved = ov != null && ov.optBoolean("require_approved_only", false);
                boolean isApproved = Boolean.TRUE.equals(r.get("is_approved")) || "1".equals(String.valueOf(r.get("is_approved")));
                if (reqApproved && !isApproved) continue;

                double actual = ((Number) r.get("actual_value")).doubleValue();
                Double target = null;
                if (r.get("target") != null) {
                    try { target = Double.parseDouble(String.valueOf(r.get("target")).trim()); } catch (Exception ignored) {}
                }

                String compMode = ov != null ? ov.optString("comparison_mode", "PCT_OF_TARGET") : "PCT_OF_TARGET";
                String direction = ov != null ? ov.optString("direction", "HIGHER_IS_BETTER") : ("T1.05".equals(kpiCode) ? "LOWER_IS_BETTER" : "HIGHER_IS_BETTER");
                Double warnT = (ov != null && !ov.isNull("warning_threshold")) ? ov.optDouble("warning_threshold") : globalWarn;
                Double critT = (ov != null && !ov.isNull("critical_threshold")) ? ov.optDouble("critical_threshold") : globalCrit;
                String warnAct = (ov != null && !ov.isNull("warning_action") && !ov.optString("warning_action", "").isBlank())
                        ? ov.optString("warning_action") : globalWarnAct;
                String critAct = (ov != null && !ov.isNull("critical_action") && !ov.optString("critical_action", "").isBlank())
                        ? ov.optString("critical_action") : globalCritAct;

                String severity = evaluateMetricSeverity(actual, target, compMode, direction, warnT, critT);
                if ("OK".equals(severity)) continue;

                String action = resolveActionForSeverity(severity, warnAct, critAct);
                String kpiName = r.get("kpi_name") != null ? r.get("kpi_name").toString() : kpiCode;
                String unit = r.get("unit") != null ? r.get("unit").toString() : "";
                String periodCode = r.get("period_code") != null ? r.get("period_code").toString() : "";
                String deptId = r.get("department_id") != null ? r.get("department_id").toString() : null;
                String deptName = r.get("dept_name") != null ? r.get("dept_name").toString() : "Ban ĐBCL & TTKT";

                double thresholdUsed = "CRITICAL".equals(severity) ? critT : warnT;
                double pctOfTarget = (target != null && target > 0) ? Math.round((actual / target) * 1000.0) / 10.0 : actual;

                BreachCandidate c = new BreachCandidate();
                c.sourceType = "SYSTEM_KPI";
                c.capaSourceLabel = "Cảnh báo KPI tự động";
                c.metricCode = kpiCode;
                c.metricName = kpiName;
                c.periodCode = periodCode;
                c.departmentId = deptId;
                c.departmentName = deptName;
                c.categoryName = mapKpiDimensionToCategory(kpiCode);
                c.actualValue = actual;
                c.targetValue = target;
                c.thresholdValue = thresholdUsed;
                c.unit = unit;
                c.severity = severity;
                c.action = action;
                c.cooldownDays = cooldown;
                c.dueDays = (ov != null && !ov.isNull("due_days_override"))
                        ? ov.optInt("due_days_override", dueCrit)
                        : ("CRITICAL".equals(severity) ? dueCrit : dueWarn);
                c.triggerKey = "KPI:" + kpiCode + ":" + periodCode + ":" + (deptId != null ? deptId : "ALL");
                c.title = String.format("[Cảnh báo KPI %s] %s (%s) vượt ngưỡng %s kỳ %s",
                        "CRITICAL".equals(severity) ? "NGUY HIỂM" : "CẢNH BÁO",
                        kpiCode, kpiName,
                        "PCT_OF_TARGET".equals(compMode) ? (thresholdUsed + "% mục tiêu") : (thresholdUsed + " " + unit),
                        periodCode);
                c.description = String.format(
                        "Hệ thống tự động phát hiện chỉ số KPI %s (%s) kỳ %s đạt %.2f %s (Mục tiêu: %s %s; Tỷ lệ hoàn thành: %.1f%%). " +
                        "Chế độ đánh giá: %s (%s), ngưỡng kích hoạt: %.2f. Đề nghị đơn vị %s rà soát nguyên nhân và lập kế hoạch khắc phục.",
                        kpiCode, kpiName, periodCode, actual, unit,
                        target != null ? String.format("%.2f", target) : "N/A", unit, pctOfTarget,
                        compMode, direction, thresholdUsed, deptName);
                c.rootCauseHint = "Chỉ số KPI " + kpiCode + " đạt " + actual + " " + unit + " không đạt ngưỡng chuẩn (" + thresholdUsed + ").";
                c.historyNote = "Tự động kích hoạt từ luật ngưỡng KPI (" + (ov != null ? "Ghi đè riêng KPI" : "Cấu hình chung KPI") + ")";
                out.add(c);
            }
        } catch (Exception e) {
            System.err.println("[CapaTriggerEvaluationService] KPI scan notice: " + e.getMessage());
        }
    }

    private void scanVertexBreaches(JSONObject vertexCfg, List<BreachCandidate> out) {
        try {
            String sql =
                "WITH latest_vr AS ( " +
                "  SELECT vr.vertex_id, v.vertex_code, v.vertex_name, vr.period_id, " +
                "         COALESCE(pi.period_code, CAST(vr.period_id AS NVARCHAR(50))) AS period_code, " +
                "         vr.score, vr.calculated_value, vr.target_value, " +
                "         z.warning_min, z.danger_max, " +
                "         ROW_NUMBER() OVER (PARTITION BY vr.vertex_id ORDER BY vr.period_id DESC) AS rn " +
                "  FROM dbo.vertex_results vr WITH (NOLOCK) " +
                "  JOIN dbo.vertices_def v WITH (NOLOCK) ON v.vertex_id = vr.vertex_id " +
                "  LEFT JOIN dbo.period_instances pi WITH (NOLOCK) ON pi.period_id = vr.period_id " +
                "  LEFT JOIN dbo.kpi_vertex_threshold_zones z WITH (NOLOCK) ON z.dimension_code = v.vertex_code " +
                "  WHERE vr.score IS NOT NULL " +
                ") SELECT * FROM latest_vr WHERE rn = 1";

            List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql);
            double defaultWarn = vertexCfg.optDouble("warning_threshold", 85.0);
            double defaultCrit = vertexCfg.optDouble("critical_threshold", 70.0);
            String warnAct = vertexCfg.optString("warning_action", "NOTIFY_ONLY");
            String critAct = vertexCfg.optString("critical_action", "CREATE_RQ");

            for (Map<String, Object> r : rows) {
                String vCode = String.valueOf(r.get("vertex_code")).trim().toUpperCase();
                String vName = r.get("vertex_name") != null ? r.get("vertex_name").toString() : vCode;
                double score = ((Number) r.get("score")).doubleValue();
                double warnT = r.get("warning_min") != null ? ((Number) r.get("warning_min")).doubleValue() : defaultWarn;
                double critT = Math.min(defaultCrit, warnT - 5.0);

                String severity = evaluateMetricSeverity(score, 100.0, "ABSOLUTE", "HIGHER_IS_BETTER", warnT, critT);
                if ("OK".equals(severity)) continue;

                String periodCode = r.get("period_code") != null ? r.get("period_code").toString() : "";
                BreachCandidate c = new BreachCandidate();
                c.sourceType = "SYSTEM_VERTEX";
                c.capaSourceLabel = "Cảnh báo KPI tự động";
                c.metricCode = "DIM-" + vCode;
                c.metricName = "Chiều " + vCode + " – " + vName;
                c.periodCode = periodCode;
                c.departmentName = "Ban ĐBCL & TTKT";
                c.categoryName = mapKpiDimensionToCategory(vCode);
                c.actualValue = score;
                c.targetValue = 100.0;
                c.thresholdValue = "CRITICAL".equals(severity) ? critT : warnT;
                c.unit = "%";
                c.severity = severity;
                c.action = resolveActionForSeverity(severity, warnAct, critAct);
                c.cooldownDays = vertexCfg.optInt("cooldown_days", 14);
                c.dueDays = "CRITICAL".equals(severity) ? vertexCfg.optInt("due_days_critical", 20) : vertexCfg.optInt("due_days_warning", 30);
                c.triggerKey = "VERTEX:" + vCode + ":" + periodCode;
                c.title = String.format("[Cảnh báo 8 Chiều] Chiều %s (%s) đạt %.1f%% (< %.1f%%) kỳ %s",
                        vCode, vName, score, c.thresholdValue, periodCode);
                c.description = String.format(
                        "Điểm tổng hợp Chiều %s (%s) kỳ %s chỉ đạt %.1f%%, thấp hơn ngưỡng %s (%.1f%%). Đề nghị rà soát các chỉ số thành phần gây kéo giảm điểm chiều.",
                        vCode, vName, periodCode, score, severity, c.thresholdValue);
                c.historyNote = "Tự động kích hoạt từ điểm tổng hợp 8 Chiều (Radar Vertex)";
                out.add(c);
            }
        } catch (Exception e) {
            System.err.println("[CapaTriggerEvaluationService] Vertex scan notice: " + e.getMessage());
        }
    }

    private void scanCourseRiskBreaches(JSONObject courseCfg, List<BreachCandidate> out) {
        if (courseTestResultService == null) return;
        try {
            List<String> semesters = courseTestResultService.getAvailableSemesters();
            String latestSem = (semesters != null && !semesters.isEmpty()) ? semesters.get(0) : "ALL";
            List<Map<String, Object>> stats = courseTestResultService.getCourseRiskStats(latestSem);

            int minSample = courseCfg.optInt("min_sample_size", 10);
            double satWarn = courseCfg.optDouble("warning_threshold", 88.0);
            double satCrit = courseCfg.optDouble("critical_threshold", 80.0);
            double failWarn = courseCfg.optDouble("secondary_warn_val", 15.0);
            double failCrit = courseCfg.optDouble("secondary_crit_val", 25.0);
            String warnAct = courseCfg.optString("warning_action", "CREATE_RQ");
            String critAct = courseCfg.optString("critical_action", "AUTO_CAPA");

            for (Map<String, Object> m : stats) {
                Double failRate = m.get("failRate") instanceof Number ? ((Number) m.get("failRate")).doubleValue() : null;
                Double sat = m.get("satisfaction") instanceof Number ? ((Number) m.get("satisfaction")).doubleValue() : null;
                int respCount = m.get("satisfactionResponses") instanceof Number ? ((Number) m.get("satisfactionResponses")).intValue() : 0;

                String severity = evaluateCourseRiskSeverity(failRate, sat, respCount, minSample, satWarn, satCrit, failWarn, failCrit);
                if ("OK".equals(severity)) continue;

                String code = String.valueOf(m.get("code"));
                String name = m.get("name") != null ? m.get("name").toString() : code;
                String dept = m.get("department") != null ? m.get("department").toString() : "Phòng Đào tạo";
                String sem = m.get("semester") != null ? m.get("semester").toString() : latestSem;

                boolean satBreach = (sat != null && respCount >= minSample && sat < satWarn);
                BreachCandidate c = new BreachCandidate();
                c.sourceType = "SYSTEM_COURSE_RISK";
                c.capaSourceLabel = "Rủi ro Học phần tự động";
                c.metricCode = code;
                c.metricName = name;
                c.periodCode = sem;
                c.departmentName = dept;
                c.categoryName = "Đào tạo & Giảng dạy";
                c.actualValue = satBreach ? sat : (failRate != null ? failRate : 0.0);
                c.thresholdValue = satBreach
                        ? ("CRITICAL".equals(severity) ? satCrit : satWarn)
                        : ("CRITICAL".equals(severity) ? failCrit : failWarn);
                c.targetValue = satBreach ? 100.0 : 0.0;
                c.unit = "%";
                c.sampleSize = respCount > 0 ? respCount : null;
                c.severity = severity;
                c.action = resolveActionForSeverity(severity, warnAct, critAct);
                c.cooldownDays = courseCfg.optInt("cooldown_days", 14);
                c.dueDays = "CRITICAL".equals(severity) ? courseCfg.optInt("due_days_critical", 14) : courseCfg.optInt("due_days_warning", 21);
                c.triggerKey = "COURSE_RISK:" + code + ":" + sem;
                c.title = String.format("[Rủi ro Học phần %s] %s – %s (%s)",
                        "CRITICAL".equals(severity) ? "CAO" : "TRUNG BÌNH", code, name, sem);
                c.description = String.format(
                        "Học phần %s (%s) kỳ %s thuộc đơn vị %s vượt ngưỡng rủi ro: Tỷ lệ trượt = %.2f%% (ngưỡng %.0f%%/%.0f%%), " +
                        "Hài lòng khảo sát SV = %s (cỡ mẫu n=%d, ngưỡng %.0f%%/%.0f%%). Đề nghị rà soát đề cương, giảng dạy và ngân hàng đề thi.",
                        code, name, sem, dept,
                        failRate != null ? failRate : 0.0, failWarn, failCrit,
                        sat != null ? String.format("%.1f%%", sat) : "N/A", respCount, satWarn, satCrit);
                c.rootCauseHint = "Học phần " + code + " có tỷ lệ trượt " + (failRate != null ? failRate + "%" : "N/A")
                        + " / mức hài lòng " + (sat != null ? sat + "%" : "N/A");
                c.historyNote = "Tự động kích hoạt từ mô hình Rủi ro Học phần & Hài lòng khảo sát (Escalation-Only)";
                out.add(c);
            }
        } catch (Exception e) {
            System.err.println("[CapaTriggerEvaluationService] Course risk scan notice: " + e.getMessage());
        }
    }

    private void scanSurveyStatsBreaches(JSONObject surveyCfg, List<BreachCandidate> out) {
        try {
            int minSample = surveyCfg.optInt("min_sample_size", 15);
            double meanWarn = surveyCfg.optDouble("warning_threshold", 3.5);
            double meanCrit = surveyCfg.optDouble("critical_threshold", 3.0);
            String evalTiming = surveyCfg.optString("eval_timing", "ON_CLOSE");
            String warnAct = surveyCfg.optString("warning_action", "CREATE_RQ");
            String critAct = surveyCfg.optString("critical_action", "CREATE_RQ");

            String sql =
                "SELECT TOP 50 bs.survey_id, s.title AS survey_title, bs.campaign_id, " +
                "       COALESCE(sc.title, N'Toàn bộ đợt') AS campaign_title, " +
                "       COALESCE(sc.semester_code, N'ALL') AS semester_code, " +
                "       bs.block_id, COALESCE(b.title, bs.block_id) AS block_title, " +
                "       bs.total_responses, bs.mean, bs.std_dev, sc.is_active " +
                "FROM dbo.survey_block_stats bs WITH (NOLOCK) " +
                "JOIN dbo.surveys s WITH (NOLOCK) ON s.id = bs.survey_id " +
                "LEFT JOIN dbo.survey_campaigns sc WITH (NOLOCK) ON sc.id = bs.campaign_id " +
                "LEFT JOIN dbo.survey_blocks b WITH (NOLOCK) ON b.id = bs.block_id " +
                "WHERE bs.mean IS NOT NULL AND bs.mean > 0 AND bs.mean <= 5.0 " +
                "  AND bs.total_responses >= ? " +
                "  AND bs.mean < ? " +
                ("ON_CLOSE".equalsIgnoreCase(evalTiming) ? "  AND (sc.is_active = 0 OR sc.end_time < GETDATE()) " : "") +
                "ORDER BY bs.mean ASC";

            List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, minSample, meanWarn);
            for (Map<String, Object> r : rows) {
                double mean = ((Number) r.get("mean")).doubleValue();
                int resp = ((Number) r.get("total_responses")).intValue();
                String severity = evaluateMetricSeverity(mean, 5.0, "ABSOLUTE", "HIGHER_IS_BETTER", meanWarn, meanCrit);
                if ("OK".equals(severity)) continue;

                String surveyId = String.valueOf(r.get("survey_id"));
                String surveyTitle = r.get("survey_title") != null ? r.get("survey_title").toString() : surveyId;
                String blockId = String.valueOf(r.get("block_id"));
                String blockTitle = r.get("block_title") != null ? r.get("block_title").toString() : blockId;
                String semCode = r.get("semester_code") != null ? r.get("semester_code").toString() : "ALL";
                String campTitle = r.get("campaign_title") != null ? r.get("campaign_title").toString() : "";

                BreachCandidate c = new BreachCandidate();
                c.sourceType = "SYSTEM_SURVEY";
                c.capaSourceLabel = "Cảnh báo Khảo sát tự động";
                c.metricCode = "SURVEY-" + surveyId;
                c.metricName = surveyTitle + " / " + blockTitle;
                c.periodCode = semCode;
                c.departmentName = "Ban ĐBCL & TTKT";
                c.categoryName = "Đào tạo & Giảng dạy";
                c.actualValue = mean;
                c.targetValue = 5.0;
                c.thresholdValue = "CRITICAL".equals(severity) ? meanCrit : meanWarn;
                c.unit = "Điểm (1-5)";
                c.sampleSize = resp;
                c.severity = severity;
                c.action = resolveActionForSeverity(severity, warnAct, critAct);
                c.cooldownDays = surveyCfg.optInt("cooldown_days", 14);
                c.dueDays = "CRITICAL".equals(severity) ? surveyCfg.optInt("due_days_critical", 15) : surveyCfg.optInt("due_days_warning", 30);
                c.triggerKey = "SURVEY_BLOCK:" + surveyId + ":" + blockId + ":" + semCode;
                c.title = String.format("[Khảo sát dưới ngưỡng] %s — Khối '%s' đạt %.2f/5.0",
                        truncate(surveyTitle, 70), truncate(blockTitle, 60), mean);
                c.description = String.format(
                        "Khối câu hỏi '%s' trong khảo sát '%s' (%s) có điểm trung bình Likert = %.2f/5.0 (cỡ mẫu n=%d), thấp hơn ngưỡng %s (%.2f/5.0). Đề nghị rà soát các tiêu chí có điểm thấp.",
                        blockTitle, surveyTitle, campTitle, mean, resp, severity, c.thresholdValue);
                c.historyNote = "Tự động kích hoạt từ Thống kê Khảo sát (survey_block_stats)";
                out.add(c);
            }
        } catch (Exception e) {
            System.err.println("[CapaTriggerEvaluationService] Survey stats scan notice: " + e.getMessage());
        }
    }

    private void scanAiCommentBreaches(JSONObject aiCfg, List<BreachCandidate> out) {
        if (surveyCommentRunRepository == null) return;
        try {
            int minSample = aiCfg.optInt("min_sample_size", 10);
            double negWarnPct = aiCfg.optDouble("warning_threshold", 25.0);
            double negCritPct = aiCfg.optDouble("critical_threshold", 40.0);
            double minConfidence = aiCfg.optDouble("secondary_warn_val", 0.60);
            String warnAct = aiCfg.optString("warning_action", "CREATE_RQ");
            String critAct = aiCfg.optString("critical_action", "CREATE_RQ");

            List<Run> runs = surveyCommentRunRepository.findAll();
            if (runs == null || runs.isEmpty()) return;

            // Scan most recent 3 completed AI runs
            int scanned = 0;
            for (Run run : runs) {
                if (run.getStatus() != RunStatus.DONE) continue;
                if (++scanned > 3) break;

                List<ClassificationResult> results = surveyCommentRunRepository.findResultsByRunId(run.getRunId());
                if (results == null || results.isEmpty()) continue;

                Map<String, int[]> themeCounts = new LinkedHashMap<>(); // [total, negative]
                Map<String, List<String>> themeSuggestions = new HashMap<>();

                for (ClassificationResult r : results) {
                    if (r.getConfidence() < minConfidence) continue;
                    boolean isNeg = "negative".equalsIgnoreCase(r.getOverallSentiment());
                    List<ThemeResult> themes = r.getThemes();
                    if (themes == null) continue;
                    for (ThemeResult tr : themes) {
                        String tCode = tr.getTheme();
                        if (tCode == null || "other".equalsIgnoreCase(tCode)) continue;
                        int[] cnt = themeCounts.computeIfAbsent(tCode, k -> new int[]{0, 0});
                        cnt[0]++;
                        if (isNeg) {
                            cnt[1]++;
                            if (r.isContainsSuggestion() && r.getText() != null && !r.getText().isBlank()) {
                                List<String> suggs = themeSuggestions.computeIfAbsent(tCode, k -> new ArrayList<>());
                                if (suggs.size() < 3) suggs.add("• " + truncate(r.getText(), 180));
                            }
                        }
                    }
                }

                for (Map.Entry<String, int[]> e : themeCounts.entrySet()) {
                    String theme = e.getKey();
                    int total = e.getValue()[0];
                    int neg = e.getValue()[1];
                    if (total < minSample) continue;

                    double negPct = Math.round((neg * 1000.0) / total) / 10.0;
                    String severity = evaluateMetricSeverity(negPct, 100.0, "ABSOLUTE", "LOWER_IS_BETTER", negWarnPct, negCritPct);
                    if ("OK".equals(severity)) continue;

                    String[] route = THEME_ROUTING.getOrDefault(theme, new String[]{"Ban ĐBCL & TTKT", "Khác"});
                    List<String> suggs = themeSuggestions.get(theme);

                    BreachCandidate c = new BreachCandidate();
                    c.sourceType = "SYSTEM_AI_COMMENT";
                    c.capaSourceLabel = "Cảnh báo Khảo sát tự động";
                    c.metricCode = "AI-" + theme.toUpperCase();
                    c.metricName = "Ý kiến AI tiêu cực — Chủ đề: " + theme;
                    c.periodCode = run.getSurveyId() != null ? run.getSurveyId() : run.getRunId();
                    c.departmentName = route[0];
                    c.categoryName = route[1];
                    c.actualValue = negPct;
                    c.targetValue = 0.0;
                    c.thresholdValue = "CRITICAL".equals(severity) ? negCritPct : negWarnPct;
                    c.unit = "% tiêu cực";
                    c.sampleSize = total;
                    c.severity = severity;
                    c.action = resolveActionForSeverity(severity, warnAct, critAct);
                    c.cooldownDays = aiCfg.optInt("cooldown_days", 14);
                    c.dueDays = "CRITICAL".equals(severity) ? aiCfg.optInt("due_days_critical", 15) : aiCfg.optInt("due_days_warning", 30);
                    c.triggerKey = "AI_COMMENT:" + run.getRunId() + ":" + theme;
                    c.title = String.format("[AI Khảo sát] Chủ đề '%s' có %.1f%% ý kiến tiêu cực (%d/%d)",
                            theme, negPct, neg, total);
                    c.description = String.format(
                            "Phân tích AI khảo sát (Run %s, Khảo sát %s) ghi nhận %d/%d ý kiến (%.1f%%) mang sắc thái tiêu cực ở chủ đề '%s' (độ tin cậy AI >= %.2f), vượt ngưỡng %s (%.1f%%).",
                            run.getRunId(), run.getSurveyId(), neg, total, negPct, theme, minConfidence, severity, c.thresholdValue);
                    if (suggs != null && !suggs.isEmpty()) {
                        c.suggestion = "Trích lọc kiến nghị SV (đã che PII):\n" + String.join("\n", suggs);
                    }
                    c.historyNote = "Tự động kích hoạt từ Phân tích Ý kiến Khảo sát AI (Gemini Pipeline)";
                    out.add(c);
                }
            }
        } catch (Exception e) {
            System.err.println("[CapaTriggerEvaluationService] AI comment scan notice: " + e.getMessage());
        }
    }

    private String mapKpiDimensionToCategory(String kpiCodeOrDim) {
        if (kpiCodeOrDim == null || kpiCodeOrDim.isEmpty()) return "Đào tạo & Giảng dạy";
        char dim = Character.toUpperCase(kpiCodeOrDim.charAt(0));
        switch (dim) {
            case 'T': return "Đào tạo & Giảng dạy";
            case 'G': return "Đào tạo & Giảng dạy";
            case 'H': return "Công tác sinh viên & Ký túc xá";
            case 'D': return "Hệ thống CNTT & Phần mềm";
            case 'Q': return "Quy trình & Thủ tục hành chính";
            default:  return "Khác";
        }
    }

    private String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }

    private static class BreachCandidate {
        String triggerKey;
        String sourceType;
        String capaSourceLabel;
        String metricCode;
        String metricName;
        String periodCode;
        String departmentId;
        String departmentName;
        String categoryName;
        double actualValue;
        Double targetValue;
        double thresholdValue;
        String unit;
        Integer sampleSize;
        String severity;
        String action;
        int cooldownDays;
        int dueDays;
        String title;
        String description;
        String suggestion;
        String rootCauseHint;
        String historyNote;
    }
}
