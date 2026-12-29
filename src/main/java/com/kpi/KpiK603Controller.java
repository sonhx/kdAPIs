package com.kpi;

import jakarta.annotation.PostConstruct;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.*;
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
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.text.Normalizer;
import java.time.LocalDate;
import java.time.Year;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * KpiK603Controller - REST endpoints for KPI K6.03
 * "Tỷ lệ Khoa/ Bộ môn được đánh giá nội bộ" = (Đơn vị được đánh giá / Tổng đơn vị) × 100%
 * Owner / Data Source: TT KT&ĐBCLGD | Cycle: Hàng năm
 * Supports both:
 *  - Excel upload with detailed list of Faculties/Departments & internal audit status
 *  - Direct manual count entry (evaluated_units / total_units)
 */
@RestController
@RequestMapping({"/api/kpi/k603", "/kpi/k603"})
public class KpiK603Controller {

    private static final Logger log = LoggerFactory.getLogger(KpiK603Controller.class);
    private static final boolean LONG_FORM = false;
    private static final String TEMPLATE_FILENAME = "mau_k603_danh_gia_noi_bo_khoa_bo_mon.xlsx";
    private static final String LONG_TEMPLATE_FILENAME = "mau_k603_danh_gia_noi_bo_khoa_bo_mon_long.xlsx";
    private static final DateTimeFormatter DISPLAY_DATE_FMT = DateTimeFormatter.ofPattern("dd/MM/yyyy");
    private static final List<DateTimeFormatter> PARSE_DATE_FMTS = List.of(
        DateTimeFormatter.ofPattern("dd/MM/yyyy"),
        DateTimeFormatter.ofPattern("d/M/yyyy"),
        DateTimeFormatter.ofPattern("dd-MM-yyyy"),
        DateTimeFormatter.ofPattern("d-M-yyyy"),
        DateTimeFormatter.ofPattern("yyyy-MM-dd"),
        DateTimeFormatter.ofPattern("yyyy/MM/dd"),
        DateTimeFormatter.ofPattern("dd.MM.yyyy"),
        DateTimeFormatter.ofPattern("d.M.yyyy")
    );

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private kpiExtend kpiExtendService;

    @Autowired(required = false)
    private KpiBatchLedgerService batchLedgerService;

    @PostConstruct
    public void initTable() {
        // Tables dbo.kpi_k603_internal_audit_summary and dbo.kpi_k603_internal_audit_details are managed via migration V63.
    }

    private static class PeriodInfo {
        final String periodCode;
        final String label;

        PeriodInfo(String periodCode, String label) {
            this.periodCode = periodCode;
            this.label = label;
        }
    }

    private PeriodInfo normalizePeriod(String raw, String fallbackPeriod) {
        String candidate = (raw != null && !raw.trim().isEmpty()) ? raw.trim() : fallbackPeriod;
        if (candidate == null || candidate.trim().isEmpty()) {
            String yr = String.valueOf(Year.now().getValue());
            return new PeriodInfo("ANNUAL_" + yr, yr);
        }

        String clean = candidate.trim();
        Matcher syMatcher = Pattern.compile("(\\d{4})\\s*[-_–]\\s*(\\d{4})").matcher(clean);
        if (syMatcher.find()) {
            String sy = syMatcher.group(1) + "-" + syMatcher.group(2);
            return new PeriodInfo("SCHOOLYEAR_" + sy, sy);
        }

        Matcher yrMatcher = Pattern.compile("(20\\d{2}|19\\d{2})").matcher(clean);
        if (yrMatcher.find()) {
            String yr = yrMatcher.group(1);
            return new PeriodInfo("ANNUAL_" + yr, yr);
        }

        String upper = clean.toUpperCase(Locale.ROOT);
        return new PeriodInfo(upper, clean);
    }

    private String normalizeText(String s) {
        if (s == null) return "";
        String n = Normalizer.normalize(s, Normalizer.Form.NFD);
        return n.replaceAll("\\p{InCombiningDiacriticalMarks}+", "")
                .replace('đ', 'd')
                .replace('Đ', 'D')
                .toLowerCase(Locale.ROOT)
                .trim();
    }

    private String normalizeUnitType(String raw) {
        String norm = normalizeText(raw);
        if (norm.contains("bo mon") || norm.equals("bm")) {
            return "Bộ môn";
        }
        if (norm.contains("vien") || norm.contains("trung tam") || norm.contains("tt")) {
            return "Viện / Trung tâm";
        }
        return "Khoa";
    }

    private Boolean parseEvaluatedStatus(String raw, LocalDate evalDate, String evalResult) {
        String norm = normalizeText(raw);
        if (!norm.isEmpty()) {
            if (norm.contains("chua") || norm.equals("khong") || norm.equals("no")
                    || norm.equals("0") || norm.equals("false") || norm.equals("not_evaluated")) {
                return Boolean.FALSE;
            }
            if (norm.contains("da danh gia") || norm.equals("co") || norm.equals("yes")
                    || norm.equals("x") || norm.equals("1") || norm.equals("true")
                    || norm.equals("evaluated") || norm.contains("hoan thanh")) {
                return Boolean.TRUE;
            }
        }
        // Fallback inference if status cell was left blank but evaluation date or result was provided
        if (evalDate != null || (evalResult != null && !evalResult.trim().isEmpty())) {
            return Boolean.TRUE;
        }
        return Boolean.FALSE;
    }

    private double computeRate(int evaluated, int total) {
        if (total <= 0) return 0.0;
        return BigDecimal.valueOf((evaluated * 100.0) / total)
                .setScale(2, RoundingMode.HALF_UP)
                .doubleValue();
    }

    // -------------------------------------------------------------------------
    // 1. GET /kpi/k603/template
    // -------------------------------------------------------------------------
    @GetMapping("/template")
    public ResponseEntity<byte[]> downloadTemplate(
            @RequestParam(value = "long_form", defaultValue = "false") boolean longForm) {
        try {
            boolean useLongForm = LONG_FORM || longForm;
            String targetFilename = useLongForm ? LONG_TEMPLATE_FILENAME : TEMPLATE_FILENAME;
            String profile = useLongForm ? KpiTemplateProfileHelper.PROFILE_LONG : KpiTemplateProfileHelper.PROFILE_SHORT;
            byte[] data = KpiTemplateProfileHelper.loadCanonicalTemplate(TEMPLATE_FILENAME, profile, targetFilename);

            if (data == null) {
                data = useLongForm ? generateFallbackTemplateBytes() : generateShortFallbackTemplateBytes();
            }

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
            headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + targetFilename + "\"");
            headers.setContentLength(data.length);
            return ResponseEntity.ok().headers(headers).body(data);
        } catch (Exception e) {
            log.error("Error downloading K6.03 template", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    private byte[] generateShortFallbackTemplateBytes() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            XSSFSheet wsSummary = wb.createSheet("Tong hop");
            wsSummary.addMergedRegion(new CellRangeAddress(0, 0, 0, 2));
            wsSummary.createRow(0).createCell(0).setCellValue("HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG");
            wsSummary.addMergedRegion(new CellRangeAddress(1, 1, 0, 2));
            wsSummary.createRow(1).createCell(0).setCellValue("Biểu mẫu nhập liệu KPI K6.03 — TỶ LỆ KHOA / BỘ MÔN ĐƯỢC ĐÁNH GIÁ NỘI BỘ");

            Row sHeader = wsSummary.createRow(3);
            String[] sHeaders = {
                "Năm", "Tổng số Khoa / Bộ môn", "Số đơn vị được đánh giá"
            };
            for (int i = 0; i < sHeaders.length; i++) {
                sHeader.createCell(i).setCellValue(sHeaders[i]);
            }
            wsSummary.createRow(4).createCell(0).setCellValue("2026");

            XSSFSheet wsInfo = wb.createSheet("Huongdan");
            wsInfo.createRow(0).createCell(0).setCellValue("HƯỚNG DẪN SỬ DỤNG BIỂU MẪU NHẬP LIỆU KPI K6.03 — TỶ LỆ KHOA / BỘ MÔN ĐƯỢC ĐÁNH GIÁ NỘI BỘ");
            wsInfo.createRow(1).createCell(0).setCellValue("Nhập Năm, Tổng số Khoa / Bộ môn và Số đơn vị được đánh giá trên sheet Tong hop.");

            wb.write(out);
            return out.toByteArray();
        }
    }

