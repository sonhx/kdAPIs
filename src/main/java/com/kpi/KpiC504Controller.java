package com.kpi;

import jakarta.annotation.PostConstruct;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.ss.util.CellRangeAddressList;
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
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * KpiC504Controller - REST endpoints for KPI C5.04
 * "Số báo cáo SAR được cập nhật đúng kỳ" = Tổng số báo cáo SAR đúng hạn (updated_date <= deadline_date)
 * Supports both:
 *  - Excel upload with detailed list of SAR reports (titles, programs, deadlines, updated dates, updaters)
 *  - Direct manual count entry (with optional breakdown of total / late / not updated)
 */
@RestController
@RequestMapping({"/api/kpi/c504", "/kpi/c504"})
public class KpiC504Controller {

    private static final Logger log = LoggerFactory.getLogger(KpiC504Controller.class);
    private static final boolean LONG_FORM = false;
    private static final String TEMPLATE_FILENAME = "mau_c504_bao_cao_sar_dung_ky.xlsx";
    private static final String LONG_TEMPLATE_FILENAME = "mau_c504_bao_cao_sar_dung_ky_long.xlsx";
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
        // Tables dbo.kpi_c504_sar_summary and dbo.kpi_c504_sar_details are managed via migration V62.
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

    private String normalizeSarType(String raw) {
        String norm = normalizeText(raw);
        if (norm.contains("csgd") || norm.contains("co so") || norm.contains("institution")) {
            return "CSGD";
        }
        return "CTĐT";
    }

    private double computeRate(int onTime, int total) {
        if (total <= 0) return 0.0;
        return BigDecimal.valueOf((onTime * 100.0) / total)
                .setScale(2, RoundingMode.HALF_UP)
                .doubleValue();
    }

    // -------------------------------------------------------------------------
    // 1. GET /kpi/c504/template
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
            log.error("Error downloading C5.04 template", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    private byte[] generateShortFallbackTemplateBytes() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {

            // Sheet 1: Tong hop (short form, 3 columns, no formulas)
            XSSFSheet wsSummary = wb.createSheet("Tong hop");
            wsSummary.addMergedRegion(new CellRangeAddress(0, 0, 0, 2));
            wsSummary.createRow(0).createCell(0).setCellValue("HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG");
            wsSummary.addMergedRegion(new CellRangeAddress(1, 1, 0, 2));
            wsSummary.createRow(1).createCell(0).setCellValue("Biểu mẫu nhập liệu KPI C5.04 — SỐ BÁO CÁO TỰ ĐÁNH GIÁ (SAR) ĐƯỢC CẬP NHẬT ĐÚNG KỲ");

            Row sHeader = wsSummary.createRow(3);
            String[] sHeaders = {"Năm", "Tổng số báo cáo SAR", "Số SAR đúng hạn"};
            for (int i = 0; i < sHeaders.length; i++) {
                sHeader.createCell(i).setCellValue(sHeaders[i]);
            }

            Row dataRow = wsSummary.createRow(4);
            dataRow.createCell(0).setCellValue("2026");

            DataValidationHelper dvHelper = wsSummary.getDataValidationHelper();
            DataValidationConstraint yearConstraint = dvHelper.createCustomConstraint(
                "AND(LEN(A5)=4,ISNUMBER(VALUE(A5)),VALUE(A5)>=1900,VALUE(A5)<=2999,INT(VALUE(A5))=VALUE(A5))"
            );
            DataValidation yearValidation = dvHelper.createValidation(yearConstraint, new CellRangeAddressList(4, 4, 0, 0));
            yearValidation.setErrorStyle(DataValidation.ErrorStyle.STOP);
            yearValidation.setShowErrorBox(true);
            yearValidation.createErrorBox("Định dạng Năm không hợp lệ", "Vui lòng nhập Năm theo đúng định dạng yyyy (4 chữ số, ví dụ: 2026).");
            yearValidation.createPromptBox("Định dạng Năm (yyyy)", "Chỉ nhập năm gồm 4 chữ số theo định dạng yyyy (ví dụ: 2026).");
            wsSummary.addValidationData(yearValidation);

            DataValidationConstraint intConstraint = dvHelper.createIntegerConstraint(
                DataValidationConstraint.OperatorType.GREATER_OR_EQUAL, "0", null
            );
            DataValidation intValidation = dvHelper.createValidation(intConstraint, new CellRangeAddressList(4, 4, 1, 2));
            intValidation.setErrorStyle(DataValidation.ErrorStyle.STOP);
            intValidation.setShowErrorBox(true);
            intValidation.createErrorBox("Giá trị không hợp lệ", "Chỉ được nhập số nguyên không âm (≥ 0).");
            intValidation.createPromptBox("Chỉ nhập số nguyên ≥ 0", "Vui lòng chỉ nhập số nguyên không âm (0, 1, 2...).");
            wsSummary.addValidationData(intValidation);

            // Sheet 2: Huongdan
            XSSFSheet wsInfo = wb.createSheet("Huongdan");
            wsInfo.createRow(0).createCell(0).setCellValue("HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG");
            wsInfo.createRow(1).createCell(0).setCellValue("HƯỚNG DẪN SỬ DỤNG BIỂU MẪU NHẬP LIỆU KPI C5.04 — SỐ BÁO CÁO TỰ ĐÁNH GIÁ (SAR) ĐƯỢC CẬP NHẬT ĐÚNG KỲ");
            wsInfo.createRow(4).createCell(0).setCellValue("Cột A — Năm");
            wsInfo.getRow(4).createCell(1).setCellValue("Chỉ nhập năm theo đúng định dạng yyyy (4 chữ số, ví dụ: 2026).");
            wsInfo.createRow(5).createCell(0).setCellValue("Cột B — Tổng số báo cáo SAR");
            wsInfo.getRow(5).createCell(1).setCellValue("Chỉ nhập số nguyên không âm (≥ 0).");
            wsInfo.createRow(6).createCell(0).setCellValue("Cột C — Số SAR đúng hạn");
            wsInfo.getRow(6).createCell(1).setCellValue("Chỉ nhập số nguyên không âm (≥ 0, ≤ Tổng số báo cáo SAR).");

            wb.write(out);
            return out.toByteArray();
        }
    }

    private byte[] generateFallbackTemplateBytes() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {

            // Sheet 1: Danh sach bao cao SAR
            XSSFSheet wsDetail = wb.createSheet("Danh sach bao cao SAR");
            wsDetail.addMergedRegion(new CellRangeAddress(0, 0, 0, 9));
            wsDetail.createRow(0).createCell(0).setCellValue("BIỂU MẪU KPI C5.04: DANH SÁCH BÁO CÁO TỰ ĐÁNH GIÁ (SAR) ĐƯỢC CẬP NHẬT ĐÚNG KỲ");
            wsDetail.addMergedRegion(new CellRangeAddress(1, 1, 0, 9));
            wsDetail.createRow(1).createCell(0).setCellValue("Điền danh sách báo cáo SAR, chương trình đào tạo/CSGD, hạn cập nhật theo kế hoạch, ngày cập nhật thực tế và người cập nhật.");

            Row hRow = wsDetail.createRow(3);
            String[] headers = {
                "STT", "Năm / Kỳ (*)", "Mã báo cáo SAR", "Tên báo cáo SAR (*)",
                "Tên chương trình đào tạo / CSGD (*)", "Loại báo cáo",
                "Hạn cập nhật theo kế hoạch (*)", "Ngày cập nhật thực tế",
                "Người cập nhật (*)", "Trạng thái đúng hạn"
            };
            for (int i = 0; i < headers.length; i++) {
                hRow.createCell(i).setCellValue(headers[i]);
            }
            for (int i = 1; i <= 20; i++) {
                Row r = wsDetail.createRow(3 + i);
                r.createCell(0).setCellValue(i);
            }

            // Sheet 2: Tong hop
            XSSFSheet wsSummary = wb.createSheet("Tong hop");
            wsSummary.addMergedRegion(new CellRangeAddress(0, 0, 0, 6));
            wsSummary.createRow(0).createCell(0).setCellValue("TỔNG HỢP SỐ BÁO CÁO SAR ĐƯỢC CẬP NHẬT ĐÚNG KỲ (KPI C5.04)");
            Row sHeader = wsSummary.createRow(3);
            String[] sHeaders = {
                "STT", "Năm / Kỳ (*)", "Tổng số báo cáo SAR", "Số SAR đúng hạn (C5.04)",
                "Số SAR trễ hạn", "Số SAR chưa cập nhật", "Tỷ lệ đúng hạn (%)"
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
            wsInfo.createRow(0).createCell(0).setCellValue("HƯỚNG DẪN NHẬP LIỆU BIỂU MẪU KPI C5.04 – SỐ BÁO CÁO SAR ĐƯỢC CẬP NHẬT ĐÚNG KỲ");

            wb.write(out);
            return out.toByteArray();
        }
    }

    // -------------------------------------------------------------------------
    // 2. POST /kpi/c504/upload
    // -------------------------------------------------------------------------
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<String> uploadSarTimelinessData(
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
            Map<String, List<SarDetailRow>> detailsByPeriod = new LinkedHashMap<>();
            Map<String, PeriodInfo> periodMeta = new LinkedHashMap<>();
            List<String> validationErrors = new ArrayList<>();
            Map<String, SarSummaryRow> summaryFromSheet = new LinkedHashMap<>();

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

                boolean isShortForm = (detailSheet == null);
                if (summarySheet != null) {
                    parseSummarySheet(summarySheet, evaluator, defaultPeriod, originalFilename, batchId, isShortForm, summaryFromSheet, periodMeta, validationErrors);
                }

                if (!validationErrors.isEmpty()) {
                    result.put("status", "ERROR");
                    result.put("message", String.join(" ", validationErrors.subList(0, Math.min(3, validationErrors.size()))));
                    return ResponseEntity.badRequest().body(result.toString());
                }
            }

