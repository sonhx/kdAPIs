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
 * KpiK604Controller - REST endpoints for KPI K6.04
 * "Số báo cáo tự đánh giá cấp cơ sở" = Tổng số báo cáo IQA được hoàn thiện
 * Unit: Số lượng | Source: QA System | Owner: TT KT&ĐBCLGD | Cycle: Hàng năm
 * Supports both:
 *  - Excel upload with detailed list of IQA self-assessment reports & completion status
 *  - Direct manual count entry (completed_reports with optional total / in-progress breakdown)
 */
@RestController
@RequestMapping({"/api/kpi/k604", "/kpi/k604"})
public class KpiK604Controller {

    private static final Logger log = LoggerFactory.getLogger(KpiK604Controller.class);
    private static final String TEMPLATE_FILENAME = "mau_k604_bao_cao_tu_danh_gia_cap_co_so.xlsx";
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
        // Tables dbo.kpi_k604_iqa_report_summary and dbo.kpi_k604_iqa_report_details are managed via migration V64.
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

    private String normalizeReportScope(String raw) {
        String norm = normalizeText(raw);
        if (norm.contains("ctdt") || norm.contains("chuong trinh")) {
            return "Chương trình đào tạo (CTĐT)";
        }
        if (norm.contains("khoa") || norm.contains("don vi") || norm.contains("bo mon")) {
            return "Đơn vị / Khoa";
        }
        if (norm.contains("khac") || norm.contains("other")) {
            return "Khác";
        }
        return "Cơ sở giáo dục (CSGD)";
    }

    private String parseCompletionStatus(String raw, LocalDate completedDate, String decisionNo) {
        String norm = normalizeText(raw);
        if (!norm.isEmpty()) {
            if (norm.contains("da hoan thien") || norm.contains("hoan thanh") || norm.contains("ban hanh")
                    || norm.equals("completed") || norm.equals("done") || norm.equals("co")
                    || norm.equals("yes") || norm.equals("x") || norm.equals("1") || norm.equals("true")) {
                return "COMPLETED";
            }
            if (norm.contains("dang thuc hien") || norm.contains("dang lam") || norm.contains("dang xay dung")
                    || norm.contains("in_progress") || norm.contains("in progress") || norm.contains("progress")) {
                return "IN_PROGRESS";
            }
            if (norm.contains("chua") || norm.equals("khong") || norm.equals("no")
                    || norm.equals("0") || norm.equals("false") || norm.equals("not_started")) {
                return "NOT_STARTED";
            }
        }
        // Fallback inference if status cell was left blank but completion date or approval decision was provided
        if (completedDate != null || (decisionNo != null && !decisionNo.trim().isEmpty())) {
            return "COMPLETED";
        }
        return "NOT_STARTED";
    }

    private double computeRate(int completed, int total) {
        if (total <= 0) return 0.0;
        return BigDecimal.valueOf((completed * 100.0) / total)
                .setScale(2, RoundingMode.HALF_UP)
                .doubleValue();
    }

