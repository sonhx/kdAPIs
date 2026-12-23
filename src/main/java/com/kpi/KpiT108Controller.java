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
 * KpiT108Controller - REST endpoints for KPI T1.08
 * - T1.08: "Tỷ lệ SV được cảnh báo học tập đúng hạn" = Số SV được cảnh báo / Tổng SV vi phạm ngưỡng × 100%
 * Chu kỳ: Học kỳ (Semester, cycle_id = 6, e.g. TERM_2025-2026_HK1)
 */
@RestController
@RequestMapping({"/api/kpi/t108", "/kpi/t108"})
public class KpiT108Controller {

    private static final Logger log = LoggerFactory.getLogger(KpiT108Controller.class);
    private static final String TEMPLATE_FILENAME = "mau_t108_canh_bao_hoc_tap.xlsx";

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private kpiExtend kpiExtendService;

    @PostConstruct
    public void initTable() {
        // Table dbo.kpi_t108_academic_warning_data is managed via migration V52.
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

    private String normalizeSemester(String raw) {
        if (raw == null) return null;
        String clean = raw.trim().toUpperCase();
        if (clean.isEmpty()) return null;
        if (clean.matches("^(HK)?1$") || clean.contains("SEMESTER_1") || clean.contains("HỌC KỲ 1") || clean.contains("HOC KY 1")) {
            return "HK1";
        }
        if (clean.matches("^(HK)?2$") || clean.contains("SEMESTER_2") || clean.contains("HỌC KỲ 2") || clean.contains("HOC KY 2")) {
            return "HK2";
        }
        if (clean.matches("^(HK)?3$") || clean.contains("SEMESTER_3") || clean.contains("HỌC KỲ 3") || clean.contains("HOC KY 3")
                || clean.contains("HÈ") || clean.contains("HE") || clean.contains("SUMMER")) {
            return "HK3";
        }
        Matcher m = Pattern.compile("HK\\s*([123])").matcher(clean);
        if (m.find()) {
            return "HK" + m.group(1);
        }
        return null;
    }

    private String normalizePeriod(String period, String fallbackPeriodCode) {
        if (period != null && !period.trim().isEmpty()) {
            String clean = period.trim().toUpperCase();
            String sy = normalizeSchoolYear(clean);
            String sem = normalizeSemester(clean);
            if (sy != null && sem != null) {
                return "TERM_" + sy + "_" + sem;
            }
            if (clean.startsWith("TERM_") || clean.startsWith("SEMESTER_")) {
                return clean;
            }
            if (sy != null) {
                return "TERM_" + sy + "_HK1";
            }
            return clean;
        }
        if (fallbackPeriodCode != null && !fallbackPeriodCode.isEmpty()) {
            return fallbackPeriodCode;
        }
        return "TERM_2025-2026_HK1";
    }

    // -------------------------------------------------------------------------
    // 1. GET /kpi/t108/template
    // -------------------------------------------------------------------------
    @GetMapping("/template")
    public ResponseEntity<byte[]> downloadTemplate() {
        try {
            String[] possiblePaths = {
                "e:/eclipse-workspace/qa-ims/apps/qa-dashboard/public/templates/" + TEMPLATE_FILENAME,
                "public/templates/" + TEMPLATE_FILENAME
            };

            for (String p : possiblePaths) {
                File f = new File(p);
                if (f.exists() && f.canRead()) {
                    byte[] data = Files.readAllBytes(Paths.get(p));
                    HttpHeaders headers = new HttpHeaders();
                    headers.setContentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
                    headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + TEMPLATE_FILENAME + "\"");
                    headers.setContentLength(data.length);
                    return ResponseEntity.ok().headers(headers).body(data);
                }
            }
            return ResponseEntity.notFound().build();
        } catch (Exception e) {
            log.error("Error downloading T1.08 template", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    // -------------------------------------------------------------------------
    // 2. POST /kpi/t108/upload
    // -------------------------------------------------------------------------
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> uploadAcademicWarningData(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "uploaded_by", required = false) Integer uploadedBy) {

        JSONObject result = new JSONObject();

        if (file == null || file.isEmpty()) {
            result.put("status", "ERROR");
            result.put("message", "Tệp Excel không được để trống.");
            return ResponseEntity.badRequest().body(result.toString());
        }

        String originalFilename = file.getOriginalFilename() != null ? file.getOriginalFilename() : TEMPLATE_FILENAME;

        try (InputStream is = file.getInputStream();
             Workbook workbook = WorkbookFactory.create(is)) {

            FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();
            Sheet sheet = workbook.getNumberOfSheets() > 0 ? workbook.getSheetAt(0) : null;

            if (sheet == null) {
                result.put("status", "ERROR");
                result.put("message", "Tệp Excel không chứa sheet dữ liệu hợp lệ.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            // Locate header row (contains "Học kỳ" or "Năm học")
            int headerRowIdx = -1;
            int colStt = 0;
            int colSemester = 1;
            int colYear = 2;
            int colViolating = 3;
            int colWarned = 4;
            int colDeadline = 7;
            int colNotes = -1;

            for (int r = 0; r <= Math.min(15, sheet.getLastRowNum()); r++) {
                Row row = sheet.getRow(r);
                if (row == null) continue;
                boolean foundHeader = false;
                for (int c = 0; c < row.getLastCellNum(); c++) {
                    String val = getCellString(row.getCell(c), evaluator).toLowerCase();
                    if (val.contains("học kỳ") || val.contains("hoc ky") || val.contains("năm học")) {
                        headerRowIdx = r;
                        foundHeader = true;
                        break;
                    }
                }
                if (foundHeader) {
                    for (int c = 0; c < row.getLastCellNum(); c++) {
                        String val = getCellString(row.getCell(c), evaluator).toLowerCase();
                        if (val.contains("stt")) colStt = c;
                        else if (val.contains("học kỳ") || val.contains("hoc ky")) colSemester = c;
                        else if (val.contains("năm học") || val.contains("nam hoc")) colYear = c;
                        else if (val.contains("vi phạm") || val.contains("ngưỡng")) colViolating = c;
                        else if ((val.contains("được cảnh báo") || val.contains("cảnh báo đúng hạn")) && !val.contains("tỷ lệ") && !val.contains("%")) colWarned = c;
                        else if (val.contains("đợt") || val.contains("ngày ban hành")) colDeadline = c;
                        else if (val.contains("ghi chú") || val.contains("minh chứng")) colNotes = c;
                    }
                    break;
                }
            }

            if (headerRowIdx < 0) {
                headerRowIdx = 4; // Fallback to row 5 (0-based 4)
            }

            List<WarningRow> parsedRows = new ArrayList<>();
            List<String> validationErrors = new ArrayList<>();
            String batchId = UUID.randomUUID().toString();

            for (int r = headerRowIdx + 1; r <= sheet.getLastRowNum(); r++) {
                Row row = sheet.getRow(r);
                if (row == null) continue;

                String sttRaw = getCellString(row.getCell(colStt), evaluator);
                String semRaw = getCellString(row.getCell(colSemester), evaluator);
                String yearRaw = getCellString(row.getCell(colYear), evaluator);

                if (sttRaw.toLowerCase().startsWith("ghi chú") || semRaw.toLowerCase().startsWith("ghi chú")) {
                    break;
                }

                String semester = normalizeSemester(semRaw);
                String schoolYear = normalizeSchoolYear(yearRaw);
                if (semester == null || schoolYear == null) {
                    continue;
                }

                String violatingStr = getCellString(row.getCell(colViolating), evaluator);
                String warnedStr = getCellString(row.getCell(colWarned), evaluator);

                // Skip rows where both numeric inputs are blank
                if (violatingStr.isEmpty() && warnedStr.isEmpty()) {
                    continue;
                }

                Integer violatingVal = parseNonNegativeInt(row.getCell(colViolating), evaluator);
                Integer warnedVal = parseNonNegativeInt(row.getCell(colWarned), evaluator);
                Integer sttVal = parseNonNegativeInt(row.getCell(colStt), evaluator);
                String deadlineNote = getCellString(row.getCell(colDeadline), evaluator);
                String notes = colNotes >= 0 ? getCellString(row.getCell(colNotes), evaluator) : "";

                if (violatingVal == null || warnedVal == null) {
                    validationErrors.add(semester + " (" + schoolYear + "): Số liệu SV vi phạm ngưỡng hoặc SV được cảnh báo không hợp lệ.");
                    continue;
                }
                if (warnedVal > violatingVal) {
                    validationErrors.add(semester + " (" + schoolYear + "): Số SV được cảnh báo (" + warnedVal + ") không được vượt quá Tổng SV vi phạm ngưỡng (" + violatingVal + ").");
                    continue;
                }

                double warningRate = violatingVal == 0
                        ? 100.0
                        : Math.round(((double) warnedVal / violatingVal) * 10000.0) / 100.0;

                WarningRow wr = new WarningRow();
                wr.rowOrder = sttVal != null ? sttVal : (parsedRows.size() + 1);
                wr.semester = semester;
                wr.schoolYear = schoolYear;
                wr.periodCode = "TERM_" + schoolYear + "_" + semester;
                wr.thresholdViolatingStudents = violatingVal;
                wr.warnedStudents = warnedVal;
                wr.warningRate = warningRate;
                wr.warningDeadlineNote = deadlineNote;
                wr.validationStatus = "OK";
                wr.notes = notes;
                wr.fileName = originalFilename;
                wr.batchId = batchId;
                parsedRows.add(wr);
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

            Set<String> filePeriods = new LinkedHashSet<>();
            for (WarningRow wr : parsedRows) {
                filePeriods.add(wr.periodCode);
            }
            String periodMismatchErr = KpiPeriodValidationHelper.validateSingleCycle(period, filePeriods);
            if (periodMismatchErr != null) {
                result.put("status", "ERROR");
                result.put("message", periodMismatchErr);
                return ResponseEntity.badRequest().body(result.toString());
            }

            for (WarningRow wr : parsedRows) {
                jdbcTemplate.update("DELETE FROM dbo.kpi_t108_academic_warning_data WHERE period_code = ?", wr.periodCode);
            }

            String insertSql = "INSERT INTO dbo.kpi_t108_academic_warning_data " +
                    "(period_code, semester, school_year, row_order, threshold_violating_students, warned_students, " +
                    "warning_rate, warning_deadline_note, validation_status, notes, file_name, uploaded_by, batch_id) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

            jdbcTemplate.batchUpdate(insertSql, new BatchPreparedStatementSetter() {
                @Override
                public void setValues(PreparedStatement ps, int i) throws SQLException {
                    WarningRow wr = parsedRows.get(i);
                    ps.setString(1, wr.periodCode);
                    ps.setString(2, wr.semester);
                    ps.setString(3, wr.schoolYear);
                    ps.setInt(4, wr.rowOrder);
                    ps.setInt(5, wr.thresholdViolatingStudents);
                    ps.setInt(6, wr.warnedStudents);
                    ps.setBigDecimal(7, BigDecimal.valueOf(wr.warningRate));
                    ps.setString(8, wr.warningDeadlineNote);
                    ps.setString(9, wr.validationStatus);
                    ps.setString(10, wr.notes);
                    ps.setString(11, wr.fileName);
                    if (uploadedBy != null) ps.setInt(12, uploadedBy);
                    else ps.setNull(12, Types.INTEGER);
                    ps.setString(13, wr.batchId);
                }

                @Override
                public int getBatchSize() {
                    return parsedRows.size();
                }
            });

            // Sync each uploaded semester to kpi_data_points
            for (WarningRow wr : parsedRows) {
                String t108Note = String.format(
                    "[Từ tệp \"%s\"]: %s (%s) có %,d / %,d SV vi phạm ngưỡng được cảnh báo đúng hạn → Tỷ lệ T1.08: %.2f%%.",
                    originalFilename, wr.semester, wr.schoolYear, wr.warnedStudents, wr.thresholdViolatingStudents, wr.warningRate
                );
                syncToKpiDataPoints(wr.periodCode, wr.warningRate, t108Note);
            }

            if (kpiExtendService != null) {
                try {
                    kpiExtendService.invalidateKpisWithAssignmentsCache();
                } catch (Exception ignore) {}
            }

            String targetPeriod = normalizePeriod(period, parsedRows.get(parsedRows.size() - 1).periodCode);
            JSONObject responsePayload = buildDataResponse(targetPeriod);
            responsePayload.put("status", "SUCCESS");
            responsePayload.put("message", "Tải lên và đồng bộ dữ liệu KPI T1.08 thành công (" + parsedRows.size() + " học kỳ).");
            responsePayload.put("uploaded_count", parsedRows.size());
            responsePayload.put("batch_id", batchId);
            responsePayload.put("file_name", originalFilename);

            return ResponseEntity.ok(responsePayload.toString());

        } catch (Exception e) {
            log.error("Error processing T1.08 Excel upload", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi đọc tệp Excel: " + e.getMessage());
            return ResponseEntity.badRequest().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 3. GET /kpi/t108/data
    // -------------------------------------------------------------------------
    @GetMapping("/data")
    public ResponseEntity<String> getAcademicWarningData(
            @RequestParam(value = "period", required = false) String period) {
        try {
            String normalizedPeriod = normalizePeriod(period, null);
            JSONObject response = buildDataResponse(normalizedPeriod);
            response.put("status", "SUCCESS");
            return ResponseEntity.ok(response.toString());
        } catch (Exception e) {
            log.error("Error fetching T1.08 data", e);
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", "Lỗi tải dữ liệu T1.08: " + e.getMessage());
            return ResponseEntity.internalServerError().body(err.toString());
        }
    }

    private JSONObject buildDataResponse(String targetPeriod) {
        JSONObject res = new JSONObject();
        res.put("kpi_code", "T1.08");
        res.put("active_period", targetPeriod);

        List<Map<String, Object>> dbRows = jdbcTemplate.queryForList(
            "SELECT id, period_code, semester, school_year, row_order, threshold_violating_students, warned_students, " +
            "warning_rate, warning_deadline_note, validation_status, notes, file_name, batch_id, uploaded_at " +
            "FROM dbo.kpi_t108_academic_warning_data ORDER BY school_year ASC, semester ASC"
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
            String sem = Objects.toString(row.get("semester"), "");
            String sy = Objects.toString(row.get("school_year"), "");
            int violating = row.get("threshold_violating_students") != null ? ((Number) row.get("threshold_violating_students")).intValue() : 0;
            int warned = row.get("warned_students") != null ? ((Number) row.get("warned_students")).intValue() : 0;
            double rate = row.get("warning_rate") != null ? ((Number) row.get("warning_rate")).doubleValue() : 0.0;

            jo.put("id", row.get("id"));
            jo.put("period_code", pCode);
            jo.put("semester", sem);
            jo.put("school_year", sy);
            jo.put("row_order", row.get("row_order"));
            jo.put("threshold_violating_students", violating);
            jo.put("warned_students", warned);
            jo.put("warning_rate", rate);
            jo.put("warning_deadline_note", Objects.toString(row.get("warning_deadline_note"), ""));
            jo.put("validation_status", Objects.toString(row.get("validation_status"), "OK"));
            jo.put("notes", Objects.toString(row.get("notes"), ""));
            jo.put("file_name", Objects.toString(row.get("file_name"), ""));
            jo.put("batch_id", Objects.toString(row.get("batch_id"), ""));
            jo.put("uploaded_at", row.get("uploaded_at") != null ? row.get("uploaded_at").toString() : "");
            rowsArr.put(jo);

            if (pCode.equalsIgnoreCase(targetPeriod)) {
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
            double activeRate = selected.getDouble("warning_rate");
            res.put("active_row", selected);
            res.put("active_period_code", selected.getString("period_code"));
            res.put("active_rate", activeRate);
            res.put("calc_note", String.format(
                "[Từ tệp \"%s\"]: %s (%s) có %,d / %,d SV vi phạm ngưỡng được cảnh báo đúng hạn → Tỷ lệ T1.08: %.2f%%.",
                selected.optString("file_name", "Excel"),
                selected.getString("semester"),
                selected.getString("school_year"),
                selected.getInt("warned_students"),
                selected.getInt("threshold_violating_students"),
                activeRate
            ));
        } else {
            res.put("active_rate", JSONObject.NULL);
        }

        if (latestFileName != null && !latestFileName.isEmpty()) res.put("file_name", latestFileName);
        if (latestUploadedAt != null && !latestUploadedAt.isEmpty()) res.put("uploaded_at", latestUploadedAt);
        if (latestBatchId != null && !latestBatchId.isEmpty()) res.put("batch_id", latestBatchId);

        return res;
    }

    private void syncToKpiDataPoints(String periodCode, double actualValue, String notes) {
        try {
            Integer kpiId = null;
            try {
                kpiId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 kpi_id FROM dbo.kpi_definitions WHERE kpi_code = 'T1.08' AND (is_deleted = 0 OR is_deleted IS NULL)",
                    Integer.class
                );
            } catch (Exception ignore) {}

            if (kpiId == null) {
                log.warn("KPI definition T1.08 not found in dbo.kpi_definitions; skipping kpi_data_points sync.");
                return;
            }

            Integer periodId = null;
            try {
                periodId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 period_id FROM dbo.period_instances WHERE period_code = ? AND cycle_id = 6",
                    Integer.class, periodCode
                );
            } catch (Exception ignore) {}

            if (periodId == null) {
                log.info("No matching period_id in dbo.period_instances for {}; skipping kpi_data_points sync for T1.08.", periodCode);
                return;
            }

            String checkSql = "SELECT TOP 1 data_id FROM dbo.kpi_data_points WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC";
            List<Map<String, Object>> existingRows = jdbcTemplate.queryForList(checkSql, kpiId, periodId);

            if (!existingRows.isEmpty()) {
                int dataId = ((Number) existingRows.get(0).get("data_id")).intValue();
                String updateSql = "UPDATE dbo.kpi_data_points SET actual_value = ?, updated_at = GETDATE(), notes = ?, entry_source = 'EXCEL_UPLOAD', updated_by_system = 'KpiT108Controller', is_auto_locked = 1 WHERE data_id = ?";
                jdbcTemplate.update(updateSql, actualValue, notes, dataId);
            } else {
                String insertSql = "INSERT INTO dbo.kpi_data_points (kpi_id, period_id, actual_value, updated_at, status_id, notes, entry_source, updated_by_system, is_auto_locked) VALUES (?, ?, ?, GETDATE(), 5, ?, 'EXCEL_UPLOAD', 'KpiT108Controller', 1)";
                jdbcTemplate.update(insertSql, kpiId, periodId, actualValue, notes);
            }
        } catch (Exception e) {
            log.warn("Could not sync KPI T1.08 ({}) to kpi_data_points: {}", periodCode, e.getMessage());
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

    private static class WarningRow {
        int rowOrder;
        String periodCode;
        String semester;
        String schoolYear;
        int thresholdViolatingStudents;
        int warnedStudents;
        double warningRate;
        String warningDeadlineNote;
        String validationStatus;
        String notes;
        String fileName;
        String batchId;
    }
}