            // Build final summaries: detail rows take priority for any period present in detailSheet
            Map<String, SarSummaryRow> finalSummaries = new LinkedHashMap<>();
            int rowIdx = 1;

            for (Map.Entry<String, List<SarDetailRow>> entry : detailsByPeriod.entrySet()) {
                String pCode = entry.getKey();
                List<SarDetailRow> rawList = entry.getValue();
                if (rawList.isEmpty()) continue;

                // Deduplicate by non-empty sar_code (or normalized program_name + sar_title) within the same period
                Set<String> seenCodes = new HashSet<>();
                Set<String> seenComposite = new HashSet<>();
                List<SarDetailRow> deduped = new ArrayList<>();
                int onTimeCount = 0;
                int lateCount = 0;
                int notUpdatedCount = 0;

                for (SarDetailRow dr : rawList) {
                    String codeKey = dr.sarCode != null ? dr.sarCode.trim().toUpperCase(Locale.ROOT) : "";
                    String compKey = normalizeText(dr.programName) + "|" + normalizeText(dr.sarTitle);
                    if (!codeKey.isEmpty()) {
                        if (!seenCodes.add(codeKey)) {
                            continue;
                        }
                    } else if (!compKey.equals("|")) {
                        if (!seenComposite.add(compKey)) {
                            continue;
                        }
                    }
                    deduped.add(dr);
                    if ("ON_TIME".equals(dr.timelinessStatus)) {
                        onTimeCount++;
                    } else if ("LATE".equals(dr.timelinessStatus)) {
                        lateCount++;
                    } else {
                        notUpdatedCount++;
                    }
                }
                entry.setValue(deduped);

                PeriodInfo pi = periodMeta.getOrDefault(pCode, defaultPeriod);
                SarSummaryRow sr = new SarSummaryRow();
                sr.rowOrder = rowIdx++;
                sr.periodCode = pCode;
                sr.reportPeriodLabel = pi.label;
                sr.totalSarReports = deduped.size();
                sr.onTimeSarCount = onTimeCount;
                sr.lateSarCount = lateCount;
                sr.notUpdatedCount = notUpdatedCount;
                sr.onTimeRate = computeRate(onTimeCount, deduped.size());
                sr.sourceMode = "EXCEL_UPLOAD";
                sr.validationStatus = "OK";
                SarSummaryRow sheetNoteRow = summaryFromSheet.get(pCode);
                sr.notes = (sheetNoteRow != null && sheetNoteRow.notes != null && !sheetNoteRow.notes.isEmpty())
                        ? sheetNoteRow.notes
                        : String.format("Tổng hợp từ %d báo cáo SAR (%d đúng hạn, %d trễ hạn, %d chưa cập nhật).",
                                sr.totalSarReports, sr.onTimeSarCount, sr.lateSarCount, sr.notUpdatedCount);
                sr.fileName = originalFilename;
                sr.batchId = batchId;

                finalSummaries.put(pCode, sr);
            }

            // Also include periods entered only in Tong hop sheet (explicit short-form rows or total/onTime > 0)
            for (Map.Entry<String, SarSummaryRow> entry : summaryFromSheet.entrySet()) {
                String pCode = entry.getKey();
                SarSummaryRow candidate = entry.getValue();
                if (!finalSummaries.containsKey(pCode) && (candidate.explicitRow || candidate.totalSarReports > 0 || candidate.onTimeSarCount > 0)) {
                    candidate.rowOrder = rowIdx++;
                    finalSummaries.put(pCode, candidate);
                }
            }

