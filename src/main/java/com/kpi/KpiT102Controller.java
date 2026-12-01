package com.kpi;

import jakarta.annotation.PostConstruct;
import org.apache.poi.ss.usermodel.*;
import org.json.JSONArray;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * KpiT102Controller - Combined REST endpoints for KPI T1.02 & KPI T1.05
 * - T1.02: "Tỷ lệ duy trì sinh viên qua các năm học" = Số SV tiếp tục học / Tổng SV đầu năm × 100%
 * - T1.05: "Tỷ lệ SV thôi học, bảo lưu" = Số SV thôi học, bảo lưu / Tổng SV đầu năm × 100%
 * Chu kỳ: Năm học (School Year, e.g. SCHOOLYEAR_2025-2026)
 */
@RestController
@RequestMapping({"/api/kpi/t102", "/kpi/t102", "/api/kpi/t105", "/kpi/t105"})
public class KpiT102Controller {

    private static final Logger log = LoggerFactory.getLogger(KpiT102Controller.class);

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private kpiExtend kpiExtendService;

    @PostConstruct
    public void initTable() {
        // Table dbo.kpi_t102_retention_data is managed via migrations V50 & V51.
    }

    private String normalizeSchoolYear(String raw) {
        if (raw == null) return null;
        String clean = raw.trim();
        Matcher m = Pattern.compile("(\\d{4})\\s*[-_–]\\s*(\\d{4})").matcher(clean);
        if (m.find()) {
            return m.group(1) + "-" + m.group(2);
        }
        return null;
    }

    private String normalizePeriod(String period, String fallbackSchoolYear) {
        if (period != null && !period.trim().isEmpty()) {
            String sy = normalizeSchoolYear(period);
            if (sy != null) {
                return "SCHOOLYEAR_" + sy;
            }
            return period.trim().toUpperCase();
        }
        if (fallbackSchoolYear != null) {
            return "SCHOOLYEAR_" + fallbackSchoolYear;
        }
        return "SCHOOLYEAR_2025-2026";
    }

    private String normalizeKpiCode(String kpiCode) {
        if (kpiCode != null && kpiCode.trim().equalsIgnoreCase("T1.05")) {
            return "T1.05";
        }
        return "T1.02";
    }

