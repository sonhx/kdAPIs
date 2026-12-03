package com.kpi;

import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.*;
import org.json.JSONArray;
import org.json.JSONObject;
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

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.text.Normalizer;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * KpiG204Controller - Dedicated REST endpoints for KPI G2.04
 * - G2.04: "Tỷ lệ GV hướng dẫn ĐATN" = (Σ GV hướng dẫn / Σ Tổng GV cơ hữu) × 100%
 * - Multi-department fan-in from specialized faculties (Khoa chuyên môn).
 * - Each faculty provides its own supervising count and total full-time lecturers.
 * - Period cycle: Năm học (School Year, cycle_id = 7, e.g. SCHOOLYEAR_2025-2026).
 * - Option B + Auto-publish:
 *     • Incomplete: provisional (Tạm tính X/Y Khoa) on G2.04 panel only.
 *     • 100% applicable faculties submitted: auto-publishes to kpi_data_points.
 *     • TT KT&ĐBCLGD can manually Finalize (publish & lock) or Unlock at any time.
 */
@RestController
@RequestMapping({"/api/kpi/g204", "/kpi/g204"})
public class KpiG204Controller {

    private static final Logger log = LoggerFactory.getLogger(KpiG204Controller.class);
    private static final String TEMPLATE_FILENAME = "mau_g204_gv_huong_dan_datn.xlsx";
    private static final Path PROOF_UPLOAD_DIR = Paths.get("uploads", "g204").toAbsolutePath().normalize();

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private kpiExtend kpiExtendService;

    @Autowired(required = false)
    private KpiBaseMetricService kpiBaseMetricService;

    private Object toNVarChar(String val) {
        return val == null ? null : new SqlParameterValue(Types.NVARCHAR, val);
    }

    private String normalizeSchoolYear(String raw) {
        if (raw == null) return null;
        Matcher m = Pattern.compile("(\\d{4})\\s*[-_–]\\s*(\\d{4})").matcher(raw.trim());
        return m.find() ? (m.group(1) + "-" + m.group(2)) : null;
    }

    private String normalizePeriod(String period) {
        if (period != null && !period.trim().isEmpty()) {
            String sy = normalizeSchoolYear(period);
            if (sy != null) return "SCHOOLYEAR_" + sy;
            return period.trim().toUpperCase();
        }
        return "SCHOOLYEAR_2025-2026";
    }

    private String extractSchoolYear(String periodCode) {
        String sy = normalizeSchoolYear(periodCode);
        return sy != null ? sy : "2025-2026";
    }

    private String getPreviousPeriodCode(String schoolYear) {
        if (schoolYear == null) return null;
        Matcher m = Pattern.compile("^(\\d{4})-(\\d{4})$").matcher(schoolYear.trim());
        if (m.find()) {
            int y1 = Integer.parseInt(m.group(1)) - 1;
            int y2 = Integer.parseInt(m.group(2)) - 1;
            return "SCHOOLYEAR_" + y1 + "-" + y2;
        }
        return null;
    }

    private String normalizeText(String s) {
        if (s == null) return "";
        String n = Normalizer.normalize(s, Normalizer.Form.NFD);
        return n.replaceAll("\\p{InCombiningDiacriticalMarks}+", "")
                .replace('đ', 'd')
                .replace('Đ', 'D')
                .toLowerCase(Locale.ROOT)
                .replaceAll("\\s+", " ")
                .trim();
    }

    private String formatTimestamp(Object tsObj) {
        if (tsObj == null) return "";
        if (tsObj instanceof Timestamp) {
            return new SimpleDateFormat("yyyy-MM-dd HH:mm").format(new Date(((Timestamp) tsObj).getTime()));
        }
        String s = tsObj.toString();
        return s.length() >= 16 ? s.substring(0, 16).replace('T', ' ') : s;
    }

    private boolean toBool(Object val) {
        if (val == null) return false;
        if (val instanceof Boolean) return (Boolean) val;
        if (val instanceof Number) return ((Number) val).intValue() != 0;
        String s = val.toString().trim();
        return "1".equals(s) || "true".equalsIgnoreCase(s);
    }

