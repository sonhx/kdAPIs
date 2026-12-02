package com.kpi;

import com.personnel.PersonnelSyncScheduler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.math.BigDecimal;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Date;
import java.sql.Timestamp;
import java.sql.Types;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * KpiBaseMetricsController - REST endpoints for Institutional Base Metrics
 * (Số liệu nền & Tham số dùng chung).
 * Tables managed via Flyway migration V65__create_kpi_base_metrics_tables.sql:
 *   - dbo.kpi_base_metric_definitions
 *   - dbo.kpi_base_metric_values
 *   - dbo.kpi_base_metric_logs
 */
@RestController
@RequestMapping({"/api/kpi/base-metrics", "/kpi/base-metrics"})
public class KpiBaseMetricsController {

    private static final Logger log = LoggerFactory.getLogger(KpiBaseMetricsController.class);
    private static final Path PROOF_UPLOAD_DIR = Paths.get("uploads", "base-metrics").toAbsolutePath().normalize();

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private PersonnelSyncScheduler personnelSyncScheduler;

    @Autowired(required = false)
    private KpiBaseMetricCascadeService cascadeService;

    private Object toNVarChar(String val) {
        return val == null ? null : new SqlParameterValue(Types.NVARCHAR, val);
    }

    private String extractSchoolYear(String periodCode) {
        if (periodCode == null) return "2025-2026";
        Matcher m = Pattern.compile("(\\d{4}-\\d{4})").matcher(periodCode);
        return m.find() ? m.group(1) : "2025-2026";
    }

    private String formatTimestamp(Object tsObj) {
        if (tsObj == null) return null;
        if (tsObj instanceof Timestamp) {
            return new SimpleDateFormat("yyyy-MM-dd HH:mm").format(new java.util.Date(((Timestamp) tsObj).getTime()));
        }
        String s = tsObj.toString();
        return s.length() >= 16 ? s.substring(0, 16).replace('T', ' ') : s;
    }

    private String formatDateIso(Object dateObj) {
        if (dateObj == null) return "";
        String s = dateObj.toString();
        return s.length() >= 10 ? s.substring(0, 10) : s;
    }