    // -------------------------------------------------------------------------
    // 1. GET /kpi/k604/template
    // -------------------------------------------------------------------------
    @GetMapping("/template")
    public ResponseEntity<byte[]> downloadTemplate(
            @RequestParam(value = "long_form", defaultValue = "false") boolean longForm) {
        try {
            String profile = longForm ? KpiTemplateProfileHelper.PROFILE_LONG : KpiTemplateProfileHelper.PROFILE_SHORT;
            String legacyName = longForm ? "mau_k604_bao_cao_tu_danh_gia_cap_co_so_long.xlsx" : TEMPLATE_FILENAME;
            byte[] data = KpiTemplateProfileHelper.loadCanonicalTemplate(TEMPLATE_FILENAME, profile, legacyName);

            if (data == null) {
                data = generateFallbackTemplateBytes();
                data = KpiTemplateProfileHelper.stampKeywordsIfMissing(data, profile, "K6.04", TEMPLATE_FILENAME);
            }

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
            headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + TEMPLATE_FILENAME + "\"");
            headers.setContentLength(data.length);
            return ResponseEntity.ok().headers(headers).body(data);
        } catch (Exception e) {
            log.error("Error downloading K6.04 template", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    private byte[] generateFallbackTemplateBytes() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {

            // Sheet 1: Danh sach bao cao IQA
            XSSFSheet wsDetail = wb.createSheet("Danh sach bao cao IQA");
            wsDetail.addMergedRegion(new CellRangeAddress(0, 0, 0, 9));
            wsDetail.createRow(0).createCell(0).setCellValue("BIỂU MẪU KPI K6.04: DANH SÁCH BÁO CÁO TỰ ĐÁNH GIÁ CẤP CƠ SỞ (IQA)");
            wsDetail.addMergedRegion(new CellRangeAddress(1, 1, 0, 9));
            wsDetail.createRow(1).createCell(0).setCellValue("Liệt kê danh sách báo cáo tự đánh giá cấp cơ sở (IQA) và trạng thái hoàn thiện trong kỳ báo cáo.");

            Row hRow = wsDetail.createRow(3);
            String[] headers = {
                "STT", "Năm / Kỳ (*)", "Mã báo cáo IQA", "Tên báo cáo tự đánh giá cấp cơ sở (*)",
                "Phạm vi / Loại báo cáo", "Đơn vị chủ trì / Thực hiện",
                "Trạng thái hoàn thiện (*)", "Ngày hoàn thiện / Ban hành",
                "Số QĐ / Văn bản phê duyệt", "Người phê duyệt / Ký ban hành"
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
            wsSummary.addMergedRegion(new CellRangeAddress(0, 0, 0, 6));
            wsSummary.createRow(0).createCell(0).setCellValue("TỔNG HỢP SỐ BÁO CÁO TỰ ĐÁNH GIÁ CẤP CƠ SỞ ĐƯỢC HOÀN THIỆN (KPI K6.04)");
            Row sHeader = wsSummary.createRow(3);
            String[] sHeaders = {
                "STT", "Năm / Kỳ (*)", "Tổng số báo cáo theo kế hoạch",
                "Số báo cáo IQA đã hoàn thiện (K6.04)", "Số báo cáo đang thực hiện",
                "Số báo cáo chưa thực hiện", "Tỷ lệ hoàn thiện (%)"
            };
            for (int i = 0; i < sHeaders.length; i++) {
                sHeader.createCell(i).setCellValue(sHeaders[i]);
            }
            String[] labels = {"2024", "2025", "2026", "2025-2026"};
            for (int i = 0; i < labels.length; i++) {
                Row r = wsSummary.createRow(4 + i);
                r.createCell(0).setCellValue(i + 1);
                r.createCell(1).setCellValue(labels[i]);
            }

            // Sheet 3: Huong dan
            XSSFSheet wsInfo = wb.createSheet("Huong dan");
            wsInfo.createRow(0).createCell(0).setCellValue("HƯỚNG DẪN NHẬP LIỆU BIỂU MẪU KPI K6.04 – SỐ BÁO CÁO TỰ ĐÁNH GIÁ CẤP CƠ SỞ");

            wb.write(out);
            return out.toByteArray();
        }
    }

    // -------------------------------------------------------------------------
    // 2. POST /kpi/k604/upload
    // -------------------------------------------------------------------------
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<String> uploadIqaReportsData(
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
            Map<String, List<IqaReportDetailRow>> detailsByPeriod = new LinkedHashMap<>();
            Map<String, PeriodInfo> periodMeta = new LinkedHashMap<>();
            List<String> validationErrors = new ArrayList<>();
            Map<String, IqaReportSummaryRow> summaryFromSheet = new LinkedHashMap<>();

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
            Map<String, IqaReportSummaryRow> finalSummaries = new LinkedHashMap<>();
            int rowIdx = 1;

            for (Map.Entry<String, List<IqaReportDetailRow>> entry : detailsByPeriod.entrySet()) {
                String pCode = entry.getKey();
                List<IqaReportDetailRow> rawList = entry.getValue();
                if (rawList.isEmpty()) continue;

                // Deduplicate by non-empty report_code or normalized report_title within the same period
                Set<String> seenCodes = new HashSet<>();
                Set<String> seenTitles = new HashSet<>();
                List<IqaReportDetailRow> deduped = new ArrayList<>();
                int completedCount = 0;
                int inProgressCount = 0;
                int notStartedCount = 0;

                for (IqaReportDetailRow dr : rawList) {
                    String codeKey = dr.reportCode != null ? dr.reportCode.trim().toUpperCase(Locale.ROOT) : "";
                    String titleKey = normalizeText(dr.reportTitle);
                    if (!codeKey.isEmpty()) {
                        if (!seenCodes.add(codeKey)) continue;
                    } else if (!titleKey.isEmpty()) {
                        if (!seenTitles.add(titleKey)) continue;
                    }
                    deduped.add(dr);
                    if ("COMPLETED".equals(dr.completionStatus)) {
                        completedCount++;
                    } else if ("IN_PROGRESS".equals(dr.completionStatus)) {
                        inProgressCount++;
                    } else {
                        notStartedCount++;
                    }
                }
                entry.setValue(deduped);

                PeriodInfo pi = periodMeta.getOrDefault(pCode, defaultPeriod);
                IqaReportSummaryRow sr = new IqaReportSummaryRow();
                sr.rowOrder = rowIdx++;
                sr.periodCode = pCode;
                sr.reportPeriodLabel = pi.label;
                sr.totalReports = deduped.size();
                sr.completedReports = completedCount;
                sr.inProgressReports = inProgressCount;
                sr.notStartedReports = notStartedCount;
                sr.completionRate = computeRate(completedCount, deduped.size());
                sr.sourceMode = "EXCEL_UPLOAD";
                sr.validationStatus = "OK";
                IqaReportSummaryRow sheetNoteRow = summaryFromSheet.get(pCode);
                sr.notes = (sheetNoteRow != null && sheetNoteRow.notes != null && !sheetNoteRow.notes.isEmpty())
                        ? sheetNoteRow.notes
                        : String.format("Tổng hợp từ %d báo cáo IQA (%d đã hoàn thiện, %d đang thực hiện, %d chưa thực hiện; tỷ lệ %.2f%%).",
                                sr.totalReports, sr.completedReports, sr.inProgressReports, sr.notStartedReports, sr.completionRate);
                sr.fileName = originalFilename;
                sr.batchId = batchId;

                finalSummaries.put(pCode, sr);
            }

            // Also include periods entered only in Tong hop sheet
            for (Map.Entry<String, IqaReportSummaryRow> entry : summaryFromSheet.entrySet()) {
                String pCode = entry.getKey();
                IqaReportSummaryRow candidate = entry.getValue();
                if (!finalSummaries.containsKey(pCode) && (candidate.totalReports > 0 || candidate.completedReports > 0)) {
                    candidate.rowOrder = rowIdx++;
                    finalSummaries.put(pCode, candidate);
                }
            }

            if (finalSummaries.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", "Không tìm thấy dữ liệu báo cáo IQA hợp lệ trong tệp Excel. Vui lòng nhập danh sách tại Sheet \"Danh sach bao cao IQA\" hoặc số tổng hợp tại Sheet \"Tong hop\".");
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
                Map.Entry<String, IqaReportSummaryRow> only = finalSummaries.entrySet().iterator().next();
                return handleMultiBatchUploadK604(
                        only.getKey(), only.getValue(), detailsByPeriod.get(only.getKey()),
                        fileBytes, originalFilename, uploadedBy, uploadedByName,
                        KpiBatchLedgerService.UploadMode.parse(uploadModeParam),
                        targetBatchId, batchLabel, sourceOrgId, sourceOrgName,
                        duplicateStrategy, dryRun, confirmWarnings
                );
            }

            // Persist per period (replace existing records for uploaded periods)
            for (IqaReportSummaryRow sr : finalSummaries.values()) {
                jdbcTemplate.update("DELETE FROM dbo.kpi_k604_iqa_report_summary WHERE period_code = ?", sr.periodCode);
                jdbcTemplate.update(
                    "INSERT INTO dbo.kpi_k604_iqa_report_summary " +
                    "(period_code, report_period_label, row_order, total_reports, completed_reports, in_progress_reports, " +
                    " not_started_reports, completion_rate, source_mode, validation_status, notes, file_name, uploaded_by, uploaded_at, updated_at, batch_id) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, SYSDATETIME(), SYSDATETIME(), ?)",
                    sr.periodCode, sr.reportPeriodLabel, sr.rowOrder,
                    sr.totalReports, sr.completedReports, sr.inProgressReports, sr.notStartedReports,
                    BigDecimal.valueOf(sr.completionRate), sr.sourceMode, sr.validationStatus,
                    sr.notes, sr.fileName, uploadedBy, sr.batchId
                );

                List<IqaReportDetailRow> pDetails = detailsByPeriod.get(sr.periodCode);
                jdbcTemplate.update("DELETE FROM dbo.kpi_k604_iqa_report_details WHERE period_code = ?", sr.periodCode);
                if (pDetails != null && !pDetails.isEmpty()) {
                    batchInsertDetails(pDetails);
                }

                syncKpiDataPoint(sr.periodCode, sr.reportPeriodLabel, sr.completedReports, sr.notes, "EXCEL_UPLOAD");
            }

            // Determine active period to return
            String activePeriodCode = finalSummaries.containsKey(defaultPeriod.periodCode)
                    ? defaultPeriod.periodCode
                    : finalSummaries.keySet().iterator().next();
            IqaReportSummaryRow activeSummary = finalSummaries.get(activePeriodCode);

            JSONObject responsePayload = buildDataResponse(activePeriodCode);
            responsePayload.put("status", "SUCCESS");
            responsePayload.put("uploaded_periods", finalSummaries.size());
            responsePayload.put("file_name", originalFilename);
            responsePayload.put("calc_note", String.format(
                "[Từ tệp \"%s\"]: Chỉ số K6.04 kỳ %s = %d báo cáo IQA đã hoàn thiện / %d kế hoạch (%.2f%%; %d đang thực hiện, %d chưa thực hiện).",
                originalFilename, activeSummary.reportPeriodLabel,
                activeSummary.completedReports, activeSummary.totalReports, activeSummary.completionRate,
                activeSummary.inProgressReports, activeSummary.notStartedReports
            ));
            responsePayload.put("message", String.format(
                "Đã tải lên thành công dữ liệu K6.04 cho %d kỳ báo cáo (Kỳ %s: %d báo cáo IQA được hoàn thiện / %d kế hoạch).",
                finalSummaries.size(), activeSummary.reportPeriodLabel,
                activeSummary.completedReports, activeSummary.totalReports
            ));

            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(responsePayload.toString());

        } catch (Exception e) {
            log.error("Failed to upload K6.04 IQA reports Excel", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi xử lý tệp Excel K6.04: " + e.getMessage());
            return ResponseEntity.internalServerError().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 3. POST /kpi/k604/save (Direct manual entry)
    // -------------------------------------------------------------------------
    @PostMapping(value = "/save", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> saveManualIqaReportsData(@RequestBody Map<String, Object> body) {
        JSONObject result = new JSONObject();
        try {
            String rawPeriod = body.get("period") != null ? String.valueOf(body.get("period")) : null;
            PeriodInfo pi = normalizePeriod(rawPeriod, null);

            Integer completedReports = parseJsonNonNegativeInt(body.get("completed_reports"));
            Integer totalReports = parseJsonNonNegativeInt(body.get("total_reports"));
            Integer inProgressReports = parseJsonNonNegativeInt(body.get("in_progress_reports"));

            if (completedReports == null || completedReports < 0) {
                result.put("status", "ERROR");
                result.put("message", "Tổng số báo cáo IQA được hoàn thiện phải là số nguyên ≥ 0.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            int inProg = inProgressReports != null ? inProgressReports : 0;
            int total = (totalReports != null && totalReports > 0)
                    ? Math.max(totalReports, completedReports + inProg)
                    : (completedReports + inProg);
            int notStarted = Math.max(0, total - completedReports - inProg);
            double rate = computeRate(completedReports, total);

            String notes = body.get("notes") != null ? String.valueOf(body.get("notes")).trim() : "";
            if (notes.isEmpty()) {
                notes = total > 0
                        ? String.format("Nhập trực tiếp: %d báo cáo IQA đã hoàn thiện / %d kế hoạch (%.2f%%).", completedReports, total, rate)
                        : String.format("Nhập trực tiếp: %d báo cáo IQA đã hoàn thiện.", completedReports);
            }
            Integer uploadedBy = parseJsonNonNegativeInt(body.get("uploaded_by"));
            String batchId = UUID.randomUUID().toString();

            jdbcTemplate.update("DELETE FROM dbo.kpi_k604_iqa_report_summary WHERE period_code = ?", pi.periodCode);
            jdbcTemplate.update("DELETE FROM dbo.kpi_k604_iqa_report_details WHERE period_code = ?", pi.periodCode);

            jdbcTemplate.update(
                "INSERT INTO dbo.kpi_k604_iqa_report_summary " +
                "(period_code, report_period_label, row_order, total_reports, completed_reports, in_progress_reports, " +
                " not_started_reports, completion_rate, source_mode, validation_status, notes, file_name, uploaded_by, uploaded_at, updated_at, batch_id) " +
                "VALUES (?, ?, 1, ?, ?, ?, ?, ?, N'MANUAL_DIRECT', N'OK', ?, NULL, ?, SYSDATETIME(), SYSDATETIME(), ?)",
                pi.periodCode, pi.label, total, completedReports, inProg, notStarted,
                BigDecimal.valueOf(rate), notes, uploadedBy, batchId
            );

            syncKpiDataPoint(pi.periodCode, pi.label, completedReports, notes, "MANUAL_DIRECT");

            JSONObject responsePayload = buildDataResponse(pi.periodCode);
            responsePayload.put("status", "SUCCESS");
            responsePayload.put("calc_note", String.format(
                "[Nhập trực tiếp]: Chỉ số K6.04 kỳ %s = %d báo cáo IQA đã hoàn thiện (Tổng kế hoạch: %d, tỷ lệ: %.2f%%).",
                pi.label, completedReports, total, rate
            ));
            responsePayload.put("message", String.format(
                "Đã lưu thành công dữ liệu K6.04 kỳ %s (%d báo cáo tự đánh giá cấp cơ sở được hoàn thiện).",
                pi.label, completedReports
            ));

            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(responsePayload.toString());

        } catch (Exception e) {
            log.error("Failed to save manual K6.04 data", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi lưu dữ liệu K6.04: " + e.getMessage());
            return ResponseEntity.internalServerError().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 4. GET /kpi/k604/data
    // -------------------------------------------------------------------------
    @GetMapping("/data")
    public ResponseEntity<String> getIqaReportsData(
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
            log.error("Error fetching K6.04 data", e);
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", "Lỗi truy vấn dữ liệu K6.04: " + e.getMessage());
            return ResponseEntity.internalServerError().body(err.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 5. DELETE /kpi/k604/data
    // -------------------------------------------------------------------------
    @DeleteMapping("/data")
    public ResponseEntity<String> deleteIqaReportsData(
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
                if (batchLedgerService.isPeriodApproved("K6.04", pi.periodCode)) {
                    return KpiBatchLedgerService.buildPeriodApprovedResponse("K6.04", pi.periodCode);
                }
                ensureLegacySeededK604(pi.periodCode);
                batchLedgerService.deleteAllBatches(
                        "K6.04", pi.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                        KpiShortFormController.ShortShape.COUNT, actorId, actorName,
                        "Xóa toàn bộ các đợt dữ liệu K6.04 trong kỳ"
                );
                jdbcTemplate.update("DELETE FROM dbo.kpi_k604_iqa_report_summary WHERE period_code = ? OR report_period_label = ?", pi.periodCode, pi.label);
                JSONObject payload = buildDataResponse(pi.periodCode);
                payload.put("status", "SUCCESS");
                payload.put("message", "Đã xóa toàn bộ các đợt dữ liệu K6.04 (có thể khôi phục từ Lịch sử).");
                return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(payload.toString());
            }
            int deletedSummary = jdbcTemplate.update(
                "DELETE FROM dbo.kpi_k604_iqa_report_summary WHERE period_code = ? OR report_period_label = ?",
                pi.periodCode, pi.label
            );
            int deletedDetails = jdbcTemplate.update(
                "DELETE FROM dbo.kpi_k604_iqa_report_details WHERE period_code = ? OR report_period_label = ?",
                pi.periodCode, pi.label
            );

            JSONObject payload = buildDataResponse(pi.periodCode);
            payload.put("status", "SUCCESS");
            payload.put("deleted_summary", deletedSummary);
            payload.put("deleted_details", deletedDetails);
            payload.put("message", String.format("Đã xóa dữ liệu K6.04 của kỳ %s.", pi.label));
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload.toString());
        } catch (Exception e) {
            log.error("Error deleting K6.04 data", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi xóa dữ liệu K6.04: " + e.getMessage());
            return ResponseEntity.internalServerError().body(result.toString());
        }
    }

    @DeleteMapping(value = "/batches/{batchId}", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteSingleBatchK604(
            @PathVariable("batchId") String batchId,
            @RequestParam("period") String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        PeriodInfo pi = normalizePeriod(period, null);
        if (batchLedgerService.isPeriodApproved("K6.04", pi.periodCode)) return KpiBatchLedgerService.buildPeriodApprovedResponse("K6.04", pi.periodCode);
        ensureLegacySeededK604(pi.periodCode);
        KpiBatchLedgerService.MutationOutcome outcome = batchLedgerService.deleteBatch("K6.04", pi.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, KpiShortFormController.ShortShape.COUNT, batchId, actorId, actorName, null);
        if (outcome.error != null) return ResponseEntity.status(404).body(new JSONObject().put("status", "ERROR").put("message", outcome.error).toString());
        recomputeSummaryFromActiveBatchesK604(pi, outcome.activeBatches, actorId);
        JSONObject dataRes = buildDataResponse(pi.periodCode);
        dataRes.put("status", "SUCCESS").put("operation_id", outcome.operationId)
                .put("message", outcome.activeBatches.isEmpty() ? "Đã xóa đợt cuối cùng của kỳ " + pi.label + "." : "Đã xóa đợt dữ liệu và tính lại tổng K6.04.");
        return ResponseEntity.ok(dataRes.toString());
    }

    @PatchMapping(value = "/batches/{batchId}", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> renameBatchK604(@PathVariable("batchId") String batchId, @RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        PeriodInfo pi = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        boolean ok = batchLedgerService.updateBatchMetadata("K6.04", pi.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, batchId,
                body != null && body.get("batch_label") != null ? String.valueOf(body.get("batch_label")) : null,
                body != null && body.get("notes") != null ? String.valueOf(body.get("notes")) : null);
        if (!ok) return ResponseEntity.status(404).body(new JSONObject().put("status", "ERROR").put("message", "Không tìm thấy đợt dữ liệu.").toString());
        JSONObject dataRes = buildDataResponse(pi.periodCode);
        dataRes.put("status", "SUCCESS");
        return ResponseEntity.ok(dataRes.toString());
    }

    @PostMapping(value = "/batches/restore", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> restoreBatchK604(@RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        PeriodInfo pi = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        if (batchLedgerService.isPeriodApproved("K6.04", pi.periodCode)) return KpiBatchLedgerService.buildPeriodApprovedResponse("K6.04", pi.periodCode);
        String opId = body != null && body.get("operation_id") != null ? String.valueOf(body.get("operation_id")) : null;
        String batchId = body != null && body.get("batch_id") != null ? String.valueOf(body.get("batch_id")) : null;
        Integer actorId = body != null && body.get("actor_id") instanceof Number ? ((Number) body.get("actor_id")).intValue() : null;
        String actorName = body != null && body.get("actor_name") != null ? String.valueOf(body.get("actor_name")) : null;
        KpiBatchLedgerService.MutationOutcome outcome = batchLedgerService.restoreBatchOrOperation("K6.04", pi.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, KpiShortFormController.ShortShape.COUNT, opId, batchId, actorId, actorName);
        if (outcome.error != null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", outcome.error).toString());
        recomputeSummaryFromActiveBatchesK604(pi, outcome.activeBatches, actorId);
        JSONObject dataRes = buildDataResponse(pi.periodCode);
        dataRes.put("status", "SUCCESS").put("operation_id", outcome.operationId).put("message", "Đã khôi phục thành công dữ liệu K6.04 từ lịch sử.");
        return ResponseEntity.ok(dataRes.toString());
    }

    private String reportNaturalKey(String reportCode, String reportTitle) {
        String c = reportCode != null ? reportCode.trim().toUpperCase(Locale.ROOT) : "";
        if (!c.isEmpty()) return "CODE:" + c;
        String t = normalizeText(reportTitle);
        return t.isEmpty() ? "" : ("TITLE:" + t);
    }

    private Map<String, Set<String>> loadExistingReportKeysByBatch(String pCode, List<KpiBatchLedgerService.BatchRecord> activeBatches) {
        Map<String, Set<String>> map = new LinkedHashMap<>();
        List<String> ids = KpiBatchLedgerService.extractActiveBatchIds(activeBatches);
        if (ids.isEmpty()) return map;
        Object[] args = new Object[ids.size() + 1];
        args[0] = pCode;
        for (int i = 0; i < ids.size(); i++) args[i + 1] = ids.get(i);
        try {
            for (Map<String, Object> r : jdbcTemplate.queryForList(
                    "SELECT batch_id, report_code, report_title FROM dbo.kpi_k604_iqa_report_details WHERE period_code = ? AND batch_id IN ("
                            + KpiBatchLedgerService.buildInPlaceholders(ids.size()) + ")", args)) {
                String bId = Objects.toString(r.get("batch_id"), "");
                String k = reportNaturalKey(Objects.toString(r.get("report_code"), ""), Objects.toString(r.get("report_title"), ""));
                if (!bId.isEmpty() && !k.isEmpty()) map.computeIfAbsent(bId, x -> new HashSet<>()).add(k);
            }
        } catch (Exception e) {
            log.debug("loadExistingReportKeysByBatch notice: {}", e.getMessage());
        }
        return map;
    }

    private void ensureLegacySeededK604(String periodCode) {
        if (batchLedgerService == null) return;
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT TOP 1 period_code, report_period_label, total_reports, completed_reports, in_progress_reports, not_started_reports, source_mode, file_name, notes, uploaded_by, batch_id "
                            + "FROM dbo.kpi_k604_iqa_report_summary WHERE period_code = ? ORDER BY id DESC", periodCode);
            if (rows.isEmpty()) return;
            Map<String, Object> r = rows.get(0);
            int comp = r.get("completed_reports") instanceof Number ? ((Number) r.get("completed_reports")).intValue() : 0;
            int total = r.get("total_reports") instanceof Number ? ((Number) r.get("total_reports")).intValue() : comp;
            int inProg = r.get("in_progress_reports") instanceof Number ? ((Number) r.get("in_progress_reports")).intValue() : 0;
            int notSt = r.get("not_started_reports") instanceof Number ? ((Number) r.get("not_started_reports")).intValue() : 0;
            batchLedgerService.ensureLegacyRosterSeeded(
                    "K6.04", periodCode, Objects.toString(r.get("report_period_label"), periodCode),
                    KpiSourcePrecedenceService.PROFILE_DEPT_LONG, Objects.toString(r.get("batch_id"), ""),
                    KpiShortFormController.ShortShape.COUNT, (double) comp, null, (double) comp, Math.max(total, 1),
                    Objects.toString(r.get("source_mode"), "EXCEL_UPLOAD"), Objects.toString(r.get("file_name"), null),
                    Objects.toString(r.get("notes"), null), r.get("uploaded_by") instanceof Number ? ((Number) r.get("uploaded_by")).intValue() : null
            );
            JSONObject m = new JSONObject();
            m.put("total_reports", total).put("completed_reports", comp).put("in_progress_reports", inProg).put("not_started_reports", notSt);
            jdbcTemplate.update("UPDATE dbo.kpi_upload_batches SET metrics_json = ? WHERE kpi_code = N'K6.04' AND period_code = ? AND input_profile = N'DEPT_LONG' AND upload_mode = N'LEGACY_SEED' AND metrics_json IS NULL",
                    m.toString(), periodCode);
        } catch (Exception e) {
            log.debug("ensureLegacySeededK604 notice: {}", e.getMessage());
        }
    }

    private ResponseEntity<String> handleMultiBatchUploadK604(
            String pCode, IqaReportSummaryRow sr, List<IqaReportDetailRow> pDetails, byte[] fileBytes, String originalFilename,
            Integer uploadedBy, String uploadedByName, KpiBatchLedgerService.UploadMode requestedMode, String targetBatchId,
            String batchLabel, String sourceOrgId, String sourceOrgName, String duplicateStrategy, boolean dryRun, boolean confirmWarnings) {
        PeriodInfo pi = new PeriodInfo(pCode, sr.reportPeriodLabel);
        if (!dryRun && batchLedgerService.isPeriodApproved("K6.04", pCode)) return KpiBatchLedgerService.buildPeriodApprovedResponse("K6.04", pCode);
        ensureLegacySeededK604(pCode);
        List<KpiBatchLedgerService.BatchRecord> activeBatches = batchLedgerService.listBatches("K6.04", pCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, false);
        boolean skipDuplicates = !"KEEP_NEW".equalsIgnoreCase(duplicateStrategy);
        KpiBatchLedgerService.RosterOverlapResult overlap = null;
        List<IqaReportDetailRow> effectiveDetails = pDetails != null ? new ArrayList<>(pDetails) : Collections.emptyList();

        if (!effectiveDetails.isEmpty() && !activeBatches.isEmpty() && requestedMode != KpiBatchLedgerService.UploadMode.REPLACE_ALL) {
            Map<String, String> incomingKeys = new LinkedHashMap<>();
            for (IqaReportDetailRow d : effectiveDetails) {
                String k = reportNaturalKey(d.reportCode, d.reportTitle);
                if (!k.isEmpty()) incomingKeys.put(k, d.reportCode != null && !d.reportCode.isEmpty() ? d.reportCode : d.reportTitle);
            }
            String excludeId = requestedMode == KpiBatchLedgerService.UploadMode.REPLACE_BATCH ? targetBatchId : null;
            overlap = KpiBatchLedgerService.detectRosterOverlap(incomingKeys, loadExistingReportKeysByBatch(pCode, activeBatches), activeBatches, excludeId);
        }

        int effTotal = sr.totalReports, effComp = sr.completedReports, effInProg = sr.inProgressReports, effNotSt = sr.notStartedReports;
        if (overlap != null && overlap.duplicateCount > 0 && skipDuplicates && (requestedMode == null || requestedMode == KpiBatchLedgerService.UploadMode.APPEND)) {
            List<IqaReportDetailRow> filtered = new ArrayList<>();
            int cp = 0, ip = 0, ns = 0;
            for (IqaReportDetailRow d : effectiveDetails) {
                if (!overlap.duplicateKeys.contains(reportNaturalKey(d.reportCode, d.reportTitle))) {
                    filtered.add(d);
                    if ("COMPLETED".equals(d.completionStatus)) cp++; else if ("IN_PROGRESS".equals(d.completionStatus)) ip++; else ns++;
                }
            }
            effectiveDetails = filtered;
            effTotal = filtered.size(); effComp = cp; effInProg = ip; effNotSt = ns;
        }

        JSONObject metrics = new JSONObject();
        metrics.put("total_reports", effTotal).put("completed_reports", effComp).put("in_progress_reports", effInProg).put("not_started_reports", effNotSt);

        KpiBatchLedgerService.IncomingBatch incoming = new KpiBatchLedgerService.IncomingBatch();
        incoming.kpiCode = "K6.04"; incoming.periodCode = pCode; incoming.reportPeriodLabel = sr.reportPeriodLabel;
        incoming.inputProfile = KpiSourcePrecedenceService.PROFILE_DEPT_LONG; incoming.shortShape = KpiShortFormController.ShortShape.COUNT;
        incoming.numerator = (double) effComp; incoming.computedValue = (double) effComp;
        incoming.rowCount = Math.max(effectiveDetails.size(), 1); incoming.metricsJson = metrics.toString();
        incoming.sourceMode = "EXCEL_UPLOAD"; incoming.batchLabel = batchLabel; incoming.sourceOrgId = sourceOrgId;
        incoming.sourceOrgName = sourceOrgName; incoming.fileName = originalFilename;
        incoming.fileSha256 = KpiBatchLedgerService.computeSha256(fileBytes); incoming.notes = sr.notes;
        incoming.uploadedBy = uploadedBy; incoming.uploadedByName = uploadedByName;

        KpiBatchLedgerService.PreviewReport preview = batchLedgerService.evaluatePreview(incoming, requestedMode, targetBatchId, activeBatches);
        if (overlap != null && overlap.duplicateCount > 0 && (requestedMode == null || requestedMode == KpiBatchLedgerService.UploadMode.APPEND)) {
            KpiBatchLedgerService.attachRosterOverlapWarning(preview, overlap, "báo cáo IQA");
        }
        if (dryRun) return KpiBatchLedgerService.buildPreviewResponse("K6.04", pCode, sr.reportPeriodLabel, "báo cáo", batchLedgerService.isPeriodApproved("K6.04", pCode), preview);
        if (preview.requiresModeSelection) return KpiBatchLedgerService.buildModeRequiredResponse(pCode, activeBatches.size(), preview);
        if (preview.hasHardErrors()) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", preview.hardErrors.get(0).message).put("preview", KpiBatchLedgerService.previewToJson(preview)).toString());
        if (preview.hasWarnings() && !confirmWarnings) return KpiBatchLedgerService.buildWarningsConflictResponse(pCode, preview);

        List<String> ackCodes = new ArrayList<>();
        for (KpiBatchLedgerService.GuardrailIssue w : preview.warnings) ackCodes.add(w.code);
        KpiBatchLedgerService.CommitOutcome committed = batchLedgerService.commitBatch(incoming, preview.effectiveMode, targetBatchId, ackCodes);
        String committedBatchId = committed.createdBatch.batchId;

        if (!effectiveDetails.isEmpty()) {
            for (IqaReportDetailRow d : effectiveDetails) d.batchId = committedBatchId;
            batchInsertDetails(effectiveDetails);
        }

        recomputeSummaryFromActiveBatchesK604(pi, committed.activeBatches, uploadedBy);
        JSONObject responsePayload = buildDataResponse(pCode);
        responsePayload.put("status", "SUCCESS").put("operation_id", committed.operationId).put("upload_mode", committed.uploadMode.name())
                .put("active_batch_count", committed.activeBatches.size()).put("file_name", originalFilename)
                .put("message", committed.activeBatches.size() > 1
                        ? String.format("Đã cập nhật Đợt #%d cho K6.04 (tổng hợp %d đợt = %d báo cáo IQA).", committed.createdBatch.batchNo, committed.activeBatches.size(), (int) Math.round(committed.aggregate.computedValue))
                        : String.format("Đã tải lên thành công dữ liệu K6.04 (%d báo cáo IQA).", effComp));
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(responsePayload.toString());
    }

    private void recomputeSummaryFromActiveBatchesK604(PeriodInfo pi, List<KpiBatchLedgerService.BatchRecord> activeBatches, Integer actorId) {
        jdbcTemplate.update("DELETE FROM dbo.kpi_k604_iqa_report_summary WHERE period_code = ?", pi.periodCode);
        if (activeBatches == null || activeBatches.isEmpty()) return;
        int total = 0, comp = 0, inProg = 0, notSt = 0;
        for (KpiBatchLedgerService.BatchRecord b : activeBatches) {
            int bComp = b.numerator != null ? (int) Math.round(b.numerator) : 0;
            int bTotal = bComp, bInProg = 0, bNotSt = 0;
            if (b.metricsJson != null && !b.metricsJson.isEmpty()) {
                try {
                    JSONObject m = new JSONObject(b.metricsJson);
                    bTotal = m.optInt("total_reports", bComp);
                    bComp = m.optInt("completed_reports", bComp);
                    bInProg = m.optInt("in_progress_reports", 0);
                    bNotSt = m.optInt("not_started_reports", 0);
                } catch (Exception ignore) {}
            }
            total += bTotal; comp += bComp; inProg += bInProg; notSt += bNotSt;
        }
        double rate = computeRate(comp, total);
        KpiBatchLedgerService.BatchRecord latest = activeBatches.get(activeBatches.size() - 1);
        String fileSummary = activeBatches.size() == 1 ? (latest.fileName != null ? latest.fileName : "Excel") : (activeBatches.size() + " đợt dữ liệu");
        String note = activeBatches.size() > 1
                ? String.format("Tổng hợp từ %d đợt (%d/%d báo cáo IQA hoàn thiện).", activeBatches.size(), comp, total)
                : (latest.notes != null ? latest.notes : "");
        jdbcTemplate.update(
                "INSERT INTO dbo.kpi_k604_iqa_report_summary " +
                "(period_code, report_period_label, row_order, total_reports, completed_reports, in_progress_reports, " +
                " not_started_reports, completion_rate, source_mode, validation_status, notes, file_name, uploaded_by, uploaded_at, updated_at, batch_id) " +
                "VALUES (?, ?, 1, ?, ?, ?, ?, ?, ?, N'OK', ?, ?, ?, SYSDATETIME(), SYSDATETIME(), ?)",
                pi.periodCode, pi.label, total, comp, inProg, notSt, BigDecimal.valueOf(rate),
                latest.sourceMode != null ? latest.sourceMode : "EXCEL_UPLOAD", note, fileSummary, actorId, latest.batchId
        );
        syncKpiDataPoint(pi.periodCode, pi.label, comp, note, "EXCEL_UPLOAD");
    }

    // -------------------------------------------------------------------------
    // Response Builder
    // -------------------------------------------------------------------------
    private JSONObject buildDataResponse(String requestedPeriodCode) {
        JSONObject payload = new JSONObject();

        List<Map<String, Object>> summaryRows = jdbcTemplate.queryForList(
            "SELECT id, period_code, report_period_label, row_order, total_reports, completed_reports, " +
            "       in_progress_reports, not_started_reports, completion_rate, source_mode, validation_status, notes, " +
            "       file_name, uploaded_by, uploaded_at, updated_at, batch_id " +
            "FROM dbo.kpi_k604_iqa_report_summary " +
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
            obj.put("total_reports", r.get("total_reports"));
            obj.put("completed_reports", r.get("completed_reports"));
            obj.put("in_progress_reports", r.get("in_progress_reports"));
            obj.put("not_started_reports", r.get("not_started_reports"));
            obj.put("completion_rate", r.get("completion_rate"));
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
            if (activeRowMap != null) ensureLegacySeededK604(activePeriodCode);
            activeLedgerBatches = batchLedgerService.appendBatchFieldsToDataResponse(payload, "K6.04", activePeriodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG);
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
                    "SELECT id, period_code, report_period_label, row_order, report_code, report_title, report_scope, " +
                    "       responsible_unit, is_completed, completion_status, completed_date, approval_decision_no, " +
                    "       approved_by_name, notes " +
                    "FROM dbo.kpi_k604_iqa_report_details " +
                    "WHERE period_code = ? AND batch_id IN (" + KpiBatchLedgerService.buildInPlaceholders(activeIds.size()) + ") " +
                    "ORDER BY row_order ASC, id ASC",
                    args
                );
            } else {
                detailRows = jdbcTemplate.queryForList(
                    "SELECT id, period_code, report_period_label, row_order, report_code, report_title, report_scope, " +
                    "       responsible_unit, is_completed, completion_status, completed_date, approval_decision_no, " +
                    "       approved_by_name, notes " +
                    "FROM dbo.kpi_k604_iqa_report_details " +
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
                dobj.put("report_code", d.get("report_code") != null ? d.get("report_code") : "");
                dobj.put("report_title", d.get("report_title") != null ? d.get("report_title") : "");
                dobj.put("report_scope", d.get("report_scope") != null ? d.get("report_scope") : "Cơ sở giáo dục (CSGD)");
                dobj.put("responsible_unit", d.get("responsible_unit") != null ? d.get("responsible_unit") : "");
                Object isCompObj = d.get("is_completed");
                boolean isComp = (isCompObj instanceof Boolean)
                        ? (Boolean) isCompObj
                        : (isCompObj instanceof Number && ((Number) isCompObj).intValue() != 0);
                dobj.put("is_completed", isComp);
                dobj.put("completion_status", d.get("completion_status") != null ? d.get("completion_status") : (isComp ? "COMPLETED" : "NOT_STARTED"));
                dobj.put("completed_date", formatSqlDate(d.get("completed_date")));
                dobj.put("approval_decision_no", d.get("approval_decision_no") != null ? d.get("approval_decision_no") : "");
                dobj.put("approved_by_name", d.get("approved_by_name") != null ? d.get("approved_by_name") : "");
                dobj.put("notes", d.get("notes") != null ? d.get("notes") : "");
                detailsArr.put(dobj);
            }
        }

        payload.put("has_data", activeRowMap != null);
        payload.put("active_period", activePeriodCode);
        payload.put("active_report_label", activeRowMap != null
                ? activeRowMap.get("report_period_label")
                : normalizePeriod(activePeriodCode, null).label);
        payload.put("active_value", activeRowMap != null ? activeRowMap.get("completed_reports") : JSONObject.NULL);

        if (activeRowMap != null) {
            JSONObject activeObj = new JSONObject();
            activeObj.put("id", activeRowMap.get("id"));
            activeObj.put("period_code", activeRowMap.get("period_code"));
            activeObj.put("report_period_label", activeRowMap.get("report_period_label"));
            activeObj.put("total_reports", activeRowMap.get("total_reports"));
            activeObj.put("completed_reports", activeRowMap.get("completed_reports"));
            activeObj.put("in_progress_reports", activeRowMap.get("in_progress_reports"));
            activeObj.put("not_started_reports", activeRowMap.get("not_started_reports"));
            activeObj.put("completion_rate", activeRowMap.get("completion_rate"));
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
            if (name.contains("huong dan") || name.contains("guide")) continue;
            if (name.contains("danh sach") || name.contains("bao cao") || name.contains("iqa")) {
                return s;
            }
        }
        for (int i = 0; i < workbook.getNumberOfSheets(); i++) {
            Sheet s = workbook.getSheetAt(i);
            String name = normalizeText(s.getSheetName());
            if (!name.contains("huong dan") && !name.contains("tong hop")) {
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
            Map<String, List<IqaReportDetailRow>> detailsByPeriod,
            Map<String, PeriodInfo> periodMeta,
            List<String> validationErrors) {

        int headerRowIdx = -1;
        int colPeriod = 1, colCode = 2, colTitle = 3, colScope = 4, colUnit = 5;
        int colStatus = 6, colDate = 7, colDecision = 8, colApprover = 9, colNotes = -1;

        int maxScan = Math.min(12, sheet.getLastRowNum());
        for (int r = 0; r <= maxScan; r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            boolean hasTitle = false;
            boolean hasStatus = false;
            for (int c = 0; c < row.getLastCellNum(); c++) {
                String txt = normalizeText(getCellString(row.getCell(c), evaluator));
                if (txt.contains("ten bao cao") || txt.contains("bao cao tu danh gia")) {
                    hasTitle = true;
                    colTitle = c;
                } else if (txt.contains("trang thai")) {
                    hasStatus = true;
                    colStatus = c;
                } else if (txt.contains("nam") || txt.contains("ky")) {
                    colPeriod = c;
                } else if (txt.contains("ma bao cao")) {
                    colCode = c;
                } else if (txt.contains("pham vi") || txt.contains("loai bao cao")) {
                    colScope = c;
                } else if (txt.contains("don vi chu tri") || txt.contains("don vi thuc hien")) {
                    colUnit = c;
                } else if (txt.contains("ngay hoan thien") || txt.contains("ngay ban hanh")) {
                    colDate = c;
                } else if (txt.contains("so qd") || txt.contains("van ban phe duyet") || txt.contains("quyet dinh")) {
                    colDecision = c;
                } else if (txt.contains("nguoi phe duyet") || txt.contains("ky ban hanh")) {
                    colApprover = c;
                } else if (txt.contains("ghi chu")) {
                    colNotes = c;
                }
            }
            if (hasTitle && hasStatus) {
                headerRowIdx = r;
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

            String reportTitle = getCellString(row.getCell(colTitle), evaluator);
            String reportCode = getCellString(row.getCell(colCode), evaluator);
            String statusStr = getCellString(row.getCell(colStatus), evaluator);

            // Skip blank template rows
            if (reportTitle.isEmpty() && reportCode.isEmpty() && statusStr.isEmpty()) {
                continue;
            }

            if (reportTitle.isEmpty()) {
                validationErrors.add("Dòng " + (r + 1) + ": Thiếu Tên báo cáo tự đánh giá cấp cơ sở.");
                continue;
            }

            String periodRaw = getCellString(row.getCell(colPeriod), evaluator);
            PeriodInfo pi = normalizePeriod(periodRaw, defaultPeriod.periodCode);
            periodMeta.putIfAbsent(pi.periodCode, pi);

            LocalDate completedDate = parseLocalDate(row.getCell(colDate), evaluator);
            String decisionNo = getCellString(row.getCell(colDecision), evaluator);
            String status = parseCompletionStatus(statusStr, completedDate, decisionNo);
            boolean isCompleted = "COMPLETED".equals(status);

            IqaReportDetailRow dr = new IqaReportDetailRow();
            dr.rowOrder = orderCounter++;
            dr.periodCode = pi.periodCode;
            dr.reportPeriodLabel = pi.label;
            dr.reportCode = reportCode;
            dr.reportTitle = reportTitle;
            dr.reportScope = normalizeReportScope(getCellString(row.getCell(colScope), evaluator));
            dr.responsibleUnit = getCellString(row.getCell(colUnit), evaluator);
            dr.isCompleted = isCompleted;
            dr.completionStatus = status;
            dr.completedDate = completedDate;
            dr.approvalDecisionNo = decisionNo;
            dr.approvedByName = getCellString(row.getCell(colApprover), evaluator);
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
            Map<String, IqaReportSummaryRow> outMap,
            Map<String, PeriodInfo> periodMeta) {

        int headerRowIdx = 3;
        int colPeriod = 1, colTotal = 2, colCompleted = 3, colInProgress = 4, colNotStarted = 5, colNotes = -1;

        int maxScan = Math.min(10, sheet.getLastRowNum());
        for (int r = 0; r <= maxScan; r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            boolean hasTotal = false;
            boolean hasCompleted = false;
            for (int c = 0; c < row.getLastCellNum(); c++) {
                String txt = normalizeText(getCellString(row.getCell(c), evaluator));
                if (txt.contains("nam") || txt.contains("ky")) {
                    colPeriod = c;
                } else if (txt.contains("tong so")) {
                    colTotal = c;
                    hasTotal = true;
                } else if (txt.contains("da hoan thien") || txt.contains("hoan thien") && !txt.contains("ty le")) {
                    colCompleted = c;
                    hasCompleted = true;
                } else if (txt.contains("dang thuc hien")) {
                    colInProgress = c;
                } else if (txt.contains("chua thuc hien")) {
                    colNotStarted = c;
                } else if (txt.contains("ghi chu")) {
                    colNotes = c;
                }
            }
            if (hasTotal && hasCompleted) {
                headerRowIdx = r;
                break;
            }
        }

        int orderIdx = 1;
        for (int r = headerRowIdx + 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;

            String pRaw = getCellString(row.getCell(colPeriod), evaluator);
            Integer totalParsed = parseNonNegativeInt(row.getCell(colTotal), evaluator);
            Integer compParsed = parseNonNegativeInt(row.getCell(colCompleted), evaluator);
            if (pRaw.isEmpty() && totalParsed == null && compParsed == null) continue;
            if ((totalParsed == null || totalParsed <= 0) && (compParsed == null || compParsed <= 0)) continue;

            int completed = compParsed != null ? compParsed : 0;
            int inProg = Optional.ofNullable(parseNonNegativeInt(row.getCell(colInProgress), evaluator)).orElse(0);
            int total = totalParsed != null ? Math.max(totalParsed, completed + inProg) : (completed + inProg);
            int notStarted = Optional.ofNullable(parseNonNegativeInt(row.getCell(colNotStarted), evaluator))
                    .orElse(Math.max(0, total - completed - inProg));

            PeriodInfo pi = normalizePeriod(pRaw, defaultPeriod.periodCode);
            periodMeta.putIfAbsent(pi.periodCode, pi);

            IqaReportSummaryRow sr = new IqaReportSummaryRow();
            sr.rowOrder = orderIdx++;
            sr.periodCode = pi.periodCode;
            sr.reportPeriodLabel = pi.label;
            sr.totalReports = total;
            sr.completedReports = completed;
            sr.inProgressReports = inProg;
            sr.notStartedReports = Math.max(0, notStarted);
            sr.completionRate = computeRate(completed, total);
            sr.sourceMode = "EXCEL_UPLOAD";
            sr.validationStatus = "OK";
            sr.notes = colNotes >= 0 ? getCellString(row.getCell(colNotes), evaluator) : "";
            sr.fileName = fileName;
            sr.batchId = batchId;

            outMap.put(pi.periodCode, sr);
        }
    }

    private void batchInsertDetails(List<IqaReportDetailRow> details) {
        String sql =
            "INSERT INTO dbo.kpi_k604_iqa_report_details " +
            "(period_code, report_period_label, row_order, report_code, report_title, report_scope, " +
            " responsible_unit, is_completed, completion_status, completed_date, approval_decision_no, " +
            " approved_by_name, notes, batch_id, uploaded_at) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, SYSDATETIME())";

        jdbcTemplate.batchUpdate(sql, new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                IqaReportDetailRow dr = details.get(i);
                ps.setString(1, dr.periodCode);
                ps.setString(2, dr.reportPeriodLabel);
                ps.setInt(3, dr.rowOrder);
                setNullableString(ps, 4, dr.reportCode);
                ps.setString(5, dr.reportTitle);
                ps.setString(6, dr.reportScope);
                setNullableString(ps, 7, dr.responsibleUnit);
                ps.setBoolean(8, dr.isCompleted);
                ps.setString(9, dr.completionStatus);
                if (dr.completedDate != null) {
                    ps.setDate(10, Date.valueOf(dr.completedDate));
                } else {
                    ps.setNull(10, Types.DATE);
                }
                setNullableString(ps, 11, dr.approvalDecisionNo);
                setNullableString(ps, 12, dr.approvedByName);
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
                    "SELECT TOP 1 kpi_id FROM dbo.kpi_definitions WHERE kpi_code = 'K6.04' AND (is_deleted = 0 OR is_deleted IS NULL)",
                    Integer.class
                );
            } catch (Exception ignore) {}

            if (kpiId == null) {
                log.warn("KPI definition K6.04 not found in dbo.kpi_definitions; skipping kpi_data_points sync.");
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
                log.info("No matching period_id in dbo.period_instances for {}; skipping kpi_data_points sync for K6.04.", periodCode);
                return;
            }

            String checkSql = "SELECT TOP 1 data_id FROM dbo.kpi_data_points WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC";
            List<Map<String, Object>> existingRows = jdbcTemplate.queryForList(checkSql, kpiId, periodId);

            if (!existingRows.isEmpty()) {
                int dataId = ((Number) existingRows.get(0).get("data_id")).intValue();
                String updateSql = "UPDATE dbo.kpi_data_points SET actual_value = ?, updated_at = GETDATE(), notes = ?, entry_source = ?, updated_by_system = 'KpiK604Controller', is_auto_locked = 1 WHERE data_id = ?";
                jdbcTemplate.update(updateSql, actualValue, notes, entrySource, dataId);
            } else {
                String insertSql = "INSERT INTO dbo.kpi_data_points (kpi_id, period_id, actual_value, updated_at, status_id, notes, entry_source, updated_by_system, is_auto_locked) VALUES (?, ?, ?, GETDATE(), 5, ?, ?, 'KpiK604Controller', 1)";
                jdbcTemplate.update(insertSql, kpiId, periodId, actualValue, notes, entrySource);
            }

            if (kpiExtendService != null) {
                try {
                    kpiExtendService.invalidateKpisWithAssignmentsCache();
                } catch (Exception ignore) {}
            }
        } catch (Exception e) {
            log.warn("Could not sync KPI K6.04 ({}) to kpi_data_points: {}", periodCode, e.getMessage());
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

    private static class IqaReportSummaryRow {
        int rowOrder;
        String periodCode;
        String reportPeriodLabel;
        int totalReports;
        int completedReports;
        int inProgressReports;
        int notStartedReports;
        double completionRate;
        String sourceMode;
        String validationStatus;
        String notes;
        String fileName;
        String batchId;
    }

    private static class IqaReportDetailRow {
        int rowOrder;
        String periodCode;
        String reportPeriodLabel;
        String reportCode;
        String reportTitle;
        String reportScope;
        String responsibleUnit;
        boolean isCompleted;
        String completionStatus;
        LocalDate completedDate;
        String approvalDecisionNo;
        String approvedByName;
        String notes;
        String batchId;
    }
}
