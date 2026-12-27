package com.kpi;

import jakarta.annotation.PostConstruct;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.text.Normalizer;
import java.time.LocalDate;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * KpiT110Controller - REST endpoints for KPI T1.10
 * "Tỷ lệ SV đạt giải thưởng học thuật" = Số SV đạt giải / Tổng SV toàn trường × 100%
 * Chu kỳ: Năm học (School Year, e.g. SCHOOLYEAR_2025-2026)
 * Đơn vị đầu mối: P. QLKHCN & HTQT
 * Chỉ ghi nhận 1 dòng tổng hợp toàn Học viện cho năm học đang chọn trên thẻ KPI.
 */
@RestController
@RequestMapping({"/api/kpi/t110", "/kpi/t110"})
public class KpiT110Controller {

    private static final Logger log = LoggerFactory.getLogger(KpiT110Controller.class);
    private static final String TEMPLATE_FILENAME = "mau_t110_sv_dat_giai_hoc_thuat.xlsx";

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private kpiExtend kpiExtendService;

    @Autowired(required = false)
    private KpiBatchLedgerService batchLedgerService;

    @PostConstruct
    public void initTable() {
        // Tables dbo.kpi_t110_award_summary and dbo.kpi_t110_award_details are managed via migration V79.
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

    private String resolveTemplateSchoolYear(String period) {
        String sy = normalizeSchoolYear(period);
        if (sy != null) {
            return sy;
        }
        LocalDate now = LocalDate.now();
        int y = now.getYear();
        return now.getMonthValue() >= 9 ? (y + "-" + (y + 1)) : ((y - 1) + "-" + y);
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
        return "SCHOOLYEAR_" + resolveTemplateSchoolYear(null);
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

    // -------------------------------------------------------------------------
    // 1. GET /kpi/t110/template
    // -------------------------------------------------------------------------
    @GetMapping("/template")
    public ResponseEntity<byte[]> downloadTemplate(@RequestParam(value = "period", required = false) String period) {
        try {
            String targetSchoolYear = resolveTemplateSchoolYear(period);
            String[] possiblePaths = {
                "e:/eclipse-workspace/qa-ims/apps/qa-dashboard/public/templates/" + TEMPLATE_FILENAME,
                "e:/eclipse-workspace/qa-ims/apps/qa-ims/public/templates/" + TEMPLATE_FILENAME,
                "public/templates/" + TEMPLATE_FILENAME
            };

            for (String p : possiblePaths) {
                File f = new File(p);
                if (f.exists() && f.canRead()) {
                    byte[] data = Files.readAllBytes(Paths.get(p));
                    byte[] adapted = adaptTemplateBytesToSingleSchoolYear(data, targetSchoolYear);
                    return buildXlsxDownloadResponse(adapted);
                }
            }
            byte[] dynamicData = buildFallbackWorkbook(targetSchoolYear);
            return buildXlsxDownloadResponse(dynamicData);
        } catch (Exception e) {
            log.error("Error downloading T1.10 template", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    private byte[] adaptTemplateBytesToSingleSchoolYear(byte[] rawBytes, String targetSchoolYear) throws Exception {
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(rawBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            FormulaEvaluator evaluator = wb.getCreationHelper().createFormulaEvaluator();
            Sheet dataSheet = wb.getNumberOfSheets() > 0 ? wb.getSheetAt(0) : null;
            if (dataSheet != null) {
                int headerRowIdx = -1;
                int colStt = -1;
                int colYear = 0;
                for (int r = 0; r <= Math.min(12, dataSheet.getLastRowNum()); r++) {
                    Row row = dataSheet.getRow(r);
                    if (row == null) continue;
                    int foundYearCol = -1;
                    int foundMetricCol = -1;
                    for (int c = 0; c < row.getLastCellNum(); c++) {
                        String text = normalizeText(getCellString(row.getCell(c), evaluator));
                        if (text.isEmpty() || text.length() > 80) continue;
                        if (text.contains("nam hoc")) {
                            foundYearCol = c;
                        } else if (text.contains("sv dat giai") || text.contains("tong sv") || text.contains("tong so sv")) {
                            foundMetricCol = c;
                        }
                    }
                    if (foundYearCol >= 0 && foundMetricCol >= 0) {
                        headerRowIdx = r;
                        for (int c = 0; c < row.getLastCellNum(); c++) {
                            String h = normalizeText(getCellString(row.getCell(c), evaluator));
                            if (h.equals("stt")) colStt = c;
                            else if (h.contains("nam hoc")) colYear = c;
                        }
                        break;
                    }
                }
                if (headerRowIdx < 0) headerRowIdx = 3;

                int dataRowIdx = headerRowIdx + 1;
                Row dataRow = dataSheet.getRow(dataRowIdx);
                if (dataRow == null) dataRow = dataSheet.createRow(dataRowIdx);

                if (colStt >= 0 && colStt != colYear) {
                    Cell sttCell = dataRow.getCell(colStt);
                    if (sttCell == null) sttCell = dataRow.createCell(colStt);
                    KpiTemplateProfileHelper.setCellNumericSafely(sttCell, 1);
                }

                Cell yearCell = dataRow.getCell(colYear);
                if (yearCell == null) yearCell = dataRow.createCell(colYear);
                KpiTemplateProfileHelper.setCellStringSafely(yearCell, targetSchoolYear);

                for (int i = dataSheet.getNumMergedRegions() - 1; i >= 0; i--) {
                    CellRangeAddress region = dataSheet.getMergedRegion(i);
                    if (region != null && region.getFirstRow() > dataRowIdx) {
                        dataSheet.removeMergedRegion(i);
                    }
                }

                for (int r = dataSheet.getLastRowNum(); r > dataRowIdx; r--) {
                    Row extra = dataSheet.getRow(r);
                    if (extra != null) {
                        dataSheet.removeRow(extra);
                    }
                }
            }
            wb.write(out);
            return out.toByteArray();
        }
    }

    private ResponseEntity<byte[]> buildXlsxDownloadResponse(byte[] data) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
        headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + TEMPLATE_FILENAME + "\"");
        headers.setContentLength(data.length);
        return ResponseEntity.ok().headers(headers).body(data);
    }

    private byte[] buildFallbackWorkbook(String targetSchoolYear) throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            XSSFSheet sheet = wb.createSheet("T1.10 - SV dat giai hoc thuat");
            sheet.addMergedRegion(new CellRangeAddress(0, 0, 0, 3));
            sheet.createRow(0).createCell(0).setCellValue("HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG");
            sheet.addMergedRegion(new CellRangeAddress(1, 1, 0, 3));
            sheet.createRow(1).createCell(0).setCellValue("Biểu mẫu nhập liệu KPI T1.10 — TỶ LỆ SINH VIÊN ĐẠT GIẢI THƯỞNG HỌC THUẬT");
            Row hdr = sheet.createRow(3);
            String[] headers = {
                "STT", "Năm học", "Số SV đạt giải",
                "Tổng SV toàn trường"
            };
            for (int i = 0; i < headers.length; i++) {
                hdr.createCell(i).setCellValue(headers[i]);
            }

            Row r = sheet.createRow(4);
            r.createCell(0).setCellValue(1);
            r.createCell(1).setCellValue(targetSchoolYear);

            XSSFSheet info = wb.createSheet("Huongdan");
            info.setColumnWidth(0, 24000);
            String[] lines = {
                "HƯỚNG DẪN SỬ DỤNG BIỂU MẪU KPI T1.10 (P. QLKHCN & HTQT - CHU KỲ NĂM HỌC)",
                "1. Mỗi tệp Excel chỉ khai báo đúng 1 năm học khớp với thẻ KPI đang chọn.",
                "2. Nhập một giá trị tổng hợp toàn Học viện cho Số SV đạt giải (>= 0) và Tổng SV toàn trường (> 0).",
                "3. Tải lên tệp Excel để hệ thống tự động tính tỷ lệ % và đồng bộ KPI T1.10."
            };
            for (int i = 0; i < lines.length; i++) {
                info.createRow(i).createCell(0).setCellValue(lines[i]);
            }

            wb.write(out);
            return out.toByteArray();
        }
    }

    // -------------------------------------------------------------------------
    // 2. POST /kpi/t110/upload
    // -------------------------------------------------------------------------
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<String> uploadAwardData(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "uploaded_by", required = false) Integer uploadedBy,
            @RequestParam(value = "uploaded_by_name", required = false) String uploadedByName,
            @RequestParam(value = "upload_mode", required = false) String uploadModeParam,
            @RequestParam(value = "target_batch_id", required = false) String targetBatchId,
            @RequestParam(value = "batch_label", required = false) String batchLabel,
            @RequestParam(value = "source_org_id", required = false) String sourceOrgId,
            @RequestParam(value = "source_org_name", required = false) String sourceOrgName,
            @RequestParam(value = "shared_denominator", defaultValue = "false") boolean sharedDenominator,
            @RequestParam(value = "dry_run", defaultValue = "false") boolean dryRun,
            @RequestParam(value = "confirm_warnings", defaultValue = "false") boolean confirmWarnings) {

        JSONObject result = new JSONObject();

        if (file == null || file.isEmpty()) {
            result.put("status", "ERROR");
            result.put("message", "Tệp Excel không được để trống.");
            return ResponseEntity.badRequest().body(result.toString());
        }

        String originalFilename = file.getOriginalFilename() != null ? file.getOriginalFilename() : TEMPLATE_FILENAME;
        String batchId = UUID.randomUUID().toString();

        try {
            byte[] fileBytes = file.getBytes();
            List<AwardSummaryRow> parsedSummaries = new ArrayList<>();
            List<String> validationErrors = new ArrayList<>();

            try (InputStream is = new ByteArrayInputStream(fileBytes);
                 Workbook workbook = WorkbookFactory.create(is)) {

                FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();
                Sheet summarySheet = workbook.getNumberOfSheets() > 0 ? workbook.getSheetAt(0) : null;

                if (summarySheet == null) {
                    result.put("status", "ERROR");
                    result.put("message", "Tệp Excel không chứa sheet dữ liệu hợp lệ.");
                    return ResponseEntity.badRequest().body(result.toString());
                }

                // Locate header row in Sheet 1 (contains "Năm học")
                int headerRowIdx = -1;
                int colStt = 0;
                int colYear = -1;
                int colAwardStudents = -1;
                int colTotalStudents = -1;
                int colNotes = -1;

                for (int r = 0; r <= Math.min(15, summarySheet.getLastRowNum()); r++) {
                    Row row = summarySheet.getRow(r);
                    if (row == null) continue;
                    int foundYear = -1;
                    for (int c = 0; c < row.getLastCellNum(); c++) {
                        String val = normalizeText(getCellString(row.getCell(c), evaluator));
                        if (val.contains("nam hoc")) {
                            foundYear = c;
                            break;
                        }
                    }
                    if (foundYear >= 0) {
                        headerRowIdx = r;
                        colYear = foundYear;
                        for (int c = 0; c < row.getLastCellNum(); c++) {
                            String val = normalizeText(getCellString(row.getCell(c), evaluator));
                            if (val.isEmpty()) continue;
                            if (val.equals("stt")) {
                                colStt = c;
                            } else if (val.contains("ty le") || val.contains("%")) {
                                continue;
                            } else if (val.contains("sv dat giai") || val.contains("sinh vien dat giai") || val.contains("tu so")) {
                                colAwardStudents = c;
                            } else if (val.contains("tong sv") || val.contains("tong so sv") || val.contains("mau so")) {
                                colTotalStudents = c;
                            } else if (val.contains("ghi chu")) {
                                colNotes = c;
                            }
                        }
                        break;
                    }
                }

                if (headerRowIdx < 0) headerRowIdx = 3;
                if (colYear < 0) colYear = 1;
                if (colAwardStudents < 0) colAwardStudents = 2;
                if (colTotalStudents < 0) colTotalStudents = 3;

                for (int r = headerRowIdx + 1; r <= summarySheet.getLastRowNum(); r++) {
                    Row row = summarySheet.getRow(r);
                    if (row == null) continue;

                    String yearRaw = getCellString(row.getCell(colYear), evaluator);
                    String sttRaw = getCellString(row.getCell(colStt), evaluator);
                    String sttNorm = normalizeText(sttRaw);
                    String yearNorm = normalizeText(yearRaw);
                    if (sttNorm.startsWith("ghi chu") || yearNorm.startsWith("ghi chu")
                            || sttNorm.startsWith("luu y") || yearNorm.startsWith("luu y")) {
                        break;
                    }

                    String schoolYear = normalizeSchoolYear(yearRaw);
                    if (schoolYear == null) continue;

                    String totalSvStr = getCellString(row.getCell(colTotalStudents), evaluator);
                    String awardSvStr = getCellString(row.getCell(colAwardStudents), evaluator);

                    if (totalSvStr.isEmpty() && awardSvStr.isEmpty()) {
                        continue;
                    }

                    Integer totalSvVal = parseNonNegativeInt(row.getCell(colTotalStudents), evaluator);
                    if (totalSvVal == null || totalSvVal <= 0) {
                        validationErrors.add("Năm học " + schoolYear + ": Tổng SV toàn trường (mẫu số) phải là số nguyên dương (> 0).");
                        continue;
                    }

                    Integer awardSvVal = awardSvStr.isEmpty() ? null : parseNonNegativeInt(row.getCell(colAwardStudents), evaluator);
                    if (awardSvVal == null) {
                        validationErrors.add("Năm học " + schoolYear + ": Số SV đạt giải không hợp lệ hoặc bị bỏ trống.");
                        continue;
                    }

                    if (awardSvVal > totalSvVal) {
                        validationErrors.add("Năm học " + schoolYear + ": Số SV đạt giải (" + awardSvVal + ") vượt quá Tổng SV toàn trường (" + totalSvVal + ").");
                        continue;
                    }

                    double rate = Math.round(((double) awardSvVal / totalSvVal) * 10000.0) / 100.0;
                    Integer sttVal = parseNonNegativeInt(row.getCell(colStt), evaluator);
                    String notes = colNotes >= 0 ? getCellString(row.getCell(colNotes), evaluator) : "";

                    AwardSummaryRow sr = new AwardSummaryRow();
                    sr.rowOrder = sttVal != null ? sttVal : 1;
                    sr.schoolYear = schoolYear;
                    sr.periodCode = "SCHOOLYEAR_" + schoolYear;
                    sr.totalStudents = totalSvVal;
                    sr.awardWinningStudents = awardSvVal;
                    sr.totalAwards = 0;
                    sr.internationalAwards = 0;
                    sr.nationalAwards = 0;
                    sr.universityAwards = 0;
                    sr.awardRate = rate;
                    sr.validationStatus = "OK";
                    sr.notes = notes;
                    sr.fileName = originalFilename;
                    sr.batchId = batchId;
                    parsedSummaries.add(sr);
                }
            }

            if (!validationErrors.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", String.join(" ", validationErrors));
                result.put("errors", new JSONArray(validationErrors));
                return ResponseEntity.badRequest().body(result.toString());
            }

            if (parsedSummaries.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", "Không tìm thấy dòng dữ liệu hợp lệ nào trong tệp Excel.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            if (parsedSummaries.size() > 1) {
                result.put("status", "ERROR");
                result.put("message", "KPI T1.10 chỉ chấp nhận duy nhất 1 dòng số liệu tổng hợp toàn Học viện cho năm học đang chọn. Tệp tải lên đang chứa " + parsedSummaries.size() + " dòng dữ liệu.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            Set<String> filePeriods = new LinkedHashSet<>();
            for (AwardSummaryRow sr : parsedSummaries) {
                filePeriods.add(sr.periodCode != null ? sr.periodCode : ("SCHOOLYEAR_" + sr.schoolYear));
            }
            String periodMismatchErr = KpiPeriodValidationHelper.validateSingleCycle(period, filePeriods);
            if (periodMismatchErr != null) {
                result.put("status", "ERROR");
                result.put("message", periodMismatchErr);
                return ResponseEntity.badRequest().body(result.toString());
            }

            AwardSummaryRow sr = parsedSummaries.get(0);

            if (batchLedgerService != null) {
                return handleMultiBatchUploadT110(
                        sr, fileBytes, originalFilename, uploadedBy, uploadedByName,
                        KpiBatchLedgerService.UploadMode.parse(uploadModeParam),
                        targetBatchId, batchLabel, sourceOrgId, sourceOrgName,
                        sharedDenominator, dryRun, confirmWarnings
                );
            }

            jdbcTemplate.update("DELETE FROM dbo.kpi_t110_award_summary WHERE school_year = ?", sr.schoolYear);
            jdbcTemplate.update("DELETE FROM dbo.kpi_t110_award_details WHERE school_year = ?", sr.schoolYear);

            String insertSummarySql = "INSERT INTO dbo.kpi_t110_award_summary " +
                    "(period_code, school_year, row_order, total_students, award_winning_students, total_awards, " +
                    "international_awards, national_awards, university_awards, award_rate, validation_status, notes, " +
                    "file_name, uploaded_by, batch_id) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

            jdbcTemplate.batchUpdate(insertSummarySql, new BatchPreparedStatementSetter() {
                @Override
                public void setValues(PreparedStatement ps, int i) throws SQLException {
                    AwardSummaryRow rowItem = parsedSummaries.get(i);
                    ps.setString(1, rowItem.periodCode);
                    ps.setString(2, rowItem.schoolYear);
                    ps.setInt(3, 1);
                    ps.setInt(4, rowItem.totalStudents);
                    ps.setInt(5, rowItem.awardWinningStudents);
                    ps.setInt(6, 0);
                    ps.setInt(7, 0);
                    ps.setInt(8, 0);
                    ps.setInt(9, 0);
                    ps.setBigDecimal(10, BigDecimal.valueOf(rowItem.awardRate));
                    ps.setString(11, rowItem.validationStatus);
                    ps.setString(12, rowItem.notes);
                    ps.setString(13, rowItem.fileName);
                    if (uploadedBy != null) ps.setInt(14, uploadedBy);
                    else ps.setNull(14, Types.INTEGER);
                    ps.setString(15, rowItem.batchId);
                }

                @Override
                public int getBatchSize() {
                    return parsedSummaries.size();
                }
            });

            // Sync uploaded school year to kpi_data_points
            String note = String.format(
                "[Từ tệp \"%s\"]: Năm học %s có %,d / %,d SV đạt giải thưởng học thuật → Tỷ lệ T1.10: %.2f%%.",
                originalFilename, sr.schoolYear, sr.awardWinningStudents, sr.totalStudents, sr.awardRate
            );
            syncToKpiDataPoints(sr.schoolYear, sr.periodCode, sr.awardRate, note);

            if (kpiExtendService != null) {
                try {
                    kpiExtendService.invalidateKpisWithAssignmentsCache();
                } catch (Exception ignore) {}
            }

            String targetPeriod = normalizePeriod(period, sr.schoolYear);
            JSONObject responsePayload = buildDataResponse(targetPeriod);
            responsePayload.put("status", "SUCCESS");
            responsePayload.put("message", "Tải lên và đồng bộ dữ liệu KPI T1.10 thành công cho năm học " + sr.schoolYear + ".");
            responsePayload.put("uploaded_count", 1);
            responsePayload.put("detail_count", 0);
            responsePayload.put("batch_id", batchId);
            responsePayload.put("file_name", originalFilename);

            return ResponseEntity.ok(responsePayload.toString());

        } catch (Exception e) {
            log.error("Error processing T1.10 Excel upload", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi đọc tệp Excel: " + e.getMessage());
            return ResponseEntity.badRequest().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 3b. V109 Multi-Batch Lifecycle Endpoints (DELETE / PATCH / RESTORE)
    // -------------------------------------------------------------------------
    @DeleteMapping(value = "/data", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteAllT110(
            @RequestParam("period") String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {
        String pCode = normalizePeriod(period, null);
        String sy = normalizeSchoolYear(pCode);
        if (batchLedgerService != null) {
            if (batchLedgerService.isPeriodApproved("T1.10", pCode)) {
                return KpiBatchLedgerService.buildPeriodApprovedResponse("T1.10", pCode);
            }
            ensureLegacySeededT110(pCode);
            batchLedgerService.deleteAllBatches(
                    "T1.10", pCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                    KpiShortFormController.ShortShape.RATIO, actorId, actorName,
                    "Xóa toàn bộ các đợt dữ liệu T1.10 trong kỳ"
            );
        }
        if (sy != null) {
            jdbcTemplate.update("DELETE FROM dbo.kpi_t110_award_summary WHERE school_year = ? OR period_code = ?", sy, pCode);
        } else {
            jdbcTemplate.update("DELETE FROM dbo.kpi_t110_award_summary WHERE period_code = ?", pCode);
        }
        JSONObject res = buildDataResponse(pCode);
        res.put("status", "SUCCESS");
        res.put("message", "Đã xóa toàn bộ các đợt dữ liệu KPI T1.10 (có thể khôi phục từ Lịch sử).");
        return ResponseEntity.ok(res.toString());
    }

    @DeleteMapping(value = "/batches/{batchId}", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteSingleBatchT110(
            @PathVariable("batchId") String batchId,
            @RequestParam("period") String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {
        if (batchLedgerService == null) {
            return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        }
        String pCode = normalizePeriod(period, null);
        if (batchLedgerService.isPeriodApproved("T1.10", pCode)) {
            return KpiBatchLedgerService.buildPeriodApprovedResponse("T1.10", pCode);
        }
        ensureLegacySeededT110(pCode);
        KpiBatchLedgerService.MutationOutcome outcome = batchLedgerService.deleteBatch(
                "T1.10", pCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                KpiShortFormController.ShortShape.RATIO, batchId, actorId, actorName, null
        );
        if (outcome.error != null) {
            return ResponseEntity.status(404).body(new JSONObject().put("status", "ERROR").put("message", outcome.error).toString());
        }
        recomputeSummaryFromActiveBatchesT110(pCode, outcome.activeBatches, outcome.aggregate, actorId);
        JSONObject res = buildDataResponse(pCode);
        res.put("status", "SUCCESS");
        res.put("operation_id", outcome.operationId);
        res.put("message", outcome.activeBatches.isEmpty()
                ? "Đã xóa đợt cuối cùng của KPI T1.10."
                : "Đã xóa đợt dữ liệu và tự động tính lại tỷ lệ T1.10 từ " + outcome.activeBatches.size() + " đợt còn lại.");
        return ResponseEntity.ok(res.toString());
    }

    @PatchMapping(value = "/batches/{batchId}", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> renameBatchT110(
            @PathVariable("batchId") String batchId,
            @RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) {
            return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        }
        String pCode = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        String label = body != null && body.get("batch_label") != null ? String.valueOf(body.get("batch_label")) : null;
        String notes = body != null && body.get("notes") != null ? String.valueOf(body.get("notes")) : null;
        boolean ok = batchLedgerService.updateBatchMetadata("T1.10", pCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, batchId, label, notes);
        if (!ok) {
            return ResponseEntity.status(404).body(new JSONObject().put("status", "ERROR").put("message", "Không tìm thấy đợt dữ liệu.").toString());
        }
        JSONObject res = buildDataResponse(pCode);
        res.put("status", "SUCCESS");
        return ResponseEntity.ok(res.toString());
    }

    @PostMapping(value = "/batches/restore", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> restoreBatchT110(@RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) {
            return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        }
        String pCode = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        if (batchLedgerService.isPeriodApproved("T1.10", pCode)) {
            return KpiBatchLedgerService.buildPeriodApprovedResponse("T1.10", pCode);
        }
        String opId = body != null && body.get("operation_id") != null ? String.valueOf(body.get("operation_id")) : null;
        String batchId = body != null && body.get("batch_id") != null ? String.valueOf(body.get("batch_id")) : null;
        Integer actorId = body != null && body.get("actor_id") instanceof Number ? ((Number) body.get("actor_id")).intValue() : null;
        String actorName = body != null && body.get("actor_name") != null ? String.valueOf(body.get("actor_name")) : null;

        KpiBatchLedgerService.MutationOutcome outcome = batchLedgerService.restoreBatchOrOperation(
                "T1.10", pCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                KpiShortFormController.ShortShape.RATIO, opId, batchId, actorId, actorName
        );
        if (outcome.error != null) {
            return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", outcome.error).toString());
        }
        recomputeSummaryFromActiveBatchesT110(pCode, outcome.activeBatches, outcome.aggregate, actorId);
        JSONObject res = buildDataResponse(pCode);
        res.put("status", "SUCCESS");
        res.put("operation_id", outcome.operationId);
        res.put("message", "Đã khôi phục thành công dữ liệu T1.10 từ lịch sử.");
        return ResponseEntity.ok(res.toString());
    }

    private ResponseEntity<String> handleMultiBatchUploadT110(
            AwardSummaryRow sr,
            byte[] fileBytes,
            String originalFilename,
            Integer uploadedBy,
            String uploadedByName,
            KpiBatchLedgerService.UploadMode requestedMode,
            String targetBatchId,
            String batchLabel,
            String sourceOrgId,
            String sourceOrgName,
            boolean sharedDenominator,
            boolean dryRun,
            boolean confirmWarnings) {

        String pCode = sr.periodCode;
        if (!dryRun && batchLedgerService.isPeriodApproved("T1.10", pCode)) {
            return KpiBatchLedgerService.buildPeriodApprovedResponse("T1.10", pCode);
        }

        ensureLegacySeededT110(pCode);
        List<KpiBatchLedgerService.BatchRecord> activeBatches = batchLedgerService.listBatches(
                "T1.10", pCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, false
        );

        KpiBatchLedgerService.IncomingBatch incoming = new KpiBatchLedgerService.IncomingBatch();
        incoming.kpiCode = "T1.10";
        incoming.periodCode = pCode;
        incoming.reportPeriodLabel = sr.schoolYear;
        incoming.inputProfile = KpiSourcePrecedenceService.PROFILE_DEPT_LONG;
        incoming.shortShape = KpiShortFormController.ShortShape.RATIO;
        incoming.numerator = (double) sr.awardWinningStudents;
        incoming.denominator = (double) sr.totalStudents;
        incoming.sharedDenominator = sharedDenominator;
        incoming.computedValue = sr.awardRate;
        incoming.rowCount = 1;
        incoming.sourceMode = "EXCEL_UPLOAD";
        incoming.batchLabel = batchLabel;
        incoming.sourceOrgId = sourceOrgId;
        incoming.sourceOrgName = sourceOrgName;
        incoming.fileName = originalFilename;
        incoming.fileSha256 = KpiBatchLedgerService.computeSha256(fileBytes);
        incoming.notes = sr.notes;
        incoming.uploadedBy = uploadedBy;
        incoming.uploadedByName = uploadedByName;

        KpiBatchLedgerService.PreviewReport preview = batchLedgerService.evaluatePreview(
                incoming, requestedMode, targetBatchId, activeBatches
        );

        if (dryRun) {
            return KpiBatchLedgerService.buildPreviewResponse(
                    "T1.10", pCode, sr.schoolYear, "%",
                    batchLedgerService.isPeriodApproved("T1.10", pCode), preview
            );
        }
        if (preview.requiresModeSelection) {
            return KpiBatchLedgerService.buildModeRequiredResponse(pCode, activeBatches.size(), preview);
        }
        if (preview.hasHardErrors()) {
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", preview.hardErrors.get(0).message);
            err.put("preview", KpiBatchLedgerService.previewToJson(preview));
            return ResponseEntity.badRequest().body(err.toString());
        }
        if (preview.hasWarnings() && !confirmWarnings) {
            return KpiBatchLedgerService.buildWarningsConflictResponse(pCode, preview);
        }

        List<String> ackCodes = new ArrayList<>();
        for (KpiBatchLedgerService.GuardrailIssue w : preview.warnings) ackCodes.add(w.code);
        KpiBatchLedgerService.CommitOutcome committed = batchLedgerService.commitBatch(
                incoming, preview.effectiveMode, targetBatchId, ackCodes
        );

        recomputeSummaryFromActiveBatchesT110(pCode, committed.activeBatches, committed.aggregate, uploadedBy);

        if (kpiExtendService != null) {
            try {
                kpiExtendService.invalidateKpisWithAssignmentsCache();
            } catch (Exception ignore) {}
        }

        JSONObject responsePayload = buildDataResponse(pCode);
        responsePayload.put("status", "SUCCESS");
        responsePayload.put("operation_id", committed.operationId);
        responsePayload.put("upload_mode", committed.uploadMode.name());
        responsePayload.put("active_batch_count", committed.activeBatches.size());
        responsePayload.put("uploaded_count", 1);
        responsePayload.put("detail_count", 0);
        responsePayload.put("batch_id", committed.createdBatch.batchId);
        responsePayload.put("file_name", originalFilename);
        responsePayload.put("message", committed.activeBatches.size() > 1
                ? String.format("Đã cập nhật Đợt #%d cho KPI T1.10 (tổng hợp %d đợt = %.2f%%).",
                    committed.createdBatch.batchNo, committed.activeBatches.size(), committed.aggregate.computedValue)
                : "Tải lên và đồng bộ dữ liệu KPI T1.10 thành công cho năm học " + sr.schoolYear + ".");
        return ResponseEntity.ok(responsePayload.toString());
    }

    private void ensureLegacySeededT110(String periodCode) {
        if (batchLedgerService == null) return;
        String sy = normalizeSchoolYear(periodCode);
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT TOP 1 period_code, school_year, total_students, award_winning_students, award_rate, "
                            + "notes, file_name, uploaded_by, batch_id "
                            + "FROM dbo.kpi_t110_award_summary WHERE period_code = ? OR school_year = ? ORDER BY id DESC",
                    periodCode, sy != null ? sy : periodCode
            );
            if (rows.isEmpty()) return;
            Map<String, Object> r = rows.get(0);
            int num = r.get("award_winning_students") instanceof Number ? ((Number) r.get("award_winning_students")).intValue() : 0;
            int den = r.get("total_students") instanceof Number ? ((Number) r.get("total_students")).intValue() : 0;
            double rate = r.get("award_rate") instanceof Number ? ((Number) r.get("award_rate")).doubleValue() : 0.0;
            batchLedgerService.ensureLegacyRosterSeeded(
                    "T1.10", periodCode,
                    Objects.toString(r.get("school_year"), sy != null ? sy : periodCode),
                    KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                    Objects.toString(r.get("batch_id"), ""),
                    KpiShortFormController.ShortShape.RATIO,
                    (double) num, (double) den, rate, 1,
                    "EXCEL_UPLOAD",
                    Objects.toString(r.get("file_name"), null),
                    Objects.toString(r.get("notes"), null),
                    r.get("uploaded_by") instanceof Number ? ((Number) r.get("uploaded_by")).intValue() : null
            );
        } catch (Exception e) {
            log.debug("ensureLegacySeededT110 notice: {}", e.getMessage());
        }
    }

    private void recomputeSummaryFromActiveBatchesT110(
            String periodCode,
            List<KpiBatchLedgerService.BatchRecord> activeBatches,
            KpiBatchLedgerService.AggregateSnapshot agg,
            Integer actorId) {
        String sy = normalizeSchoolYear(periodCode);
        if (sy != null) {
            jdbcTemplate.update("DELETE FROM dbo.kpi_t110_award_summary WHERE school_year = ? OR period_code = ?", sy, periodCode);
        } else {
            jdbcTemplate.update("DELETE FROM dbo.kpi_t110_award_summary WHERE period_code = ?", periodCode);
        }
        if (activeBatches == null || activeBatches.isEmpty() || agg == null || agg.computedValue == null) {
            return;
        }
        int num = agg.numerator != null ? (int) Math.round(agg.numerator) : 0;
        int den = agg.denominator != null ? (int) Math.round(agg.denominator) : 0;
        double rate = agg.computedValue;
        KpiBatchLedgerService.BatchRecord latest = activeBatches.get(activeBatches.size() - 1);
        String fileSummary = activeBatches.size() == 1
                ? (latest.fileName != null ? latest.fileName : "Excel")
                : (activeBatches.size() + " đợt dữ liệu");
        String note = activeBatches.size() > 1
                ? String.format("Tổng hợp từ %d đợt: %,d / %,d SV đạt giải (%.2f%%).", activeBatches.size(), num, den, rate)
                : (latest.notes != null ? latest.notes : "");

        jdbcTemplate.update(
                "INSERT INTO dbo.kpi_t110_award_summary " +
                "(period_code, school_year, row_order, total_students, award_winning_students, total_awards, " +
                "international_awards, national_awards, university_awards, award_rate, validation_status, notes, " +
                "file_name, uploaded_by, batch_id) " +
                "VALUES (?, ?, 1, ?, ?, 0, 0, 0, 0, ?, N'OK', ?, ?, ?, ?)",
                periodCode, sy != null ? sy : periodCode, den, num, BigDecimal.valueOf(rate),
                note, fileSummary, actorId, latest.batchId
        );

        String syncNote = activeBatches.size() > 1
                ? String.format("[Tổng hợp từ %d đợt]: Năm học %s có %,d / %,d SV đạt giải thưởng học thuật → Tỷ lệ T1.10: %.2f%%.",
                    activeBatches.size(), sy != null ? sy : periodCode, num, den, rate)
                : String.format("[Từ tệp \"%s\"]: Năm học %s có %,d / %,d SV đạt giải thưởng học thuật → Tỷ lệ T1.10: %.2f%%.",
                    fileSummary, sy != null ? sy : periodCode, num, den, rate);
        syncToKpiDataPoints(sy != null ? sy : periodCode, periodCode, rate, syncNote);
    }

    // -------------------------------------------------------------------------
    // 3. GET /kpi/t110/data
    // -------------------------------------------------------------------------
    @GetMapping("/data")
    public ResponseEntity<String> getAwardData(
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "exact_period", required = false) Boolean exactPeriod) {
        try {
            String normalizedPeriod = normalizePeriod(period, null);
            JSONObject response = buildDataResponse(normalizedPeriod);
            response.put("status", "SUCCESS");
            return ResponseEntity.ok(response.toString());
        } catch (Exception e) {
            log.error("Error fetching T1.10 data", e);
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", "Lỗi tải dữ liệu T1.10: " + e.getMessage());
            return ResponseEntity.internalServerError().body(err.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 4. POST /kpi/t110/save (Quick manual entry / update for a school year)
    // -------------------------------------------------------------------------
    @PostMapping(value = "/save", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> saveManualSummary(@RequestBody String body) {
        JSONObject result = new JSONObject();
        try {
            JSONObject req = new JSONObject(body);
            String rawPeriod = req.optString("period", "SCHOOLYEAR_" + resolveTemplateSchoolYear(null));
            String schoolYear = normalizeSchoolYear(req.optString("school_year", rawPeriod));
            if (schoolYear == null) {
                schoolYear = resolveTemplateSchoolYear(rawPeriod);
            }
            String periodCode = "SCHOOLYEAR_" + schoolYear;

            int totalStudents = req.optInt("total_students", 0);
            int awardStudents = req.optInt("award_winning_students", 0);
            String notes = req.optString("notes", "");
            Integer uploadedBy = req.has("uploaded_by") && !req.isNull("uploaded_by") ? req.optInt("uploaded_by") : null;

            if (totalStudents <= 0) {
                result.put("status", "ERROR");
                result.put("message", "Tổng SV toàn trường phải lớn hơn 0.");
                return ResponseEntity.badRequest().body(result.toString());
            }
            if (awardStudents < 0 || awardStudents > totalStudents) {
                result.put("status", "ERROR");
                result.put("message", "Số SV đạt giải phải từ 0 đến Tổng SV toàn trường (" + totalStudents + ").");
                return ResponseEntity.badRequest().body(result.toString());
            }

            double rate = Math.round(((double) awardStudents / totalStudents) * 10000.0) / 100.0;
            String batchId = UUID.randomUUID().toString();

            jdbcTemplate.update("DELETE FROM dbo.kpi_t110_award_summary WHERE school_year = ?", schoolYear);
            jdbcTemplate.update("DELETE FROM dbo.kpi_t110_award_details WHERE school_year = ?", schoolYear);
            jdbcTemplate.update(
                "INSERT INTO dbo.kpi_t110_award_summary " +
                "(period_code, school_year, row_order, total_students, award_winning_students, total_awards, " +
                "international_awards, national_awards, university_awards, award_rate, validation_status, notes, " +
                "file_name, uploaded_by, batch_id) " +
                "VALUES (?, ?, 1, ?, ?, 0, 0, 0, 0, ?, N'OK', ?, N'Nhập trực tiếp', ?, ?)",
                periodCode, schoolYear, totalStudents, awardStudents,
                BigDecimal.valueOf(rate), notes,
                uploadedBy, batchId
            );

            String syncNote = String.format(
                "[Nhập trực tiếp T1.10]: Năm học %s có %,d / %,d SV đạt giải thưởng học thuật → Tỷ lệ T1.10: %.2f%%.",
                schoolYear, awardStudents, totalStudents, rate
            );
            syncToKpiDataPoints(schoolYear, periodCode, rate, syncNote);

            if (kpiExtendService != null) {
                try {
                    kpiExtendService.invalidateKpisWithAssignmentsCache();
                } catch (Exception ignore) {}
            }

            JSONObject resp = buildDataResponse(periodCode);
            resp.put("status", "SUCCESS");
            resp.put("message", "Đã lưu và đồng bộ số liệu KPI T1.10 cho năm học " + schoolYear + ".");
            return ResponseEntity.ok(resp.toString());
        } catch (Exception e) {
            log.error("Error saving T1.10 manual data", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi lưu dữ liệu T1.10: " + e.getMessage());
            return ResponseEntity.internalServerError().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 5. DELETE /kpi/t110/data
    // -------------------------------------------------------------------------
    @DeleteMapping("/data")
    public ResponseEntity<String> deleteAwardData(@RequestParam("period") String period) {
        JSONObject result = new JSONObject();
        try {
            String schoolYear = normalizeSchoolYear(period);
            if (schoolYear == null) {
                result.put("status", "ERROR");
                result.put("message", "Chu kỳ năm học không hợp lệ.");
                return ResponseEntity.badRequest().body(result.toString());
            }
            int sumDel = jdbcTemplate.update("DELETE FROM dbo.kpi_t110_award_summary WHERE school_year = ?", schoolYear);
            int detDel = jdbcTemplate.update("DELETE FROM dbo.kpi_t110_award_details WHERE school_year = ?", schoolYear);
            result.put("status", "SUCCESS");
            result.put("deleted_summary", sumDel);
            result.put("deleted_details", detDel);
            return ResponseEntity.ok(result.toString());
        } catch (Exception e) {
            log.error("Error deleting T1.10 data", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi xóa dữ liệu T1.10: " + e.getMessage());
            return ResponseEntity.internalServerError().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------
    private JSONObject buildDataResponse(String targetPeriod) {
        JSONObject res = new JSONObject();
        res.put("kpi_code", "T1.10");
        res.put("active_period", targetPeriod);
        res.put("active_period_code", targetPeriod);

        String targetSchoolYear = normalizeSchoolYear(targetPeriod);
        List<Map<String, Object>> dbRows;
        if (targetSchoolYear != null) {
            dbRows = jdbcTemplate.queryForList(
                "SELECT TOP 1 id, period_code, school_year, row_order, total_students, award_winning_students, " +
                "award_rate, validation_status, notes, file_name, batch_id, uploaded_at " +
                "FROM dbo.kpi_t110_award_summary " +
                "WHERE period_code = ? OR school_year = ? " +
                "ORDER BY updated_at DESC, id DESC",
                targetPeriod, targetSchoolYear
            );
        } else {
            dbRows = jdbcTemplate.queryForList(
                "SELECT TOP 1 id, period_code, school_year, row_order, total_students, award_winning_students, " +
                "award_rate, validation_status, notes, file_name, batch_id, uploaded_at " +
                "FROM dbo.kpi_t110_award_summary " +
                "WHERE period_code = ? " +
                "ORDER BY updated_at DESC, id DESC",
                targetPeriod
            );
        }

        JSONArray rowsArr = new JSONArray();
        JSONObject activeRow = null;

        if (!dbRows.isEmpty()) {
            Map<String, Object> row = dbRows.get(0);
            JSONObject jo = new JSONObject();
            String pCode = Objects.toString(row.get("period_code"), targetPeriod);
            String sy = Objects.toString(row.get("school_year"), targetSchoolYear != null ? targetSchoolYear : "");
            int totalSv = row.get("total_students") != null ? ((Number) row.get("total_students")).intValue() : 0;
            int awardSv = row.get("award_winning_students") != null ? ((Number) row.get("award_winning_students")).intValue() : 0;
            double rate = row.get("award_rate") != null ? ((Number) row.get("award_rate")).doubleValue() : 0.0;

            jo.put("id", row.get("id"));
            jo.put("period_code", pCode);
            jo.put("school_year", sy);
            jo.put("row_order", 1);
            jo.put("total_students", totalSv);
            jo.put("award_winning_students", awardSv);
            jo.put("award_rate", rate);
            jo.put("validation_status", Objects.toString(row.get("validation_status"), "OK"));
            jo.put("notes", Objects.toString(row.get("notes"), ""));
            jo.put("file_name", Objects.toString(row.get("file_name"), ""));
            jo.put("batch_id", Objects.toString(row.get("batch_id"), ""));
            jo.put("uploaded_at", row.get("uploaded_at") != null ? row.get("uploaded_at").toString() : "");
            rowsArr.put(jo);
            activeRow = jo;
        }

        res.put("rows", rowsArr);

        if (activeRow != null) {
            double rate = activeRow.getDouble("award_rate");
            String sy = activeRow.getString("school_year");
            String fileName = activeRow.optString("file_name", "");
            String uploadedAt = activeRow.optString("uploaded_at", "");
            String batchId = activeRow.optString("batch_id", "");

            res.put("active_row", activeRow);
            res.put("active_period_code", activeRow.getString("period_code"));
            res.put("active_school_year", sy);
            res.put("active_rate", rate);
            res.put("calc_note", String.format(
                "[Từ tệp \"%s\"]: Năm học %s có %,d / %,d SV đạt giải thưởng học thuật → Tỷ lệ T1.10: %.2f%%.",
                fileName.isEmpty() ? "Excel" : fileName,
                sy,
                activeRow.getInt("award_winning_students"),
                activeRow.getInt("total_students"),
                rate
            ));

            if (!fileName.isEmpty()) res.put("file_name", fileName);
            if (!uploadedAt.isEmpty()) res.put("uploaded_at", uploadedAt);
            if (!batchId.isEmpty()) res.put("batch_id", batchId);
        } else {
            res.put("active_row", JSONObject.NULL);
            res.put("active_rate", JSONObject.NULL);
        }
        res.put("details", new JSONArray());

        if (batchLedgerService != null) {
            ensureLegacySeededT110(targetPeriod);
            batchLedgerService.appendBatchFieldsToDataResponse(
                    res, "T1.10", targetPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG
            );
        }

        return res;
    }

    private void syncToKpiDataPoints(String schoolYear, String periodCode, double actualValue, String notes) {
        try {
            Integer kpiId = null;
            try {
                kpiId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 kpi_id FROM dbo.kpi_definitions WHERE kpi_code = 'T1.10' AND (is_deleted = 0 OR is_deleted IS NULL)",
                    Integer.class
                );
            } catch (Exception ignore) {}

            if (kpiId == null) {
                log.warn("KPI definition T1.10 not found in dbo.kpi_definitions; skipping kpi_data_points sync.");
                return;
            }

            Integer periodId = null;
            try {
                periodId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 period_id FROM dbo.period_instances WHERE period_code = ? OR period_code LIKE ?",
                    Integer.class, periodCode, "%" + schoolYear + "%"
                );
            } catch (Exception ignore) {}

            if (periodId == null) {
                log.info("No matching period_id in dbo.period_instances for {}; skipping kpi_data_points sync for T1.10.", periodCode);
                return;
            }

            String checkSql = "SELECT TOP 1 data_id FROM dbo.kpi_data_points WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC";
            List<Map<String, Object>> existingRows = jdbcTemplate.queryForList(checkSql, kpiId, periodId);

            if (!existingRows.isEmpty()) {
                int dataId = ((Number) existingRows.get(0).get("data_id")).intValue();
                String updateSql = "UPDATE dbo.kpi_data_points SET actual_value = ?, updated_at = GETDATE(), notes = ?, entry_source = 'EXCEL_UPLOAD', updated_by_system = 'KpiT110Controller', is_auto_locked = 1 WHERE data_id = ?";
                jdbcTemplate.update(updateSql, actualValue, notes, dataId);
            } else {
                String insertSql = "INSERT INTO dbo.kpi_data_points (kpi_id, period_id, actual_value, updated_at, status_id, notes, entry_source, updated_by_system, is_auto_locked) VALUES (?, ?, ?, GETDATE(), 5, ?, 'EXCEL_UPLOAD', 'KpiT110Controller', 1)";
                jdbcTemplate.update(insertSql, kpiId, periodId, actualValue, notes);
            }
        } catch (Exception e) {
            log.warn("Could not sync KPI T1.10 ({}) to kpi_data_points: {}", schoolYear, e.getMessage());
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

    private static class AwardSummaryRow {
        int rowOrder;
        String schoolYear;
        String periodCode;
        int totalStudents;
        int awardWinningStudents;
        int totalAwards;
        int internationalAwards;
        int nationalAwards;
        int universityAwards;
        double awardRate;
        String validationStatus;
        String notes;
        String fileName;
        String batchId;
    }
}