    // -------------------------------------------------------------------------
    // 1. GET /kpi/t102/template & /kpi/t105/template
    // -------------------------------------------------------------------------
    @GetMapping("/template")
    public ResponseEntity<byte[]> downloadTemplate() {
        try {
            String[] possiblePaths = {
                "e:/eclipse-workspace/qa-ims/apps/qa-dashboard/public/templates/mau_t102_t105_duy_tri_thoi_hoc.xlsx",
                "public/templates/mau_t102_t105_duy_tri_thoi_hoc.xlsx"
            };

            for (String p : possiblePaths) {
                File f = new File(p);
                if (f.exists() && f.canRead()) {
                    byte[] data = Files.readAllBytes(Paths.get(p));
                    HttpHeaders headers = new HttpHeaders();
                    headers.setContentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
                    headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"mau_t102_t105_duy_tri_thoi_hoc.xlsx\"");
                    headers.setContentLength(data.length);
                    return ResponseEntity.ok().headers(headers).body(data);
                }
            }
            return ResponseEntity.notFound().build();
        } catch (Exception e) {
            log.error("Error downloading T1.02/T1.05 template", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    // -------------------------------------------------------------------------
    // 2. POST /kpi/t102/upload & /kpi/t105/upload
    // -------------------------------------------------------------------------
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<String> uploadRetentionData(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "kpi_code", defaultValue = "T1.02") String kpiCode,
            @RequestParam(value = "uploaded_by", required = false) Integer uploadedBy) {

        JSONObject result = new JSONObject();
        String activeKpi = normalizeKpiCode(kpiCode);

        if (file == null || file.isEmpty()) {
            result.put("status", "ERROR");
            result.put("message", "Tệp Excel không được để trống.");
            return ResponseEntity.badRequest().body(result.toString());
        }

        String originalFilename = file.getOriginalFilename() != null ? file.getOriginalFilename() : "mau_t102_t105_duy_tri_thoi_hoc.xlsx";

        try (InputStream is = file.getInputStream();
             Workbook workbook = WorkbookFactory.create(is)) {

            FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();
            Sheet sheet = workbook.getNumberOfSheets() > 0 ? workbook.getSheetAt(0) : null;

            if (sheet == null) {
                result.put("status", "ERROR");
                result.put("message", "Tệp Excel không chứa sheet dữ liệu hợp lệ.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            // Locate header row (contains "Năm học")
            int headerRowIdx = -1;
            int colStt = 0;
            int colYear = 1;
            int colInitial = 2;
            int colRetained = 3;
            int colDropout = 4;
            int colNotes = 8;

            for (int r = 0; r <= Math.min(15, sheet.getLastRowNum()); r++) {
                Row row = sheet.getRow(r);
                if (row == null) continue;
                for (int c = 0; c < row.getLastCellNum(); c++) {
                    String val = getCellString(row.getCell(c), evaluator).toLowerCase();
                    if (val.contains("năm học")) {
                        headerRowIdx = r;
                        colYear = c;
                        break;
                    }
                }
                if (headerRowIdx >= 0) {
                    for (int c = 0; c < row.getLastCellNum(); c++) {
                        String val = getCellString(row.getCell(c), evaluator).toLowerCase();
                        if (val.contains("stt")) colStt = c;
                        else if (val.contains("đầu năm")) colInitial = c;
                        else if (val.contains("tiếp tục")) colRetained = c;
                        else if ((val.contains("thôi học") || val.contains("bảo lưu")) && !val.contains("tỷ lệ") && !val.contains("%")) colDropout = c;
                        else if (val.contains("ghi chú")) colNotes = c;
                    }
                    break;
                }
            }

            if (headerRowIdx < 0) {
                headerRowIdx = 4; // Fallback to row 5 (0-based 4)
            }

            List<RetentionRow> parsedRows = new ArrayList<>();
            List<String> validationErrors = new ArrayList<>();
            String batchId = UUID.randomUUID().toString();

            for (int r = headerRowIdx + 1; r <= sheet.getLastRowNum(); r++) {
                Row row = sheet.getRow(r);
                if (row == null) continue;

                String yearRaw = getCellString(row.getCell(colYear), evaluator);
                String sttRaw = getCellString(row.getCell(colStt), evaluator);

                if (sttRaw.toLowerCase().startsWith("ghi chú") || yearRaw.toLowerCase().startsWith("ghi chú")) {
                    break;
                }

                String schoolYear = normalizeSchoolYear(yearRaw);
                if (schoolYear == null) {
                    continue;
                }

                String initialStr = getCellString(row.getCell(colInitial), evaluator);
                String retainedStr = getCellString(row.getCell(colRetained), evaluator);
                String dropoutStr = getCellString(row.getCell(colDropout), evaluator);
                String notes = getCellString(row.getCell(colNotes), evaluator);

                // Skip rows where all numeric inputs are blank
                if (initialStr.isEmpty() && retainedStr.isEmpty() && dropoutStr.isEmpty()) {
                    continue;
                }

                Integer initialVal = parseNonNegativeInt(row.getCell(colInitial), evaluator);
                Integer retainedVal = parseNonNegativeInt(row.getCell(colRetained), evaluator);
                Integer dropoutVal = dropoutStr.isEmpty() ? 0 : parseNonNegativeInt(row.getCell(colDropout), evaluator);
                Integer sttVal = parseNonNegativeInt(row.getCell(colStt), evaluator);

                if (initialVal == null || retainedVal == null || dropoutVal == null) {
                    validationErrors.add("Năm học " + schoolYear + ": Số liệu SV đầu năm, tiếp tục học hoặc thôi học/bảo lưu không hợp lệ.");
                    continue;
                }
                if (initialVal <= 0) {
                    validationErrors.add("Năm học " + schoolYear + ": Tổng SV đầu năm phải > 0.");
                    continue;
                }
                if (retainedVal + dropoutVal > initialVal) {
                    validationErrors.add("Năm học " + schoolYear + ": Tổng SV tiếp tục học (" + retainedVal + ") + SV thôi học, bảo lưu (" + dropoutVal + ") vượt quá Tổng SV đầu năm (" + initialVal + ").");
                    continue;
                }

                double retentionRate = Math.round(((double) retainedVal / initialVal) * 10000.0) / 100.0;
                double dropoutRate = Math.round(((double) dropoutVal / initialVal) * 10000.0) / 100.0;

                RetentionRow rr = new RetentionRow();
                rr.rowOrder = sttVal != null ? sttVal : (parsedRows.size() + 1);
                rr.schoolYear = schoolYear;
                rr.periodCode = "SCHOOLYEAR_" + schoolYear;
                rr.initialStudents = initialVal;
                rr.retainedStudents = retainedVal;
                rr.dropoutSuspendedStudents = dropoutVal;
                rr.retentionRate = retentionRate;
                rr.dropoutRate = dropoutRate;
                rr.validationStatus = "OK";
                rr.notes = notes;
                rr.fileName = originalFilename;
                rr.batchId = batchId;
                parsedRows.add(rr);
            }

            if (!validationErrors.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", String.join(" ", validationErrors));
                result.put("errors", new JSONArray(validationErrors));
                return ResponseEntity.badRequest().body(result.toString());
            }

            if (parsedRows.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", "Không tìm thấy dòng dữ liệu hợp lệ nào trong tệp Excel.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            for (RetentionRow rr : parsedRows) {
                jdbcTemplate.update("DELETE FROM dbo.kpi_t102_retention_data WHERE school_year = ?", rr.schoolYear);
            }

            String insertSql = "INSERT INTO dbo.kpi_t102_retention_data " +
                    "(period_code, school_year, row_order, initial_students, retained_students, dropout_suspended_students, " +
                    "retention_rate, dropout_rate, validation_status, notes, file_name, uploaded_by, batch_id) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

            jdbcTemplate.batchUpdate(insertSql, new BatchPreparedStatementSetter() {
                @Override
                public void setValues(PreparedStatement ps, int i) throws SQLException {
                    RetentionRow rr = parsedRows.get(i);
                    ps.setString(1, rr.periodCode);
                    ps.setString(2, rr.schoolYear);
                    ps.setInt(3, rr.rowOrder);
                    ps.setInt(4, rr.initialStudents);
                    ps.setInt(5, rr.retainedStudents);
                    ps.setInt(6, rr.dropoutSuspendedStudents);
                    ps.setBigDecimal(7, BigDecimal.valueOf(rr.retentionRate));
                    ps.setBigDecimal(8, BigDecimal.valueOf(rr.dropoutRate));
                    ps.setString(9, rr.validationStatus);
                    ps.setString(10, rr.notes);
                    ps.setString(11, rr.fileName);
                    if (uploadedBy != null) ps.setInt(12, uploadedBy);
                    else ps.setNull(12, Types.INTEGER);
                    ps.setString(13, rr.batchId);
                }

                @Override
                public int getBatchSize() {
                    return parsedRows.size();
                }
            });

            // Sync both T1.02 and T1.05 to kpi_data_points for each uploaded school year
            for (RetentionRow rr : parsedRows) {
                String t102Note = String.format(
                    "[Từ tệp \"%s\"]: Năm học %s có %,d / %,d SV tiếp tục học → Tỷ lệ duy trì T1.02: %.2f%%.",
                    originalFilename, rr.schoolYear, rr.retainedStudents, rr.initialStudents, rr.retentionRate
                );
                syncToKpiDataPoints("T1.02", rr.schoolYear, rr.periodCode, rr.retentionRate, t102Note);

                String t105Note = String.format(
                    "[Từ tệp \"%s\"]: Năm học %s có %,d / %,d SV thôi học, bảo lưu → Tỷ lệ T1.05: %.2f%%.",
                    originalFilename, rr.schoolYear, rr.dropoutSuspendedStudents, rr.initialStudents, rr.dropoutRate
                );
                syncToKpiDataPoints("T1.05", rr.schoolYear, rr.periodCode, rr.dropoutRate, t105Note);
            }

            if (kpiExtendService != null) {
                try {
                    kpiExtendService.invalidateKpisWithAssignmentsCache();
                } catch (Exception ignore) {}
            }

            String targetPeriod = normalizePeriod(period, parsedRows.get(parsedRows.size() - 1).schoolYear);
            JSONObject responsePayload = buildDataResponse(targetPeriod, activeKpi);
            responsePayload.put("status", "SUCCESS");
            responsePayload.put("message", "Tải lên và đồng bộ dữ liệu KPI T1.02 & T1.05 thành công (" + parsedRows.size() + " năm học).");
            responsePayload.put("uploaded_count", parsedRows.size());
            responsePayload.put("batch_id", batchId);
            responsePayload.put("file_name", originalFilename);

            return ResponseEntity.ok(responsePayload.toString());

        } catch (Exception e) {
            log.error("Error processing T1.02/T1.05 Excel upload", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi đọc tệp Excel: " + e.getMessage());
            return ResponseEntity.badRequest().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 3. GET /kpi/t102/data & /kpi/t105/data
    // -------------------------------------------------------------------------
    @GetMapping("/data")
    public ResponseEntity<String> getRetentionData(
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "kpi_code", defaultValue = "T1.02") String kpiCode) {
        try {
            String normalizedPeriod = normalizePeriod(period, null);
            String activeKpi = normalizeKpiCode(kpiCode);
            JSONObject response = buildDataResponse(normalizedPeriod, activeKpi);
            response.put("status", "SUCCESS");
            return ResponseEntity.ok(response.toString());
        } catch (Exception e) {
            log.error("Error fetching T1.02/T1.05 data", e);
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", "Lỗi tải dữ liệu T1.02/T1.05: " + e.getMessage());
            return ResponseEntity.internalServerError().body(err.toString());
        }
    }

    private JSONObject buildDataResponse(String targetPeriod, String activeKpi) {
        JSONObject res = new JSONObject();
        res.put("kpi_code", activeKpi);
        res.put("active_period", targetPeriod);

        List<Map<String, Object>> dbRows = jdbcTemplate.queryForList(
            "SELECT id, period_code, school_year, row_order, initial_students, retained_students, " +
            "dropout_suspended_students, retention_rate, dropout_rate, validation_status, notes, file_name, batch_id, uploaded_at " +
            "FROM dbo.kpi_t102_retention_data ORDER BY school_year ASC"
        );

        JSONArray rowsArr = new JSONArray();
        JSONObject activeRow = null;
        JSONObject latestRow = null;
        String latestFileName = null;
        String latestUploadedAt = null;
        String latestBatchId = null;

        for (Map<String, Object> row : dbRows) {
            JSONObject jo = new JSONObject();
            String pCode = Objects.toString(row.get("period_code"), "");
            String sy = Objects.toString(row.get("school_year"), "");
            int initial = row.get("initial_students") != null ? ((Number) row.get("initial_students")).intValue() : 0;
            int retained = row.get("retained_students") != null ? ((Number) row.get("retained_students")).intValue() : 0;
            int dropout = row.get("dropout_suspended_students") != null ? ((Number) row.get("dropout_suspended_students")).intValue() : 0;
            double rate = row.get("retention_rate") != null ? ((Number) row.get("retention_rate")).doubleValue() : 0.0;
            double dRate = row.get("dropout_rate") != null ? ((Number) row.get("dropout_rate")).doubleValue() : 0.0;

            jo.put("id", row.get("id"));
            jo.put("period_code", pCode);
            jo.put("school_year", sy);
            jo.put("row_order", row.get("row_order"));
            jo.put("initial_students", initial);
            jo.put("retained_students", retained);
            jo.put("dropout_suspended_students", dropout);
            jo.put("retention_rate", rate);
            jo.put("dropout_rate", dRate);
            jo.put("validation_status", Objects.toString(row.get("validation_status"), "OK"));
            jo.put("notes", Objects.toString(row.get("notes"), ""));
            jo.put("file_name", Objects.toString(row.get("file_name"), ""));
            jo.put("batch_id", Objects.toString(row.get("batch_id"), ""));
            jo.put("uploaded_at", row.get("uploaded_at") != null ? row.get("uploaded_at").toString() : "");
            rowsArr.put(jo);

            if (pCode.equalsIgnoreCase(targetPeriod) || targetPeriod.contains(sy)) {
                activeRow = jo;
            }
            latestRow = jo;
            latestFileName = jo.optString("file_name", null);
            latestUploadedAt = jo.optString("uploaded_at", null);
            latestBatchId = jo.optString("batch_id", null);
        }

        JSONObject selected = activeRow != null ? activeRow : latestRow;
        res.put("rows", rowsArr);
        if (selected != null) {
            double t102Rate = selected.getDouble("retention_rate");
            double t105Rate = selected.getDouble("dropout_rate");
            double activeRate = "T1.05".equals(activeKpi) ? t105Rate : t102Rate;

            res.put("active_row", selected);
            res.put("active_school_year", selected.getString("school_year"));
            res.put("active_t102_rate", t102Rate);
            res.put("active_t105_rate", t105Rate);
            res.put("active_rate", activeRate);

            if ("T1.05".equals(activeKpi)) {
                res.put("calc_note", String.format(
                    "[Từ tệp \"%s\"]: Năm học %s có %,d / %,d SV thôi học, bảo lưu → Tỷ lệ T1.05: %.2f%%.",
                    selected.optString("file_name", "Excel"),
                    selected.getString("school_year"),
                    selected.getInt("dropout_suspended_students"),
                    selected.getInt("initial_students"),
                    t105Rate
                ));
            } else {
                res.put("calc_note", String.format(
                    "[Từ tệp \"%s\"]: Năm học %s có %,d / %,d SV tiếp tục học → Tỷ lệ duy trì T1.02: %.2f%%.",
                    selected.optString("file_name", "Excel"),
                    selected.getString("school_year"),
                    selected.getInt("retained_students"),
                    selected.getInt("initial_students"),
                    t102Rate
                ));
            }
        } else {
            res.put("active_rate", JSONObject.NULL);
        }

        if (latestFileName != null && !latestFileName.isEmpty()) res.put("file_name", latestFileName);
        if (latestUploadedAt != null && !latestUploadedAt.isEmpty()) res.put("uploaded_at", latestUploadedAt);
        if (latestBatchId != null && !latestBatchId.isEmpty()) res.put("batch_id", latestBatchId);

        return res;
    }

    private void syncToKpiDataPoints(String kpiCode, String schoolYear, String periodCode, double actualValue, String notes) {
        try {
            Integer kpiId = null;
            try {
                kpiId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 kpi_id FROM dbo.kpi_definitions WHERE kpi_code = ? AND (is_deleted = 0 OR is_deleted IS NULL)",
                    Integer.class, kpiCode
                );
            } catch (Exception ignore) {}

            if (kpiId == null) {
                log.warn("KPI definition {} not found in dbo.kpi_definitions; skipping kpi_data_points sync.", kpiCode);
                return;
            }

            Integer periodId = null;
            try {
                periodId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 period_id FROM dbo.timeline WHERE period = ? OR period LIKE ?",
                    Integer.class, periodCode, "%" + schoolYear + "%"
                );
            } catch (Exception ignore) {}

            if (periodId == null) {
                log.info("No matching period_id in dbo.timeline for {}; skipping kpi_data_points sync for {}.", periodCode, kpiCode);
                return;
            }

            String checkSql = "SELECT TOP 1 data_id FROM dbo.kpi_data_points WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC";
            List<Map<String, Object>> existingRows = jdbcTemplate.queryForList(checkSql, kpiId, periodId);

            if (!existingRows.isEmpty()) {
                int dataId = ((Number) existingRows.get(0).get("data_id")).intValue();
                String updateSql = "UPDATE dbo.kpi_data_points SET actual_value = ?, updated_at = GETDATE(), notes = ?, entry_source = 'EXCEL_UPLOAD', updated_by_system = 'KpiT102Controller', is_auto_locked = 1 WHERE data_id = ?";
                jdbcTemplate.update(updateSql, actualValue, notes, dataId);
            } else {
                String insertSql = "INSERT INTO dbo.kpi_data_points (kpi_id, period_id, actual_value, updated_at, status_id, notes, entry_source, updated_by_system, is_auto_locked) VALUES (?, ?, ?, GETDATE(), 5, ?, 'EXCEL_UPLOAD', 'KpiT102Controller', 1)";
                jdbcTemplate.update(insertSql, kpiId, periodId, actualValue, notes);
            }
        } catch (Exception e) {
            log.warn("Could not sync KPI {} ({}) to kpi_data_points: {}", kpiCode, schoolYear, e.getMessage());
        }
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
                    if (d == Math.floor(d)) yield String.valueOf((long) d);
                    yield String.valueOf(d);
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
                if (d < 0) return null;
                return (int) Math.round(d);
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

    private static class RetentionRow {
        int rowOrder;
        String schoolYear;
        String periodCode;
        int initialStudents;
        int retainedStudents;
        int dropoutSuspendedStudents;
        double retentionRate;
        double dropoutRate;
        String validationStatus;
        String notes;
        String fileName;
        String batchId;
    }
}