    // -------------------------------------------------------------------------
    // 1. GET /kpi/g204/data
    // -------------------------------------------------------------------------
    @GetMapping("/data")
    public ResponseEntity<String> getData(
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "org_id", required = false) String orgId) {
        try {
            String periodCode = normalizePeriod(period);
            JSONObject payload = buildDataResponse(periodCode);
            payload.put("status", "SUCCESS");
            return ResponseEntity.ok(payload.toString());
        } catch (Exception e) {
            log.error("Error fetching G2.04 data", e);
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", "Lỗi tải dữ liệu KPI G2.04: " + e.getMessage());
            return ResponseEntity.internalServerError().body(err.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 2. GET /kpi/g204/progress (lightweight summary for KpiInput table pill)
    // -------------------------------------------------------------------------
    @GetMapping("/progress")
    public ResponseEntity<String> getProgress(
            @RequestParam(value = "period", required = false) String period) {
        try {
            String periodCode = normalizePeriod(period);
            PeriodAggregation agg = computeAggregation(periodCode);
            JSONObject res = new JSONObject();
            res.put("status", "SUCCESS");
            res.put("period_code", periodCode);
            res.put("school_year", agg.schoolYear);
            res.put("submitted_count", agg.submittedCount);
            res.put("na_count", agg.naCount);
            res.put("pending_count", agg.pendingCount);
            res.put("applicable_count", agg.applicableCount);
            res.put("expected_count", agg.expectedCount);
            res.put("completion_pct", agg.completionPct);
            res.put("is_complete", agg.isComplete);
            res.put("is_finalized", agg.isFinalized);
            res.put("is_published", agg.isPublished);
            res.put("publish_mode", agg.publishMode != null ? agg.publishMode : "");
            res.put("aggregated_rate", agg.aggregatedRate != null ? agg.aggregatedRate : JSONObject.NULL);
            res.put("total_supervising", agg.totalSupervising);
            res.put("total_fulltime", agg.totalFulltime);
            return ResponseEntity.ok(res.toString());
        } catch (Exception e) {
            log.error("Error fetching G2.04 progress", e);
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", e.getMessage());
            return ResponseEntity.internalServerError().body(err.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 3. POST /kpi/g204/submit (Immediate submit for a single faculty)
    // -------------------------------------------------------------------------
    @PostMapping("/submit")
    public ResponseEntity<String> submitDepartmentData(@RequestBody Map<String, Object> body) {
        JSONObject result = new JSONObject();
        try {
            String periodCode = normalizePeriod(Objects.toString(body.get("period"), null));
            String schoolYear = extractSchoolYear(periodCode);
            String orgId = body.get("org_id") != null ? body.get("org_id").toString().trim() : "";

            if (orgId.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", "Thiếu mã đơn vị (org_id) của Khoa chuyên môn.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            // Check period lock
            Map<String, Object> periodStatus = fetchPeriodStatusRow(periodCode);
            if (periodStatus != null && toBool(periodStatus.get("is_finalized"))) {
                result.put("status", "ERROR");
                result.put("message", "Kỳ " + schoolYear + " đã được TT KT&ĐBCLGD chốt và khóa số liệu. Vui lòng mở khóa trước khi chỉnh sửa.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            String status = body.get("status") != null ? body.get("status").toString().trim().toUpperCase() : "SUBMITTED";
            if (!"SUBMITTED".equals(status) && !"NOT_APPLICABLE".equals(status)) {
                status = "SUBMITTED";
            }

            Integer supervising = parseNullableInt(body.get("supervising_lecturers"));
            Integer totalFulltime = parseNullableInt(body.get("total_fulltime_lecturers"));
            Double rate = null;
            String naReason = body.get("na_reason") != null ? body.get("na_reason").toString().trim() : null;
            String notes = body.get("notes") != null ? body.get("notes").toString().trim() : "";
            boolean isAdminEntry = toBool(body.get("is_admin_entry"));
            String sourceMode = isAdminEntry ? "ADMIN_ENTRY" : "DEPT_FORM";

            if ("SUBMITTED".equals(status)) {
                if (supervising == null || supervising < 0) {
                    result.put("status", "ERROR");
                    result.put("message", "Số GV hướng dẫn ĐATN phải là số nguyên không âm (≥ 0).");
                    return ResponseEntity.badRequest().body(result.toString());
                }
                if (totalFulltime == null || totalFulltime <= 0) {
                    result.put("status", "ERROR");
                    result.put("message", "Tổng GV cơ hữu của Khoa phải là số nguyên dương (> 0).");
                    return ResponseEntity.badRequest().body(result.toString());
                }
                if (supervising > totalFulltime) {
                    result.put("status", "ERROR");
                    result.put("message", "Số GV hướng dẫn ĐATN (" + supervising + ") không được lớn hơn Tổng GV cơ hữu của Khoa (" + totalFulltime + ").");
                    return ResponseEntity.badRequest().body(result.toString());
                }
                rate = BigDecimal.valueOf((supervising * 100.0) / totalFulltime)
                        .setScale(2, RoundingMode.HALF_UP)
                        .doubleValue();
                naReason = null;
            } else {
                supervising = null;
                totalFulltime = null;
                rate = null;
                if (naReason == null || naReason.isEmpty()) {
                    naReason = "Không có sinh viên làm ĐATN trong năm học này";
                }
            }

            // Resolve org_code and org_name from scope or orgs table
            String orgCode = body.get("org_code") != null ? body.get("org_code").toString().trim() : null;
            String orgName = body.get("org_name") != null ? body.get("org_name").toString().trim() : null;
            Map<String, Object> orgInfo = resolveOrgInfo(orgId);
            if (orgInfo != null) {
                if (orgCode == null || orgCode.isEmpty()) orgCode = Objects.toString(orgInfo.get("org_code"), null);
                if (orgName == null || orgName.isEmpty()) orgName = Objects.toString(orgInfo.get("org_name"), null);
            }
            if (orgName == null || orgName.isEmpty()) orgName = orgId;

            Integer actorId = parseNullableInt(body.get("submitted_by"));
            String actorName = body.get("submitted_by_name") != null ? body.get("submitted_by_name").toString().trim() : "";

            upsertDepartmentSubmission(
                periodCode, schoolYear, orgId, orgCode, orgName,
                supervising, totalFulltime, rate, status, naReason,
                sourceMode, notes, null, null, actorId, actorName
            );

            // Recompute period aggregation & auto-publish if 100% complete
            PeriodAggregation agg = recalculateAndAutoPublish(periodCode, false, actorId, actorName);

            JSONObject response = buildDataResponse(periodCode);
            response.put("status", "SUCCESS");
            if (agg.isPublished && "AUTO_COMPLETE".equals(agg.publishMode)) {
                response.put("message", "Đã lưu số liệu cho " + orgName + ". Tất cả các Khoa đã hoàn tất (" + agg.submittedCount + "/" + agg.applicableCount + ") → Hệ thống tự động công bố G2.04 = " + String.format("%.2f%%", agg.aggregatedRate) + " lên Dashboard!");
            } else {
                response.put("message", "Đã lưu số liệu G2.04 cho " + orgName + " thành công.");
            }
            return ResponseEntity.ok(response.toString());
        } catch (Exception e) {
            log.error("Error submitting G2.04 department data", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi lưu số liệu G2.04: " + e.getMessage());
            return ResponseEntity.badRequest().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 4. POST /kpi/g204/proof (Upload optional proof file for a faculty)
    // -------------------------------------------------------------------------
    @PostMapping(value = "/proof", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<String> uploadProof(
            @RequestParam("file") MultipartFile file,
            @RequestParam("period") String period,
            @RequestParam("org_id") String orgId,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {
        JSONObject result = new JSONObject();
        try {
            if (file == null || file.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", "Vui lòng chọn tệp minh chứng hợp lệ.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            String periodCode = normalizePeriod(period);
            Map<String, Object> periodStatus = fetchPeriodStatusRow(periodCode);
            if (periodStatus != null && toBool(periodStatus.get("is_finalized"))) {
                result.put("status", "ERROR");
                result.put("message", "Kỳ đã bị khóa. Không thể tải thêm minh chứng.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            List<Map<String, Object>> existing = jdbcTemplate.queryForList(
                "SELECT id FROM dbo.kpi_g204_dept_submissions WHERE period_code = ? AND org_id = ?",
                periodCode, orgId
            );
            if (existing.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", "Vui lòng lưu số liệu của Khoa trước khi đính kèm minh chứng.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            String originalName = file.getOriginalFilename() != null ? Paths.get(file.getOriginalFilename()).getFileName().toString() : "minh_chung.pdf";
            String safeName = originalName.replaceAll("[^a-zA-Z0-9._-]", "_");
            Path periodDir = PROOF_UPLOAD_DIR.resolve(periodCode);
            Files.createDirectories(periodDir);
            String storedFileName = orgId.replaceAll("[^a-zA-Z0-9_-]", "") + "_" + System.currentTimeMillis() + "_" + safeName;
            Path targetPath = periodDir.resolve(storedFileName).normalize();
            file.transferTo(targetPath.toFile());

            long subId = ((Number) existing.get(0).get("id")).longValue();
            jdbcTemplate.update(
                "UPDATE dbo.kpi_g204_dept_submissions SET proof_file_name = ?, proof_file_path = ?, proof_file_size = ?, " +
                "updated_by = ?, updated_by_name = ?, updated_at = SYSDATETIME() WHERE id = ?",
                toNVarChar(originalName), toNVarChar(targetPath.toString()), file.getSize(),
                actorId, toNVarChar(actorName), subId
            );

            JSONObject resp = buildDataResponse(periodCode);
            resp.put("status", "SUCCESS");
            resp.put("message", "Đã đính kèm minh chứng \"" + originalName + "\" thành công.");
            return ResponseEntity.ok(resp.toString());
        } catch (Exception e) {
            log.error("Error uploading G2.04 proof file", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi tải tệp minh chứng: " + e.getMessage());
            return ResponseEntity.internalServerError().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 5. GET /kpi/g204/proof/{id}
    // -------------------------------------------------------------------------
    @GetMapping("/proof/{id}")
    public ResponseEntity<Resource> downloadProof(@PathVariable("id") Long id) {
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT proof_file_name, proof_file_path FROM dbo.kpi_g204_dept_submissions WHERE id = ?", id
            );
            if (rows.isEmpty() || rows.get(0).get("proof_file_path") == null) {
                return ResponseEntity.notFound().build();
            }
            Path path = Paths.get(rows.get(0).get("proof_file_path").toString());
            if (!Files.exists(path)) {
                return ResponseEntity.notFound().build();
            }
            String fileName = Objects.toString(rows.get(0).get("proof_file_name"), path.getFileName().toString());
            String encoded = URLEncoder.encode(fileName, StandardCharsets.UTF_8).replace("+", "%20");
            Resource res = new FileSystemResource(path.toFile());
            return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''" + encoded)
                .body(res);
        } catch (Exception e) {
            log.error("Error downloading G2.04 proof", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    // -------------------------------------------------------------------------
    // 6. POST /kpi/g204/finalize (Manual Finalize & Lock by TT KT&ĐBCLGD)
    // -------------------------------------------------------------------------
    @PostMapping("/finalize")
    public ResponseEntity<String> finalizePeriod(@RequestBody Map<String, Object> body) {
        JSONObject result = new JSONObject();
        try {
            String periodCode = normalizePeriod(Objects.toString(body.get("period"), null));
            Integer actorId = parseNullableInt(body.get("actor_id"));
            String actorName = body.get("actor_name") != null ? body.get("actor_name").toString().trim() : "TT KT&ĐBCLGD";

            PeriodAggregation agg = computeAggregation(periodCode);
            if (agg.submittedCount <= 0 || agg.totalFulltime <= 0 || agg.aggregatedRate == null) {
                result.put("status", "ERROR");
                result.put("message", "Chưa có Khoa chuyên môn nào nộp số liệu hợp lệ để chốt kỳ " + agg.schoolYear + ".");
                return ResponseEntity.badRequest().body(result.toString());
            }

            recalculateAndAutoPublish(periodCode, true, actorId, actorName);

            JSONObject resp = buildDataResponse(periodCode);
            resp.put("status", "SUCCESS");
            resp.put("message", String.format(
                "Đã chốt và công bố KPI G2.04 năm học %s = %.2f%% (%d/%d Khoa) lên Dashboard.",
                agg.schoolYear, agg.aggregatedRate, agg.submittedCount, agg.applicableCount
            ));
            return ResponseEntity.ok(resp.toString());
        } catch (Exception e) {
            log.error("Error finalizing G2.04 period", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi chốt số liệu G2.04: " + e.getMessage());
            return ResponseEntity.internalServerError().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 7. POST /kpi/g204/unlock (Re-open locked period for edits)
    // -------------------------------------------------------------------------
    @PostMapping("/unlock")
    public ResponseEntity<String> unlockPeriod(@RequestBody Map<String, Object> body) {
        JSONObject result = new JSONObject();
        try {
            String periodCode = normalizePeriod(Objects.toString(body.get("period"), null));
            jdbcTemplate.update(
                "UPDATE dbo.kpi_g204_period_status SET is_finalized = 0, updated_at = SYSDATETIME() WHERE period_code = ?",
                periodCode
            );
            JSONObject resp = buildDataResponse(periodCode);
            resp.put("status", "SUCCESS");
            resp.put("message", "Đã mở khóa kỳ " + extractSchoolYear(periodCode) + ". Các Khoa có thể tiếp tục cập nhật số liệu.");
            return ResponseEntity.ok(resp.toString());
        } catch (Exception e) {
            log.error("Error unlocking G2.04 period", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi mở khóa kỳ G2.04: " + e.getMessage());
            return ResponseEntity.internalServerError().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 8. GET & POST /kpi/g204/scope (Configure participating specialized faculties)
    // -------------------------------------------------------------------------
    @GetMapping("/scope")
    public ResponseEntity<String> getScope() {
        try {
            JSONObject res = new JSONObject();
            List<Map<String, Object>> scopeRows = jdbcTemplate.queryForList(
                "SELECT org_id, org_code, org_name, org_short_name, is_active, display_order " +
                "FROM dbo.kpi_g204_scope_orgs ORDER BY display_order ASC, org_name ASC"
            );
            Set<String> activeIds = new HashSet<>();
            JSONArray scopeArr = new JSONArray();
            for (Map<String, Object> r : scopeRows) {
                String oid = Objects.toString(r.get("org_id"), "");
                boolean active = toBool(r.get("is_active"));
                if (active) activeIds.add(oid);
                JSONObject jo = new JSONObject();
                jo.put("org_id", oid);
                jo.put("org_code", Objects.toString(r.get("org_code"), ""));
                jo.put("org_name", Objects.toString(r.get("org_name"), ""));
                jo.put("org_short_name", Objects.toString(r.get("org_short_name"), ""));
                jo.put("is_active", active);
                jo.put("display_order", r.get("display_order") != null ? ((Number) r.get("display_order")).intValue() : 0);
                scopeArr.put(jo);
            }

            JSONArray allOrgsArr = new JSONArray();
            try {
                List<Map<String, Object>> orgRows = jdbcTemplate.queryForList(
                    "SELECT id, maDonVi, ten, tenVietTat, level FROM dbo.orgs " +
                    "WHERE (isDeleted = 0 OR isDeleted IS NULL) " +
                    "AND LTRIM(ten) NOT LIKE N'Bộ môn%' AND LTRIM(ten) NOT LIKE N'Bo mon%' " +
                    "AND LTRIM(ten) NOT LIKE N'Ban %' " +
                    "AND LTRIM(ten) NOT LIKE N'Bộ phận%' AND LTRIM(ten) NOT LIKE N'Bo phan%' " +
                    "AND LTRIM(ten) NOT LIKE N'Các %' AND LTRIM(ten) NOT LIKE N'Cac %' " +
                    "AND LTRIM(ten) NOT LIKE N'Cơ sở%' AND LTRIM(ten) NOT LIKE N'Co so%' " +
                    "AND LTRIM(ten) NOT LIKE N'Học viện%' AND LTRIM(ten) NOT LIKE N'Hoc vien%' " +
                    "AND LTRIM(ten) NOT LIKE N'Hội đồng%' AND LTRIM(ten) NOT LIKE N'Hoi dong%' " +
                    "AND LTRIM(ten) NOT LIKE N'Lab %' " +
                    "AND LTRIM(ten) NOT LIKE N'Lãnh đạo%' AND LTRIM(ten) NOT LIKE N'Lanh dao%' " +
                    "AND LTRIM(ten) NOT LIKE N'Phòng %' AND LTRIM(ten) NOT LIKE N'Phong %' " +
                    "AND LTRIM(ten) NOT LIKE N'Văn phòng%' AND LTRIM(ten) NOT LIKE N'Van phong%' " +
                    "AND LTRIM(ten) NOT LIKE N'Trung tâm%' AND LTRIM(ten) NOT LIKE N'Trung tam%' " +
                    "ORDER BY ten ASC"
                );
                for (Map<String, Object> o : orgRows) {
                    String oid = Objects.toString(o.get("id"), "");
                    JSONObject jo = new JSONObject();
                    jo.put("org_id", oid);
                    jo.put("org_code", Objects.toString(o.get("maDonVi"), ""));
                    jo.put("org_name", Objects.toString(o.get("ten"), ""));
                    jo.put("org_short_name", Objects.toString(o.get("tenVietTat"), ""));
                    jo.put("level", o.get("level") != null ? ((Number) o.get("level")).intValue() : 0);
                    jo.put("is_selected", activeIds.contains(oid));
                    allOrgsArr.put(jo);
                }
            } catch (Exception ex) {
                log.warn("Could not list dbo.orgs for G2.04 scope: {}", ex.getMessage());
            }

            res.put("status", "SUCCESS");
            res.put("scope_orgs", scopeArr);
            res.put("all_orgs", allOrgsArr);
            return ResponseEntity.ok(res.toString());
        } catch (Exception e) {
            log.error("Error getting G2.04 scope", e);
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", e.getMessage());
            return ResponseEntity.internalServerError().body(err.toString());
        }
    }

    @PostMapping("/scope")
    @SuppressWarnings("unchecked")
    public ResponseEntity<String> saveScope(@RequestBody Map<String, Object> body) {
        JSONObject res = new JSONObject();
        try {
            List<String> selectedIds = new ArrayList<>();
            Object rawIds = body.get("org_ids");
            if (rawIds instanceof List<?>) {
                for (Object item : (List<?>) rawIds) {
                    if (item != null && !item.toString().trim().isEmpty()) {
                        selectedIds.add(item.toString().trim());
                    }
                }
            }
            Integer actorId = parseNullableInt(body.get("actor_id"));
            String actorName = body.get("actor_name") != null ? body.get("actor_name").toString().trim() : "";
            String periodCode = body.get("period") != null ? normalizePeriod(body.get("period").toString()) : null;

            // Deactivate all first
            jdbcTemplate.update("UPDATE dbo.kpi_g204_scope_orgs SET is_active = 0, updated_by = ?, updated_at = SYSDATETIME()", actorId);

            int order = 1;
            for (String oid : selectedIds) {
                Map<String, Object> orgInfo = resolveOrgInfo(oid);
                String orgCode = orgInfo != null ? Objects.toString(orgInfo.get("org_code"), "") : "";
                String orgName = orgInfo != null ? Objects.toString(orgInfo.get("org_name"), oid) : oid;
                String orgShort = orgInfo != null ? Objects.toString(orgInfo.get("org_short_name"), "") : "";

                Integer cnt = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM dbo.kpi_g204_scope_orgs WHERE org_id = ?", Integer.class, oid
                );
                if (cnt != null && cnt > 0) {
                    jdbcTemplate.update(
                        "UPDATE dbo.kpi_g204_scope_orgs SET is_active = 1, display_order = ?, org_code = ?, org_name = ?, org_short_name = ?, updated_by = ?, updated_at = SYSDATETIME() WHERE org_id = ?",
                        order++, toNVarChar(orgCode), toNVarChar(orgName), toNVarChar(orgShort), actorId, oid
                    );
                } else {
                    jdbcTemplate.update(
                        "INSERT INTO dbo.kpi_g204_scope_orgs (org_id, org_code, org_name, org_short_name, is_active, display_order, created_by, updated_by) VALUES (?, ?, ?, ?, 1, ?, ?, ?)",
                        oid, toNVarChar(orgCode), toNVarChar(orgName), toNVarChar(orgShort), order++, actorId, actorId
                    );
                }
            }

            if (periodCode != null) {
                recalculateAndAutoPublish(periodCode, false, actorId, actorName);
                JSONObject data = buildDataResponse(periodCode);
                data.put("status", "SUCCESS");
                data.put("message", "Đã cập nhật danh sách " + selectedIds.size() + " Khoa chuyên môn áp dụng G2.04.");
                return ResponseEntity.ok(data.toString());
            }

            res.put("status", "SUCCESS");
            res.put("message", "Đã cập nhật danh sách " + selectedIds.size() + " Khoa chuyên môn áp dụng G2.04.");
            return ResponseEntity.ok(res.toString());
        } catch (Exception e) {
            log.error("Error saving G2.04 scope", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi lưu cấu hình Khoa chuyên môn: " + e.getMessage());
            return ResponseEntity.internalServerError().body(res.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 9. GET /kpi/g204/template (Live pre-filled with configured faculties or static fallback)
    // -------------------------------------------------------------------------
    @GetMapping("/template")
    public ResponseEntity<byte[]> downloadTemplate(
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "prefill", required = false, defaultValue = "true") boolean prefill) {
        try {
            if (prefill) {
                List<Map<String, Object>> activeScope = jdbcTemplate.queryForList(
                    "SELECT org_code, org_name FROM dbo.kpi_g204_scope_orgs WHERE is_active = 1 ORDER BY display_order ASC, org_name ASC"
                );
                if (!activeScope.isEmpty()) {
                    String sy = extractSchoolYear(normalizePeriod(period));
                    byte[] liveData = buildDynamicWorkbook(sy, activeScope);
                    return buildXlsxDownloadResponse(liveData);
                }
            }

            String[] possiblePaths = {
                "e:/eclipse-workspace/qa-ims/apps/qa-dashboard/public/templates/" + TEMPLATE_FILENAME,
                "public/templates/" + TEMPLATE_FILENAME
            };
            for (String p : possiblePaths) {
                File f = new File(p);
                if (f.exists() && f.canRead()) {
                    byte[] data = Files.readAllBytes(Paths.get(p));
                    return buildXlsxDownloadResponse(data);
                }
            }
            byte[] fallback = buildDynamicWorkbook(extractSchoolYear(normalizePeriod(period)), Collections.emptyList());
            return buildXlsxDownloadResponse(fallback);
        } catch (Exception e) {
            log.error("Error downloading G2.04 template", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    private ResponseEntity<byte[]> buildXlsxDownloadResponse(byte[] data) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
        headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + TEMPLATE_FILENAME + "\"");
        headers.setContentLength(data.length);
        return ResponseEntity.ok().headers(headers).body(data);
    }

    private byte[] buildDynamicWorkbook(String schoolYear, List<Map<String, Object>> scopeOrgs) throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            XSSFSheet sheet = wb.createSheet("G2.04 - GV huong dan DATN");

            XSSFCellStyle titleStyle = wb.createCellStyle();
            XSSFFont titleFont = wb.createFont();
            titleFont.setBold(true);
            titleFont.setFontHeightInPoints((short) 13);
            titleFont.setColor(IndexedColors.WHITE.getIndex());
            titleStyle.setFont(titleFont);
            titleStyle.setFillForegroundColor(new XSSFColor(new byte[]{(byte) 29, (byte) 78, (byte) 216}, null));
            titleStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            titleStyle.setAlignment(HorizontalAlignment.CENTER);
            titleStyle.setVerticalAlignment(VerticalAlignment.CENTER);

            XSSFCellStyle subStyle = wb.createCellStyle();
            XSSFFont subFont = wb.createFont();
            subFont.setItalic(true);
            subFont.setFontHeightInPoints((short) 10);
            subStyle.setFont(subFont);
            subStyle.setFillForegroundColor(new XSSFColor(new byte[]{(byte) 239, (byte) 246, (byte) 255}, null));
            subStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            subStyle.setAlignment(HorizontalAlignment.CENTER);

            XSSFCellStyle hdrStyle = wb.createCellStyle();
            XSSFFont hdrFont = wb.createFont();
            hdrFont.setBold(true);
            hdrFont.setColor(IndexedColors.WHITE.getIndex());
            hdrStyle.setFont(hdrFont);
            hdrStyle.setFillForegroundColor(new XSSFColor(new byte[]{(byte) 30, (byte) 64, (byte) 175}, null));
            hdrStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            hdrStyle.setAlignment(HorizontalAlignment.CENTER);
            hdrStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            hdrStyle.setWrapText(true);

            XSSFCellStyle dataStyle = wb.createCellStyle();
            dataStyle.setBorderTop(BorderStyle.THIN);
            dataStyle.setBorderBottom(BorderStyle.THIN);
            dataStyle.setBorderLeft(BorderStyle.THIN);
            dataStyle.setBorderRight(BorderStyle.THIN);

            XSSFCellStyle centerStyle = wb.createCellStyle();
            centerStyle.cloneStyleFrom(dataStyle);
            centerStyle.setAlignment(HorizontalAlignment.CENTER);

            sheet.addMergedRegion(new CellRangeAddress(0, 0, 0, 8));
            Row r0 = sheet.createRow(0);
            r0.setHeightInPoints(28);
            Cell c0 = r0.createCell(0);
            c0.setCellValue("KÊ KHAI KPI G2.04 — TỶ LỆ GIẢNG VIÊN HƯỚNG DẪN ĐỒ ÁN TỐT NGHIỆP (THEO KHOA CHUYÊN MÔN)");
            c0.setCellStyle(titleStyle);

            sheet.addMergedRegion(new CellRangeAddress(1, 1, 0, 8));
            Row r1 = sheet.createRow(1);
            r1.setHeightInPoints(20);
            Cell c1 = r1.createCell(0);
            c1.setCellValue("Công thức toàn trường: (Σ GV hướng dẫn ÷ Σ Tổng GV cơ hữu các Khoa) × 100% | Chu kỳ: Năm học | Để trống dòng Khoa chưa nộp");
            c1.setCellStyle(subStyle);

            Row hdr = sheet.createRow(3);
            hdr.setHeightInPoints(32);
            String[] headers = {
                "STT", "Năm học (*)", "Mã Khoa", "Tên Khoa chuyên môn (*)",
                "Số GV hướng dẫn ĐATN (*)", "Tổng GV cơ hữu của Khoa (*)",
                "Tỷ lệ G2.04 (%)", "Không áp dụng (N/A)", "Ghi chú"
            };
            int[] widths = {2200, 4200, 3800, 10500, 6200, 6600, 4600, 5200, 8000};
            for (int i = 0; i < headers.length; i++) {
                sheet.setColumnWidth(i, widths[i]);
                Cell cell = hdr.createCell(i);
                cell.setCellValue(headers[i]);
                cell.setCellStyle(hdrStyle);
            }

            List<Map<String, Object>> rowsToWrite = scopeOrgs;
            if (rowsToWrite.isEmpty()) {
                rowsToWrite = Arrays.asList(
                    Map.of("org_code", "KCN1", "org_name", "Khoa Công nghệ thông tin 1"),
                    Map.of("org_code", "KAT1", "org_name", "Khoa An toàn thông tin"),
                    Map.of("org_code", "KVT1", "org_name", "Khoa Viễn thông 1"),
                    Map.of("org_code", "KDT1", "org_name", "Khoa Kỹ thuật điện tử 1"),
                    Map.of("org_code", "KQT1", "org_name", "Khoa Quản trị kinh doanh 1"),
                    Map.of("org_code", "KTC1", "org_name", "Khoa Tài chính kế toán 1"),
                    Map.of("org_code", "KTT1", "org_name", "Khoa Đa phương tiện")
                );
            }

            int startRow = 4;
            for (int i = 0; i < rowsToWrite.size(); i++) {
                int rIdx = startRow + i;
                int excelRow = rIdx + 1;
                Row row = sheet.createRow(rIdx);
                row.setHeightInPoints(22);

                Cell sttCell = row.createCell(0);
                sttCell.setCellValue(i + 1);
                sttCell.setCellStyle(centerStyle);

                Cell syCell = row.createCell(1);
                syCell.setCellValue(schoolYear);
                syCell.setCellStyle(centerStyle);

                Cell codeCell = row.createCell(2);
                codeCell.setCellValue(Objects.toString(rowsToWrite.get(i).get("org_code"), ""));
                codeCell.setCellStyle(centerStyle);

                Cell nameCell = row.createCell(3);
                nameCell.setCellValue(Objects.toString(rowsToWrite.get(i).get("org_name"), ""));
                nameCell.setCellStyle(dataStyle);

                row.createCell(4).setCellStyle(centerStyle);
                row.createCell(5).setCellStyle(centerStyle);

                Cell rateCell = row.createCell(6);
                rateCell.setCellFormula(
                    "IF(AND(ISNUMBER(E" + excelRow + "),ISNUMBER(F" + excelRow + "),F" + excelRow + ">0),ROUND(E" + excelRow + "/F" + excelRow + "*100,2),\"\")"
                );
                rateCell.setCellStyle(centerStyle);

                row.createCell(7).setCellStyle(centerStyle);
                row.createCell(8).setCellStyle(dataStyle);
            }

            int totalIdx = startRow + rowsToWrite.size();
            int firstExcel = startRow + 1;
            int lastExcel = startRow + rowsToWrite.size();
            Row totRow = sheet.createRow(totalIdx);
            totRow.setHeightInPoints(24);
            totRow.createCell(3).setCellValue("TỔNG HỢP TOÀN TRƯỜNG (Tự tính)");
            totRow.createCell(4).setCellFormula("SUM(E" + firstExcel + ":E" + lastExcel + ")");
            totRow.createCell(5).setCellFormula("SUM(F" + firstExcel + ":F" + lastExcel + ")");
            int totExcel = totalIdx + 1;
            totRow.createCell(6).setCellFormula("IF(F" + totExcel + ">0,ROUND(E" + totExcel + "/F" + totExcel + "*100,2),\"\")");

            XSSFSheet guide = wb.createSheet("Huong dan");
            guide.setColumnWidth(0, 26000);
            String[] lines = {
                "HƯỚNG DẪN SỬ DỤNG BIỂU MẪU KPI G2.04 — TỶ LỆ GV HƯỚNG DẪN ĐATN (CHU KỲ NĂM HỌC)",
                "1. Mỗi dòng tương ứng với 01 Khoa chuyên môn trong năm học cần kê khai.",
                "2. Cột E (Số GV hướng dẫn ĐATN) và Cột F (Tổng GV cơ hữu của Khoa): nhập số nguyên, đảm bảo 0 ≤ Cột E ≤ Cột F và Cột F > 0.",
                "3. Nếu Khoa không có sinh viên làm ĐATN trong năm học: để trống Cột E, F và nhập 'N/A' vào Cột H (kèm lý do ở Cột I).",
                "4. Các dòng Khoa chưa nhập số liệu (để trống Cột E, F, H) sẽ được hệ thống tự động bỏ qua khi tải lên.",
                "5. Công thức toàn trường tính theo tỷ lệ có trọng số: (Σ GV hướng dẫn ÷ Σ Tổng GV cơ hữu các Khoa) × 100%."
            };
            for (int i = 0; i < lines.length; i++) {
                guide.createRow(i).createCell(0).setCellValue(lines[i]);
            }

            wb.write(out);
            return out.toByteArray();
        }
    }

    // -------------------------------------------------------------------------
    // 10. POST /kpi/g204/upload (Excel bulk import for QA or single-faculty import)
    // -------------------------------------------------------------------------
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<String> uploadExcel(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "uploaded_by", required = false) Integer uploadedBy,
            @RequestParam(value = "uploaded_by_name", required = false) String uploadedByName,
            @RequestParam(value = "restrict_org_id", required = false) String restrictOrgId) {
        JSONObject result = new JSONObject();
        try {
            if (file == null || file.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", "Vui lòng chọn tệp Excel (.xlsx) hợp lệ.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            String defaultPeriod = normalizePeriod(period);
            String originalFilename = file.getOriginalFilename() != null ? file.getOriginalFilename() : TEMPLATE_FILENAME;
            String batchId = UUID.randomUUID().toString();

            // Build lookup maps for org matching (by org_code and normalized org_name / short_name)
            Map<String, Map<String, Object>> orgByCode = new HashMap<>();
            Map<String, Map<String, Object>> orgByName = new HashMap<>();
            loadOrgLookupMaps(orgByCode, orgByName);

            List<ParsedRow> parsedRows = new ArrayList<>();
            List<String> validationErrors = new ArrayList<>();

            try (InputStream is = file.getInputStream(); Workbook workbook = WorkbookFactory.create(is)) {
                FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();
                Sheet dataSheet = findDataSheet(workbook);
                if (dataSheet == null) {
                    result.put("status", "ERROR");
                    result.put("message", "Không tìm thấy sheet dữ liệu hợp lệ cho KPI G2.04.");
                    return ResponseEntity.badRequest().body(result.toString());
                }
                parseExcelSheet(dataSheet, evaluator, defaultPeriod, orgByCode, orgByName, restrictOrgId, parsedRows, validationErrors);
            }

            if (!validationErrors.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", String.join(" ", validationErrors));
                result.put("errors", new JSONArray(validationErrors));
                return ResponseEntity.badRequest().body(result.toString());
            }

            if (parsedRows.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", "Không tìm thấy dòng số liệu hợp lệ nào trong tệp Excel G2.04.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            Set<String> touchedPeriods = new LinkedHashSet<>();
            for (ParsedRow r : parsedRows) {
                Map<String, Object> ps = fetchPeriodStatusRow(r.periodCode);
                if (ps != null && toBool(ps.get("is_finalized"))) {
                    result.put("status", "ERROR");
                    result.put("message", "Năm học " + r.schoolYear + " đã được chốt và khóa. Vui lòng mở khóa trước khi nhập Excel.");
                    return ResponseEntity.badRequest().body(result.toString());
                }
            }

            for (ParsedRow r : parsedRows) {
                upsertDepartmentSubmission(
                    r.periodCode, r.schoolYear, r.orgId, r.orgCode, r.orgName,
                    r.supervising, r.totalFulltime, r.rate, r.status, r.naReason,
                    "EXCEL_UPLOAD", r.notes, originalFilename, batchId,
                    uploadedBy, uploadedByName != null ? uploadedByName : ""
                );
                touchedPeriods.add(r.periodCode);
            }

            for (String pCode : touchedPeriods) {
                recalculateAndAutoPublish(pCode, false, uploadedBy, uploadedByName);
            }

            String targetPeriod = period != null && !period.trim().isEmpty()
                ? normalizePeriod(period)
                : touchedPeriods.iterator().next();

            JSONObject response = buildDataResponse(targetPeriod);
            response.put("status", "SUCCESS");
            response.put("message", "Đã nhập thành công số liệu G2.04 cho " + parsedRows.size() + " Khoa chuyên môn từ tệp \"" + originalFilename + "\".");
            response.put("uploaded_count", parsedRows.size());
            response.put("batch_id", batchId);
            response.put("file_name", originalFilename);
            return ResponseEntity.ok(response.toString());
        } catch (Exception e) {
            log.error("Error uploading G2.04 Excel", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi đọc tệp Excel G2.04: " + e.getMessage());
            return ResponseEntity.badRequest().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // Core Aggregation, Auto-Publish, and Response Builder
    // -------------------------------------------------------------------------
    private PeriodAggregation computeAggregation(String periodCode) {
        PeriodAggregation agg = new PeriodAggregation();
        agg.periodCode = periodCode;
        agg.schoolYear = extractSchoolYear(periodCode);

        List<Map<String, Object>> scopeRows = jdbcTemplate.queryForList(
            "SELECT org_id, org_code, org_name, org_short_name, display_order " +
            "FROM dbo.kpi_g204_scope_orgs WHERE is_active = 1 ORDER BY display_order ASC, org_name ASC"
        );
        List<Map<String, Object>> subRows = jdbcTemplate.queryForList(
            "SELECT * FROM dbo.kpi_g204_dept_submissions WHERE period_code = ?", periodCode
        );

        Map<String, Map<String, Object>> subByOrg = new LinkedHashMap<>();
        for (Map<String, Object> s : subRows) {
            subByOrg.put(Objects.toString(s.get("org_id"), ""), s);
        }

        int expected = scopeRows.size();
        int submitted = 0;
        int naCount = 0;
        int totalSup = 0;
        int totalFt = 0;

        // Strictly aggregate ONLY active faculties configured in dbo.kpi_g204_scope_orgs
        // (excluded departments such as Cơ bản / Sau đại học are never counted)
        for (Map<String, Object> sc : scopeRows) {
            String oid = Objects.toString(sc.get("org_id"), "");
            Map<String, Object> sub = subByOrg.get(oid);
            if (sub != null) {
                String st = Objects.toString(sub.get("status"), "SUBMITTED");
                if ("NOT_APPLICABLE".equalsIgnoreCase(st)) {
                    naCount++;
                } else {
                    submitted++;
                    totalSup += sub.get("supervising_lecturers") != null ? ((Number) sub.get("supervising_lecturers")).intValue() : 0;
                    totalFt += sub.get("total_fulltime_lecturers") != null ? ((Number) sub.get("total_fulltime_lecturers")).intValue() : 0;
                }
            }
        }

        int applicable = Math.max(0, expected - naCount);
        int pending = Math.max(0, applicable - submitted);
        double completionPct = applicable > 0
            ? BigDecimal.valueOf((submitted * 100.0) / applicable).setScale(1, RoundingMode.HALF_UP).doubleValue()
            : (expected > 0 && naCount == expected ? 100.0 : 0.0);

        Double rate = totalFt > 0
            ? BigDecimal.valueOf((totalSup * 100.0) / totalFt).setScale(2, RoundingMode.HALF_UP).doubleValue()
            : null;

        Map<String, Object> ps = fetchPeriodStatusRow(periodCode);
        agg.expectedCount = expected;
        agg.applicableCount = applicable;
        agg.submittedCount = submitted;
        agg.naCount = naCount;
        agg.pendingCount = pending;
        agg.completionPct = completionPct;
        agg.totalSupervising = totalSup;
        agg.totalFulltime = totalFt;
        agg.aggregatedRate = rate;
        agg.isComplete = applicable > 0 && pending == 0 && submitted > 0;
        agg.isFinalized = ps != null && toBool(ps.get("is_finalized"));
        agg.isPublished = ps != null && toBool(ps.get("is_published"));
        agg.publishMode = ps != null ? Objects.toString(ps.get("publish_mode"), null) : null;
        agg.finalizedByName = ps != null ? Objects.toString(ps.get("finalized_by_name"), "") : "";
        agg.finalizedAt = ps != null ? formatTimestamp(ps.get("finalized_at")) : "";
        return agg;
    }

    private PeriodAggregation recalculateAndAutoPublish(String periodCode, boolean manualFinalize, Integer actorId, String actorName) {
        PeriodAggregation agg = computeAggregation(periodCode);
        boolean shouldFinalize = manualFinalize || agg.isFinalized;
        boolean shouldPublish = (agg.aggregatedRate != null) && (shouldFinalize || agg.isComplete);
        String publishMode = shouldFinalize ? "MANUAL_FINALIZE" : (agg.isComplete ? "AUTO_COMPLETE" : null);

        // Upsert dbo.kpi_g204_period_status
        Integer cnt = jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM dbo.kpi_g204_period_status WHERE period_code = ?", Integer.class, periodCode
        );
        if (cnt != null && cnt > 0) {
            if (manualFinalize) {
                jdbcTemplate.update(
                    "UPDATE dbo.kpi_g204_period_status SET is_finalized = 1, is_published = ?, publish_mode = ?, " +
                    "published_rate = ?, total_supervising = ?, total_fulltime = ?, submitted_count = ?, na_count = ?, expected_count = ?, " +
                    "finalized_by = ?, finalized_by_name = ?, finalized_at = SYSDATETIME(), updated_at = SYSDATETIME() WHERE period_code = ?",
                    shouldPublish ? 1 : 0, publishMode, agg.aggregatedRate, agg.totalSupervising, agg.totalFulltime,
                    agg.submittedCount, agg.naCount, agg.expectedCount, actorId, toNVarChar(actorName), periodCode
                );
            } else {
                jdbcTemplate.update(
                    "UPDATE dbo.kpi_g204_period_status SET is_published = ?, publish_mode = COALESCE(?, publish_mode), " +
                    "published_rate = ?, total_supervising = ?, total_fulltime = ?, submitted_count = ?, na_count = ?, expected_count = ?, " +
                    "updated_at = SYSDATETIME() WHERE period_code = ?",
                    shouldPublish ? 1 : 0, publishMode, shouldPublish ? agg.aggregatedRate : null,
                    agg.totalSupervising, agg.totalFulltime, agg.submittedCount, agg.naCount, agg.expectedCount, periodCode
                );
            }
        } else {
            jdbcTemplate.update(
                "INSERT INTO dbo.kpi_g204_period_status (period_code, school_year, is_finalized, is_published, publish_mode, " +
                "published_rate, total_supervising, total_fulltime, submitted_count, na_count, expected_count, finalized_by, finalized_by_name, finalized_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                periodCode, agg.schoolYear, shouldFinalize ? 1 : 0, shouldPublish ? 1 : 0, publishMode,
                shouldPublish ? agg.aggregatedRate : null, agg.totalSupervising, agg.totalFulltime,
                agg.submittedCount, agg.naCount, agg.expectedCount,
                manualFinalize ? actorId : null, manualFinalize ? toNVarChar(actorName) : null,
                manualFinalize ? new Timestamp(System.currentTimeMillis()) : null
            );
        }

        if (shouldPublish && agg.aggregatedRate != null) {
            String modeLabel = "MANUAL_FINALIZE".equals(publishMode) ? "Chốt thủ công bởi TTKT" : "Tự động công bố (100% Khoa đã nộp)";
            String note = String.format(
                "[G2.04 - %s]: Năm học %s tổng hợp %d/%d Khoa chuyên môn (%d N/A): %,d GV hướng dẫn ĐATN / %,d GV cơ hữu → Tỷ lệ G2.04: %.2f%%.",
                modeLabel, agg.schoolYear, agg.submittedCount, agg.applicableCount, agg.naCount,
                agg.totalSupervising, agg.totalFulltime, agg.aggregatedRate
            );
            syncToKpiDataPoints(periodCode, agg.schoolYear, agg.aggregatedRate, note,
                "MANUAL_FINALIZE".equals(publishMode) ? "G204_FINALIZED" : "G204_AUTO_COMPLETE");
            invalidateKpiCache();
        }

        agg.isFinalized = shouldFinalize;
        agg.isPublished = shouldPublish;
        agg.publishMode = publishMode;
        return agg;
    }

    private void syncToKpiDataPoints(String periodCode, String schoolYear, double actualValue, String notes, String entrySource) {
        try {
            Integer kpiId = null;
            try {
                kpiId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 kpi_id FROM dbo.kpi_definitions WHERE kpi_code = 'G2.04' AND (is_deleted = 0 OR is_deleted IS NULL)",
                    Integer.class
                );
            } catch (Exception ignore) {}

            if (kpiId == null) {
                log.warn("KPI definition G2.04 not found in dbo.kpi_definitions; skipping kpi_data_points sync.");
                return;
            }

            Integer periodId = null;
            try {
                periodId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 period_id FROM dbo.period_instances WHERE cycle_id = 7 AND (period_code = ? OR period_code = ?)",
                    Integer.class, periodCode, schoolYear
                );
            } catch (Exception ignore) {}

            if (periodId == null) {
                log.info("No matching period_id in dbo.period_instances for {} ({}); skipping kpi_data_points sync for G2.04.", periodCode, schoolYear);
                return;
            }

            List<Map<String, Object>> existingRows = jdbcTemplate.queryForList(
                "SELECT TOP 1 data_id FROM dbo.kpi_data_points WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC",
                kpiId, periodId
            );

            if (!existingRows.isEmpty()) {
                int dataId = ((Number) existingRows.get(0).get("data_id")).intValue();
                jdbcTemplate.update(
                    "UPDATE dbo.kpi_data_points SET actual_value = ?, updated_at = GETDATE(), notes = ?, entry_source = ?, updated_by_system = 'KpiG204Controller', is_auto_locked = 1 WHERE data_id = ?",
                    actualValue, toNVarChar(notes), entrySource, dataId
                );
            } else {
                jdbcTemplate.update(
                    "INSERT INTO dbo.kpi_data_points (kpi_id, period_id, actual_value, updated_at, status_id, notes, entry_source, updated_by_system, is_auto_locked) VALUES (?, ?, ?, GETDATE(), 5, ?, ?, 'KpiG204Controller', 1)",
                    kpiId, periodId, actualValue, toNVarChar(notes), entrySource
                );
            }
        } catch (Exception e) {
            log.warn("Could not sync KPI G2.04 ({}) to kpi_data_points: {}", periodCode, e.getMessage());
        }
    }

    private JSONObject buildDataResponse(String periodCode) {
        PeriodAggregation agg = computeAggregation(periodCode);
        String prevPeriodCode = getPreviousPeriodCode(agg.schoolYear);

        List<Map<String, Object>> scopeRows = jdbcTemplate.queryForList(
            "SELECT org_id, org_code, org_name, org_short_name, display_order " +
            "FROM dbo.kpi_g204_scope_orgs WHERE is_active = 1 ORDER BY display_order ASC, org_name ASC"
        );
        List<Map<String, Object>> subRows = jdbcTemplate.queryForList(
            "SELECT * FROM dbo.kpi_g204_dept_submissions WHERE period_code = ?", periodCode
        );
        Map<String, Map<String, Object>> subByOrg = new LinkedHashMap<>();
        for (Map<String, Object> s : subRows) {
            subByOrg.put(Objects.toString(s.get("org_id"), ""), s);
        }

        // Previous school year hints
        Map<String, Map<String, Object>> prevByOrg = new HashMap<>();
        if (prevPeriodCode != null) {
            List<Map<String, Object>> prevRows = jdbcTemplate.queryForList(
                "SELECT org_id, supervising_lecturers, total_fulltime_lecturers, supervision_rate, status " +
                "FROM dbo.kpi_g204_dept_submissions WHERE period_code = ?", prevPeriodCode
            );
            for (Map<String, Object> pr : prevRows) {
                prevByOrg.put(Objects.toString(pr.get("org_id"), ""), pr);
            }
        }

        // Build department matrix strictly from active configured scope orgs
        JSONArray deptsArr = new JSONArray();
        for (Map<String, Object> sc : scopeRows) {
            String oid = Objects.toString(sc.get("org_id"), "");
            deptsArr.put(buildDepartmentJson(oid, sc, subByOrg.get(oid), prevByOrg.get(oid), true));
        }

        // Institutional base metric FULLTIME_LECTURERS soft sanity check
        Integer institutionalFulltime = null;
        if (kpiBaseMetricService != null) {
            try {
                institutionalFulltime = kpiBaseMetricService.getApprovedMetric("FULLTIME_LECTURERS", periodCode)
                    .map(KpiBaseMetricService.ApprovedBaseMetric::intValue)
                    .orElse(null);
            } catch (Exception ignore) {}
        }
        String sanityWarning = null;
        if (institutionalFulltime != null && institutionalFulltime > 0 && agg.totalFulltime > institutionalFulltime) {
            sanityWarning = String.format(
                "Cảnh báo đối chiếu: Tổng GV cơ hữu cộng dồn từ các Khoa (%,d GV) đang vượt Số liệu nền toàn Học viện FULLTIME_LECTURERS (%,d GV). Vui lòng kiểm tra lại số liệu các Khoa.",
                agg.totalFulltime, institutionalFulltime
            );
        }

        JSONObject summary = new JSONObject();
        summary.put("period_code", periodCode);
        summary.put("school_year", agg.schoolYear);
        summary.put("total_supervising", agg.totalSupervising);
        summary.put("total_fulltime", agg.totalFulltime);
        summary.put("aggregated_rate", agg.aggregatedRate != null ? agg.aggregatedRate : JSONObject.NULL);
        summary.put("submitted_count", agg.submittedCount);
        summary.put("na_count", agg.naCount);
        summary.put("pending_count", agg.pendingCount);
        summary.put("applicable_count", agg.applicableCount);
        summary.put("expected_count", agg.expectedCount);
        summary.put("completion_pct", agg.completionPct);
        summary.put("is_complete", agg.isComplete);
        summary.put("is_finalized", agg.isFinalized);
        summary.put("is_published", agg.isPublished);
        summary.put("publish_mode", agg.publishMode != null ? agg.publishMode : "");
        summary.put("finalized_by_name", agg.finalizedByName != null ? agg.finalizedByName : "");
        summary.put("finalized_at", agg.finalizedAt != null ? agg.finalizedAt : "");
        summary.put("institutional_fulltime_base_metric", institutionalFulltime != null ? institutionalFulltime : JSONObject.NULL);
        summary.put("sanity_warning", sanityWarning != null ? sanityWarning : JSONObject.NULL);

        if (agg.aggregatedRate != null) {
            String tag = agg.isPublished
                ? (agg.isFinalized ? "Đã chốt" : "Đủ dữ liệu — Đã công bố")
                : String.format("Tạm tính (%d/%d Khoa)", agg.submittedCount, agg.applicableCount);
            summary.put("calc_note", String.format(
                "[%s]: Năm học %s có %,d / %,d GV cơ hữu hướng dẫn ĐATN → Tỷ lệ G2.04: %.2f%%.",
                tag, agg.schoolYear, agg.totalSupervising, agg.totalFulltime, agg.aggregatedRate
            ));
        }

        JSONObject res = new JSONObject();
        res.put("kpi_code", "G2.04");
        res.put("active_period", periodCode);
        res.put("school_year", agg.schoolYear);
        res.put("summary", summary);
        res.put("departments", deptsArr);
        return res;
    }

    private JSONObject buildDepartmentJson(
            String orgId,
            Map<String, Object> scopeRow,
            Map<String, Object> subRow,
            Map<String, Object> prevRow,
            boolean inActiveScope) {
        JSONObject jo = new JSONObject();
        jo.put("org_id", orgId);
        jo.put("in_active_scope", inActiveScope);
        jo.put("org_code", scopeRow != null
            ? Objects.toString(scopeRow.get("org_code"), "")
            : (subRow != null ? Objects.toString(subRow.get("org_code"), "") : ""));
        jo.put("org_name", scopeRow != null
            ? Objects.toString(scopeRow.get("org_name"), orgId)
            : (subRow != null ? Objects.toString(subRow.get("org_name"), orgId) : orgId));
        jo.put("org_short_name", scopeRow != null ? Objects.toString(scopeRow.get("org_short_name"), "") : "");

        if (subRow != null) {
            jo.put("submission_id", subRow.get("id"));
            jo.put("status", Objects.toString(subRow.get("status"), "SUBMITTED"));
            putNullableInt(jo, "supervising_lecturers", subRow.get("supervising_lecturers"));
            putNullableInt(jo, "total_fulltime_lecturers", subRow.get("total_fulltime_lecturers"));
            putNullableDouble(jo, "supervision_rate", subRow.get("supervision_rate"));
            jo.put("na_reason", Objects.toString(subRow.get("na_reason"), ""));
            jo.put("source_mode", Objects.toString(subRow.get("source_mode"), "DEPT_FORM"));
            jo.put("notes", Objects.toString(subRow.get("notes"), ""));
            jo.put("proof_file_name", Objects.toString(subRow.get("proof_file_name"), ""));
            jo.put("has_proof", subRow.get("proof_file_path") != null && !subRow.get("proof_file_path").toString().isEmpty());
            jo.put("submitted_by_name", Objects.toString(subRow.get("submitted_by_name"), ""));
            jo.put("submitted_at", formatTimestamp(subRow.get("submitted_at")));
            jo.put("updated_by_name", Objects.toString(subRow.get("updated_by_name"), ""));
            jo.put("updated_at", formatTimestamp(subRow.get("updated_at")));
        } else {
            jo.put("submission_id", JSONObject.NULL);
            jo.put("status", "PENDING");
            jo.put("supervising_lecturers", JSONObject.NULL);
            jo.put("total_fulltime_lecturers", JSONObject.NULL);
            jo.put("supervision_rate", JSONObject.NULL);
            jo.put("na_reason", "");
            jo.put("source_mode", "");
            jo.put("notes", "");
            jo.put("proof_file_name", "");
            jo.put("has_proof", false);
            jo.put("submitted_by_name", "");
            jo.put("submitted_at", "");
            jo.put("updated_by_name", "");
            jo.put("updated_at", "");
        }

        if (prevRow != null && "SUBMITTED".equalsIgnoreCase(Objects.toString(prevRow.get("status"), ""))) {
            putNullableInt(jo, "prev_supervising", prevRow.get("supervising_lecturers"));
            putNullableInt(jo, "prev_fulltime", prevRow.get("total_fulltime_lecturers"));
            putNullableDouble(jo, "prev_rate", prevRow.get("supervision_rate"));
        } else {
            jo.put("prev_supervising", JSONObject.NULL);
            jo.put("prev_fulltime", JSONObject.NULL);
            jo.put("prev_rate", JSONObject.NULL);
        }

        return jo;
    }

    private void upsertDepartmentSubmission(
            String periodCode, String schoolYear, String orgId, String orgCode, String orgName,
            Integer supervising, Integer totalFulltime, Double rate, String status, String naReason,
            String sourceMode, String notes, String fileName, String batchId,
            Integer actorId, String actorName) {
        List<Map<String, Object>> existing = jdbcTemplate.queryForList(
            "SELECT id FROM dbo.kpi_g204_dept_submissions WHERE period_code = ? AND org_id = ?",
            periodCode, orgId
        );
        if (!existing.isEmpty()) {
            long id = ((Number) existing.get(0).get("id")).longValue();
            jdbcTemplate.update(
                "UPDATE dbo.kpi_g204_dept_submissions SET org_code = ?, org_name = ?, " +
                "supervising_lecturers = ?, total_fulltime_lecturers = ?, supervision_rate = ?, " +
                "status = ?, na_reason = ?, source_mode = ?, notes = ?, " +
                "file_name = COALESCE(?, file_name), batch_id = COALESCE(?, batch_id), " +
                "updated_by = ?, updated_by_name = ?, updated_at = SYSDATETIME() WHERE id = ?",
                ps -> {
                    ps.setNString(1, orgCode != null ? orgCode : "");
                    ps.setNString(2, orgName);
                    setNullableInt(ps, 3, supervising);
                    setNullableInt(ps, 4, totalFulltime);
                    setNullableDecimal(ps, 5, rate);
                    ps.setString(6, status);
                    if (naReason != null) ps.setNString(7, naReason); else ps.setNull(7, Types.NVARCHAR);
                    ps.setNString(8, sourceMode);
                    ps.setNString(9, notes != null ? notes : "");
                    if (fileName != null) ps.setNString(10, fileName); else ps.setNull(10, Types.NVARCHAR);
                    if (batchId != null) ps.setNString(11, batchId); else ps.setNull(11, Types.NVARCHAR);
                    setNullableInt(ps, 12, actorId);
                    ps.setNString(13, actorName != null ? actorName : "");
                    ps.setLong(14, id);
                }
            );
        } else {
            jdbcTemplate.update(
                "INSERT INTO dbo.kpi_g204_dept_submissions " +
                "(period_code, school_year, org_id, org_code, org_name, supervising_lecturers, total_fulltime_lecturers, " +
                "supervision_rate, status, na_reason, source_mode, notes, file_name, batch_id, " +
                "submitted_by, submitted_by_name, updated_by, updated_by_name) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                ps -> {
                    ps.setNString(1, periodCode);
                    ps.setNString(2, schoolYear);
                    ps.setString(3, orgId);
                    ps.setNString(4, orgCode != null ? orgCode : "");
                    ps.setNString(5, orgName);
                    setNullableInt(ps, 6, supervising);
                    setNullableInt(ps, 7, totalFulltime);
                    setNullableDecimal(ps, 8, rate);
                    ps.setString(9, status);
                    if (naReason != null) ps.setNString(10, naReason); else ps.setNull(10, Types.NVARCHAR);
                    ps.setNString(11, sourceMode);
                    ps.setNString(12, notes != null ? notes : "");
                    if (fileName != null) ps.setNString(13, fileName); else ps.setNull(13, Types.NVARCHAR);
                    if (batchId != null) ps.setNString(14, batchId); else ps.setNull(14, Types.NVARCHAR);
                    setNullableInt(ps, 15, actorId);
                    ps.setNString(16, actorName != null ? actorName : "");
                    setNullableInt(ps, 17, actorId);
                    ps.setNString(18, actorName != null ? actorName : "");
                }
            );
        }
    }

    private Map<String, Object> fetchPeriodStatusRow(String periodCode) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
            "SELECT TOP 1 * FROM dbo.kpi_g204_period_status WHERE period_code = ?", periodCode
        );
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Map<String, Object> resolveOrgInfo(String orgId) {
        List<Map<String, Object>> sc = jdbcTemplate.queryForList(
            "SELECT TOP 1 org_id, org_code, org_name, org_short_name FROM dbo.kpi_g204_scope_orgs WHERE org_id = ?", orgId
        );
        if (!sc.isEmpty()) return sc.get(0);
        try {
            List<Map<String, Object>> orgs = jdbcTemplate.queryForList(
                "SELECT TOP 1 id AS org_id, maDonVi AS org_code, ten AS org_name, tenVietTat AS org_short_name FROM dbo.orgs WHERE id = ?", orgId
            );
            if (!orgs.isEmpty()) return orgs.get(0);
        } catch (Exception ignore) {}
        return null;
    }

    private void loadOrgLookupMaps(Map<String, Map<String, Object>> orgByCode, Map<String, Map<String, Object>> orgByName) {
        // Strictly match only active specialized faculties configured in G2.04 scope
        // (excludes non-applicable units such as Cơ bản, Sau đại học, etc.)
        List<Map<String, Object>> scope = jdbcTemplate.queryForList(
            "SELECT org_id, org_code, org_name, org_short_name FROM dbo.kpi_g204_scope_orgs WHERE is_active = 1"
        );
        for (Map<String, Object> o : scope) {
            String code = normalizeText(Objects.toString(o.get("org_code"), ""));
            String name = normalizeText(Objects.toString(o.get("org_name"), ""));
            String shortName = normalizeText(Objects.toString(o.get("org_short_name"), ""));
            if (!code.isEmpty()) orgByCode.put(code, o);
            if (!name.isEmpty()) orgByName.put(name, o);
            if (!shortName.isEmpty()) orgByName.putIfAbsent(shortName, o);
        }
    }

    private Sheet findDataSheet(Workbook wb) {
        for (int i = 0; i < wb.getNumberOfSheets(); i++) {
            String norm = normalizeText(wb.getSheetName(i));
            if (norm.contains("huong dan") || norm.contains("huongdan")) continue;
            if (norm.contains("g2.04") || norm.contains("g204") || norm.contains("datn") || norm.contains("huong dan")) {
                return wb.getSheetAt(i);
            }
        }
        for (int i = 0; i < wb.getNumberOfSheets(); i++) {
            String norm = normalizeText(wb.getSheetName(i));
            if (!norm.contains("huong dan") && !norm.contains("huongdan")) return wb.getSheetAt(i);
        }
        return wb.getNumberOfSheets() > 0 ? wb.getSheetAt(0) : null;
    }

    private void parseExcelSheet(
            Sheet sheet,
            FormulaEvaluator evaluator,
            String defaultPeriod,
            Map<String, Map<String, Object>> orgByCode,
            Map<String, Map<String, Object>> orgByName,
            String restrictOrgId,
            List<ParsedRow> outRows,
            List<String> errors) {

        int headerRowIdx = -1;
        int colYear = 1, colCode = 2, colName = 3, colSup = 4, colTotal = 5, colNa = 7, colNotes = 8;

        for (int r = 0; r <= Math.min(10, sheet.getLastRowNum()); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            boolean foundSup = false;
            for (int c = 0; c < row.getLastCellNum(); c++) {
                String txt = normalizeText(getCellString(row.getCell(c), evaluator));
                if (txt.contains("nam hoc")) colYear = c;
                else if (txt.contains("ma khoa") || txt.contains("ma don vi")) colCode = c;
                else if (txt.contains("ten khoa") || txt.contains("khoa chuyen mon")) colName = c;
                else if (txt.contains("huong dan")) { colSup = c; foundSup = true; }
                else if (txt.contains("co huu") || txt.contains("tong gv")) colTotal = c;
                else if (txt.contains("khong ap dung") || txt.contains("n/a")) colNa = c;
                else if (txt.contains("ghi chu")) colNotes = c;
            }
            if (foundSup) {
                headerRowIdx = r;
                break;
            }
        }
        if (headerRowIdx < 0) headerRowIdx = 3;

        for (int r = headerRowIdx + 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;

            String nameStr = getCellString(row.getCell(colName), evaluator);
            String codeStr = getCellString(row.getCell(colCode), evaluator);
            String normName = normalizeText(nameStr);
            if (normName.startsWith("tong hop") || normName.startsWith("tong cong")) continue;

            String naStr = getCellString(row.getCell(colNa), evaluator);
            Integer sup = parseNonNegativeInt(row.getCell(colSup), evaluator);
            Integer tot = parseNonNegativeInt(row.getCell(colTotal), evaluator);
            String notes = getCellString(row.getCell(colNotes), evaluator);

            boolean isNa = !naStr.isEmpty() && (
                normalizeText(naStr).contains("n/a") ||
                normalizeText(naStr).contains("khong") ||
                "x".equalsIgnoreCase(naStr.trim()) ||
                "1".equals(naStr.trim())
            );

            // Skip empty untouched faculty rows
            if (!isNa && sup == null && tot == null) continue;

            int excelRowNum = r + 1;
            if (nameStr.isEmpty() && codeStr.isEmpty()) {
                errors.add("Dòng " + excelRowNum + ": Thiếu Mã Khoa / Tên Khoa chuyên môn.");
                continue;
            }

            Map<String, Object> matchedOrg = null;
            if (!codeStr.isEmpty()) matchedOrg = orgByCode.get(normalizeText(codeStr));
            if (matchedOrg == null && !nameStr.isEmpty()) matchedOrg = orgByName.get(normName);

            if (matchedOrg == null) {
                errors.add("Dòng " + excelRowNum + ": Đơn vị \"" + (nameStr.isEmpty() ? codeStr : nameStr) + "\" không nằm trong danh sách Khoa chuyên môn áp dụng KPI G2.04 (hoặc chưa được bật trong Cấu hình Khoa).");
                continue;
            }

            String matchedOrgId = Objects.toString(matchedOrg.get("org_id"), "");
            if (restrictOrgId != null && !restrictOrgId.trim().isEmpty() && !restrictOrgId.trim().equals(matchedOrgId)) {
                // Skip rows belonging to other faculties if a faculty user uploads the shared template
                continue;
            }

            String yearStr = getCellString(row.getCell(colYear), evaluator);
            String sy = normalizeSchoolYear(yearStr);
            String pCode = sy != null ? ("SCHOOLYEAR_" + sy) : defaultPeriod;
            if (sy == null) sy = extractSchoolYear(pCode);

            ParsedRow pr = new ParsedRow();
            pr.periodCode = pCode;
            pr.schoolYear = sy;
            pr.orgId = matchedOrgId;
            pr.orgCode = Objects.toString(matchedOrg.get("org_code"), codeStr);
            pr.orgName = Objects.toString(matchedOrg.get("org_name"), nameStr);
            pr.notes = notes;

            if (isNa) {
                pr.status = "NOT_APPLICABLE";
                pr.naReason = !notes.isEmpty() ? notes : "Không có sinh viên làm ĐATN trong năm học này";
            } else {
                if (sup == null) {
                    errors.add("Dòng " + excelRowNum + " (" + pr.orgName + "): Thiếu Số GV hướng dẫn ĐATN.");
                    continue;
                }
                if (tot == null || tot <= 0) {
                    errors.add("Dòng " + excelRowNum + " (" + pr.orgName + "): Tổng GV cơ hữu phải lớn hơn 0.");
                    continue;
                }
                if (sup > tot) {
                    errors.add("Dòng " + excelRowNum + " (" + pr.orgName + "): Số GV hướng dẫn (" + sup + ") vượt quá Tổng GV cơ hữu (" + tot + ").");
                    continue;
                }
                pr.status = "SUBMITTED";
                pr.supervising = sup;
                pr.totalFulltime = tot;
                pr.rate = BigDecimal.valueOf((sup * 100.0) / tot).setScale(2, RoundingMode.HALF_UP).doubleValue();
            }

            outRows.add(pr);
        }
    }

    private void invalidateKpiCache() {
        if (kpiExtendService != null) {
            try {
                kpiExtendService.invalidateKpisWithAssignmentsCache();
            } catch (Exception ignore) {}
        }
    }

    private Integer parseNullableInt(Object obj) {
        if (obj == null) return null;
        if (obj instanceof Number) return ((Number) obj).intValue();
        String s = obj.toString().trim();
        if (s.isEmpty()) return null;
        try {
            return Integer.parseInt(s);
        } catch (Exception e) {
            return null;
        }
    }

    private void setNullableInt(PreparedStatement ps, int idx, Integer val) throws SQLException {
        if (val != null) ps.setInt(idx, val);
        else ps.setNull(idx, Types.INTEGER);
    }

    private void setNullableDecimal(PreparedStatement ps, int idx, Double val) throws SQLException {
        if (val != null) ps.setBigDecimal(idx, BigDecimal.valueOf(val));
        else ps.setNull(idx, Types.DECIMAL);
    }

    private void putNullableInt(JSONObject jo, String key, Object val) {
        if (val != null) jo.put(key, ((Number) val).intValue());
        else jo.put(key, JSONObject.NULL);
    }

    private void putNullableDouble(JSONObject jo, String key, Object val) {
        if (val != null) jo.put(key, ((Number) val).doubleValue());
        else jo.put(key, JSONObject.NULL);
    }

    private String getCellString(Cell cell, FormulaEvaluator evaluator) {
        if (cell == null) return "";
        try {
            CellValue cv = evaluator.evaluate(cell);
            if (cv == null) return "";
            return switch (cv.getCellType()) {
                case STRING -> cv.getStringValue().trim();
                case NUMERIC -> {
                    double d = cv.getNumberValue();
                    yield (d == Math.floor(d)) ? String.valueOf((long) d) : String.valueOf(d);
                }
                case BOOLEAN -> String.valueOf(cv.getBooleanValue());
                default -> "";
            };
        } catch (Exception e) {
            return cell.toString().trim();
        }
    }

    private Integer parseNonNegativeInt(Cell cell, FormulaEvaluator evaluator) {
        if (cell == null) return null;
        try {
            CellValue cv = evaluator.evaluate(cell);
            if (cv == null) return null;
            if (cv.getCellType() == CellType.NUMERIC) {
                double d = cv.getNumberValue();
                return d < 0 ? null : (int) Math.round(d);
            }
            if (cv.getCellType() == CellType.STRING) {
                String s = cv.getStringValue().replaceAll("[,\\s]", "").trim();
                if (s.isEmpty()) return null;
                int v = Integer.parseInt(s);
                return v >= 0 ? v : null;
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    private static class PeriodAggregation {
        String periodCode;
        String schoolYear;
        int expectedCount;
        int applicableCount;
        int submittedCount;
        int naCount;
        int pendingCount;
        double completionPct;
        int totalSupervising;
        int totalFulltime;
        Double aggregatedRate;
        boolean isComplete;
        boolean isFinalized;
        boolean isPublished;
        String publishMode;
        String finalizedByName;
        String finalizedAt;
    }

    private static class ParsedRow {
        String periodCode;
        String schoolYear;
        String orgId;
        String orgCode;
        String orgName;
        String status;
        Integer supervising;
        Integer totalFulltime;
        Double rate;
        String naReason;
        String notes;
    }
}