    private byte[] generateFallbackTemplateBytes() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {

            // Sheet 1: Danh sach Khoa - Bo mon
            XSSFSheet wsDetail = wb.createSheet("Danh sach Khoa - Bo mon");
            wsDetail.addMergedRegion(new CellRangeAddress(0, 0, 0, 3));
            wsDetail.createRow(0).createCell(0).setCellValue("HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG");
            wsDetail.addMergedRegion(new CellRangeAddress(1, 1, 0, 3));
            wsDetail.createRow(1).createCell(0).setCellValue("Biểu mẫu nhập liệu KPI K6.03 — TỶ LỆ KHOA / BỘ MÔN ĐƯỢC ĐÁNH GIÁ NỘI BỘ");

            Row hRow = wsDetail.createRow(3);
            String[] headers = {
                "STT", "Năm / Kỳ", "Tên Khoa / Bộ môn", "Trạng thái đánh giá nội bộ"
            };
            for (int i = 0; i < headers.length; i++) {
                hRow.createCell(i).setCellValue(headers[i]);
            }
            for (int i = 1; i <= 30; i++) {
                Row r = wsDetail.createRow(3 + i);
                r.createCell(0).setCellValue(i);
            }

            // Sheet 2: Tong hop
            XSSFSheet wsSummary = wb.createSheet("Tong hop");
            wsSummary.addMergedRegion(new CellRangeAddress(0, 0, 0, 2));
            wsSummary.createRow(0).createCell(0).setCellValue("HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG");
            wsSummary.addMergedRegion(new CellRangeAddress(1, 1, 0, 2));
            wsSummary.createRow(1).createCell(0).setCellValue("Biểu mẫu tổng hợp KPI K6.03 — TỔNG HỢP ĐÁNH GIÁ NỘI BỘ KHOA / BỘ MÔN");
            Row sHeader = wsSummary.createRow(3);
            String[] sHeaders = {
                "Năm", "Tổng số Khoa / Bộ môn", "Số đơn vị được đánh giá"
            };
            for (int i = 0; i < sHeaders.length; i++) {
                sHeader.createCell(i).setCellValue(sHeaders[i]);
            }
            Row sRow5 = wsSummary.createRow(4);
            sRow5.createCell(0).setCellValue("2026");
            sRow5.createCell(1).setCellFormula("COUNTIFS('Danh sach Khoa - Bo mon'!$B$5:$B$34,A5,'Danh sach Khoa - Bo mon'!$C$5:$C$34,\"<>\")");
            sRow5.createCell(2).setCellFormula("COUNTIFS('Danh sach Khoa - Bo mon'!$B$5:$B$34,A5,'Danh sach Khoa - Bo mon'!$D$5:$D$34,\"Đã đánh giá\")");

            // Sheet 3: Huongdan
            XSSFSheet wsInfo = wb.createSheet("Huongdan");
            wsInfo.createRow(0).createCell(0).setCellValue("HƯỚNG DẪN SỬ DỤNG BIỂU MẪU NHẬP LIỆU KPI K6.03 — TỶ LỆ KHOA / BỘ MÔN ĐƯỢC ĐÁNH GIÁ NỘI BỘ");

            wb.write(out);
            return out.toByteArray();
        }
    }

    // -------------------------------------------------------------------------
    // 2. POST /kpi/k603/upload
    // -------------------------------------------------------------------------
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<String> uploadInternalAuditData(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "uploaded_by", required = false) Integer uploadedBy,
            @RequestParam(value = "uploaded_by_name", required = false) String uploadedByName,
            @RequestParam(value = "upload_mode", required = false) String uploadModeParam,
            @RequestParam(value = "target_batch_id", required = false) String targetBatchId,
            @RequestParam(value = "batch_label", required = false) String batchLabel,
            @RequestParam(value = "source_org_id", required = false) String sourceOrgId,
            @RequestParam(value = "source_org_name", required = false) String sourceOrgName,
            @RequestParam(value = "duplicate_strategy", defaultValue = "SKIP") String duplicateStrategy,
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
        PeriodInfo defaultPeriod = normalizePeriod(period, null);

        try {
            byte[] fileBytes = file.getBytes();
            Map<String, List<AuditDetailRow>> detailsByPeriod = new LinkedHashMap<>();
            Map<String, PeriodInfo> periodMeta = new LinkedHashMap<>();
            List<String> validationErrors = new ArrayList<>();
            Map<String, AuditSummaryRow> summaryFromSheet = new LinkedHashMap<>();

            try (InputStream is = new ByteArrayInputStream(fileBytes);
                 Workbook workbook = WorkbookFactory.create(is)) {

                FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();

                Sheet detailSheet = findDetailSheet(workbook);
                Sheet summarySheet = findSummarySheet(workbook, detailSheet);

                if (detailSheet != null) {
                    parseDetailSheet(detailSheet, evaluator, defaultPeriod, batchId, detailsByPeriod, periodMeta, validationErrors);
                }

                if (!validationErrors.isEmpty()) {
                    result.put("status", "ERROR");
                    result.put("message", String.join(" ", validationErrors.subList(0, Math.min(3, validationErrors.size()))));
                    return ResponseEntity.badRequest().body(result.toString());
                }

                if (summarySheet != null) {
                    parseSummarySheet(summarySheet, evaluator, defaultPeriod, originalFilename, batchId, summaryFromSheet, periodMeta);
                }
            }

            // Build final summaries: detail rows take priority for any period present in detailSheet
            Map<String, AuditSummaryRow> finalSummaries = new LinkedHashMap<>();
            int rowIdx = 1;

            for (Map.Entry<String, List<AuditDetailRow>> entry : detailsByPeriod.entrySet()) {
                String pCode = entry.getKey();
                List<AuditDetailRow> rawList = entry.getValue();
                if (rawList.isEmpty()) continue;

                // Deduplicate by non-empty unit_code or normalized unit_name within the same period
                Set<String> seenCodes = new HashSet<>();
                Set<String> seenNames = new HashSet<>();
                List<AuditDetailRow> deduped = new ArrayList<>();
                int evaluatedCount = 0;
                int notEvaluatedCount = 0;

                for (AuditDetailRow dr : rawList) {
                    String codeKey = dr.unitCode != null ? dr.unitCode.trim().toUpperCase(Locale.ROOT) : "";
                    String nameKey = normalizeText(dr.unitName);
                    if (!codeKey.isEmpty()) {
                        if (!seenCodes.add(codeKey)) continue;
                    } else if (!nameKey.isEmpty()) {
                        if (!seenNames.add(nameKey)) continue;
                    }
                    deduped.add(dr);
                    if (dr.isEvaluated) {
                        evaluatedCount++;
                    } else {
                        notEvaluatedCount++;
                    }
                }
                entry.setValue(deduped);

                PeriodInfo pi = periodMeta.getOrDefault(pCode, defaultPeriod);
                AuditSummaryRow sr = new AuditSummaryRow();
                sr.rowOrder = rowIdx++;
                sr.periodCode = pCode;
                sr.reportPeriodLabel = pi.label;
                sr.totalUnits = deduped.size();
                sr.evaluatedUnits = evaluatedCount;
                sr.notEvaluatedUnits = notEvaluatedCount;
                sr.evaluationRate = computeRate(evaluatedCount, deduped.size());
                sr.sourceMode = "EXCEL_UPLOAD";
                sr.validationStatus = "OK";
                AuditSummaryRow sheetNoteRow = summaryFromSheet.get(pCode);
                sr.notes = (sheetNoteRow != null && sheetNoteRow.notes != null && !sheetNoteRow.notes.isEmpty())
                        ? sheetNoteRow.notes
                        : String.format("Tổng hợp từ %d Khoa/Bộ môn (%d đã đánh giá nội bộ, %d chưa đánh giá; tỷ lệ %.2f%%).",
                                sr.totalUnits, sr.evaluatedUnits, sr.notEvaluatedUnits, sr.evaluationRate);
                sr.fileName = originalFilename;
                sr.batchId = batchId;

                finalSummaries.put(pCode, sr);
            }

            // Also include periods entered only in Tong hop sheet (with totalUnits > 0)
            for (Map.Entry<String, AuditSummaryRow> entry : summaryFromSheet.entrySet()) {
                String pCode = entry.getKey();
                AuditSummaryRow candidate = entry.getValue();
                if (!finalSummaries.containsKey(pCode) && candidate.totalUnits > 0) {
                    candidate.rowOrder = rowIdx++;
                    finalSummaries.put(pCode, candidate);
                }
            }

            if (finalSummaries.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", "Không tìm thấy dữ liệu Khoa/Bộ môn hợp lệ trong tệp Excel. Vui lòng nhập danh sách tại Sheet \"Danh sach Khoa - Bo mon\" hoặc số tổng hợp tại Sheet \"Tong hop\".");
                return ResponseEntity.badRequest().body(result.toString());
            }

            Set<String> uploadedPeriods = new LinkedHashSet<>();
            uploadedPeriods.addAll(detailsByPeriod.keySet());
            uploadedPeriods.addAll(finalSummaries.keySet());
            String periodMismatchErr = KpiPeriodValidationHelper.validateSingleCycle(period, uploadedPeriods);
            if (periodMismatchErr != null) {
                result.put("status", "ERROR");
                result.put("message", periodMismatchErr);
                return ResponseEntity.badRequest().body(result.toString());
            }

            if (batchLedgerService != null && finalSummaries.size() == 1) {
                Map.Entry<String, AuditSummaryRow> only = finalSummaries.entrySet().iterator().next();
                return handleMultiBatchUploadK603(
                        only.getKey(), only.getValue(), detailsByPeriod.get(only.getKey()),
                        fileBytes, originalFilename, uploadedBy, uploadedByName,
                        KpiBatchLedgerService.UploadMode.parse(uploadModeParam),
                        targetBatchId, batchLabel, sourceOrgId, sourceOrgName,
                        duplicateStrategy, sharedDenominator, dryRun, confirmWarnings
                );
            }

            // Persist per period (replace existing records for uploaded periods)
            for (AuditSummaryRow sr : finalSummaries.values()) {
                jdbcTemplate.update("DELETE FROM dbo.kpi_k603_internal_audit_summary WHERE period_code = ?", sr.periodCode);
                jdbcTemplate.update(
                    "INSERT INTO dbo.kpi_k603_internal_audit_summary " +
                    "(period_code, report_period_label, row_order, total_units, evaluated_units, not_evaluated_units, " +
                    " evaluation_rate, source_mode, validation_status, notes, file_name, uploaded_by, uploaded_at, updated_at, batch_id) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, SYSDATETIME(), SYSDATETIME(), ?)",
                    sr.periodCode, sr.reportPeriodLabel, sr.rowOrder,
                    sr.totalUnits, sr.evaluatedUnits, sr.notEvaluatedUnits,
                    BigDecimal.valueOf(sr.evaluationRate), sr.sourceMode, sr.validationStatus,
                    sr.notes, sr.fileName, uploadedBy, sr.batchId
                );

                List<AuditDetailRow> pDetails = detailsByPeriod.get(sr.periodCode);
                jdbcTemplate.update("DELETE FROM dbo.kpi_k603_internal_audit_details WHERE period_code = ?", sr.periodCode);
                if (pDetails != null && !pDetails.isEmpty()) {
                    batchInsertDetails(pDetails);
                }

                syncKpiDataPoint(sr.periodCode, sr.reportPeriodLabel, sr.evaluationRate, sr.notes, "EXCEL_UPLOAD");
            }

            // Determine active period to return
            String activePeriodCode = finalSummaries.containsKey(defaultPeriod.periodCode)
                    ? defaultPeriod.periodCode
                    : finalSummaries.keySet().iterator().next();
            AuditSummaryRow activeSummary = finalSummaries.get(activePeriodCode);

            JSONObject responsePayload = buildDataResponse(activePeriodCode);
            responsePayload.put("status", "SUCCESS");
            responsePayload.put("uploaded_periods", finalSummaries.size());
            responsePayload.put("file_name", originalFilename);
            responsePayload.put("calc_note", String.format(
                "[Từ tệp \"%s\"]: Chỉ số K6.03 kỳ %s = %d / %d × 100%% = %.2f%% (%d đã đánh giá, %d chưa đánh giá).",
                originalFilename, activeSummary.reportPeriodLabel,
                activeSummary.evaluatedUnits, activeSummary.totalUnits, activeSummary.evaluationRate,
                activeSummary.evaluatedUnits, activeSummary.notEvaluatedUnits
            ));
            responsePayload.put("message", String.format(
                "Đã tải lên thành công dữ liệu K6.03 cho %d kỳ báo cáo (Kỳ %s: %.2f%% — %d/%d đơn vị được đánh giá nội bộ).",
                finalSummaries.size(), activeSummary.reportPeriodLabel,
                activeSummary.evaluationRate, activeSummary.evaluatedUnits, activeSummary.totalUnits
            ));

            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(responsePayload.toString());

        } catch (Exception e) {
            log.error("Failed to upload K6.03 internal audit Excel", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi xử lý tệp Excel K6.03: " + e.getMessage());
            return ResponseEntity.internalServerError().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 3. POST /kpi/k603/save (Direct manual entry)
    // -------------------------------------------------------------------------
    @PostMapping(value = "/save", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> saveManualInternalAuditData(@RequestBody Map<String, Object> body) {
        JSONObject result = new JSONObject();
        try {
            String rawPeriod = body.get("period") != null ? String.valueOf(body.get("period")) : null;
            PeriodInfo pi = normalizePeriod(rawPeriod, null);

            Integer evaluatedUnits = parseJsonNonNegativeInt(body.get("evaluated_units"));
            Integer totalUnits = parseJsonNonNegativeInt(body.get("total_units"));

            if (totalUnits == null || totalUnits <= 0) {
                result.put("status", "ERROR");
                result.put("message", "Tổng số Khoa / Bộ môn phải là số nguyên lớn hơn 0.");
                return ResponseEntity.badRequest().body(result.toString());
            }
            if (evaluatedUnits == null || evaluatedUnits < 0) {
                result.put("status", "ERROR");
                result.put("message", "Số Khoa / Bộ môn được đánh giá nội bộ phải là số nguyên ≥ 0.");
                return ResponseEntity.badRequest().body(result.toString());
            }
            if (evaluatedUnits > totalUnits) {
                result.put("status", "ERROR");
                result.put("message", "Số đơn vị được đánh giá không được lớn hơn Tổng số Khoa / Bộ môn.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            int notEvaluatedUnits = totalUnits - evaluatedUnits;
            double rate = computeRate(evaluatedUnits, totalUnits);

            String notes = body.get("notes") != null ? String.valueOf(body.get("notes")).trim() : "";
            if (notes.isEmpty()) {
                notes = String.format("Nhập trực tiếp: %d/%d Khoa/Bộ môn được đánh giá nội bộ (%.2f%%).",
                        evaluatedUnits, totalUnits, rate);
            }
            Integer uploadedBy = parseJsonNonNegativeInt(body.get("uploaded_by"));
            String batchId = UUID.randomUUID().toString();

            jdbcTemplate.update("DELETE FROM dbo.kpi_k603_internal_audit_summary WHERE period_code = ?", pi.periodCode);
            jdbcTemplate.update("DELETE FROM dbo.kpi_k603_internal_audit_details WHERE period_code = ?", pi.periodCode);

            jdbcTemplate.update(
                "INSERT INTO dbo.kpi_k603_internal_audit_summary " +
                "(period_code, report_period_label, row_order, total_units, evaluated_units, not_evaluated_units, " +
                " evaluation_rate, source_mode, validation_status, notes, file_name, uploaded_by, uploaded_at, updated_at, batch_id) " +
                "VALUES (?, ?, 1, ?, ?, ?, ?, N'MANUAL_DIRECT', N'OK', ?, NULL, ?, SYSDATETIME(), SYSDATETIME(), ?)",
                pi.periodCode, pi.label, totalUnits, evaluatedUnits, notEvaluatedUnits,
                BigDecimal.valueOf(rate), notes, uploadedBy, batchId
            );

            syncKpiDataPoint(pi.periodCode, pi.label, rate, notes, "MANUAL_DIRECT");

            JSONObject responsePayload = buildDataResponse(pi.periodCode);
            responsePayload.put("status", "SUCCESS");
            responsePayload.put("calc_note", String.format(
                "[Nhập trực tiếp]: Chỉ số K6.03 kỳ %s = %d / %d × 100%% = %.2f%%.",
                pi.label, evaluatedUnits, totalUnits, rate
            ));
            responsePayload.put("message", String.format(
                "Đã lưu thành công dữ liệu K6.03 kỳ %s (%.2f%% — %d/%d Khoa/Bộ môn được đánh giá nội bộ).",
                pi.label, rate, evaluatedUnits, totalUnits
            ));

            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(responsePayload.toString());

        } catch (Exception e) {
            log.error("Failed to save manual K6.03 data", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi lưu dữ liệu K6.03: " + e.getMessage());
            return ResponseEntity.internalServerError().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 4. GET /kpi/k603/data
    // -------------------------------------------------------------------------
    @GetMapping("/data")
    public ResponseEntity<String> getInternalAuditData(
            @RequestParam(value = "period", required = false) String period) {
        try {
            PeriodInfo reqPeriod = (period != null && !period.trim().isEmpty())
                    ? normalizePeriod(period, null)
                    : null;
            JSONObject payload = buildDataResponse(reqPeriod != null ? reqPeriod.periodCode : null);
            payload.put("status", "SUCCESS");
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload.toString());
        } catch (Exception e) {
            log.error("Error fetching K6.03 data", e);
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", "Lỗi truy vấn dữ liệu K6.03: " + e.getMessage());
            return ResponseEntity.internalServerError().body(err.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 5. DELETE /kpi/k603/data
    // -------------------------------------------------------------------------
    @DeleteMapping("/data")
    public ResponseEntity<String> deleteInternalAuditData(
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {
        JSONObject result = new JSONObject();
        try {
            if (period == null || period.trim().isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", "Thiếu tham số period cần xóa.");
                return ResponseEntity.badRequest().body(result.toString());
            }
            PeriodInfo pi = normalizePeriod(period, null);
            if (batchLedgerService != null) {
                if (batchLedgerService.isPeriodApproved("K6.03", pi.periodCode)) {
                    return KpiBatchLedgerService.buildPeriodApprovedResponse("K6.03", pi.periodCode);
                }
                ensureLegacySeededK603(pi.periodCode);
                batchLedgerService.deleteAllBatches(
                        "K6.03", pi.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                        KpiShortFormController.ShortShape.RATIO, actorId, actorName,
                        "Xóa toàn bộ các đợt dữ liệu K6.03 trong kỳ"
                );
                jdbcTemplate.update("DELETE FROM dbo.kpi_k603_internal_audit_summary WHERE period_code = ? OR report_period_label = ?", pi.periodCode, pi.label);
                JSONObject payload = buildDataResponse(pi.periodCode);
                payload.put("status", "SUCCESS");
                payload.put("message", "Đã xóa toàn bộ các đợt dữ liệu K6.03 (có thể khôi phục từ Lịch sử).");
                return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(payload.toString());
            }
            int deletedSummary = jdbcTemplate.update(
                "DELETE FROM dbo.kpi_k603_internal_audit_summary WHERE period_code = ? OR report_period_label = ?",
                pi.periodCode, pi.label
            );
            int deletedDetails = jdbcTemplate.update(
                "DELETE FROM dbo.kpi_k603_internal_audit_details WHERE period_code = ? OR report_period_label = ?",
                pi.periodCode, pi.label
            );

            JSONObject payload = buildDataResponse(pi.periodCode);
            payload.put("status", "SUCCESS");
            payload.put("deleted_summary", deletedSummary);
            payload.put("deleted_details", deletedDetails);
            payload.put("message", String.format("Đã xóa dữ liệu K6.03 của kỳ %s.", pi.label));
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload.toString());
        } catch (Exception e) {
            log.error("Error deleting K6.03 data", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi xóa dữ liệu K6.03: " + e.getMessage());
            return ResponseEntity.internalServerError().body(result.toString());
        }
    }

    @DeleteMapping(value = "/batches/{batchId}", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteSingleBatchK603(
            @PathVariable("batchId") String batchId,
            @RequestParam("period") String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        PeriodInfo pi = normalizePeriod(period, null);
        if (batchLedgerService.isPeriodApproved("K6.03", pi.periodCode)) return KpiBatchLedgerService.buildPeriodApprovedResponse("K6.03", pi.periodCode);
        ensureLegacySeededK603(pi.periodCode);
        KpiBatchLedgerService.MutationOutcome outcome = batchLedgerService.deleteBatch("K6.03", pi.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, KpiShortFormController.ShortShape.RATIO, batchId, actorId, actorName, null);
        if (outcome.error != null) return ResponseEntity.status(404).body(new JSONObject().put("status", "ERROR").put("message", outcome.error).toString());
        recomputeSummaryFromActiveBatchesK603(pi, outcome.activeBatches, outcome.aggregate, actorId);
        JSONObject dataRes = buildDataResponse(pi.periodCode);
        dataRes.put("status", "SUCCESS").put("operation_id", outcome.operationId)
                .put("message", outcome.activeBatches.isEmpty() ? "Đã xóa đợt cuối cùng của kỳ " + pi.label + "." : "Đã xóa đợt dữ liệu và tính lại tỷ lệ K6.03.");
        return ResponseEntity.ok(dataRes.toString());
    }

    @PatchMapping(value = "/batches/{batchId}", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> renameBatchK603(@PathVariable("batchId") String batchId, @RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        PeriodInfo pi = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        boolean ok = batchLedgerService.updateBatchMetadata("K6.03", pi.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, batchId,
                body != null && body.get("batch_label") != null ? String.valueOf(body.get("batch_label")) : null,
                body != null && body.get("notes") != null ? String.valueOf(body.get("notes")) : null);
        if (!ok) return ResponseEntity.status(404).body(new JSONObject().put("status", "ERROR").put("message", "Không tìm thấy đợt dữ liệu.").toString());
        JSONObject dataRes = buildDataResponse(pi.periodCode);
        dataRes.put("status", "SUCCESS");
        return ResponseEntity.ok(dataRes.toString());
    }

    @PostMapping(value = "/batches/restore", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> restoreBatchK603(@RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        PeriodInfo pi = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        if (batchLedgerService.isPeriodApproved("K6.03", pi.periodCode)) return KpiBatchLedgerService.buildPeriodApprovedResponse("K6.03", pi.periodCode);
        String opId = body != null && body.get("operation_id") != null ? String.valueOf(body.get("operation_id")) : null;
        String batchId = body != null && body.get("batch_id") != null ? String.valueOf(body.get("batch_id")) : null;
        Integer actorId = body != null && body.get("actor_id") instanceof Number ? ((Number) body.get("actor_id")).intValue() : null;
        String actorName = body != null && body.get("actor_name") != null ? String.valueOf(body.get("actor_name")) : null;
        KpiBatchLedgerService.MutationOutcome outcome = batchLedgerService.restoreBatchOrOperation("K6.03", pi.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, KpiShortFormController.ShortShape.RATIO, opId, batchId, actorId, actorName);
        if (outcome.error != null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", outcome.error).toString());
        recomputeSummaryFromActiveBatchesK603(pi, outcome.activeBatches, outcome.aggregate, actorId);
        JSONObject dataRes = buildDataResponse(pi.periodCode);
        dataRes.put("status", "SUCCESS").put("operation_id", outcome.operationId).put("message", "Đã khôi phục thành công dữ liệu K6.03 từ lịch sử.");
        return ResponseEntity.ok(dataRes.toString());
    }

    private String unitNaturalKey(String unitCode, String unitName) {
        String c = unitCode != null ? unitCode.trim().toUpperCase(Locale.ROOT) : "";
        if (!c.isEmpty()) return "CODE:" + c;
        String n = normalizeText(unitName);
        return n.isEmpty() ? "" : ("NAME:" + n);
    }

    private Map<String, Set<String>> loadExistingUnitKeysByBatch(String pCode, List<KpiBatchLedgerService.BatchRecord> activeBatches) {
        Map<String, Set<String>> map = new LinkedHashMap<>();
        List<String> ids = KpiBatchLedgerService.extractActiveBatchIds(activeBatches);
        if (ids.isEmpty()) return map;
        Object[] args = new Object[ids.size() + 1];
        args[0] = pCode;
        for (int i = 0; i < ids.size(); i++) args[i + 1] = ids.get(i);
        try {
            for (Map<String, Object> r : jdbcTemplate.queryForList(
                    "SELECT batch_id, unit_code, unit_name FROM dbo.kpi_k603_internal_audit_details WHERE period_code = ? AND batch_id IN ("
                            + KpiBatchLedgerService.buildInPlaceholders(ids.size()) + ")", args)) {
                String bId = Objects.toString(r.get("batch_id"), "");
                String k = unitNaturalKey(Objects.toString(r.get("unit_code"), ""), Objects.toString(r.get("unit_name"), ""));
                if (!bId.isEmpty() && !k.isEmpty()) map.computeIfAbsent(bId, x -> new HashSet<>()).add(k);
            }
        } catch (Exception e) {
            log.debug("loadExistingUnitKeysByBatch notice: {}", e.getMessage());
        }
        return map;
    }

    private void ensureLegacySeededK603(String periodCode) {
        if (batchLedgerService == null) return;
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT TOP 1 period_code, report_period_label, total_units, evaluated_units, evaluation_rate, source_mode, file_name, notes, uploaded_by, batch_id "
                            + "FROM dbo.kpi_k603_internal_audit_summary WHERE period_code = ? ORDER BY id DESC", periodCode);
            if (rows.isEmpty()) return;
            Map<String, Object> r = rows.get(0);
            int total = r.get("total_units") instanceof Number ? ((Number) r.get("total_units")).intValue() : 0;
            int eval = r.get("evaluated_units") instanceof Number ? ((Number) r.get("evaluated_units")).intValue() : 0;
            double rate = r.get("evaluation_rate") instanceof Number ? ((Number) r.get("evaluation_rate")).doubleValue() : 0.0;
            batchLedgerService.ensureLegacyRosterSeeded(
                    "K6.03", periodCode, Objects.toString(r.get("report_period_label"), periodCode),
                    KpiSourcePrecedenceService.PROFILE_DEPT_LONG, Objects.toString(r.get("batch_id"), ""),
                    KpiShortFormController.ShortShape.RATIO, (double) eval, (double) total, rate, Math.max(total, 1),
                    Objects.toString(r.get("source_mode"), "EXCEL_UPLOAD"), Objects.toString(r.get("file_name"), null),
                    Objects.toString(r.get("notes"), null), r.get("uploaded_by") instanceof Number ? ((Number) r.get("uploaded_by")).intValue() : null
            );
        } catch (Exception e) {
            log.debug("ensureLegacySeededK603 notice: {}", e.getMessage());
        }
    }

    private ResponseEntity<String> handleMultiBatchUploadK603(
            String pCode, AuditSummaryRow sr, List<AuditDetailRow> pDetails, byte[] fileBytes, String originalFilename,
            Integer uploadedBy, String uploadedByName, KpiBatchLedgerService.UploadMode requestedMode, String targetBatchId,
            String batchLabel, String sourceOrgId, String sourceOrgName, String duplicateStrategy, boolean sharedDenominator, boolean dryRun, boolean confirmWarnings) {
        PeriodInfo pi = new PeriodInfo(pCode, sr.reportPeriodLabel);
        if (!dryRun && batchLedgerService.isPeriodApproved("K6.03", pCode)) return KpiBatchLedgerService.buildPeriodApprovedResponse("K6.03", pCode);
        ensureLegacySeededK603(pCode);
        List<KpiBatchLedgerService.BatchRecord> activeBatches = batchLedgerService.listBatches("K6.03", pCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, false);
        boolean skipDuplicates = !"KEEP_NEW".equalsIgnoreCase(duplicateStrategy);
        KpiBatchLedgerService.RosterOverlapResult overlap = null;
        List<AuditDetailRow> effectiveDetails = pDetails != null ? new ArrayList<>(pDetails) : Collections.emptyList();

        if (!effectiveDetails.isEmpty() && !activeBatches.isEmpty() && requestedMode != KpiBatchLedgerService.UploadMode.REPLACE_ALL) {
            Map<String, String> incomingKeys = new LinkedHashMap<>();
            for (AuditDetailRow d : effectiveDetails) {
                String k = unitNaturalKey(d.unitCode, d.unitName);
                if (!k.isEmpty()) incomingKeys.put(k, d.unitName);
            }
            String excludeId = requestedMode == KpiBatchLedgerService.UploadMode.REPLACE_BATCH ? targetBatchId : null;
            overlap = KpiBatchLedgerService.detectRosterOverlap(incomingKeys, loadExistingUnitKeysByBatch(pCode, activeBatches), activeBatches, excludeId);
        }

        int effTotal = sr.totalUnits, effEval = sr.evaluatedUnits;
        if (overlap != null && overlap.duplicateCount > 0 && skipDuplicates && (requestedMode == null || requestedMode == KpiBatchLedgerService.UploadMode.APPEND)) {
            List<AuditDetailRow> filtered = new ArrayList<>();
            int ev = 0;
            for (AuditDetailRow d : effectiveDetails) {
                if (!overlap.duplicateKeys.contains(unitNaturalKey(d.unitCode, d.unitName))) {
                    filtered.add(d);
                    if (d.isEvaluated) ev++;
                }
            }
            effectiveDetails = filtered;
            effTotal = filtered.size(); effEval = ev;
        }
        double effRate = computeRate(effEval, Math.max(effTotal, 1));

        KpiBatchLedgerService.IncomingBatch incoming = new KpiBatchLedgerService.IncomingBatch();
        incoming.kpiCode = "K6.03"; incoming.periodCode = pCode; incoming.reportPeriodLabel = sr.reportPeriodLabel;
        incoming.inputProfile = KpiSourcePrecedenceService.PROFILE_DEPT_LONG; incoming.shortShape = KpiShortFormController.ShortShape.RATIO;
        incoming.numerator = (double) effEval; incoming.denominator = (double) Math.max(effTotal, 1);
        incoming.sharedDenominator = sharedDenominator; incoming.computedValue = effRate;
        incoming.rowCount = Math.max(effectiveDetails.size(), 1);
        incoming.sourceMode = "EXCEL_UPLOAD"; incoming.batchLabel = batchLabel; incoming.sourceOrgId = sourceOrgId;
        incoming.sourceOrgName = sourceOrgName; incoming.fileName = originalFilename;
        incoming.fileSha256 = KpiBatchLedgerService.computeSha256(fileBytes); incoming.notes = sr.notes;
        incoming.uploadedBy = uploadedBy; incoming.uploadedByName = uploadedByName;

        KpiBatchLedgerService.PreviewReport preview = batchLedgerService.evaluatePreview(incoming, requestedMode, targetBatchId, activeBatches);
        if (overlap != null && overlap.duplicateCount > 0 && (requestedMode == null || requestedMode == KpiBatchLedgerService.UploadMode.APPEND)) {
            KpiBatchLedgerService.attachRosterOverlapWarning(preview, overlap, "Khoa/Bộ môn");
        }
        if (dryRun) return KpiBatchLedgerService.buildPreviewResponse("K6.03", pCode, sr.reportPeriodLabel, "%", batchLedgerService.isPeriodApproved("K6.03", pCode), preview);
        if (preview.requiresModeSelection) return KpiBatchLedgerService.buildModeRequiredResponse(pCode, activeBatches.size(), preview);
        if (preview.hasHardErrors()) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", preview.hardErrors.get(0).message).put("preview", KpiBatchLedgerService.previewToJson(preview)).toString());
        if (preview.hasWarnings() && !confirmWarnings) return KpiBatchLedgerService.buildWarningsConflictResponse(pCode, preview);

        List<String> ackCodes = new ArrayList<>();
        for (KpiBatchLedgerService.GuardrailIssue w : preview.warnings) ackCodes.add(w.code);
        KpiBatchLedgerService.CommitOutcome committed = batchLedgerService.commitBatch(incoming, preview.effectiveMode, targetBatchId, ackCodes);
        String committedBatchId = committed.createdBatch.batchId;

        if (!effectiveDetails.isEmpty()) {
            for (AuditDetailRow d : effectiveDetails) d.batchId = committedBatchId;
            batchInsertDetails(effectiveDetails);
        }

        recomputeSummaryFromActiveBatchesK603(pi, committed.activeBatches, committed.aggregate, uploadedBy);
        JSONObject responsePayload = buildDataResponse(pCode);
        responsePayload.put("status", "SUCCESS").put("operation_id", committed.operationId).put("upload_mode", committed.uploadMode.name())
                .put("active_batch_count", committed.activeBatches.size()).put("file_name", originalFilename)
                .put("message", committed.activeBatches.size() > 1
                        ? String.format("Đã cập nhật Đợt #%d cho K6.03 (tổng hợp %d đợt = %.2f%%).", committed.createdBatch.batchNo, committed.activeBatches.size(), committed.aggregate.computedValue)
                        : String.format("Đã tải lên thành công dữ liệu K6.03 (%.2f%%).", effRate));
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(responsePayload.toString());
    }

    private void recomputeSummaryFromActiveBatchesK603(PeriodInfo pi, List<KpiBatchLedgerService.BatchRecord> activeBatches, KpiBatchLedgerService.AggregateSnapshot agg, Integer actorId) {
        jdbcTemplate.update("DELETE FROM dbo.kpi_k603_internal_audit_summary WHERE period_code = ?", pi.periodCode);
        if (activeBatches == null || activeBatches.isEmpty() || agg == null || agg.computedValue == null) return;
        int eval = agg.numerator != null ? (int) Math.round(agg.numerator) : 0;
        int total = agg.denominator != null ? (int) Math.round(agg.denominator) : 0;
        int notEval = Math.max(0, total - eval);
        double rate = agg.computedValue;
        KpiBatchLedgerService.BatchRecord latest = activeBatches.get(activeBatches.size() - 1);
        String fileSummary = activeBatches.size() == 1 ? (latest.fileName != null ? latest.fileName : "Excel") : (activeBatches.size() + " đợt dữ liệu");
        String note = activeBatches.size() > 1
                ? String.format("Tổng hợp từ %d đợt (%d/%d Khoa/Bộ môn đánh giá nội bộ = %.2f%%).", activeBatches.size(), eval, total, rate)
                : (latest.notes != null ? latest.notes : "");
        jdbcTemplate.update(
                "INSERT INTO dbo.kpi_k603_internal_audit_summary " +
                "(period_code, report_period_label, row_order, total_units, evaluated_units, not_evaluated_units, " +
                " evaluation_rate, source_mode, validation_status, notes, file_name, uploaded_by, uploaded_at, updated_at, batch_id) " +
                "VALUES (?, ?, 1, ?, ?, ?, ?, ?, N'OK', ?, ?, ?, SYSDATETIME(), SYSDATETIME(), ?)",
                pi.periodCode, pi.label, total, eval, notEval, BigDecimal.valueOf(rate),
                latest.sourceMode != null ? latest.sourceMode : "EXCEL_UPLOAD", note, fileSummary, actorId, latest.batchId
        );
        syncKpiDataPoint(pi.periodCode, pi.label, rate, note, "EXCEL_UPLOAD");
    }

    // -------------------------------------------------------------------------
    // Response Builder
    // -------------------------------------------------------------------------
    private JSONObject buildDataResponse(String requestedPeriodCode) {
        JSONObject payload = new JSONObject();

        List<Map<String, Object>> summaryRows = jdbcTemplate.queryForList(
            "SELECT id, period_code, report_period_label, row_order, total_units, evaluated_units, " +
            "       not_evaluated_units, evaluation_rate, source_mode, validation_status, notes, " +
            "       file_name, uploaded_by, uploaded_at, updated_at, batch_id " +
            "FROM dbo.kpi_k603_internal_audit_summary " +
            "ORDER BY report_period_label DESC, period_code DESC, id DESC"
        );

        JSONArray rowsArr = new JSONArray();
        Map<String, Object> activeRowMap = null;

        for (Map<String, Object> r : summaryRows) {
            JSONObject obj = new JSONObject();
            String pCode = String.valueOf(r.get("period_code"));
            obj.put("id", r.get("id"));
            obj.put("period_code", pCode);
            obj.put("report_period_label", r.get("report_period_label"));
            obj.put("row_order", r.get("row_order"));
            obj.put("total_units", r.get("total_units"));
            obj.put("evaluated_units", r.get("evaluated_units"));
            obj.put("not_evaluated_units", r.get("not_evaluated_units"));
            obj.put("evaluation_rate", r.get("evaluation_rate"));
            obj.put("source_mode", r.get("source_mode"));
            obj.put("validation_status", r.get("validation_status"));
            obj.put("notes", r.get("notes") != null ? r.get("notes") : "");
            obj.put("file_name", r.get("file_name") != null ? r.get("file_name") : JSONObject.NULL);
            obj.put("uploaded_at", r.get("uploaded_at") != null ? String.valueOf(r.get("uploaded_at")) : JSONObject.NULL);
            obj.put("updated_at", r.get("updated_at") != null ? String.valueOf(r.get("updated_at")) : JSONObject.NULL);
            rowsArr.put(obj);

            if (activeRowMap == null && requestedPeriodCode != null && pCode.equalsIgnoreCase(requestedPeriodCode)) {
                activeRowMap = r;
            }
        }

        if (activeRowMap == null && requestedPeriodCode == null && !summaryRows.isEmpty()) {
            activeRowMap = summaryRows.get(0);
        }

        String activePeriodCode = activeRowMap != null
                ? String.valueOf(activeRowMap.get("period_code"))
                : (requestedPeriodCode != null ? requestedPeriodCode : normalizePeriod(null, null).periodCode);

        List<KpiBatchLedgerService.BatchRecord> activeLedgerBatches = Collections.emptyList();
        if (batchLedgerService != null) {
            if (activeRowMap != null) ensureLegacySeededK603(activePeriodCode);
            activeLedgerBatches = batchLedgerService.appendBatchFieldsToDataResponse(payload, "K6.03", activePeriodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG);
        }

        JSONArray detailsArr = new JSONArray();
        if (activeRowMap != null) {
            List<String> activeIds = KpiBatchLedgerService.extractActiveBatchIds(activeLedgerBatches);
            List<Map<String, Object>> detailRows;
            if (batchLedgerService != null && !activeIds.isEmpty()) {
                Object[] args = new Object[activeIds.size() + 1];
                args[0] = activePeriodCode;
                for (int i = 0; i < activeIds.size(); i++) args[i + 1] = activeIds.get(i);
                detailRows = jdbcTemplate.queryForList(
                    "SELECT id, period_code, report_period_label, row_order, unit_code, unit_name, unit_type, " +
                    "       is_evaluated, evaluation_status, evaluation_date, audit_decision_no, evaluation_result, " +
                    "       lead_auditor, notes " +
                    "FROM dbo.kpi_k603_internal_audit_details " +
                    "WHERE period_code = ? AND batch_id IN (" + KpiBatchLedgerService.buildInPlaceholders(activeIds.size()) + ") " +
                    "ORDER BY row_order ASC, id ASC",
                    args
                );
            } else {
                detailRows = jdbcTemplate.queryForList(
                    "SELECT id, period_code, report_period_label, row_order, unit_code, unit_name, unit_type, " +
                    "       is_evaluated, evaluation_status, evaluation_date, audit_decision_no, evaluation_result, " +
                    "       lead_auditor, notes " +
                    "FROM dbo.kpi_k603_internal_audit_details " +
                    "WHERE period_code = ? " +
                    "ORDER BY row_order ASC, id ASC",
                    activePeriodCode
                );
            }

            for (Map<String, Object> d : detailRows) {
                JSONObject dobj = new JSONObject();
                dobj.put("id", d.get("id"));
                dobj.put("period_code", d.get("period_code"));
                dobj.put("report_period_label", d.get("report_period_label"));
                dobj.put("row_order", d.get("row_order"));
                dobj.put("unit_code", d.get("unit_code") != null ? d.get("unit_code") : "");
                dobj.put("unit_name", d.get("unit_name") != null ? d.get("unit_name") : "");
                dobj.put("unit_type", d.get("unit_type") != null ? d.get("unit_type") : "Khoa");
                Object isEvalObj = d.get("is_evaluated");
                boolean isEval = (isEvalObj instanceof Boolean)
                        ? (Boolean) isEvalObj
                        : (isEvalObj instanceof Number && ((Number) isEvalObj).intValue() != 0);
                dobj.put("is_evaluated", isEval);
                dobj.put("evaluation_status", d.get("evaluation_status") != null ? d.get("evaluation_status") : (isEval ? "EVALUATED" : "NOT_EVALUATED"));
                dobj.put("evaluation_date", formatSqlDate(d.get("evaluation_date")));
                dobj.put("audit_decision_no", d.get("audit_decision_no") != null ? d.get("audit_decision_no") : "");
                dobj.put("evaluation_result", d.get("evaluation_result") != null ? d.get("evaluation_result") : "");
                dobj.put("lead_auditor", d.get("lead_auditor") != null ? d.get("lead_auditor") : "");
                dobj.put("notes", d.get("notes") != null ? d.get("notes") : "");
                detailsArr.put(dobj);
            }
        }

        payload.put("has_data", activeRowMap != null);
        payload.put("active_period", activePeriodCode);
        payload.put("active_report_label", activeRowMap != null
                ? activeRowMap.get("report_period_label")
                : normalizePeriod(activePeriodCode, null).label);
        payload.put("active_value", activeRowMap != null ? activeRowMap.get("evaluation_rate") : JSONObject.NULL);

        if (activeRowMap != null) {
            JSONObject activeObj = new JSONObject();
            activeObj.put("id", activeRowMap.get("id"));
            activeObj.put("period_code", activeRowMap.get("period_code"));
            activeObj.put("report_period_label", activeRowMap.get("report_period_label"));
            activeObj.put("total_units", activeRowMap.get("total_units"));
            activeObj.put("evaluated_units", activeRowMap.get("evaluated_units"));
            activeObj.put("not_evaluated_units", activeRowMap.get("not_evaluated_units"));
            activeObj.put("evaluation_rate", activeRowMap.get("evaluation_rate"));
            activeObj.put("source_mode", activeRowMap.get("source_mode"));
            activeObj.put("notes", activeRowMap.get("notes") != null ? activeRowMap.get("notes") : "");
            activeObj.put("file_name", activeRowMap.get("file_name") != null ? activeRowMap.get("file_name") : JSONObject.NULL);
            activeObj.put("updated_at", activeRowMap.get("updated_at") != null ? String.valueOf(activeRowMap.get("updated_at")) : JSONObject.NULL);
            payload.put("active_row", activeObj);
        } else {
            payload.put("active_row", JSONObject.NULL);
        }

        payload.put("rows", rowsArr);
        payload.put("details", detailsArr);
        return payload;
    }

    private String formatSqlDate(Object val) {
        if (val == null) return "";
        if (val instanceof java.sql.Date sqlDate) {
            return sqlDate.toLocalDate().format(DISPLAY_DATE_FMT);
        }
        if (val instanceof LocalDate ld) {
            return ld.format(DISPLAY_DATE_FMT);
        }
        String s = String.valueOf(val).trim();
        if (s.length() >= 10) {
            try {
                return LocalDate.parse(s.substring(0, 10)).format(DISPLAY_DATE_FMT);
            } catch (Exception ignore) {}
        }
        return s;
    }

    // -------------------------------------------------------------------------
    // Sheet Detection & Parsing
    // -------------------------------------------------------------------------
    private Sheet findDetailSheet(Workbook workbook) {
        for (int i = 0; i < workbook.getNumberOfSheets(); i++) {
            Sheet s = workbook.getSheetAt(i);
            String name = normalizeText(s.getSheetName());
            if (name.contains("huong dan") || name.contains("huongdan") || name.contains("guide") || name.contains("tong hop") || name.contains("summary")) {
                continue;
            }
            if (name.contains("danh sach") || name.contains("khoa") || name.contains("bo mon") || name.contains("don vi")) {
                return s;
            }
        }
        for (int i = 0; i < workbook.getNumberOfSheets(); i++) {
            Sheet s = workbook.getSheetAt(i);
            String name = normalizeText(s.getSheetName());
            if (!name.contains("huong dan") && !name.contains("huongdan") && !name.contains("guide") && !name.contains("tong hop") && !name.contains("summary")) {
                return s;
            }
        }
        return null;
    }

    private Sheet findSummarySheet(Workbook workbook, Sheet detailSheet) {
        for (int i = 0; i < workbook.getNumberOfSheets(); i++) {
            Sheet s = workbook.getSheetAt(i);
            if (s == detailSheet) continue;
            String name = normalizeText(s.getSheetName());
            if (name.contains("tong hop") || name.contains("summary")) {
                return s;
            }
        }
        return null;
    }

    private void parseDetailSheet(
            Sheet sheet,
            FormulaEvaluator evaluator,
            PeriodInfo defaultPeriod,
            String batchId,
            Map<String, List<AuditDetailRow>> detailsByPeriod,
            Map<String, PeriodInfo> periodMeta,
            List<String> validationErrors) {

        int headerRowIdx = -1;
        int colPeriod = 1, colName = 2, colStatus = 3;
        int colCode = -1, colType = -1, colDate = -1, colDecision = -1, colResult = -1, colAuditor = -1, colNotes = -1;

        int maxScan = Math.min(12, sheet.getLastRowNum());
        for (int r = 0; r <= maxScan; r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            int rPeriod = 1, rCode = -1, rName = -1, rType = -1, rStatus = -1;
            int rDate = -1, rDecision = -1, rResult = -1, rAuditor = -1, rNotes = -1;
            boolean hasUnitName = false;
            boolean hasStatus = false;
            for (int c = 0; c < row.getLastCellNum(); c++) {
                String txt = normalizeText(getCellString(row.getCell(c), evaluator));
                if (txt.contains("ten khoa") || txt.contains("khoa / bo mon") || txt.contains("ten don vi")) {
                    hasUnitName = true;
                    rName = c;
                } else if (txt.contains("trang thai") || txt.contains("da danh gia")) {
                    hasStatus = true;
                    rStatus = c;
                } else if (txt.contains("nam") || txt.contains("ky")) {
                    rPeriod = c;
                } else if (txt.contains("ma don vi") || txt.contains("ma khoa")) {
                    rCode = c;
                } else if (txt.contains("loai don vi")) {
                    rType = c;
                } else if (txt.contains("ngay danh gia")) {
                    rDate = c;
                } else if (txt.contains("so qd") || txt.contains("bien ban") || txt.contains("quyet dinh")) {
                    rDecision = c;
                } else if (txt.contains("ket qua")) {
                    rResult = c;
                } else if (txt.contains("truong doan") || txt.contains("don vi danh gia") || txt.contains("don vi / truong doan")) {
                    rAuditor = c;
                } else if (txt.contains("ghi chu")) {
                    rNotes = c;
                }
            }
            if (hasUnitName && hasStatus) {
                headerRowIdx = r;
                colPeriod = rPeriod;
                colCode = rCode;
                colName = rName;
                colType = rType;
                colStatus = rStatus;
                colDate = rDate;
                colDecision = rDecision;
                colResult = rResult;
                colAuditor = rAuditor;
                colNotes = rNotes;
                break;
            }
        }

        if (headerRowIdx < 0) {
            headerRowIdx = 3; // Default Row 4 (0-based 3)
        }

        int orderCounter = 1;
        for (int r = headerRowIdx + 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;

            String unitName = getCellString(row.getCell(colName), evaluator);
            String unitCode = colCode >= 0 ? getCellString(row.getCell(colCode), evaluator) : "";
            String statusStr = getCellString(row.getCell(colStatus), evaluator);

            // Skip blank template rows
            if (unitName.isEmpty() && unitCode.isEmpty() && statusStr.isEmpty()) {
                continue;
            }

            if (unitName.isEmpty()) {
                validationErrors.add("Dòng " + (r + 1) + ": Thiếu Tên Khoa / Bộ môn.");
                continue;
            }

            String periodRaw = getCellString(row.getCell(colPeriod), evaluator);
            PeriodInfo pi = normalizePeriod(periodRaw, defaultPeriod.periodCode);
            periodMeta.putIfAbsent(pi.periodCode, pi);

            LocalDate evalDate = colDate >= 0 ? parseLocalDate(row.getCell(colDate), evaluator) : null;
            String evalResult = colResult >= 0 ? getCellString(row.getCell(colResult), evaluator) : "";
            boolean isEvaluated = Boolean.TRUE.equals(parseEvaluatedStatus(statusStr, evalDate, evalResult));

            AuditDetailRow dr = new AuditDetailRow();
            dr.rowOrder = orderCounter++;
            dr.periodCode = pi.periodCode;
            dr.reportPeriodLabel = pi.label;
            dr.unitCode = unitCode;
            dr.unitName = unitName;
            dr.unitType = colType >= 0 ? normalizeUnitType(getCellString(row.getCell(colType), evaluator)) : "Khoa";
            dr.isEvaluated = isEvaluated;
            dr.evaluationStatus = isEvaluated ? "EVALUATED" : "NOT_EVALUATED";
            dr.evaluationDate = evalDate;
            dr.auditDecisionNo = colDecision >= 0 ? getCellString(row.getCell(colDecision), evaluator) : "";
            dr.evaluationResult = evalResult;
            dr.leadAuditor = colAuditor >= 0 ? getCellString(row.getCell(colAuditor), evaluator) : "";
            dr.notes = colNotes >= 0 ? getCellString(row.getCell(colNotes), evaluator) : "";
            dr.batchId = batchId;

            detailsByPeriod.computeIfAbsent(pi.periodCode, k -> new ArrayList<>()).add(dr);
        }
    }

    private void parseSummarySheet(
            Sheet sheet,
            FormulaEvaluator evaluator,
            PeriodInfo defaultPeriod,
            String fileName,
            String batchId,
            Map<String, AuditSummaryRow> outMap,
            Map<String, PeriodInfo> periodMeta) {

        int headerRowIdx = 3;
        int colPeriod = 0, colTotal = 1, colEval = 2, colNotEval = -1, colNotes = -1;

        int maxScan = Math.min(10, sheet.getLastRowNum());
        for (int r = 0; r <= maxScan; r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            int rPeriod = colPeriod, rTotal = colTotal, rEval = colEval, rNotEval = -1, rNotes = -1;
            boolean hasTotal = false;
            boolean hasEval = false;
            for (int c = 0; c < row.getLastCellNum(); c++) {
                String txt = normalizeText(getCellString(row.getCell(c), evaluator));
                if (txt.contains("nam") || txt.contains("ky")) {
                    rPeriod = c;
                } else if (txt.contains("tong so")) {
                    rTotal = c;
                    hasTotal = true;
                } else if (txt.contains("duoc danh gia") || txt.contains("da danh gia")) {
                    rEval = c;
                    hasEval = true;
                } else if (txt.contains("chua danh gia")) {
                    rNotEval = c;
                } else if (txt.contains("ghi chu")) {
                    rNotes = c;
                }
            }
            if (hasTotal && hasEval) {
                headerRowIdx = r;
                colPeriod = rPeriod;
                colTotal = rTotal;
                colEval = rEval;
                colNotEval = rNotEval;
                colNotes = rNotes;
                break;
            }
        }

        int orderIdx = 1;
        for (int r = headerRowIdx + 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;

            String pRaw = getCellString(row.getCell(colPeriod), evaluator);
            Integer total = parseNonNegativeInt(row.getCell(colTotal), evaluator);
            Integer eval = parseNonNegativeInt(row.getCell(colEval), evaluator);
            if (pRaw.isEmpty() && total == null && eval == null) continue;
            if (total == null || total <= 0) continue;

            int evalCount = eval != null ? Math.min(eval, total) : 0;
            Integer notEvalParsed = colNotEval >= 0 ? parseNonNegativeInt(row.getCell(colNotEval), evaluator) : null;
            int notEvalCount = notEvalParsed != null ? Math.max(0, total - evalCount) : Math.max(0, total - evalCount);

            PeriodInfo pi = normalizePeriod(pRaw, defaultPeriod.periodCode);
            periodMeta.putIfAbsent(pi.periodCode, pi);

            AuditSummaryRow sr = new AuditSummaryRow();
            sr.rowOrder = orderIdx++;
            sr.periodCode = pi.periodCode;
            sr.reportPeriodLabel = pi.label;
            sr.totalUnits = total;
            sr.evaluatedUnits = evalCount;
            sr.notEvaluatedUnits = notEvalCount;
            sr.evaluationRate = computeRate(evalCount, total);
            sr.sourceMode = "EXCEL_UPLOAD";
            sr.validationStatus = "OK";
            sr.notes = colNotes >= 0 ? getCellString(row.getCell(colNotes), evaluator) : "";
            sr.fileName = fileName;
            sr.batchId = batchId;

            outMap.put(pi.periodCode, sr);
        }
    }

    private void batchInsertDetails(List<AuditDetailRow> details) {
        String sql =
            "INSERT INTO dbo.kpi_k603_internal_audit_details " +
            "(period_code, report_period_label, row_order, unit_code, unit_name, unit_type, " +
            " is_evaluated, evaluation_status, evaluation_date, audit_decision_no, evaluation_result, " +
            " lead_auditor, notes, batch_id, uploaded_at) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, SYSDATETIME())";

        jdbcTemplate.batchUpdate(sql, new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                AuditDetailRow dr = details.get(i);
                ps.setString(1, dr.periodCode);
                ps.setString(2, dr.reportPeriodLabel);
                ps.setInt(3, dr.rowOrder);
                setNullableString(ps, 4, dr.unitCode);
                ps.setString(5, dr.unitName);
                ps.setString(6, dr.unitType);
                ps.setBoolean(7, dr.isEvaluated);
                ps.setString(8, dr.evaluationStatus);
                if (dr.evaluationDate != null) {
                    ps.setDate(9, Date.valueOf(dr.evaluationDate));
                } else {
                    ps.setNull(9, Types.DATE);
                }
                setNullableString(ps, 10, dr.auditDecisionNo);
                setNullableString(ps, 11, dr.evaluationResult);
                setNullableString(ps, 12, dr.leadAuditor);
                setNullableString(ps, 13, dr.notes);
                ps.setString(14, dr.batchId);
            }

            @Override
            public int getBatchSize() {
                return details.size();
            }
        });
    }

    private void syncKpiDataPoint(String periodCode, String reportLabel, double actualValue, String notes, String entrySource) {
        try {
            Integer kpiId = null;
            try {
                kpiId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 kpi_id FROM dbo.kpi_definitions WHERE kpi_code = 'K6.03' AND (is_deleted = 0 OR is_deleted IS NULL)",
                    Integer.class
                );
            } catch (Exception ignore) {}

            if (kpiId == null) {
                log.warn("KPI definition K6.03 not found in dbo.kpi_definitions; skipping kpi_data_points sync.");
                return;
            }

            Integer periodId = null;
            try {
                periodId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 period_id FROM dbo.period_instances WHERE period_code = ? OR period_code LIKE ?",
                    Integer.class, periodCode, "%" + reportLabel + "%"
                );
            } catch (Exception ignore) {}

            if (periodId == null) {
                log.info("No matching period_id in dbo.period_instances for {}; skipping kpi_data_points sync for K6.03.", periodCode);
                return;
            }

            String checkSql = "SELECT TOP 1 data_id FROM dbo.kpi_data_points WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC";
            List<Map<String, Object>> existingRows = jdbcTemplate.queryForList(checkSql, kpiId, periodId);

            if (!existingRows.isEmpty()) {
                int dataId = ((Number) existingRows.get(0).get("data_id")).intValue();
                String updateSql = "UPDATE dbo.kpi_data_points SET actual_value = ?, updated_at = GETDATE(), notes = ?, entry_source = ?, updated_by_system = 'KpiK603Controller', is_auto_locked = 1 WHERE data_id = ?";
                jdbcTemplate.update(updateSql, actualValue, notes, entrySource, dataId);
            } else {
                String insertSql = "INSERT INTO dbo.kpi_data_points (kpi_id, period_id, actual_value, updated_at, status_id, notes, entry_source, updated_by_system, is_auto_locked) VALUES (?, ?, ?, GETDATE(), 5, ?, ?, 'KpiK603Controller', 1)";
                jdbcTemplate.update(insertSql, kpiId, periodId, actualValue, notes, entrySource);
            }
        } catch (Exception e) {
            log.warn("Could not sync KPI K6.03 ({}) to kpi_data_points: {}", periodCode, e.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // Utility Helpers
    // -------------------------------------------------------------------------
    private void setNullableString(PreparedStatement ps, int index, String val) throws SQLException {
        if (val == null || val.trim().isEmpty()) {
            ps.setNull(index, Types.NVARCHAR);
        } else {
            ps.setString(index, val.trim());
        }
    }

    private Integer parseJsonNonNegativeInt(Object val) {
        if (val == null) return null;
        if (val instanceof Number n) {
            int v = n.intValue();
            return v >= 0 ? v : null;
        }
        try {
            String s = String.valueOf(val).replaceAll("[,\\s]", "").trim();
            if (s.isEmpty()) return null;
            int v = Integer.parseInt(s);
            return v >= 0 ? v : null;
        } catch (Exception e) {
            return null;
        }
    }

    private LocalDate parseLocalDate(Cell cell, FormulaEvaluator evaluator) {
        if (cell == null) return null;
        try {
            if (cell.getCellType() == CellType.NUMERIC && DateUtil.isCellDateFormatted(cell)) {
                return cell.getLocalDateTimeCellValue().toLocalDate();
            }
            CellValue cv = evaluator.evaluate(cell);
            if (cv == null) return null;
            if (cv.getCellType() == CellType.NUMERIC) {
                double num = cv.getNumberValue();
                if (DateUtil.isValidExcelDate(num) && num >= 20000) {
                    return DateUtil.getLocalDateTime(num).toLocalDate();
                }
                return null;
            }
            if (cv.getCellType() == CellType.STRING) {
                String s = cv.getStringValue().trim();
                if (s.isEmpty()) return null;
                if (s.length() > 10 && (s.charAt(10) == 'T' || s.charAt(10) == ' ')) {
                    s = s.substring(0, 10);
                }
                for (DateTimeFormatter fmt : PARSE_DATE_FMTS) {
                    try {
                        return LocalDate.parse(s, fmt);
                    } catch (Exception ignore) {}
                }
            }
        } catch (Exception e) {
            log.debug("Could not parse date cell: {}", e.getMessage());
        }
        return null;
    }

    private String getCellString(Cell cell, FormulaEvaluator evaluator) {
        if (cell == null) return "";
        try {
            if (cell.getCellType() == CellType.NUMERIC && DateUtil.isCellDateFormatted(cell)) {
                LocalDate ld = cell.getLocalDateTimeCellValue().toLocalDate();
                return ld.format(DISPLAY_DATE_FMT);
            }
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

    private static class AuditSummaryRow {
        int rowOrder;
        String periodCode;
        String reportPeriodLabel;
        int totalUnits;
        int evaluatedUnits;
        int notEvaluatedUnits;
        double evaluationRate;
        String sourceMode;
        String validationStatus;
        String notes;
        String fileName;
        String batchId;
    }

    private static class AuditDetailRow {
        int rowOrder;
        String periodCode;
        String reportPeriodLabel;
        String unitCode;
        String unitName;
        String unitType;
        boolean isEvaluated;
        String evaluationStatus;
        LocalDate evaluationDate;
        String auditDecisionNo;
        String evaluationResult;
        String leadAuditor;
        String notes;
        String batchId;
    }
}