    private Integer fetchLiveLecturerSuggestion() {
        try {
            if (personnelSyncScheduler != null) {
                int count = personnelSyncScheduler.getLecturerCount(false);
                if (count > 0) return count;
            }
            Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM personnel WHERE (isDeleted = 0 OR isDeleted IS NULL) AND trangThai = N'Đang làm việc' AND tenChucVu LIKE N'%Giảng viên%'",
                Integer.class
            );
            return (count != null && count > 0) ? count : null;
        } catch (Exception e) {
            log.debug("Could not fetch live lecturer suggestion: {}", e.getMessage());
            return null;
        }
    }

    // -------------------------------------------------------------------------
    // 1. GET /kpi/base-metrics — Fetch definitions + period values (+ live suggestion)
    // -------------------------------------------------------------------------
    @GetMapping
    public ResponseEntity<Map<String, Object>> getBaseMetrics(
        @RequestParam(value = "periodCode", required = false) String periodCode
    ) {
        Map<String, Object> resp = new LinkedHashMap<>();
        try {
            Integer liveLecturerCount = fetchLiveLecturerSuggestion();

            List<Map<String, Object>> defRows = jdbcTemplate.queryForList(
                "SELECT id, metric_code, metric_name, unit, cycle_type, owner_org_id, owner_unit_name, " +
                "source_mode, sync_source_label, allow_dept_override, scope_note, dependent_kpis, display_order " +
                "FROM dbo.kpi_base_metric_definitions " +
                "WHERE is_active = 1 " +
                "ORDER BY display_order ASC, id ASC"
            );

            Map<Long, String> idToCode = new HashMap<>();
            List<Map<String, Object>> metrics = new ArrayList<>();
            for (Map<String, Object> row : defRows) {
                Long id = ((Number) row.get("id")).longValue();
                String code = String.valueOf(row.get("metric_code"));
                idToCode.put(id, code);

                String depRaw = row.get("dependent_kpis") != null ? String.valueOf(row.get("dependent_kpis")) : "";
                List<String> depList = new ArrayList<>();
                for (String token : depRaw.split("[,;\\s]+")) {
                    if (!token.trim().isEmpty()) depList.add(token.trim().toUpperCase());
                }

                String sourceMode = row.get("source_mode") != null ? String.valueOf(row.get("source_mode")) : "MANUAL";
                Integer suggestedValue = null;
                if ("AUTO_SYNC".equalsIgnoreCase(sourceMode)
                    && ("TOTAL_LECTURERS".equalsIgnoreCase(code) || "FULLTIME_LECTURERS".equalsIgnoreCase(code))) {
                    suggestedValue = liveLecturerCount;
                }

                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", id);
                m.put("code", code);
                m.put("name", row.get("metric_name"));
                m.put("unit", row.get("unit"));
                m.put("cycleType", row.get("cycle_type"));
                m.put("ownerOrgId", row.get("owner_org_id"));
                m.put("ownerUnit", row.get("owner_unit_name"));
                m.put("sourceMode", sourceMode);
                m.put("syncSourceLabel", row.get("sync_source_label"));
                m.put("suggestedValue", suggestedValue);
                Object ov = row.get("allow_dept_override");
                m.put("allowDeptOverride", ov instanceof Boolean ? ov : (ov instanceof Number && ((Number) ov).intValue() == 1));
                m.put("scopeNote", row.get("scope_note") != null ? row.get("scope_note") : "");
                m.put("dependentKpis", depList);
                metrics.add(m);
            }

            // Load period values (filtered by periodCode if supplied, otherwise all)
            List<Map<String, Object>> valRows;
            if (periodCode != null && !periodCode.trim().isEmpty()) {
                valRows = jdbcTemplate.queryForList(
                    "SELECT id, metric_id, period_code, school_year, metric_value, deadline_date, status, " +
                    "reject_reason, proof_file_name, proof_file_path, proof_file_size, notes, " +
                    "submitted_by_name, approved_by_name, updated_by_name, updated_at " +
                    "FROM dbo.kpi_base_metric_values WHERE period_code = ?",
                    toNVarChar(periodCode.trim())
                );
            } else {
                valRows = jdbcTemplate.queryForList(
                    "SELECT id, metric_id, period_code, school_year, metric_value, deadline_date, status, " +
                    "reject_reason, proof_file_name, proof_file_path, proof_file_size, notes, " +
                    "submitted_by_name, approved_by_name, updated_by_name, updated_at " +
                    "FROM dbo.kpi_base_metric_values"
                );
            }

            Map<String, Map<String, Object>> periodValues = new LinkedHashMap<>();
            for (Map<String, Object> r : valRows) {
                Long metricId = ((Number) r.get("metric_id")).longValue();
                String code = idToCode.get(metricId);
                if (code == null) continue;
                String pCode = String.valueOf(r.get("period_code"));

                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("id", r.get("id"));
                BigDecimal valDec = r.get("metric_value") != null ? new BigDecimal(r.get("metric_value").toString()) : null;
                entry.put("value", valDec != null ? valDec.stripTrailingZeros().toPlainString() : "");
                entry.put("deadline", formatDateIso(r.get("deadline_date")));
                entry.put("status", r.get("status") != null ? String.valueOf(r.get("status")) : "EMPTY");
                entry.put("rejectReason", r.get("reject_reason") != null ? String.valueOf(r.get("reject_reason")) : "");
                entry.put("note", r.get("notes") != null ? String.valueOf(r.get("notes")) : "");

                if (r.get("proof_file_name") != null && !String.valueOf(r.get("proof_file_name")).isEmpty()) {
                    Map<String, Object> proof = new LinkedHashMap<>();
                    proof.put("name", r.get("proof_file_name"));
                    proof.put("path", r.get("proof_file_path"));
                    proof.put("size", r.get("proof_file_size"));
                    entry.put("proofFile", proof);
                } else {
                    entry.put("proofFile", null);
                }

                entry.put("updatedBy", r.get("updated_by_name") != null ? String.valueOf(r.get("updated_by_name")) : "");
                entry.put("updatedAt", formatTimestamp(r.get("updated_at")));

                periodValues.computeIfAbsent(pCode, k -> new LinkedHashMap<>()).put(code, entry);
            }

            resp.put("code", 200);
            resp.put("metrics", metrics);
            resp.put("periodValues", periodValues);
            return ResponseEntity.ok(resp);
        } catch (Exception e) {
            log.error("Error loading base metrics", e);
            resp.put("code", 500);
            resp.put("description", "Lỗi tải danh sách số liệu nền: " + e.getMessage());
            return ResponseEntity.internalServerError().body(resp);
        }
    }

    // -------------------------------------------------------------------------
    // 2. POST /kpi/base-metrics/definitions/save — Create or update a definition
    // -------------------------------------------------------------------------
    @PostMapping("/definitions/save")
    public ResponseEntity<Map<String, Object>> saveDefinition(@RequestBody Map<String, Object> body) {
        Map<String, Object> resp = new LinkedHashMap<>();
        try {
            String code = body.get("code") != null ? String.valueOf(body.get("code")).trim().toUpperCase().replaceAll("\\s+", "_") : "";
            String name = body.get("name") != null ? String.valueOf(body.get("name")).trim() : "";
            if (code.isEmpty() || name.isEmpty()) {
                resp.put("code", 400);
                resp.put("description", "Mã chỉ số và Tên chỉ số nền là bắt buộc.");
                return ResponseEntity.badRequest().body(resp);
            }

            String unit = body.get("unit") != null && !String.valueOf(body.get("unit")).trim().isEmpty()
                ? String.valueOf(body.get("unit")).trim() : "đơn vị";
            String cycleType = body.get("cycleType") != null ? String.valueOf(body.get("cycleType")).trim().toUpperCase() : "SCHOOLYEAR";
            Integer ownerOrgId = body.get("ownerOrgId") instanceof Number ? ((Number) body.get("ownerOrgId")).intValue() : null;
            String ownerUnit = body.get("ownerUnit") != null ? String.valueOf(body.get("ownerUnit")).trim() : "TT KT&ĐBCLGD";
            String sourceMode = body.get("sourceMode") != null ? String.valueOf(body.get("sourceMode")).trim().toUpperCase() : "MANUAL";
            String syncLabel = "AUTO_SYNC".equals(sourceMode) ? "S-Link / Hệ thống" : null;
            boolean allowOverride = body.get("allowDeptOverride") == null || Boolean.TRUE.equals(body.get("allowDeptOverride"));
            String scopeNote = body.get("scopeNote") != null ? String.valueOf(body.get("scopeNote")).trim() : "";

            String depKpis = "";
            Object depObj = body.get("dependentKpis");
            if (depObj instanceof List<?>) {
                List<String> list = new ArrayList<>();
                for (Object item : (List<?>) depObj) {
                    if (item != null && !item.toString().trim().isEmpty()) list.add(item.toString().trim().toUpperCase());
                }
                depKpis = String.join(",", list);
            } else if (depObj != null) {
                depKpis = depObj.toString().trim();
            }

            Integer actorId = body.get("actorId") instanceof Number ? ((Number) body.get("actorId")).intValue() : null;

            List<Map<String, Object>> existing = jdbcTemplate.queryForList(
                "SELECT id FROM dbo.kpi_base_metric_definitions WHERE metric_code = ?", code
            );

            if (!existing.isEmpty()) {
                jdbcTemplate.update(
                    "UPDATE dbo.kpi_base_metric_definitions SET " +
                    "metric_name = ?, unit = ?, cycle_type = ?, owner_org_id = ?, owner_unit_name = ?, " +
                    "source_mode = ?, sync_source_label = ?, allow_dept_override = ?, scope_note = ?, " +
                    "dependent_kpis = ?, is_active = 1, updated_by = ?, updated_at = SYSDATETIME() " +
                    "WHERE metric_code = ?",
                    toNVarChar(name), toNVarChar(unit), cycleType, ownerOrgId, toNVarChar(ownerUnit),
                    sourceMode, toNVarChar(syncLabel), allowOverride ? 1 : 0, toNVarChar(scopeNote),
                    toNVarChar(depKpis), actorId, code
                );
            } else {
                Integer maxOrder = jdbcTemplate.queryForObject(
                    "SELECT ISNULL(MAX(display_order), 0) FROM dbo.kpi_base_metric_definitions", Integer.class
                );
                jdbcTemplate.update(
                    "INSERT INTO dbo.kpi_base_metric_definitions " +
                    "(metric_code, metric_name, unit, cycle_type, owner_org_id, owner_unit_name, " +
                    "source_mode, sync_source_label, allow_dept_override, scope_note, dependent_kpis, display_order, created_by, updated_by) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    code, toNVarChar(name), toNVarChar(unit), cycleType, ownerOrgId, toNVarChar(ownerUnit),
                    sourceMode, toNVarChar(syncLabel), allowOverride ? 1 : 0, toNVarChar(scopeNote),
                    toNVarChar(depKpis), (maxOrder != null ? maxOrder + 1 : 1), actorId, actorId
                );
            }

            resp.put("code", 200);
            resp.put("message", "Đã lưu định nghĩa chỉ số nền.");
            return ResponseEntity.ok(resp);
        } catch (Exception e) {
            log.error("Error saving base metric definition", e);
            resp.put("code", 500);
            resp.put("description", "Lỗi lưu định nghĩa: " + e.getMessage());
            return ResponseEntity.internalServerError().body(resp);
        }
    }

    // -------------------------------------------------------------------------
    // 3. POST /kpi/base-metrics/definitions/assign-owner — Quick owner assignment
    // -------------------------------------------------------------------------
    @PostMapping("/definitions/assign-owner")
    public ResponseEntity<Map<String, Object>> assignOwner(@RequestBody Map<String, Object> body) {
        Map<String, Object> resp = new LinkedHashMap<>();
        try {
            String code = String.valueOf(body.getOrDefault("code", "")).trim();
            String ownerUnit = String.valueOf(body.getOrDefault("ownerUnit", "")).trim();
            Integer ownerOrgId = body.get("ownerOrgId") instanceof Number ? ((Number) body.get("ownerOrgId")).intValue() : null;
            Integer actorId = body.get("actorId") instanceof Number ? ((Number) body.get("actorId")).intValue() : null;

            jdbcTemplate.update(
                "UPDATE dbo.kpi_base_metric_definitions SET owner_org_id = ?, owner_unit_name = ?, updated_by = ?, updated_at = SYSDATETIME() WHERE metric_code = ?",
                ownerOrgId, toNVarChar(ownerUnit), actorId, code
            );
            resp.put("code", 200);
            return ResponseEntity.ok(resp);
        } catch (Exception e) {
            log.error("Error assigning owner unit", e);
            resp.put("code", 500);
            resp.put("description", e.getMessage());
            return ResponseEntity.internalServerError().body(resp);
        }
    }

    // -------------------------------------------------------------------------
    // 4. POST /kpi/base-metrics/definitions/toggle-override — Toggle allow_dept_override
    // -------------------------------------------------------------------------
    @PostMapping("/definitions/toggle-override")
    public ResponseEntity<Map<String, Object>> toggleOverride(@RequestBody Map<String, Object> body) {
        Map<String, Object> resp = new LinkedHashMap<>();
        try {
            String code = String.valueOf(body.getOrDefault("code", "")).trim();
            boolean allow = Boolean.TRUE.equals(body.get("allowDeptOverride"));
            jdbcTemplate.update(
                "UPDATE dbo.kpi_base_metric_definitions SET allow_dept_override = ?, updated_at = SYSDATETIME() WHERE metric_code = ?",
                allow ? 1 : 0, code
            );
            resp.put("code", 200);
            return ResponseEntity.ok(resp);
        } catch (Exception e) {
            log.error("Error toggling override policy", e);
            resp.put("code", 500);
            resp.put("description", e.getMessage());
            return ResponseEntity.internalServerError().body(resp);
        }
    }

    // -------------------------------------------------------------------------
    // 5. POST /kpi/base-metrics/values/save — Submit / Approve / Reject / Unlock / Set Deadline
    // -------------------------------------------------------------------------
    @PostMapping("/values/save")
    public ResponseEntity<Map<String, Object>> saveValue(@RequestBody Map<String, Object> body) {
        Map<String, Object> resp = new LinkedHashMap<>();
        try {
            String metricCode = String.valueOf(body.getOrDefault("metricCode", "")).trim();
            String periodCode = String.valueOf(body.getOrDefault("periodCode", "")).trim();
            if (metricCode.isEmpty() || periodCode.isEmpty()) {
                resp.put("code", 400);
                resp.put("description", "metricCode và periodCode là bắt buộc.");
                return ResponseEntity.badRequest().body(resp);
            }

            List<Map<String, Object>> defRows = jdbcTemplate.queryForList(
                "SELECT id, allow_dept_override FROM dbo.kpi_base_metric_definitions WHERE metric_code = ?", metricCode
            );
            if (defRows.isEmpty()) {
                resp.put("code", 404);
                resp.put("description", "Không tìm thấy chỉ số nền: " + metricCode);
                return ResponseEntity.status(404).body(resp);
            }
            Long metricId = ((Number) defRows.get(0).get("id")).longValue();
            Object ovObj = defRows.get(0).get("allow_dept_override");
            boolean allowDeptOverride = ovObj instanceof Boolean ? (Boolean) ovObj : (ovObj instanceof Number && ((Number) ovObj).intValue() == 1);
            String schoolYear = extractSchoolYear(periodCode);

            List<Map<String, Object>> existingRows = jdbcTemplate.queryForList(
                "SELECT id, metric_value, deadline_date, status, reject_reason, proof_file_name, proof_file_path, proof_file_size, notes " +
                "FROM dbo.kpi_base_metric_values WHERE metric_id = ? AND period_code = ?",
                metricId, toNVarChar(periodCode)
            );
            Map<String, Object> existing = existingRows.isEmpty() ? Collections.emptyMap() : existingRows.get(0);

            BigDecimal oldMetricValue = existing.get("metric_value") != null ? new BigDecimal(existing.get("metric_value").toString()) : null;
            BigDecimal metricValue = oldMetricValue;
            if (body.containsKey("value")) {
                Object rawVal = body.get("value");
                if (rawVal == null || rawVal.toString().trim().isEmpty()) {
                    metricValue = null;
                } else {
                    metricValue = new BigDecimal(rawVal.toString().trim());
                }
            }

            Date deadlineDate = existing.get("deadline_date") instanceof Date ? (Date) existing.get("deadline_date") : null;
            if (body.containsKey("deadline")) {
                Object rawDl = body.get("deadline");
                if (rawDl == null || rawDl.toString().trim().isEmpty()) {
                    deadlineDate = null;
                } else {
                    deadlineDate = Date.valueOf(rawDl.toString().trim().substring(0, 10));
                }
            }

            String status = body.containsKey("status") && body.get("status") != null
                ? String.valueOf(body.get("status")).trim().toUpperCase()
                : (existing.get("status") != null ? String.valueOf(existing.get("status")) : (metricValue != null ? "SUBMITTED" : "EMPTY"));

            String rejectReason = body.containsKey("rejectReason")
                ? (body.get("rejectReason") != null ? String.valueOf(body.get("rejectReason")).trim() : "")
                : ("REJECTED".equals(status) && existing.get("reject_reason") != null ? String.valueOf(existing.get("reject_reason")) : "");

            String note = body.containsKey("note")
                ? (body.get("note") != null ? String.valueOf(body.get("note")).trim() : "")
                : (existing.get("notes") != null ? String.valueOf(existing.get("notes")) : "");

            String proofName = existing.get("proof_file_name") != null ? String.valueOf(existing.get("proof_file_name")) : null;
            String proofPath = existing.get("proof_file_path") != null ? String.valueOf(existing.get("proof_file_path")) : null;
            Long proofSize = existing.get("proof_file_size") instanceof Number ? ((Number) existing.get("proof_file_size")).longValue() : null;

            if (body.containsKey("proofFile")) {
                Object pf = body.get("proofFile");
                if (pf instanceof Map<?, ?>) {
                    Map<?, ?> pfMap = (Map<?, ?>) pf;
                    proofName = pfMap.get("name") != null ? String.valueOf(pfMap.get("name")) : null;
                    proofPath = pfMap.get("path") != null ? String.valueOf(pfMap.get("path")) : proofPath;
                    proofSize = pfMap.get("size") instanceof Number ? ((Number) pfMap.get("size")).longValue() : null;
                } else if (pf == null) {
                    proofName = null;
                    proofPath = null;
                    proofSize = null;
                }
            }

            Integer actorId = body.get("actorId") instanceof Number ? ((Number) body.get("actorId")).intValue() : null;
            String actorName = body.get("actorName") != null ? String.valueOf(body.get("actorName")).trim() : "Hệ thống";
            String actionLabel = body.get("actionLabel") != null ? String.valueOf(body.get("actionLabel")).trim() : "Cập nhật số liệu";

            Long valueId;
            if (!existingRows.isEmpty()) {
                valueId = ((Number) existing.get("id")).longValue();
                jdbcTemplate.update(
                    "UPDATE dbo.kpi_base_metric_values SET " +
                    "metric_value = ?, deadline_date = ?, status = ?, reject_reason = ?, " +
                    "proof_file_name = ?, proof_file_path = ?, proof_file_size = ?, notes = ?, " +
                    "submitted_by = CASE WHEN ? = 'SUBMITTED' THEN ? ELSE submitted_by END, " +
                    "submitted_by_name = CASE WHEN ? = 'SUBMITTED' THEN ? ELSE submitted_by_name END, " +
                    "submitted_at = CASE WHEN ? = 'SUBMITTED' THEN SYSDATETIME() ELSE submitted_at END, " +
                    "approved_by = CASE WHEN ? = 'APPROVED' THEN ? ELSE approved_by END, " +
                    "approved_by_name = CASE WHEN ? = 'APPROVED' THEN ? ELSE approved_by_name END, " +
                    "approved_at = CASE WHEN ? = 'APPROVED' THEN SYSDATETIME() ELSE approved_at END, " +
                    "updated_by = ?, updated_by_name = ?, updated_at = SYSDATETIME() " +
                    "WHERE id = ?",
                    metricValue, deadlineDate, status, toNVarChar(rejectReason),
                    toNVarChar(proofName), toNVarChar(proofPath), proofSize, toNVarChar(note),
                    status, actorId, status, toNVarChar(actorName), status,
                    status, actorId, status, toNVarChar(actorName), status,
                    actorId, toNVarChar(actorName), valueId
                );
            } else {
                jdbcTemplate.update(
                    "INSERT INTO dbo.kpi_base_metric_values " +
                    "(metric_id, period_code, school_year, metric_value, deadline_date, status, reject_reason, " +
                    "proof_file_name, proof_file_path, proof_file_size, notes, " +
                    "submitted_by, submitted_by_name, submitted_at, approved_by, approved_by_name, approved_at, " +
                    "updated_by, updated_by_name) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    metricId, toNVarChar(periodCode), toNVarChar(schoolYear), metricValue, deadlineDate, status, toNVarChar(rejectReason),
                    toNVarChar(proofName), toNVarChar(proofPath), proofSize, toNVarChar(note),
                    "SUBMITTED".equals(status) ? actorId : null,
                    "SUBMITTED".equals(status) ? toNVarChar(actorName) : null,
                    "SUBMITTED".equals(status) ? new Timestamp(System.currentTimeMillis()) : null,
                    "APPROVED".equals(status) ? actorId : null,
                    "APPROVED".equals(status) ? toNVarChar(actorName) : null,
                    "APPROVED".equals(status) ? new Timestamp(System.currentTimeMillis()) : null,
                    actorId, toNVarChar(actorName)
                );
                valueId = jdbcTemplate.queryForObject(
                    "SELECT id FROM dbo.kpi_base_metric_values WHERE metric_id = ? AND period_code = ?",
                    Long.class, metricId, toNVarChar(periodCode)
                );
            }

            // Write audit log
            String logNote = "REJECTED".equals(status)
                ? ("Lý do trả lại: " + rejectReason)
                : (!note.isEmpty() ? note : (proofName != null ? "Minh chứng: " + proofName : "—"));
            jdbcTemplate.update(
                "INSERT INTO dbo.kpi_base_metric_logs " +
                "(value_id, metric_id, metric_code, period_code, action, metric_value, proof_file_name, note, acted_by, acted_by_name) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                valueId, metricId, metricCode, toNVarChar(periodCode), toNVarChar(actionLabel),
                metricValue, toNVarChar(proofName), toNVarChar(logNote), actorId, toNVarChar(actorName)
            );

            Long baseLogId = null;
            try {
                baseLogId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 id FROM dbo.kpi_base_metric_logs WHERE metric_id = ? AND period_code = ? ORDER BY id DESC",
                    Long.class, metricId, toNVarChar(periodCode)
                );
            } catch (Exception ignore) {}

            // Trigger automatic cascade recalculation of dependent KPIs when TTKT approves a value
            List<Map<String, Object>> cascadeResults = Collections.emptyList();
            if ("APPROVED".equals(status) && metricValue != null && cascadeService != null) {
                cascadeResults = cascadeService.recalculateDependentKpis(
                    baseLogId, metricCode, periodCode, oldMetricValue, metricValue, allowDeptOverride, actorId, actorName
                );
            }

            resp.put("code", 200);
            resp.put("id", valueId);
            resp.put("cascadeResults", cascadeResults);
            return ResponseEntity.ok(resp);
        } catch (Exception e) {
            log.error("Error saving base metric value", e);
            resp.put("code", 500);
            resp.put("description", "Lỗi lưu số liệu nền: " + e.getMessage());
            return ResponseEntity.internalServerError().body(resp);
        }
    }

    // -------------------------------------------------------------------------
    // 6. POST /kpi/base-metrics/values/upload-proof — Optional proof file upload
    // -------------------------------------------------------------------------
    @PostMapping(value = "/values/upload-proof", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String, Object>> uploadProof(
        @RequestParam("file") MultipartFile file,
        @RequestParam(value = "metricCode", required = false, defaultValue = "METRIC") String metricCode,
        @RequestParam(value = "periodCode", required = false, defaultValue = "PERIOD") String periodCode
    ) {
        Map<String, Object> resp = new LinkedHashMap<>();
        try {
            if (file == null || file.isEmpty()) {
                resp.put("code", 400);
                resp.put("description", "Tệp minh chứng rỗng.");
                return ResponseEntity.badRequest().body(resp);
            }
            Files.createDirectories(PROOF_UPLOAD_DIR);
            String originalName = file.getOriginalFilename() != null ? file.getOriginalFilename() : "minh_chung";
            String safeBase = originalName.replaceAll("[^a-zA-Z0-9._-]", "_");
            String storedName = System.currentTimeMillis() + "_" + metricCode.replaceAll("[^a-zA-Z0-9_]", "") + "_" + safeBase;
            Path target = PROOF_UPLOAD_DIR.resolve(storedName).normalize();
            if (!target.startsWith(PROOF_UPLOAD_DIR)) {
                resp.put("code", 400);
                resp.put("description", "Tên tệp không hợp lệ.");
                return ResponseEntity.badRequest().body(resp);
            }
            file.transferTo(target.toFile());

            Map<String, Object> proofInfo = new LinkedHashMap<>();
            proofInfo.put("name", originalName);
            proofInfo.put("path", storedName);
            proofInfo.put("size", file.getSize());

            resp.put("code", 200);
            resp.put("proofFile", proofInfo);
            return ResponseEntity.ok(resp);
        } catch (Exception e) {
            log.error("Error uploading base metric proof", e);
            resp.put("code", 500);
            resp.put("description", "Lỗi tải lên minh chứng: " + e.getMessage());
            return ResponseEntity.internalServerError().body(resp);
        }
    }

    // -------------------------------------------------------------------------
    // 7. GET /kpi/base-metrics/values/download-proof — Download/view proof file
    // -------------------------------------------------------------------------
    @GetMapping("/values/download-proof")
    public ResponseEntity<Resource> downloadProof(
        @RequestParam("path") String storedName,
        @RequestParam(value = "name", required = false) String displayName
    ) {
        try {
            Path target = PROOF_UPLOAD_DIR.resolve(storedName).normalize();
            if (!target.startsWith(PROOF_UPLOAD_DIR)) {
                return ResponseEntity.badRequest().build();
            }
            File file = target.toFile();
            if (!file.exists() || !file.isFile()) {
                return ResponseEntity.notFound().build();
            }
            String filename = (displayName != null && !displayName.trim().isEmpty()) ? displayName.trim() : file.getName();
            String encoded = URLEncoder.encode(filename, StandardCharsets.UTF_8).replace("+", "%20");
            return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''" + encoded)
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(new FileSystemResource(file));
        } catch (Exception e) {
            log.error("Error downloading proof", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    // -------------------------------------------------------------------------
    // 8. GET /kpi/base-metrics/logs — Audit history for a metric & period
    // -------------------------------------------------------------------------
    @GetMapping("/logs")
    public ResponseEntity<Map<String, Object>> getLogs(
        @RequestParam("metricCode") String metricCode,
        @RequestParam("periodCode") String periodCode
    ) {
        Map<String, Object> resp = new LinkedHashMap<>();
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT action, metric_value, proof_file_name, note, acted_by_name, acted_at " +
                "FROM dbo.kpi_base_metric_logs " +
                "WHERE metric_code = ? AND period_code = ? " +
                "ORDER BY acted_at DESC, id DESC",
                metricCode.trim(), toNVarChar(periodCode.trim())
            );
            List<Map<String, Object>> history = new ArrayList<>();
            for (Map<String, Object> r : rows) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("action", r.get("action"));
                BigDecimal val = r.get("metric_value") != null ? new BigDecimal(r.get("metric_value").toString()) : null;
                item.put("value", val != null ? val.stripTrailingZeros().toPlainString() : "");
                item.put("proofFileName", r.get("proof_file_name"));
                item.put("note", r.get("note") != null ? r.get("note") : "");
                item.put("updatedBy", r.get("acted_by_name") != null ? r.get("acted_by_name") : "");
                item.put("updatedAt", formatTimestamp(r.get("acted_at")));
                history.add(item);
            }
            resp.put("code", 200);
            resp.put("history", history);
            resp.put("cascadeLogs", cascadeService != null ? cascadeService.getCascadeLogs(metricCode, periodCode) : Collections.emptyList());
            return ResponseEntity.ok(resp);
        } catch (Exception e) {
            log.error("Error fetching base metric logs", e);
            resp.put("code", 500);
            resp.put("description", e.getMessage());
            return ResponseEntity.internalServerError().body(resp);
        }
    }

    // -------------------------------------------------------------------------
    // 9. POST /kpi/base-metrics/values/copy-previous — Copy empty values from previous period
    // -------------------------------------------------------------------------
    @PostMapping("/values/copy-previous")
    public ResponseEntity<Map<String, Object>> copyFromPrevious(@RequestBody Map<String, Object> body) {
        Map<String, Object> resp = new LinkedHashMap<>();
        try {
            String sourcePeriod = String.valueOf(body.getOrDefault("sourcePeriodCode", "")).trim();
            String targetPeriod = String.valueOf(body.getOrDefault("targetPeriodCode", "")).trim();
            Integer actorId = body.get("actorId") instanceof Number ? ((Number) body.get("actorId")).intValue() : null;
            String actorName = body.get("actorName") != null ? String.valueOf(body.get("actorName")).trim() : "TT KT&ĐBCLGD";

            if (sourcePeriod.isEmpty() || targetPeriod.isEmpty()) {
                resp.put("code", 400);
                resp.put("description", "Thiếu thông tin kỳ nguồn hoặc kỳ đích.");
                return ResponseEntity.badRequest().body(resp);
            }

            List<Map<String, Object>> sourceRows = jdbcTemplate.queryForList(
                "SELECT v.metric_id, d.metric_code, v.metric_value " +
                "FROM dbo.kpi_base_metric_values v " +
                "JOIN dbo.kpi_base_metric_definitions d ON d.id = v.metric_id " +
                "WHERE v.period_code = ? AND v.metric_value IS NOT NULL",
                toNVarChar(sourcePeriod)
            );

            int copied = 0;
            String targetYear = extractSchoolYear(targetPeriod);
            for (Map<String, Object> src : sourceRows) {
                Long metricId = ((Number) src.get("metric_id")).longValue();
                String metricCode = String.valueOf(src.get("metric_code"));
                BigDecimal val = new BigDecimal(src.get("metric_value").toString());

                Integer exists = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM dbo.kpi_base_metric_values WHERE metric_id = ? AND period_code = ? AND metric_value IS NOT NULL",
                    Integer.class, metricId, toNVarChar(targetPeriod)
                );
                if (exists != null && exists > 0) continue;

                Integer rowExists = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM dbo.kpi_base_metric_values WHERE metric_id = ? AND period_code = ?",
                    Integer.class, metricId, toNVarChar(targetPeriod)
                );
                String note = "Sao chép từ kỳ trước (" + sourcePeriod + ")";
                if (rowExists != null && rowExists > 0) {
                    jdbcTemplate.update(
                        "UPDATE dbo.kpi_base_metric_values SET metric_value = ?, status = 'SUBMITTED', notes = ?, updated_by = ?, updated_by_name = ?, updated_at = SYSDATETIME() " +
                        "WHERE metric_id = ? AND period_code = ?",
                        val, toNVarChar(note), actorId, toNVarChar(actorName), metricId, toNVarChar(targetPeriod)
                    );
                } else {
                    jdbcTemplate.update(
                        "INSERT INTO dbo.kpi_base_metric_values (metric_id, period_code, school_year, metric_value, status, notes, updated_by, updated_by_name) " +
                        "VALUES (?, ?, ?, ?, 'SUBMITTED', ?, ?, ?)",
                        metricId, toNVarChar(targetPeriod), toNVarChar(targetYear), val, toNVarChar(note), actorId, toNVarChar(actorName)
                    );
                }
                copied++;
            }

            resp.put("code", 200);
            resp.put("copiedCount", copied);
            return ResponseEntity.ok(resp);
        } catch (Exception e) {
            log.error("Error copying previous period base metrics", e);
            resp.put("code", 500);
            resp.put("description", e.getMessage());
            return ResponseEntity.internalServerError().body(resp);
        }
    }
}
