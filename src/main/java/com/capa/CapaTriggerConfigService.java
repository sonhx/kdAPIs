package com.capa;

import java.sql.Types;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.stereotype.Service;

/**
 * CapaTriggerConfigService — Manages Admin-configurable CAPA auto-trigger rules
 * (dbo.capa_trigger_config), per-KPI threshold overrides (dbo.capa_kpi_threshold_overrides),
 * and trigger execution / deduplication logs (dbo.capa_trigger_logs).
 */
@Service
public class CapaTriggerConfigService {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private static Object nv(String val) {
        return val == null ? null : new SqlParameterValue(Types.NVARCHAR, val);
    }

    public Map<String, JSONObject> getDomainConfigMap() {
        Map<String, JSONObject> map = getDefaultDomainConfigs();
        try {
            String sql =
                "SELECT config_key, domain_name, description, is_enabled, " +
                "       warning_threshold, critical_threshold, secondary_warn_val, secondary_crit_val, " +
                "       warning_action, critical_action, min_sample_size, eval_timing, cooldown_days, " +
                "       due_days_warning, due_days_critical, extra_json, updated_by, " +
                "       CONVERT(VARCHAR(19), updated_at, 120) AS updated_at " +
                "FROM dbo.capa_trigger_config WITH (NOLOCK)";
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql);
            for (Map<String, Object> r : rows) {
                String key = String.valueOf(r.get("config_key")).trim().toUpperCase();
                JSONObject obj = new JSONObject();
                obj.put("config_key", key);
                obj.put("domain_name", r.get("domain_name") != null ? r.get("domain_name") : key);
                obj.put("description", r.get("description") != null ? r.get("description") : "");
                obj.put("is_enabled", Boolean.TRUE.equals(r.get("is_enabled")) || "1".equals(String.valueOf(r.get("is_enabled"))));
                obj.put("warning_threshold", r.get("warning_threshold") != null ? ((Number) r.get("warning_threshold")).doubleValue() : JSONObject.NULL);
                obj.put("critical_threshold", r.get("critical_threshold") != null ? ((Number) r.get("critical_threshold")).doubleValue() : JSONObject.NULL);
                obj.put("secondary_warn_val", r.get("secondary_warn_val") != null ? ((Number) r.get("secondary_warn_val")).doubleValue() : JSONObject.NULL);
                obj.put("secondary_crit_val", r.get("secondary_crit_val") != null ? ((Number) r.get("secondary_crit_val")).doubleValue() : JSONObject.NULL);
                obj.put("warning_action", r.get("warning_action") != null ? r.get("warning_action") : "CREATE_RQ");
                obj.put("critical_action", r.get("critical_action") != null ? r.get("critical_action") : "AUTO_CAPA");
                obj.put("min_sample_size", r.get("min_sample_size") != null ? ((Number) r.get("min_sample_size")).intValue() : 10);
                obj.put("eval_timing", r.get("eval_timing") != null ? r.get("eval_timing") : "LIVE");
                obj.put("cooldown_days", r.get("cooldown_days") != null ? ((Number) r.get("cooldown_days")).intValue() : 7);
                obj.put("due_days_warning", r.get("due_days_warning") != null ? ((Number) r.get("due_days_warning")).intValue() : 30);
                obj.put("due_days_critical", r.get("due_days_critical") != null ? ((Number) r.get("due_days_critical")).intValue() : 15);
                obj.put("extra_json", r.get("extra_json") != null ? r.get("extra_json") : "{}");
                obj.put("updated_by", r.get("updated_by") != null ? r.get("updated_by") : JSONObject.NULL);
                obj.put("updated_at", r.get("updated_at") != null ? r.get("updated_at") : JSONObject.NULL);
                map.put(key, obj);
            }
        } catch (Exception e) {
            System.err.println("[CapaTriggerConfigService] Notice reading capa_trigger_config (using defaults): " + e.getMessage());
        }
        return map;
    }

    public JSONArray getDomainConfigsAsArray() {
        JSONArray arr = new JSONArray();
        for (JSONObject cfg : getDomainConfigMap().values()) {
            arr.put(cfg);
        }
        return arr;
    }

    public void saveDomainConfigs(JSONObject configsPayload, String updatedBy) {
        if (configsPayload == null) return;
        for (String key : configsPayload.keySet()) {
            JSONObject item = configsPayload.optJSONObject(key);
            if (item == null) continue;
            String normalizedKey = key.trim().toUpperCase();
            boolean enabled = item.optBoolean("is_enabled", true);
            Double warnT = item.has("warning_threshold") && !item.isNull("warning_threshold") && !String.valueOf(item.get("warning_threshold")).isBlank()
                    ? item.optDouble("warning_threshold") : null;
            Double critT = item.has("critical_threshold") && !item.isNull("critical_threshold") && !String.valueOf(item.get("critical_threshold")).isBlank()
                    ? item.optDouble("critical_threshold") : null;
            Double secWarn = item.has("secondary_warn_val") && !item.isNull("secondary_warn_val") && !String.valueOf(item.get("secondary_warn_val")).isBlank()
                    ? item.optDouble("secondary_warn_val") : null;
            Double secCrit = item.has("secondary_crit_val") && !item.isNull("secondary_crit_val") && !String.valueOf(item.get("secondary_crit_val")).isBlank()
                    ? item.optDouble("secondary_crit_val") : null;
            String warnAction = normalizeAction(item.optString("warning_action", "CREATE_RQ"));
            String critAction = normalizeAction(item.optString("critical_action", "AUTO_CAPA"));
            int minSample = Math.max(0, item.optInt("min_sample_size", 10));
            String evalTiming = "ON_CLOSE".equalsIgnoreCase(item.optString("eval_timing", "LIVE")) ? "ON_CLOSE" : "LIVE";
            int cooldown = Math.max(0, item.optInt("cooldown_days", 7));
            int dueWarn = Math.max(1, item.optInt("due_days_warning", 30));
            int dueCrit = Math.max(1, item.optInt("due_days_critical", 15));
            String extraJson = item.has("extra_json") && !item.isNull("extra_json")
                    ? (item.get("extra_json") instanceof JSONObject ? item.getJSONObject("extra_json").toString() : item.optString("extra_json", "{}"))
                    : "{}";
            String domainName = item.optString("domain_name", normalizedKey);
            String description = item.optString("description", "");

            String upsertSql =
                "IF EXISTS (SELECT 1 FROM dbo.capa_trigger_config WHERE config_key = ?) " +
                "BEGIN " +
                "    UPDATE dbo.capa_trigger_config SET " +
                "        is_enabled = ?, warning_threshold = ?, critical_threshold = ?, " +
                "        secondary_warn_val = ?, secondary_crit_val = ?, " +
                "        warning_action = ?, critical_action = ?, " +
                "        min_sample_size = ?, eval_timing = ?, cooldown_days = ?, " +
                "        due_days_warning = ?, due_days_critical = ?, extra_json = ?, " +
                "        updated_by = ?, updated_at = SYSDATETIME() " +
                "    WHERE config_key = ? " +
                "END " +
                "ELSE " +
                "BEGIN " +
                "    INSERT INTO dbo.capa_trigger_config (" +
                "        config_key, domain_name, description, is_enabled, " +
                "        warning_threshold, critical_threshold, secondary_warn_val, secondary_crit_val, " +
                "        warning_action, critical_action, min_sample_size, eval_timing, cooldown_days, " +
                "        due_days_warning, due_days_critical, extra_json, updated_by, updated_at" +
                "    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, SYSDATETIME()) " +
                "END";

            jdbcTemplate.update(
                upsertSql,
                normalizedKey,
                enabled ? 1 : 0, warnT, critT, secWarn, secCrit,
                warnAction, critAction, minSample, evalTiming, cooldown,
                dueWarn, dueCrit, nv(extraJson), nv(updatedBy), normalizedKey,
                normalizedKey, nv(domainName), nv(description), enabled ? 1 : 0,
                warnT, critT, secWarn, secCrit, warnAction, critAction,
                minSample, evalTiming, cooldown, dueWarn, dueCrit, nv(extraJson), nv(updatedBy)
            );
        }
    }

    public Map<String, JSONObject> getKpiOverrideMap() {
        Map<String, JSONObject> map = new LinkedHashMap<>();
        try {
            String sql =
                "SELECT o.override_id, o.kpi_id, o.kpi_code, k.name AS kpi_name, k.unit, k.target, " +
                "       o.is_enabled, o.comparison_mode, o.direction, " +
                "       o.warning_threshold, o.critical_threshold, " +
                "       o.warning_action, o.critical_action, " +
                "       o.require_approved_only, o.trend_drop_threshold, o.due_days_override, " +
                "       o.notes, o.updated_by, CONVERT(VARCHAR(19), o.updated_at, 120) AS updated_at " +
                "FROM dbo.capa_kpi_threshold_overrides o WITH (NOLOCK) " +
                "LEFT JOIN dbo.kpi_definitions k WITH (NOLOCK) ON k.kpi_code = o.kpi_code " +
                "ORDER BY o.kpi_code ASC";
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql);
            for (Map<String, Object> r : rows) {
                String code = String.valueOf(r.get("kpi_code")).trim().toUpperCase();
                map.put(code, mapOverrideRow(r));
            }
        } catch (Exception e) {
            System.err.println("[CapaTriggerConfigService] Notice reading capa_kpi_threshold_overrides: " + e.getMessage());
        }
        return map;
    }

    public JSONArray getKpiOverridesAsArray() {
        JSONArray arr = new JSONArray();
        for (JSONObject o : getKpiOverrideMap().values()) {
            arr.put(o);
        }
        return arr;
    }

    public JSONObject getKpiOverrideByCode(String kpiCode) {
        if (kpiCode == null || kpiCode.isBlank()) return null;
        return getKpiOverrideMap().get(kpiCode.trim().toUpperCase());
    }

    public JSONObject saveKpiOverride(JSONObject payload, String updatedBy) {
        String kpiCode = payload.optString("kpi_code", "").trim().toUpperCase();
        if (kpiCode.isEmpty()) {
            throw new IllegalArgumentException("kpi_code không được để trống");
        }
        Integer kpiId = payload.has("kpi_id") && !payload.isNull("kpi_id") && payload.optInt("kpi_id", 0) > 0
                ? payload.optInt("kpi_id") : null;
        if (kpiId == null) {
            try {
                List<Integer> ids = jdbcTemplate.queryForList(
                    "SELECT TOP 1 kpi_id FROM dbo.kpi_definitions WHERE kpi_code = ? AND (is_deleted = 0 OR is_deleted IS NULL)",
                    Integer.class, kpiCode
                );
                if (!ids.isEmpty()) kpiId = ids.get(0);
            } catch (Exception ignored) {}
        }

        boolean isEnabled = payload.optBoolean("is_enabled", true);
        String comparisonMode = "ABSOLUTE".equalsIgnoreCase(payload.optString("comparison_mode", "PCT_OF_TARGET"))
                ? "ABSOLUTE" : "PCT_OF_TARGET";
        String direction = "LOWER_IS_BETTER".equalsIgnoreCase(payload.optString("direction", "HIGHER_IS_BETTER"))
                ? "LOWER_IS_BETTER" : "HIGHER_IS_BETTER";
        Double warnT = parseNullableDouble(payload, "warning_threshold");
        Double critT = parseNullableDouble(payload, "critical_threshold");
        String warnAction = parseNullableAction(payload.optString("warning_action", null));
        String critAction = parseNullableAction(payload.optString("critical_action", null));
        boolean reqApproved = payload.optBoolean("require_approved_only", false);
        Double trendDrop = parseNullableDouble(payload, "trend_drop_threshold");
        Integer dueDays = payload.has("due_days_override") && !payload.isNull("due_days_override") && !String.valueOf(payload.get("due_days_override")).isBlank()
                ? payload.optInt("due_days_override") : null;
        String notes = payload.optString("notes", null);

        String sql =
            "IF EXISTS (SELECT 1 FROM dbo.capa_kpi_threshold_overrides WHERE kpi_code = ?) " +
            "BEGIN " +
            "    UPDATE dbo.capa_kpi_threshold_overrides SET " +
            "        kpi_id = COALESCE(?, kpi_id), is_enabled = ?, comparison_mode = ?, direction = ?, " +
            "        warning_threshold = ?, critical_threshold = ?, " +
            "        warning_action = ?, critical_action = ?, " +
            "        require_approved_only = ?, trend_drop_threshold = ?, due_days_override = ?, " +
            "        notes = ?, updated_by = ?, updated_at = SYSDATETIME() " +
            "    WHERE kpi_code = ? " +
            "END " +
            "ELSE " +
            "BEGIN " +
            "    INSERT INTO dbo.capa_kpi_threshold_overrides (" +
            "        kpi_id, kpi_code, is_enabled, comparison_mode, direction, " +
            "        warning_threshold, critical_threshold, warning_action, critical_action, " +
            "        require_approved_only, trend_drop_threshold, due_days_override, notes, updated_by, updated_at" +
            "    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, SYSDATETIME()) " +
            "END";

        jdbcTemplate.update(
            sql,
            kpiCode,
            kpiId, isEnabled ? 1 : 0, comparisonMode, direction,
            warnT, critT, warnAction, critAction,
            reqApproved ? 1 : 0, trendDrop, dueDays, nv(notes), nv(updatedBy), kpiCode,
            kpiId, kpiCode, isEnabled ? 1 : 0, comparisonMode, direction,
            warnT, critT, warnAction, critAction,
            reqApproved ? 1 : 0, trendDrop, dueDays, nv(notes), nv(updatedBy)
        );
        return getKpiOverrideByCode(kpiCode);
    }

    public boolean deleteKpiOverride(String kpiCode) {
        if (kpiCode == null || kpiCode.isBlank()) return false;
        int rows = jdbcTemplate.update("DELETE FROM dbo.capa_kpi_threshold_overrides WHERE kpi_code = ?", kpiCode.trim().toUpperCase());
        return rows > 0;
    }

    public boolean isInCooldown(String triggerKey, int cooldownDays) {
        if (triggerKey == null || triggerKey.isBlank() || cooldownDays <= 0) return false;
        try {
            Integer cnt = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM dbo.capa_trigger_logs WITH (NOLOCK) " +
                "WHERE trigger_key = ? AND action_taken <> 'SKIPPED_DEDUP' " +
                "  AND triggered_at > DATEADD(day, -?, SYSDATETIME())",
                Integer.class, triggerKey, cooldownDays
            );
            return cnt != null && cnt > 0;
        } catch (Exception e) {
            return false;
        }
    }

    public void insertTriggerLog(
            String triggerKey, String sourceType, String severity, String actionTaken,
            String metricCode, String metricName, String periodCode,
            String departmentId, String departmentName,
            Double actualValue, Double thresholdValue, Double targetValue, Integer sampleSize,
            String requestCode, String capaCode, String triggeredBy, String detailsJson
    ) {
        try {
            jdbcTemplate.update(
                "INSERT INTO dbo.capa_trigger_logs (" +
                "  trigger_key, source_type, severity, action_taken, metric_code, metric_name, period_code, " +
                "  department_id, department_name, actual_value, threshold_value, target_value, sample_size, " +
                "  request_code, capa_code, triggered_by, details_json, triggered_at" +
                ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, SYSDATETIME())",
                triggerKey, sourceType, severity, actionTaken, nv(metricCode), nv(metricName), nv(periodCode),
                nv(departmentId), nv(departmentName), actualValue, thresholdValue, targetValue, sampleSize,
                requestCode, capaCode, nv(triggeredBy != null ? triggeredBy : "SYSTEM_SCHEDULER"), nv(detailsJson)
            );
        } catch (Exception e) {
            System.err.println("[CapaTriggerConfigService] Could not insert trigger log: " + e.getMessage());
        }
    }

    public JSONArray getRecentTriggerLogs(int limit, String sourceType) {
        JSONArray arr = new JSONArray();
        try {
            int safeLimit = Math.min(Math.max(limit, 1), 200);
            String sql =
                "SELECT TOP (" + safeLimit + ") log_id, trigger_key, source_type, severity, action_taken, " +
                "       metric_code, metric_name, period_code, department_id, department_name, " +
                "       actual_value, threshold_value, target_value, sample_size, " +
                "       request_code, capa_code, triggered_by, " +
                "       CONVERT(VARCHAR(19), triggered_at, 120) AS triggered_at " +
                "FROM dbo.capa_trigger_logs WITH (NOLOCK) " +
                (sourceType != null && !sourceType.isBlank() && !"all".equalsIgnoreCase(sourceType) ? "WHERE source_type = ? " : "") +
                "ORDER BY triggered_at DESC, log_id DESC";
            List<Map<String, Object>> rows = (sourceType != null && !sourceType.isBlank() && !"all".equalsIgnoreCase(sourceType))
                    ? jdbcTemplate.queryForList(sql, sourceType.trim())
                    : jdbcTemplate.queryForList(sql);
            for (Map<String, Object> r : rows) {
                JSONObject o = new JSONObject();
                for (Map.Entry<String, Object> e : r.entrySet()) {
                    o.put(e.getKey(), e.getValue() != null ? e.getValue() : JSONObject.NULL);
                }
                arr.put(o);
            }
        } catch (Exception e) {
            System.err.println("[CapaTriggerConfigService] Notice reading capa_trigger_logs: " + e.getMessage());
        }
        return arr;
    }

    private JSONObject mapOverrideRow(Map<String, Object> r) {
        JSONObject obj = new JSONObject();
        obj.put("override_id", r.get("override_id"));
        obj.put("kpi_id", r.get("kpi_id") != null ? r.get("kpi_id") : JSONObject.NULL);
        obj.put("kpi_code", r.get("kpi_code"));
        obj.put("kpi_name", r.get("kpi_name") != null ? r.get("kpi_name") : "");
        obj.put("unit", r.get("unit") != null ? r.get("unit") : "");
        obj.put("target", r.get("target") != null ? r.get("target") : JSONObject.NULL);
        obj.put("is_enabled", Boolean.TRUE.equals(r.get("is_enabled")) || "1".equals(String.valueOf(r.get("is_enabled"))));
        obj.put("comparison_mode", r.get("comparison_mode") != null ? r.get("comparison_mode") : "PCT_OF_TARGET");
        obj.put("direction", r.get("direction") != null ? r.get("direction") : "HIGHER_IS_BETTER");
        obj.put("warning_threshold", r.get("warning_threshold") != null ? ((Number) r.get("warning_threshold")).doubleValue() : JSONObject.NULL);
        obj.put("critical_threshold", r.get("critical_threshold") != null ? ((Number) r.get("critical_threshold")).doubleValue() : JSONObject.NULL);
        obj.put("warning_action", r.get("warning_action") != null ? r.get("warning_action") : JSONObject.NULL);
        obj.put("critical_action", r.get("critical_action") != null ? r.get("critical_action") : JSONObject.NULL);
        obj.put("require_approved_only", Boolean.TRUE.equals(r.get("require_approved_only")) || "1".equals(String.valueOf(r.get("require_approved_only"))));
        obj.put("trend_drop_threshold", r.get("trend_drop_threshold") != null ? ((Number) r.get("trend_drop_threshold")).doubleValue() : JSONObject.NULL);
        obj.put("due_days_override", r.get("due_days_override") != null ? ((Number) r.get("due_days_override")).intValue() : JSONObject.NULL);
        obj.put("notes", r.get("notes") != null ? r.get("notes") : "");
        obj.put("updated_by", r.get("updated_by") != null ? r.get("updated_by") : JSONObject.NULL);
        obj.put("updated_at", r.get("updated_at") != null ? r.get("updated_at") : JSONObject.NULL);
        return obj;
    }

    private Double parseNullableDouble(JSONObject obj, String key) {
        if (!obj.has(key) || obj.isNull(key)) return null;
        String s = String.valueOf(obj.get(key)).trim();
        if (s.isEmpty()) return null;
        try {
            return Double.parseDouble(s);
        } catch (Exception e) {
            return null;
        }
    }

    private String parseNullableAction(String action) {
        if (action == null || action.isBlank() || "INHERIT".equalsIgnoreCase(action.trim())) return null;
        return normalizeAction(action);
    }

    public static String normalizeAction(String action) {
        if (action == null) return "CREATE_RQ";
        String a = action.trim().toUpperCase();
        if ("NOTIFY_ONLY".equals(a) || "CREATE_RQ".equals(a) || "AUTO_CAPA".equals(a)) {
            return a;
        }
        return "CREATE_RQ";
    }

    private Map<String, JSONObject> getDefaultDomainConfigs() {
        Map<String, JSONObject> map = new LinkedHashMap<>();
        map.put("GLOBAL", buildDefault("GLOBAL", "Cấu hình chung kích hoạt CAPA tự động",
                "Công tắc tổng và cấu hình mặc định chống trùng lặp (cooldown), thời hạn xử lý CAPA tự động",
                true, null, null, null, null, "CREATE_RQ", "AUTO_CAPA", 10, "LIVE", 7, 30, 15));
        map.put("KPI", buildDefault("KPI", "Chỉ số KPI đơn lẻ (% hoàn thành mục tiêu)",
                "Tự động kích hoạt khi tỷ lệ đạt mục tiêu KPI giảm dưới ngưỡng Cảnh báo (<85%) hoặc Nguy hiểm (<70%).",
                true, 85.0, 70.0, 10.0, null, "CREATE_RQ", "AUTO_CAPA", 1, "LIVE", 7, 30, 15));
        map.put("VERTEX", buildDefault("VERTEX", "Điểm tổng hợp 8 Chiều chất lượng (Radar Vertex)",
                "Kích hoạt khi điểm tổng hợp 1 trong 8 chiều rơi vào vùng Cảnh báo hoặc Nguy hiểm.",
                true, 85.0, 70.0, null, null, "NOTIFY_ONLY", "CREATE_RQ", 1, "LIVE", 14, 30, 20));
        map.put("COURSE_RISK", buildDefault("COURSE_RISK", "Khảo sát hài lòng & Rủi ro Học phần",
                "Kích hoạt khi hài lòng học phần thấp (<88% / <80%, n >= 10) hoặc tỷ lệ trượt cao (>=15% / >=25%).",
                true, 88.0, 80.0, 15.0, 25.0, "CREATE_RQ", "AUTO_CAPA", 10, "LIVE", 14, 21, 14));
        map.put("SURVEY_STATS", buildDefault("SURVEY_STATS", "Thống kê Khảo sát (Điểm TB Likert & Tỷ lệ không hài lòng)",
                "Kích hoạt khi điểm TB khối/câu hỏi thang 1–5 xuống dưới ngưỡng (<3.5 / <3.0) hoặc tỷ lệ tiêu cực vượt ngưỡng (>=20% / >=35%).",
                true, 3.5, 3.0, 20.0, 35.0, "CREATE_RQ", "CREATE_RQ", 15, "ON_CLOSE", 14, 30, 15));
        map.put("SURVEY_AI_COMMENTS", buildDefault("SURVEY_AI_COMMENTS", "Phân tích Ý kiến Khảo sát bằng AI (12 Chủ đề)",
                "Kích hoạt khi tỷ lệ ý kiến tiêu cực trong 1 chủ đề vượt ngưỡng (>=25% / >=40%) với độ tin cậy AI >= 0.60.",
                true, 25.0, 40.0, 0.60, null, "CREATE_RQ", "CREATE_RQ", 10, "ON_CLOSE", 14, 30, 15));
        return map;
    }

    private JSONObject buildDefault(String key, String name, String desc, boolean enabled,
                                    Double warnT, Double critT, Double secWarn, Double secCrit,
                                    String warnAct, String critAct, int minSample, String timing,
                                    int cooldown, int dueWarn, int dueCrit) {
        JSONObject o = new JSONObject();
        o.put("config_key", key);
        o.put("domain_name", name);
        o.put("description", desc);
        o.put("is_enabled", enabled);
        o.put("warning_threshold", warnT != null ? warnT : JSONObject.NULL);
        o.put("critical_threshold", critT != null ? critT : JSONObject.NULL);
        o.put("secondary_warn_val", secWarn != null ? secWarn : JSONObject.NULL);
        o.put("secondary_crit_val", secCrit != null ? secCrit : JSONObject.NULL);
        o.put("warning_action", warnAct);
        o.put("critical_action", critAct);
        o.put("min_sample_size", minSample);
        o.put("eval_timing", timing);
        o.put("cooldown_days", cooldown);
        o.put("due_days_warning", dueWarn);
        o.put("due_days_critical", dueCrit);
        o.put("extra_json", "{}");
        return o;
    }
}