            if (finalSummaries.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", "Không tìm thấy dòng dữ liệu hợp lệ nào trong tệp Excel. Vui lòng điền ít nhất 1 báo cáo SAR ở sheet \"Danh sach bao cao SAR\" hoặc số liệu > 0 ở sheet \"Tong hop\".");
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
                Map.Entry<String, SarSummaryRow> only = finalSummaries.entrySet().iterator().next();
                return handleMultiBatchUploadC504(
                        only.getKey(), only.getValue(), detailsByPeriod.get(only.getKey()),
                        fileBytes, originalFilename, uploadedBy, uploadedByName,
                        KpiBatchLedgerService.UploadMode.parse(uploadModeParam),
                        targetBatchId, batchLabel, sourceOrgId, sourceOrgName,
                        duplicateStrategy, dryRun, confirmWarnings
                );
            }

            int totalDetailCount = 0;

            for (Map.Entry<String, SarSummaryRow> entry : finalSummaries.entrySet()) {
                String pCode = entry.getKey();
                SarSummaryRow sr = entry.getValue();

                // Replace existing summary for this period
                jdbcTemplate.update("DELETE FROM dbo.kpi_c504_sar_summary WHERE period_code = ?", pCode);
                jdbcTemplate.update(
                    "INSERT INTO dbo.kpi_c504_sar_summary " +
                    "(period_code, report_period_label, row_order, total_sar_reports, on_time_sar_count, late_sar_count, " +
                    "not_updated_count, on_time_rate, source_mode, validation_status, notes, file_name, uploaded_by, batch_id) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    sr.periodCode, sr.reportPeriodLabel, sr.rowOrder, sr.totalSarReports, sr.onTimeSarCount,
                    sr.lateSarCount, sr.notUpdatedCount, sr.onTimeRate, sr.sourceMode, sr.validationStatus,
                    sr.notes, sr.fileName, uploadedBy, sr.batchId
                );

                // Replace detail rows if present for this period
                List<SarDetailRow> pDetails = detailsByPeriod.get(pCode);
                if (pDetails != null && !pDetails.isEmpty()) {
                    jdbcTemplate.update("DELETE FROM dbo.kpi_c504_sar_details WHERE period_code = ?", pCode);
                    String insertDetailSql =
                        "INSERT INTO dbo.kpi_c504_sar_details " +
                        "(period_code, report_period_label, row_order, sar_code, sar_title, program_name, sar_type, " +
                        "deadline_date, updated_date, updated_by_name, is_on_time, timeliness_status, days_diff, notes, batch_id) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
                    jdbcTemplate.batchUpdate(insertDetailSql, new BatchPreparedStatementSetter() {
                        @Override
                        public void setValues(PreparedStatement ps, int i) throws SQLException {
                            SarDetailRow d = pDetails.get(i);
                            ps.setString(1, d.periodCode);
                            ps.setString(2, d.reportPeriodLabel);
                            ps.setInt(3, d.rowOrder);
                            setNullableString(ps, 4, d.sarCode);
                            ps.setString(5, d.sarTitle);
                            ps.setString(6, d.programName);
                            ps.setString(7, d.sarType);
                            ps.setDate(8, Date.valueOf(d.deadlineDate));
                            if (d.updatedDate != null) {
                                ps.setDate(9, Date.valueOf(d.updatedDate));
                            } else {
                                ps.setNull(9, Types.DATE);
                            }
                            setNullableString(ps, 10, d.updatedByName);
                            ps.setBoolean(11, d.isOnTime);
                            ps.setString(12, d.timelinessStatus);
                            if (d.daysDiff != null) {
                                ps.setInt(13, d.daysDiff);
                            } else {
                                ps.setNull(13, Types.INTEGER);
                            }
                            setNullableString(ps, 14, d.notes);
                            ps.setString(15, d.batchId);
                        }

                        @Override
                        public int getBatchSize() {
                            return pDetails.size();
                        }
                    });
                    totalDetailCount += pDetails.size();
                }

                String syncNote = String.format(
                    "[Từ tệp \"%s\"]: Kỳ %s có %d/%d báo cáo SAR cập nhật đúng hạn (%d trễ hạn, %d chưa cập nhật).",
                    originalFilename, sr.reportPeriodLabel, sr.onTimeSarCount, sr.totalSarReports, sr.lateSarCount, sr.notUpdatedCount
                );
                syncToKpiDataPoints(sr.periodCode, sr.reportPeriodLabel, sr.onTimeSarCount, syncNote, "EXCEL_UPLOAD");
            }

            String targetPeriod = defaultPeriod.periodCode;
            if (!finalSummaries.containsKey(targetPeriod)) {
                targetPeriod = finalSummaries.keySet().iterator().next();
            }

            JSONObject dataRes = buildDataResponse(targetPeriod);
            dataRes.put("status", "SUCCESS");
            dataRes.put("message", String.format(
                "Đã tải lên thành công %d kỳ báo cáo (%d báo cáo SAR chi tiết).",
                finalSummaries.size(), totalDetailCount
            ));
            dataRes.put("parsed_period_count", finalSummaries.size());
            dataRes.put("parsed_detail_count", totalDetailCount);
            return ResponseEntity.ok(dataRes.toString());

        } catch (Exception e) {
            log.error("Error parsing C5.04 Excel file", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi khi đọc tệp Excel C5.04: " + e.getMessage());
            return ResponseEntity.internalServerError().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 3. POST /kpi/c504/save (Direct manual count entry)
    // -------------------------------------------------------------------------
    @PostMapping(value = "/save", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> saveManualCount(@RequestBody String body) {
        JSONObject result = new JSONObject();
        try {
            JSONObject payload = new JSONObject(body);
            PeriodInfo pi = normalizePeriod(payload.optString("period", null), null);

            List<String> inputErrors = new ArrayList<>();
            Integer onTimeCount = parseStrictJsonNonNegativeInt(payload, "on_time_sar_count", inputErrors, "Số SAR đúng hạn");
            Integer totalCount = parseStrictJsonNonNegativeInt(payload, "total_sar_reports", inputErrors, "Tổng số báo cáo SAR");
            Integer lateCount = parseStrictJsonNonNegativeInt(payload, "late_sar_count", inputErrors, "Số SAR trễ hạn");
            Integer notUpdatedCount = parseStrictJsonNonNegativeInt(payload, "not_updated_count", inputErrors, "Số SAR chưa cập nhật");

            if (!inputErrors.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", String.join(" ", inputErrors));
                return ResponseEntity.badRequest().body(result.toString());
            }

            if (onTimeCount == null) {
                result.put("status", "ERROR");
                result.put("message", "Vui lòng nhập Số SAR đúng hạn.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            if (onTimeCount < 0
                    || (totalCount != null && totalCount < 0)
                    || (lateCount != null && lateCount < 0)
                    || (notUpdatedCount != null && notUpdatedCount < 0)) {
                result.put("status", "ERROR");
                result.put("message", "Số lượng báo cáo SAR không được nhỏ hơn 0.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            int finalLate = lateCount != null ? lateCount : 0;
            int finalNotUpdated = notUpdatedCount != null ? notUpdatedCount : 0;
            int finalTotal = totalCount != null ? totalCount : (onTimeCount + finalLate + finalNotUpdated);

            if (finalTotal < onTimeCount + finalLate + finalNotUpdated) {
                result.put("status", "ERROR");
                result.put("message", "Tổng số báo cáo SAR không được nhỏ hơn tổng (Đúng hạn + Trễ hạn + Chưa cập nhật).");
                return ResponseEntity.badRequest().body(result.toString());
            }
            if (notUpdatedCount == null && totalCount != null) {
                finalNotUpdated = Math.max(0, finalTotal - onTimeCount - finalLate);
            }

            double onTimeRate = computeRate(onTimeCount, finalTotal);
            String notes = payload.optString("notes", "").trim();
            Integer uploadedBy = payload.has("uploaded_by") && !payload.isNull("uploaded_by")
                    ? payload.optInt("uploaded_by") : null;
            boolean clearDetails = payload.optBoolean("clear_details", false);
            String batchId = UUID.randomUUID().toString();

            jdbcTemplate.update("DELETE FROM dbo.kpi_c504_sar_summary WHERE period_code = ?", pi.periodCode);
            if (clearDetails) {
                jdbcTemplate.update("DELETE FROM dbo.kpi_c504_sar_details WHERE period_code = ?", pi.periodCode);
            }

            String summaryNote = notes.isEmpty()
                    ? String.format("Nhập trực tiếp: %d/%d báo cáo SAR cập nhật đúng hạn.", onTimeCount, finalTotal)
                    : notes;

            jdbcTemplate.update(
                "INSERT INTO dbo.kpi_c504_sar_summary " +
                "(period_code, report_period_label, row_order, total_sar_reports, on_time_sar_count, late_sar_count, " +
                "not_updated_count, on_time_rate, source_mode, validation_status, notes, file_name, uploaded_by, batch_id) " +
                "VALUES (?, ?, 1, ?, ?, ?, ?, ?, N'MANUAL_DIRECT', N'OK', ?, N'Nhập trực tiếp', ?, ?)",
                pi.periodCode, pi.label, finalTotal, onTimeCount, finalLate, finalNotUpdated, onTimeRate,
                summaryNote, uploadedBy, batchId
            );

            String syncNote = String.format(
                "[Nhập trực tiếp]: Kỳ %s có %d/%d báo cáo SAR được cập nhật đúng hạn (%d trễ hạn, %d chưa cập nhật).",
                pi.label, onTimeCount, finalTotal, finalLate, finalNotUpdated
            );
            syncToKpiDataPoints(pi.periodCode, pi.label, onTimeCount, syncNote, "MANUAL");

            JSONObject dataRes = buildDataResponse(pi.periodCode);
            dataRes.put("status", "SUCCESS");
            dataRes.put("message", "Đã lưu số liệu KPI C5.04 thành công.");
            return ResponseEntity.ok(dataRes.toString());

        } catch (Exception e) {
            log.error("Error saving C5.04 manual count", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi lưu số liệu C5.04: " + e.getMessage());
            return ResponseEntity.internalServerError().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 4. GET /kpi/c504/data
    // -------------------------------------------------------------------------
    @GetMapping("/data")
    public ResponseEntity<String> getSarTimelinessData(
            @RequestParam(value = "period", required = false) String period) {
        try {
            PeriodInfo pi = normalizePeriod(period, null);
            JSONObject dataRes = buildDataResponse(pi.periodCode);
            dataRes.put("status", "SUCCESS");
            return ResponseEntity.ok(dataRes.toString());
        } catch (Exception e) {
            log.error("Error retrieving C5.04 data", e);
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", "Không thể tải dữ liệu C5.04: " + e.getMessage());
            return ResponseEntity.internalServerError().body(err.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 5. DELETE /kpi/c504/data
    // -------------------------------------------------------------------------
    @DeleteMapping("/data")
    public ResponseEntity<String> deleteSarTimelinessData(
            @RequestParam(value = "period") String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {
        JSONObject res = new JSONObject();
        try {
            PeriodInfo pi = normalizePeriod(period, null);
            if (batchLedgerService != null) {
                if (batchLedgerService.isPeriodApproved("C5.04", pi.periodCode)) {
                    return KpiBatchLedgerService.buildPeriodApprovedResponse("C5.04", pi.periodCode);
                }
                ensureLegacySeededC504(pi.periodCode);
                batchLedgerService.deleteAllBatches(
                        "C5.04", pi.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                        KpiShortFormController.ShortShape.COUNT, actorId, actorName,
                        "Xóa toàn bộ các đợt dữ liệu C5.04 trong kỳ"
                );
                jdbcTemplate.update("DELETE FROM dbo.kpi_c504_sar_summary WHERE period_code = ?", pi.periodCode);
                JSONObject dataRes = buildDataResponse(pi.periodCode);
                dataRes.put("status", "SUCCESS");
                dataRes.put("message", "Đã xóa toàn bộ các đợt dữ liệu C5.04 (có thể khôi phục từ Lịch sử).");
                return ResponseEntity.ok(dataRes.toString());
            }
            int deletedDetails = jdbcTemplate.update("DELETE FROM dbo.kpi_c504_sar_details WHERE period_code = ?", pi.periodCode);
            int deletedSummaries = jdbcTemplate.update("DELETE FROM dbo.kpi_c504_sar_summary WHERE period_code = ?", pi.periodCode);
            res.put("status", "SUCCESS");
            res.put("period_code", pi.periodCode);
            res.put("deleted_summaries", deletedSummaries);
            res.put("deleted_details", deletedDetails);
            return ResponseEntity.ok(res.toString());
        } catch (Exception e) {
            log.error("Error deleting C5.04 data", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi xóa dữ liệu C5.04: " + e.getMessage());
            return ResponseEntity.internalServerError().body(res.toString());
        }
    }

    @DeleteMapping(value = "/batches/{batchId}", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteSingleBatchC504(
            @PathVariable("batchId") String batchId,
            @RequestParam("period") String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {
        if (batchLedgerService == null) {
            return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        }
        PeriodInfo pi = normalizePeriod(period, null);
        if (batchLedgerService.isPeriodApproved("C5.04", pi.periodCode)) {
            return KpiBatchLedgerService.buildPeriodApprovedResponse("C5.04", pi.periodCode);
        }
        ensureLegacySeededC504(pi.periodCode);
        KpiBatchLedgerService.MutationOutcome outcome = batchLedgerService.deleteBatch(
                "C5.04", pi.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                KpiShortFormController.ShortShape.COUNT, batchId, actorId, actorName, null
        );
        if (outcome.error != null) {
            return ResponseEntity.status(404).body(new JSONObject().put("status", "ERROR").put("message", outcome.error).toString());
        }
        recomputeSummaryFromActiveBatchesC504(pi, outcome.activeBatches, actorId);
        JSONObject dataRes = buildDataResponse(pi.periodCode);
        dataRes.put("status", "SUCCESS");
        dataRes.put("operation_id", outcome.operationId);
        dataRes.put("message", outcome.activeBatches.isEmpty()
                ? "Đã xóa đợt cuối cùng của kỳ " + pi.label + "."
                : "Đã xóa đợt dữ liệu và tính lại tổng C5.04 từ " + outcome.activeBatches.size() + " đợt còn lại.");
        return ResponseEntity.ok(dataRes.toString());
    }

    @PatchMapping(value = "/batches/{batchId}", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> renameBatchC504(
            @PathVariable("batchId") String batchId,
            @RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) {
            return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        }
        PeriodInfo pi = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        boolean ok = batchLedgerService.updateBatchMetadata("C5.04", pi.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, batchId,
                body != null && body.get("batch_label") != null ? String.valueOf(body.get("batch_label")) : null,
                body != null && body.get("notes") != null ? String.valueOf(body.get("notes")) : null);
        if (!ok) return ResponseEntity.status(404).body(new JSONObject().put("status", "ERROR").put("message", "Không tìm thấy đợt dữ liệu.").toString());
        JSONObject dataRes = buildDataResponse(pi.periodCode);
        dataRes.put("status", "SUCCESS");
        return ResponseEntity.ok(dataRes.toString());
    }

    @PostMapping(value = "/batches/restore", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> restoreBatchC504(@RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) {
            return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        }
        PeriodInfo pi = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        if (batchLedgerService.isPeriodApproved("C5.04", pi.periodCode)) {
            return KpiBatchLedgerService.buildPeriodApprovedResponse("C5.04", pi.periodCode);
        }
        String opId = body != null && body.get("operation_id") != null ? String.valueOf(body.get("operation_id")) : null;
        String batchId = body != null && body.get("batch_id") != null ? String.valueOf(body.get("batch_id")) : null;
        Integer actorId = body != null && body.get("actor_id") instanceof Number ? ((Number) body.get("actor_id")).intValue() : null;
        String actorName = body != null && body.get("actor_name") != null ? String.valueOf(body.get("actor_name")) : null;
        KpiBatchLedgerService.MutationOutcome outcome = batchLedgerService.restoreBatchOrOperation(
                "C5.04", pi.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                KpiShortFormController.ShortShape.COUNT, opId, batchId, actorId, actorName
        );
        if (outcome.error != null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", outcome.error).toString());
        recomputeSummaryFromActiveBatchesC504(pi, outcome.activeBatches, actorId);
        JSONObject dataRes = buildDataResponse(pi.periodCode);
        dataRes.put("status", "SUCCESS");
        dataRes.put("operation_id", outcome.operationId);
        dataRes.put("message", "Đã khôi phục thành công dữ liệu C5.04 từ lịch sử.");
        return ResponseEntity.ok(dataRes.toString());
    }

    private String sarNaturalKey(String sarCode, String programName, String sarTitle) {
        String code = sarCode != null ? sarCode.trim().toUpperCase(Locale.ROOT) : "";
        if (!code.isEmpty()) return "CODE:" + code;
        String comp = normalizeText(programName) + "|" + normalizeText(sarTitle);
        return comp.equals("|") ? "" : ("COMP:" + comp);
    }

    private Map<String, Set<String>> loadExistingSarKeysByBatch(String pCode, List<KpiBatchLedgerService.BatchRecord> activeBatches) {
        Map<String, Set<String>> map = new LinkedHashMap<>();
        List<String> ids = KpiBatchLedgerService.extractActiveBatchIds(activeBatches);
        if (ids.isEmpty()) return map;
        Object[] args = new Object[ids.size() + 1];
        args[0] = pCode;
        for (int i = 0; i < ids.size(); i++) args[i + 1] = ids.get(i);
        try {
            for (Map<String, Object> r : jdbcTemplate.queryForList(
                    "SELECT batch_id, sar_code, program_name, sar_title FROM dbo.kpi_c504_sar_details WHERE period_code = ? AND batch_id IN ("
                            + KpiBatchLedgerService.buildInPlaceholders(ids.size()) + ")", args)) {
                String bId = Objects.toString(r.get("batch_id"), "");
                String k = sarNaturalKey(Objects.toString(r.get("sar_code"), ""), Objects.toString(r.get("program_name"), ""), Objects.toString(r.get("sar_title"), ""));
                if (!bId.isEmpty() && !k.isEmpty()) map.computeIfAbsent(bId, x -> new HashSet<>()).add(k);
            }
        } catch (Exception e) {
            log.debug("loadExistingSarKeysByBatch notice: {}", e.getMessage());
        }
        return map;
    }

    private void ensureLegacySeededC504(String periodCode) {
        if (batchLedgerService == null) return;
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT TOP 1 period_code, report_period_label, total_sar_reports, on_time_sar_count, late_sar_count, not_updated_count, "
                            + "source_mode, file_name, notes, uploaded_by, batch_id FROM dbo.kpi_c504_sar_summary WHERE period_code = ? ORDER BY id DESC",
                    periodCode);
            if (rows.isEmpty()) return;
            Map<String, Object> r = rows.get(0);
            int onTime = r.get("on_time_sar_count") instanceof Number ? ((Number) r.get("on_time_sar_count")).intValue() : 0;
            int total = r.get("total_sar_reports") instanceof Number ? ((Number) r.get("total_sar_reports")).intValue() : onTime;
            int late = r.get("late_sar_count") instanceof Number ? ((Number) r.get("late_sar_count")).intValue() : 0;
            int notUpd = r.get("not_updated_count") instanceof Number ? ((Number) r.get("not_updated_count")).intValue() : 0;
            batchLedgerService.ensureLegacyRosterSeeded(
                    "C5.04", periodCode, Objects.toString(r.get("report_period_label"), periodCode),
                    KpiSourcePrecedenceService.PROFILE_DEPT_LONG, Objects.toString(r.get("batch_id"), ""),
                    KpiShortFormController.ShortShape.COUNT, (double) onTime, null, (double) onTime, Math.max(total, 1),
                    Objects.toString(r.get("source_mode"), "EXCEL_UPLOAD"), Objects.toString(r.get("file_name"), null),
                    Objects.toString(r.get("notes"), null), r.get("uploaded_by") instanceof Number ? ((Number) r.get("uploaded_by")).intValue() : null
            );
            JSONObject m = new JSONObject();
            m.put("total_sar_reports", total).put("on_time_sar_count", onTime).put("late_sar_count", late).put("not_updated_count", notUpd);
            jdbcTemplate.update("UPDATE dbo.kpi_upload_batches SET metrics_json = ? WHERE kpi_code = N'C5.04' AND period_code = ? AND input_profile = N'DEPT_LONG' AND upload_mode = N'LEGACY_SEED' AND metrics_json IS NULL",
                    m.toString(), periodCode);
        } catch (Exception e) {
            log.debug("ensureLegacySeededC504 notice: {}", e.getMessage());
        }
    }

    private ResponseEntity<String> handleMultiBatchUploadC504(
            String pCode, SarSummaryRow sr, List<SarDetailRow> pDetails, byte[] fileBytes, String originalFilename,
            Integer uploadedBy, String uploadedByName, KpiBatchLedgerService.UploadMode requestedMode, String targetBatchId,
            String batchLabel, String sourceOrgId, String sourceOrgName, String duplicateStrategy, boolean dryRun, boolean confirmWarnings) {
        PeriodInfo pi = new PeriodInfo(pCode, sr.reportPeriodLabel);
        if (!dryRun && batchLedgerService.isPeriodApproved("C5.04", pCode)) {
            return KpiBatchLedgerService.buildPeriodApprovedResponse("C5.04", pCode);
        }
        ensureLegacySeededC504(pCode);
        List<KpiBatchLedgerService.BatchRecord> activeBatches = batchLedgerService.listBatches("C5.04", pCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, false);
        boolean skipDuplicates = !"KEEP_NEW".equalsIgnoreCase(duplicateStrategy);
        KpiBatchLedgerService.RosterOverlapResult overlap = null;
        List<SarDetailRow> effectiveDetails = pDetails != null ? new ArrayList<>(pDetails) : Collections.emptyList();

        if (!effectiveDetails.isEmpty() && !activeBatches.isEmpty() && requestedMode != KpiBatchLedgerService.UploadMode.REPLACE_ALL) {
            Map<String, String> incomingKeys = new LinkedHashMap<>();
            for (SarDetailRow d : effectiveDetails) {
                String k = sarNaturalKey(d.sarCode, d.programName, d.sarTitle);
                if (!k.isEmpty()) incomingKeys.put(k, d.sarCode != null && !d.sarCode.isEmpty() ? d.sarCode : d.sarTitle);
            }
            String excludeId = requestedMode == KpiBatchLedgerService.UploadMode.REPLACE_BATCH ? targetBatchId : null;
            overlap = KpiBatchLedgerService.detectRosterOverlap(incomingKeys, loadExistingSarKeysByBatch(pCode, activeBatches), activeBatches, excludeId);
        }

        int effTotal = sr.totalSarReports, effOnTime = sr.onTimeSarCount, effLate = sr.lateSarCount, effNotUpd = sr.notUpdatedCount;
        if (overlap != null && overlap.duplicateCount > 0 && skipDuplicates && (requestedMode == null || requestedMode == KpiBatchLedgerService.UploadMode.APPEND)) {
            List<SarDetailRow> filtered = new ArrayList<>();
            int ot = 0, lt = 0, nu = 0;
            for (SarDetailRow d : effectiveDetails) {
                if (!overlap.duplicateKeys.contains(sarNaturalKey(d.sarCode, d.programName, d.sarTitle))) {
                    filtered.add(d);
                    if ("ON_TIME".equals(d.timelinessStatus)) ot++; else if ("LATE".equals(d.timelinessStatus)) lt++; else nu++;
                }
            }
            effectiveDetails = filtered;
            effTotal = filtered.size(); effOnTime = ot; effLate = lt; effNotUpd = nu;
        }

        JSONObject metrics = new JSONObject();
        metrics.put("total_sar_reports", effTotal).put("on_time_sar_count", effOnTime).put("late_sar_count", effLate).put("not_updated_count", effNotUpd);

        KpiBatchLedgerService.IncomingBatch incoming = new KpiBatchLedgerService.IncomingBatch();
        incoming.kpiCode = "C5.04"; incoming.periodCode = pCode; incoming.reportPeriodLabel = sr.reportPeriodLabel;
        incoming.inputProfile = KpiSourcePrecedenceService.PROFILE_DEPT_LONG; incoming.shortShape = KpiShortFormController.ShortShape.COUNT;
        incoming.numerator = (double) effOnTime; incoming.computedValue = (double) effOnTime;
        incoming.rowCount = Math.max(effectiveDetails.size(), 1); incoming.metricsJson = metrics.toString();
        incoming.sourceMode = "EXCEL_UPLOAD"; incoming.batchLabel = batchLabel; incoming.sourceOrgId = sourceOrgId;
        incoming.sourceOrgName = sourceOrgName; incoming.fileName = originalFilename;
        incoming.fileSha256 = KpiBatchLedgerService.computeSha256(fileBytes); incoming.notes = sr.notes;
        incoming.uploadedBy = uploadedBy; incoming.uploadedByName = uploadedByName;

        KpiBatchLedgerService.PreviewReport preview = batchLedgerService.evaluatePreview(incoming, requestedMode, targetBatchId, activeBatches);
        if (overlap != null && overlap.duplicateCount > 0 && (requestedMode == null || requestedMode == KpiBatchLedgerService.UploadMode.APPEND)) {
            KpiBatchLedgerService.attachRosterOverlapWarning(preview, overlap, "báo cáo SAR");
        }
        if (dryRun) return KpiBatchLedgerService.buildPreviewResponse("C5.04", pCode, sr.reportPeriodLabel, "báo cáo", batchLedgerService.isPeriodApproved("C5.04", pCode), preview);
        if (preview.requiresModeSelection) return KpiBatchLedgerService.buildModeRequiredResponse(pCode, activeBatches.size(), preview);
        if (preview.hasHardErrors()) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", preview.hardErrors.get(0).message).put("preview", KpiBatchLedgerService.previewToJson(preview)).toString());
        if (preview.hasWarnings() && !confirmWarnings) return KpiBatchLedgerService.buildWarningsConflictResponse(pCode, preview);

        List<String> ackCodes = new ArrayList<>();
        for (KpiBatchLedgerService.GuardrailIssue w : preview.warnings) ackCodes.add(w.code);
        KpiBatchLedgerService.CommitOutcome committed = batchLedgerService.commitBatch(incoming, preview.effectiveMode, targetBatchId, ackCodes);
        String committedBatchId = committed.createdBatch.batchId;

        if (!effectiveDetails.isEmpty()) {
            final List<SarDetailRow> rowsToInsert = effectiveDetails;
            String insertDetailSql = "INSERT INTO dbo.kpi_c504_sar_details " +
                "(period_code, report_period_label, row_order, sar_code, sar_title, program_name, sar_type, " +
                "deadline_date, updated_date, updated_by_name, is_on_time, timeliness_status, days_diff, notes, batch_id) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
            jdbcTemplate.batchUpdate(insertDetailSql, new BatchPreparedStatementSetter() {
                @Override
                public void setValues(PreparedStatement ps, int i) throws SQLException {
                    SarDetailRow d = rowsToInsert.get(i);
                    ps.setString(1, d.periodCode); ps.setString(2, d.reportPeriodLabel); ps.setInt(3, d.rowOrder);
                    setNullableString(ps, 4, d.sarCode); ps.setString(5, d.sarTitle); ps.setString(6, d.programName); ps.setString(7, d.sarType);
                    ps.setDate(8, Date.valueOf(d.deadlineDate));
                    if (d.updatedDate != null) ps.setDate(9, Date.valueOf(d.updatedDate)); else ps.setNull(9, Types.DATE);
                    setNullableString(ps, 10, d.updatedByName); ps.setBoolean(11, d.isOnTime); ps.setString(12, d.timelinessStatus);
                    if (d.daysDiff != null) ps.setInt(13, d.daysDiff); else ps.setNull(13, Types.INTEGER);
                    setNullableString(ps, 14, d.notes); ps.setString(15, committedBatchId);
                }
                @Override public int getBatchSize() { return rowsToInsert.size(); }
            });
        }

        recomputeSummaryFromActiveBatchesC504(pi, committed.activeBatches, uploadedBy);
        JSONObject dataRes = buildDataResponse(pCode);
        dataRes.put("status", "SUCCESS").put("operation_id", committed.operationId).put("upload_mode", committed.uploadMode.name())
                .put("active_batch_count", committed.activeBatches.size())
                .put("message", committed.activeBatches.size() > 1
                        ? String.format("Đã cập nhật Đợt #%d cho C5.04 (tổng hợp %d đợt = %d báo cáo SAR đúng hạn).", committed.createdBatch.batchNo, committed.activeBatches.size(), (int) Math.round(committed.aggregate.computedValue))
                        : String.format("Đã tải lên thành công dữ liệu C5.04 (%d báo cáo SAR đúng hạn).", effOnTime));
        return ResponseEntity.ok(dataRes.toString());
    }

    private void recomputeSummaryFromActiveBatchesC504(PeriodInfo pi, List<KpiBatchLedgerService.BatchRecord> activeBatches, Integer actorId) {
        jdbcTemplate.update("DELETE FROM dbo.kpi_c504_sar_summary WHERE period_code = ?", pi.periodCode);
        if (activeBatches == null || activeBatches.isEmpty()) return;
        int total = 0, onTime = 0, late = 0, notUpd = 0;
        for (KpiBatchLedgerService.BatchRecord b : activeBatches) {
            int bOnTime = b.numerator != null ? (int) Math.round(b.numerator) : 0;
            int bTotal = bOnTime, bLate = 0, bNotUpd = 0;
            if (b.metricsJson != null && !b.metricsJson.isEmpty()) {
                try {
                    JSONObject m = new JSONObject(b.metricsJson);
                    bTotal = m.optInt("total_sar_reports", bOnTime);
                    bOnTime = m.optInt("on_time_sar_count", bOnTime);
                    bLate = m.optInt("late_sar_count", 0);
                    bNotUpd = m.optInt("not_updated_count", 0);
                } catch (Exception ignore) {}
            }
            total += bTotal; onTime += bOnTime; late += bLate; notUpd += bNotUpd;
        }
        double rate = computeRate(onTime, total);
        KpiBatchLedgerService.BatchRecord latest = activeBatches.get(activeBatches.size() - 1);
        String fileSummary = activeBatches.size() == 1 ? (latest.fileName != null ? latest.fileName : "Excel") : (activeBatches.size() + " đợt dữ liệu");
        String note = activeBatches.size() > 1
                ? String.format("Tổng hợp từ %d đợt (%d/%d báo cáo SAR đúng hạn).", activeBatches.size(), onTime, total)
                : (latest.notes != null ? latest.notes : "");
        jdbcTemplate.update(
                "INSERT INTO dbo.kpi_c504_sar_summary " +
                "(period_code, report_period_label, row_order, total_sar_reports, on_time_sar_count, late_sar_count, " +
                "not_updated_count, on_time_rate, source_mode, validation_status, notes, file_name, uploaded_by, batch_id) " +
                "VALUES (?, ?, 1, ?, ?, ?, ?, ?, ?, N'OK', ?, ?, ?, ?)",
                pi.periodCode, pi.label, total, onTime, late, notUpd, rate,
                latest.sourceMode != null ? latest.sourceMode : "EXCEL_UPLOAD", note, fileSummary, actorId, latest.batchId
        );
        String syncNote = activeBatches.size() > 1
                ? String.format("[Tổng hợp từ %d đợt]: Kỳ %s có %d/%d báo cáo SAR cập nhật đúng hạn (%d trễ hạn, %d chưa cập nhật).", activeBatches.size(), pi.label, onTime, total, late, notUpd)
                : String.format("[Từ tệp \"%s\"]: Kỳ %s có %d/%d báo cáo SAR cập nhật đúng hạn (%d trễ hạn, %d chưa cập nhật).", fileSummary, pi.label, onTime, total, late, notUpd);
        syncToKpiDataPoints(pi.periodCode, pi.label, onTime, syncNote, "EXCEL_UPLOAD");
    }

    // -------------------------------------------------------------------------
    // Helpers: Sheet detection & parsing
    // -------------------------------------------------------------------------
    private Sheet findDetailSheet(Workbook workbook) {
        for (int i = 0; i < workbook.getNumberOfSheets(); i++) {
            Sheet s = workbook.getSheetAt(i);
            String name = normalizeText(s.getSheetName());
            if (name.contains("huong dan") || name.contains("huongdan") || name.contains("guide")
                    || name.contains("tong hop") || name.contains("summary")) {
                continue;
            }
            if (name.contains("danh sach") || name.contains("bao cao") || name.contains("sar") || name.contains("chi tiet")) {
                return s;
            }
        }
        if (workbook.getNumberOfSheets() > 0) {
            Sheet first = workbook.getSheetAt(0);
            String name = normalizeText(first.getSheetName());
            if (!name.contains("huong dan") && !name.contains("huongdan") && !name.contains("guide")
                    && !name.contains("tong hop") && !name.contains("summary")
                    && hasHeaderMatching(first, "ten bao cao", "chuong trinh", "han cap nhat")) {
                return first;
            }
        }
        return null;
    }

    private Sheet findSummarySheet(Workbook workbook, Sheet detailSheet) {
        for (int i = 0; i < workbook.getNumberOfSheets(); i++) {
            Sheet s = workbook.getSheetAt(i);
            if (s == detailSheet) continue;
            String name = normalizeText(s.getSheetName());
            if (name.contains("huong dan") || name.contains("huongdan") || name.contains("guide")) continue;
            if (name.contains("tong hop") || name.contains("summary")) {
                return s;
            }
        }
        return null;
    }

    private boolean hasHeaderMatching(Sheet sheet, String... keywords) {
        for (int r = 0; r <= Math.min(12, sheet.getLastRowNum()); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            StringBuilder sb = new StringBuilder();
            for (int c = 0; c < Math.min(15, row.getLastCellNum()); c++) {
                Cell cell = row.getCell(c);
                if (cell != null) sb.append(" ").append(normalizeText(cell.toString()));
            }
            String line = sb.toString();
            for (String kw : keywords) {
                if (line.contains(kw)) return true;
            }
        }
        return false;
    }

    private void parseDetailSheet(
            Sheet sheet,
            FormulaEvaluator evaluator,
            PeriodInfo defaultPeriod,
            String batchId,
            Map<String, List<SarDetailRow>> detailsByPeriod,
            Map<String, PeriodInfo> periodMeta,
            List<String> validationErrors) {

        int headerRowIdx = -1;
        int colStt = 0;
        int colPeriod = 1;
        int colCode = 2;
        int colTitle = 3;
        int colProgram = 4;
        int colType = 5;
        int colDeadline = 6;
        int colUpdatedDate = 7;
        int colUpdatedBy = 8;
        int colNotes = -1;

        for (int r = 0; r <= Math.min(15, sheet.getLastRowNum()); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            boolean hasTitleCol = false;
            boolean hasSecondaryCol = false;
            for (int c = 0; c < Math.min(15, row.getLastCellNum()); c++) {
                String txt = normalizeText(getCellString(row.getCell(c), evaluator));
                if (txt.contains("ten bao cao") || txt.contains("sar")) {
                    hasTitleCol = true;
                } else if (txt.contains("chuong trinh") || txt.contains("han cap nhat") || txt.contains("nguoi cap nhat")) {
                    hasSecondaryCol = true;
                }
            }
            if (hasTitleCol && hasSecondaryCol) {
                headerRowIdx = r;
                for (int c = 0; c < Math.min(15, row.getLastCellNum()); c++) {
                    String h = normalizeText(getCellString(row.getCell(c), evaluator));
                    if (h.equals("stt")) colStt = c;
                    else if (h.contains("nam") || h.contains("ky")) colPeriod = c;
                    else if (h.contains("ma bao cao") || h.contains("ma sar")) colCode = c;
                    else if (h.contains("ten bao cao") || h.contains("tieu de")) colTitle = c;
                    else if (h.contains("chuong trinh") || h.contains("csgd") || h.contains("ctdt")) colProgram = c;
                    else if (h.contains("loai")) colType = c;
                    else if (h.contains("han cap nhat") || h.contains("deadline") || h.contains("ke hoach")) colDeadline = c;
                    else if (h.contains("ngay cap nhat") || h.contains("thuc te") || h.contains("updated at")) colUpdatedDate = c;
                    else if (h.contains("nguoi cap nhat") || h.contains("updated by") || h.contains("phu trach")) colUpdatedBy = c;
                    else if (h.contains("ghi chu")) colNotes = c;
                }
                break;
            }
        }

        if (headerRowIdx < 0) headerRowIdx = 3;

        for (int r = headerRowIdx + 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;

            String sarTitle = getCellString(row.getCell(colTitle), evaluator);
            String programName = getCellString(row.getCell(colProgram), evaluator);
            String sarCode = getCellString(row.getCell(colCode), evaluator);

            if (sarTitle.isEmpty() && programName.isEmpty() && sarCode.isEmpty()) {
                continue;
            }

            LocalDate deadlineDate = parseLocalDate(row.getCell(colDeadline), evaluator);
            if (deadlineDate == null) {
                validationErrors.add(String.format(
                    "Dòng %d (\"%s\"): thiếu hoặc sai định dạng 'Hạn cập nhật theo kế hoạch' (dd/MM/yyyy).",
                    r + 1, !sarTitle.isEmpty() ? sarTitle : programName
                ));
                continue;
            }

            LocalDate updatedDate = parseLocalDate(row.getCell(colUpdatedDate), evaluator);
            String rawPeriod = getCellString(row.getCell(colPeriod), evaluator);
            PeriodInfo pi = rawPeriod.isEmpty() ? defaultPeriod : normalizePeriod(rawPeriod, defaultPeriod.periodCode);
            periodMeta.putIfAbsent(pi.periodCode, pi);

            Integer sttVal = parseNonNegativeInt(row.getCell(colStt), evaluator);

            SarDetailRow dr = new SarDetailRow();
            dr.rowOrder = sttVal != null ? sttVal : (r - headerRowIdx);
            dr.periodCode = pi.periodCode;
            dr.reportPeriodLabel = pi.label;
            dr.sarCode = sarCode;
            dr.sarTitle = !sarTitle.isEmpty() ? sarTitle : ("Báo cáo SAR - " + programName);
            dr.programName = !programName.isEmpty() ? programName : dr.sarTitle;
            dr.sarType = normalizeSarType(getCellString(row.getCell(colType), evaluator));
            dr.deadlineDate = deadlineDate;
            dr.updatedDate = updatedDate;
            dr.updatedByName = getCellString(row.getCell(colUpdatedBy), evaluator);
            dr.notes = colNotes >= 0 ? getCellString(row.getCell(colNotes), evaluator) : "";
            dr.batchId = batchId;

            if (updatedDate == null) {
                dr.isOnTime = false;
                dr.timelinessStatus = "NOT_UPDATED";
                dr.daysDiff = null;
            } else {
                int diff = (int) ChronoUnit.DAYS.between(updatedDate, deadlineDate);
                dr.daysDiff = diff;
                dr.isOnTime = diff >= 0;
                dr.timelinessStatus = dr.isOnTime ? "ON_TIME" : "LATE";
            }

            detailsByPeriod.computeIfAbsent(pi.periodCode, k -> new ArrayList<>()).add(dr);
        }
    }

    private void parseSummarySheet(
            Sheet sheet,
            FormulaEvaluator evaluator,
            PeriodInfo defaultPeriod,
            String originalFilename,
            String batchId,
            boolean isShortForm,
            Map<String, SarSummaryRow> summaryFromSheet,
            Map<String, PeriodInfo> periodMeta,
            List<String> validationErrors) {

        int headerRowIdx = -1;
        int colPeriod = 0;
        int colTotal = 1;
        int colOnTime = 2;
        int colLate = -1;
        int colNotUpdated = -1;
        int colNote = -1;
        boolean strictYearHeader = true;

        for (int r = 0; r <= Math.min(15, sheet.getLastRowNum()); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            int foundPeriodCol = -1;
            int foundMetricCol = -1;
            for (int c = 0; c < Math.min(12, row.getLastCellNum()); c++) {
                String txt = normalizeText(getCellString(row.getCell(c), evaluator));
                if (txt.isEmpty()) continue;
                if (foundPeriodCol < 0 && (txt.contains("nam") || txt.contains("ky"))) {
                    foundPeriodCol = c;
                } else if (foundMetricCol < 0 && (txt.contains("dung han") || txt.contains("tong so bao cao") || txt.contains("tong"))) {
                    foundMetricCol = c;
                }
            }
            if (foundPeriodCol >= 0 && foundMetricCol >= 0) {
                headerRowIdx = r;
                colPeriod = foundPeriodCol;
                colTotal = -1;
                colOnTime = -1;
                colLate = -1;
                colNotUpdated = -1;
                colNote = -1;
                String periodHeaderNorm = normalizeText(getCellString(row.getCell(foundPeriodCol), evaluator));
                strictYearHeader = !periodHeaderNorm.contains("ky");
                for (int c = 0; c < Math.min(12, row.getLastCellNum()); c++) {
                    String h = normalizeText(getCellString(row.getCell(c), evaluator));
                    if (h.contains("nam") || h.contains("ky")) colPeriod = c;
                    else if (h.contains("tong")) colTotal = c;
                    else if (h.contains("dung han") && !h.contains("ty le")) colOnTime = c;
                    else if (h.contains("tre han")) colLate = c;
                    else if (h.contains("chua cap nhat")) colNotUpdated = c;
                    else if (h.contains("ghi chu")) colNote = c;
                }
                if (colTotal < 0) colTotal = 1;
                if (colOnTime < 0) colOnTime = 2;
                break;
            }
        }

        if (headerRowIdx < 0) headerRowIdx = 3;

        for (int r = headerRowIdx + 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;

            String firstCellNorm = normalizeText(getCellString(row.getCell(0), evaluator));
            if (firstCellNorm.startsWith("ghi chu") || firstCellNorm.startsWith("luu y")) {
                break;
            }

            String rawPeriod = colPeriod >= 0 ? getCellString(row.getCell(colPeriod), evaluator) : "";
            Cell totalCell = colTotal >= 0 ? row.getCell(colTotal) : null;
            Cell onTimeCell = colOnTime >= 0 ? row.getCell(colOnTime) : null;
            boolean totalBlank = isCellBlank(totalCell, evaluator);
            boolean onTimeBlank = isCellBlank(onTimeCell, evaluator);

            if (rawPeriod.isEmpty() && totalBlank && onTimeBlank) continue;
            if (isShortForm && totalBlank && onTimeBlank) continue;

            if (isShortForm || strictYearHeader) {
                if (!isValidStrictYear(rawPeriod)) {
                    validationErrors.add("Dòng " + (r + 1) + ": Năm \"" + rawPeriod + "\" không hợp lệ. Vui lòng nhập đúng định dạng yyyy (ví dụ: 2026).");
                    continue;
                }
            } else if (rawPeriod.isEmpty()) {
                continue;
            }

            Integer totalCount = parseStrictNonNegativeInt(totalCell, evaluator);
            Integer onTimeCount = parseStrictNonNegativeInt(onTimeCell, evaluator);
            Integer lateCount = colLate >= 0 ? parseStrictNonNegativeInt(row.getCell(colLate), evaluator) : null;
            Integer notUpdatedCount = colNotUpdated >= 0 ? parseStrictNonNegativeInt(row.getCell(colNotUpdated), evaluator) : null;
            String notes = colNote >= 0 ? getCellString(row.getCell(colNote), evaluator) : "";

            if (isShortForm) {
                int errsBefore = validationErrors.size();
                if (totalBlank || totalCount == null) {
                    validationErrors.add("Dòng " + (r + 1) + ": \"Tổng số báo cáo SAR\" phải là số nguyên không âm (≥ 0).");
                }
                if (onTimeBlank || onTimeCount == null) {
                    validationErrors.add("Dòng " + (r + 1) + ": \"Số SAR đúng hạn\" phải là số nguyên không âm (≥ 0).");
                }
                if (totalCount != null && onTimeCount != null && onTimeCount > totalCount) {
                    validationErrors.add("Dòng " + (r + 1) + ": \"Số SAR đúng hạn\" (" + onTimeCount + ") không được lớn hơn \"Tổng số báo cáo SAR\" (" + totalCount + ").");
                }
                if (validationErrors.size() > errsBefore) continue;
            } else {
                boolean hasRowErr = false;
                if (!totalBlank && totalCell != null && totalCell.getCellType() != CellType.FORMULA && totalCount == null) {
                    validationErrors.add("Dòng " + (r + 1) + ": \"Tổng số báo cáo SAR\" phải là số nguyên không âm (≥ 0).");
                    hasRowErr = true;
                }
                if (!onTimeBlank && onTimeCell != null && onTimeCell.getCellType() != CellType.FORMULA && onTimeCount == null) {
                    validationErrors.add("Dòng " + (r + 1) + ": \"Số SAR đúng hạn\" phải là số nguyên không âm (≥ 0).");
                    hasRowErr = true;
                }
                if (hasRowErr) continue;
            }

            int ot = onTimeCount != null ? onTimeCount : 0;
            int lt = lateCount != null ? lateCount : 0;
            int tot = totalCount != null ? totalCount : (ot + lt + (notUpdatedCount != null ? notUpdatedCount : 0));
            int nu = notUpdatedCount != null
                    ? notUpdatedCount
                    : (colNotUpdated < 0 && tot >= ot + lt ? tot - ot - lt : 0);

            PeriodInfo pi = normalizePeriod(rawPeriod, defaultPeriod.periodCode);
            periodMeta.putIfAbsent(pi.periodCode, pi);

            SarSummaryRow sr = new SarSummaryRow();
            sr.periodCode = pi.periodCode;
            sr.reportPeriodLabel = pi.label;
            sr.totalSarReports = tot;
            sr.onTimeSarCount = ot;
            sr.lateSarCount = lt;
            sr.notUpdatedCount = nu;
            sr.onTimeRate = computeRate(ot, tot);
            sr.sourceMode = "EXCEL_UPLOAD";
            sr.validationStatus = "OK";
            sr.notes = notes;
            sr.fileName = originalFilename;
            sr.batchId = batchId;
            sr.explicitRow = isShortForm;

            summaryFromSheet.put(pi.periodCode, sr);
        }
    }

    private JSONObject buildDataResponse(String targetPeriod) {
        JSONObject res = new JSONObject();
        res.put("kpi_code", "C5.04");
        res.put("active_period", targetPeriod);

        List<Map<String, Object>> dbRows = jdbcTemplate.queryForList(
            "SELECT id, period_code, report_period_label, row_order, total_sar_reports, on_time_sar_count, " +
            "late_sar_count, not_updated_count, on_time_rate, source_mode, validation_status, notes, file_name, batch_id, uploaded_at " +
            "FROM dbo.kpi_c504_sar_summary ORDER BY report_period_label ASC, id ASC"
        );

        JSONArray rowsArr = new JSONArray();
        JSONObject activeRow = null;
        JSONObject latestRow = null;
        String latestFileName = null;
        String latestUploadedAt = null;
        String latestBatchId = null;

        PeriodInfo targetInfo = normalizePeriod(targetPeriod, null);

        for (Map<String, Object> row : dbRows) {
            JSONObject jo = new JSONObject();
            String pCode = Objects.toString(row.get("period_code"), "");
            String label = Objects.toString(row.get("report_period_label"), "");
            int totalSar = row.get("total_sar_reports") != null ? ((Number) row.get("total_sar_reports")).intValue() : 0;
            int onTime = row.get("on_time_sar_count") != null ? ((Number) row.get("on_time_sar_count")).intValue() : 0;
            int late = row.get("late_sar_count") != null ? ((Number) row.get("late_sar_count")).intValue() : 0;
            int notUpdated = row.get("not_updated_count") != null ? ((Number) row.get("not_updated_count")).intValue() : 0;
            double rate = row.get("on_time_rate") != null ? ((Number) row.get("on_time_rate")).doubleValue() : computeRate(onTime, totalSar);

            jo.put("id", row.get("id"));
            jo.put("period_code", pCode);
            jo.put("report_period_label", label);
            jo.put("row_order", row.get("row_order"));
            jo.put("total_sar_reports", totalSar);
            jo.put("on_time_sar_count", onTime);
            jo.put("late_sar_count", late);
            jo.put("not_updated_count", notUpdated);
            jo.put("on_time_rate", rate);
            jo.put("source_mode", Objects.toString(row.get("source_mode"), "EXCEL_UPLOAD"));
            jo.put("validation_status", Objects.toString(row.get("validation_status"), "OK"));
            jo.put("notes", Objects.toString(row.get("notes"), ""));
            jo.put("file_name", Objects.toString(row.get("file_name"), ""));
            jo.put("batch_id", Objects.toString(row.get("batch_id"), ""));
            jo.put("uploaded_at", row.get("uploaded_at") != null ? row.get("uploaded_at").toString() : "");
            rowsArr.put(jo);

            if (pCode.equalsIgnoreCase(targetPeriod) || pCode.equalsIgnoreCase(targetInfo.periodCode)
                    || (!label.isEmpty() && targetPeriod.contains(label))) {
                activeRow = jo;
            }
            latestRow = jo;
            latestFileName = jo.optString("file_name", null);
            latestUploadedAt = jo.optString("uploaded_at", null);
            latestBatchId = jo.optString("batch_id", null);
        }

        JSONObject selected = activeRow != null ? activeRow : latestRow;
        res.put("rows", rowsArr);

        JSONArray detailsArr = new JSONArray();
        if (selected != null) {
            int onTimeVal = selected.getInt("on_time_sar_count");
            int totalVal = selected.getInt("total_sar_reports");
            int lateVal = selected.getInt("late_sar_count");
            int notUpdVal = selected.getInt("not_updated_count");
            String pCode = selected.getString("period_code");
            String label = selected.getString("report_period_label");
            String srcMode = selected.optString("source_mode", "EXCEL_UPLOAD");

            res.put("active_row", selected);
            res.put("active_report_label", label);
            res.put("active_value", onTimeVal);
            String prefix = "MANUAL_DIRECT".equalsIgnoreCase(srcMode)
                    ? "Nhập trực tiếp"
                    : ("Từ tệp \"" + selected.optString("file_name", "Excel") + "\"");
            String calcNote = String.format(
                "[%s]: Kỳ %s có %d/%d báo cáo SAR cập nhật đúng hạn (%d trễ hạn, %d chưa cập nhật).",
                prefix, label, onTimeVal, totalVal, lateVal, notUpdVal
            );
            res.put("calc_note", calcNote);

            List<KpiBatchLedgerService.BatchRecord> activeLedgerBatches = Collections.emptyList();
            if (batchLedgerService != null) {
                ensureLegacySeededC504(pCode);
                activeLedgerBatches = batchLedgerService.appendBatchFieldsToDataResponse(res, "C5.04", pCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG);
            }
            List<Map<String, Object>> detailRows;
            List<String> activeIds = KpiBatchLedgerService.extractActiveBatchIds(activeLedgerBatches);
            if (batchLedgerService != null && !activeIds.isEmpty()) {
                Object[] args = new Object[activeIds.size() + 1];
                args[0] = pCode;
                for (int i = 0; i < activeIds.size(); i++) args[i + 1] = activeIds.get(i);
                detailRows = jdbcTemplate.queryForList(
                    "SELECT TOP 500 id, period_code, report_period_label, row_order, sar_code, sar_title, " +
                    "program_name, sar_type, deadline_date, updated_date, updated_by_name, is_on_time, timeliness_status, days_diff, notes " +
                    "FROM dbo.kpi_c504_sar_details WHERE period_code = ? AND batch_id IN ("
                    + KpiBatchLedgerService.buildInPlaceholders(activeIds.size()) + ") ORDER BY row_order ASC, id ASC",
                    args
                );
            } else {
                detailRows = jdbcTemplate.queryForList(
                    "SELECT TOP 500 id, period_code, report_period_label, row_order, sar_code, sar_title, " +
                    "program_name, sar_type, deadline_date, updated_date, updated_by_name, is_on_time, timeliness_status, days_diff, notes " +
                    "FROM dbo.kpi_c504_sar_details WHERE period_code = ? ORDER BY row_order ASC, id ASC",
                    pCode
                );
            }

            for (Map<String, Object> d : detailRows) {
                JSONObject dj = new JSONObject();
                dj.put("id", d.get("id"));
                dj.put("period_code", Objects.toString(d.get("period_code"), ""));
                dj.put("report_period_label", Objects.toString(d.get("report_period_label"), ""));
                dj.put("row_order", d.get("row_order"));
                dj.put("sar_code", Objects.toString(d.get("sar_code"), ""));
                dj.put("sar_title", Objects.toString(d.get("sar_title"), ""));
                dj.put("program_name", Objects.toString(d.get("program_name"), ""));
                dj.put("sar_type", Objects.toString(d.get("sar_type"), "CTĐT"));
                dj.put("deadline_date", formatSqlDate(d.get("deadline_date")));
                dj.put("updated_date", formatSqlDate(d.get("updated_date")));
                dj.put("updated_by_name", Objects.toString(d.get("updated_by_name"), ""));
                boolean isOnTime = d.get("is_on_time") instanceof Boolean
                        ? (Boolean) d.get("is_on_time")
                        : (d.get("is_on_time") instanceof Number && ((Number) d.get("is_on_time")).intValue() != 0);
                dj.put("is_on_time", isOnTime);
                dj.put("timeliness_status", Objects.toString(d.get("timeliness_status"), "NOT_UPDATED"));
                dj.put("days_diff", d.get("days_diff") != null ? ((Number) d.get("days_diff")).intValue() : JSONObject.NULL);
                dj.put("notes", Objects.toString(d.get("notes"), ""));
                detailsArr.put(dj);
            }
        } else {
            res.put("active_value", JSONObject.NULL);
            if (batchLedgerService != null) {
                batchLedgerService.appendBatchFieldsToDataResponse(res, "C5.04", targetInfo.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG);
            }
        }
        res.put("details", detailsArr);

        if (latestFileName != null && !latestFileName.isEmpty()) res.put("file_name", latestFileName);
        if (latestUploadedAt != null && !latestUploadedAt.isEmpty()) res.put("uploaded_at", latestUploadedAt);
        if (latestBatchId != null && !latestBatchId.isEmpty()) res.put("batch_id", latestBatchId);

        return res;
    }

    private String formatSqlDate(Object val) {
        if (val == null) return "";
        if (val instanceof java.sql.Date sqlDate) {
            return sqlDate.toLocalDate().format(DISPLAY_DATE_FMT);
        }
        if (val instanceof LocalDate ld) {
            return ld.format(DISPLAY_DATE_FMT);
        }
        String s = val.toString().trim();
        if (s.length() >= 10) {
            try {
                return LocalDate.parse(s.substring(0, 10)).format(DISPLAY_DATE_FMT);
            } catch (Exception ignore) {}
        }
        return s;
    }

    private void syncToKpiDataPoints(String periodCode, String reportLabel, int actualValue, String notes, String entrySource) {
        try {
            Integer kpiId = null;
            try {
                kpiId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 kpi_id FROM dbo.kpi_definitions WHERE kpi_code = 'C5.04' AND (is_deleted = 0 OR is_deleted IS NULL)",
                    Integer.class
                );
            } catch (Exception ignore) {}

            if (kpiId == null) {
                log.warn("KPI definition C5.04 not found in dbo.kpi_definitions; skipping kpi_data_points sync.");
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
                log.info("No matching period_id in dbo.period_instances for {}; skipping kpi_data_points sync for C5.04.", periodCode);
                return;
            }

            String checkSql = "SELECT TOP 1 data_id FROM dbo.kpi_data_points WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC";
            List<Map<String, Object>> existingRows = jdbcTemplate.queryForList(checkSql, kpiId, periodId);

            if (!existingRows.isEmpty()) {
                int dataId = ((Number) existingRows.get(0).get("data_id")).intValue();
                String updateSql = "UPDATE dbo.kpi_data_points SET actual_value = ?, updated_at = GETDATE(), notes = ?, entry_source = ?, updated_by_system = 'KpiC504Controller', is_auto_locked = 1 WHERE data_id = ?";
                jdbcTemplate.update(updateSql, actualValue, notes, entrySource, dataId);
            } else {
                String insertSql = "INSERT INTO dbo.kpi_data_points (kpi_id, period_id, actual_value, updated_at, status_id, notes, entry_source, updated_by_system, is_auto_locked) VALUES (?, ?, ?, GETDATE(), 5, ?, ?, 'KpiC504Controller', 1)";
                jdbcTemplate.update(insertSql, kpiId, periodId, actualValue, notes, entrySource);
            }
        } catch (Exception e) {
            log.warn("Could not sync KPI C5.04 ({}) to kpi_data_points: {}", periodCode, e.getMessage());
        }
    }

    private void setNullableString(PreparedStatement ps, int index, String val) throws SQLException {
        if (val == null || val.trim().isEmpty()) {
            ps.setNull(index, Types.NVARCHAR);
        } else {
            ps.setString(index, val.trim());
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

    private boolean isValidStrictYear(String raw) {
        if (raw == null) return false;
        String s = raw.trim();
        if (!s.matches("^\\d{4}$")) return false;
        int y = Integer.parseInt(s);
        return y >= 1900 && y <= 2999;
    }

    private boolean isCellBlank(Cell cell, FormulaEvaluator evaluator) {
        if (cell == null || cell.getCellType() == CellType.BLANK) return true;
        try {
            CellValue cv = evaluator != null ? evaluator.evaluate(cell) : null;
            if (cv == null || cv.getCellType() == CellType.BLANK) return true;
            if (cv.getCellType() == CellType.STRING) return cv.getStringValue().trim().isEmpty();
            return false;
        } catch (Exception e) {
            return cell.toString().trim().isEmpty();
        }
    }

    private Integer parseStrictNonNegativeInt(Cell cell, FormulaEvaluator evaluator) {
        if (cell == null || cell.getCellType() == CellType.BLANK) return null;
        try {
            if (cell.getCellType() == CellType.NUMERIC) {
                if (DateUtil.isCellDateFormatted(cell)) return null;
                double d = cell.getNumericCellValue();
                if (Double.isNaN(d) || Double.isInfinite(d) || d < 0 || d != Math.floor(d) || d > Integer.MAX_VALUE) {
                    return null;
                }
                return (int) d;
            }
            if (cell.getCellType() == CellType.BOOLEAN || cell.getCellType() == CellType.ERROR) {
                return null;
            }
            CellValue cv = evaluator != null ? evaluator.evaluate(cell) : null;
            if (cv == null || cv.getCellType() == CellType.BLANK || cv.getCellType() == CellType.BOOLEAN || cv.getCellType() == CellType.ERROR) {
                return null;
            }
            if (cv.getCellType() == CellType.NUMERIC) {
                double d = cv.getNumberValue();
                if (Double.isNaN(d) || Double.isInfinite(d) || d < 0 || d != Math.floor(d) || d > Integer.MAX_VALUE) {
                    return null;
                }
                return (int) d;
            }
            if (cv.getCellType() == CellType.STRING) {
                String s = cv.getStringValue().trim();
                if (s.isEmpty()) return null;
                if (s.matches("^\\d+$") || s.matches("^\\d{1,3}(,\\d{3})+$")) {
                    BigDecimal bd = new BigDecimal(s.replace(",", ""));
                    if (bd.signum() < 0) return null;
                    return bd.intValueExact();
                }
                return null;
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    private Integer parseStrictJsonNonNegativeInt(JSONObject payload, String key, List<String> errors, String label) {
        if (!payload.has(key) || payload.isNull(key)) return null;
        Object raw = payload.get(key);
        if (raw instanceof Boolean) {
            errors.add(label + " phải là số nguyên không âm (≥ 0).");
            return null;
        }
        if (raw instanceof Number num) {
            try {
                BigDecimal bd = new BigDecimal(num.toString()).stripTrailingZeros();
                if (bd.scale() > 0 || bd.signum() < 0) {
                    errors.add(label + " phải là số nguyên không âm (≥ 0).");
                    return null;
                }
                return bd.intValueExact();
            } catch (Exception e) {
                errors.add(label + " phải là số nguyên không âm (≥ 0).");
                return null;
            }
        }
        if (raw instanceof String str) {
            String s = str.trim();
            if (s.isEmpty()) return null;
            if (s.matches("^\\d+$")) {
                try {
                    return new BigDecimal(s).intValueExact();
                } catch (Exception e) {
                    errors.add(label + " phải là số nguyên không âm (≥ 0).");
                    return null;
                }
            }
            errors.add(label + " phải là số nguyên không âm (≥ 0).");
            return null;
        }
        errors.add(label + " phải là số nguyên không âm (≥ 0).");
        return null;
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

    private static class SarSummaryRow {
        int rowOrder;
        String periodCode;
        String reportPeriodLabel;
        int totalSarReports;
        int onTimeSarCount;
        int lateSarCount;
        int notUpdatedCount;
        double onTimeRate;
        String sourceMode;
        String validationStatus;
        String notes;
        String fileName;
        String batchId;
        boolean explicitRow;
    }

    private static class SarDetailRow {
        int rowOrder;
        String periodCode;
        String reportPeriodLabel;
        String sarCode;
        String sarTitle;
        String programName;
        String sarType;
        LocalDate deadlineDate;
        LocalDate updatedDate;
        String updatedByName;
        boolean isOnTime;
        String timelinessStatus;
        Integer daysDiff;
        String notes;
        String batchId;
    }
}
