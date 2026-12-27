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
import java.nio.file.Files;
import java.nio.file.Paths;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.text.Normalizer;
import java.time.Year;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * KpiN307Controller - REST endpoints for KPI N3.07
 * "Số sáng chế, giải pháp hữu ích được cấp" = Số lượng sáng chế được cấp
 * Supports both:
 *  - Excel upload with detailed list of inventions/utility solutions & author info
 *  - Direct manual number entry (with optional breakdown of Sáng chế / Giải pháp hữu ích)
 * Đơn vị đầu mối: P. QLKHCN & HTQT (Nguồn: Cục SHTT)
 */
@RestController
@RequestMapping({"/api/kpi/n307", "/kpi/n307"})
public class KpiN307Controller {

    private static final Logger log = LoggerFactory.getLogger(KpiN307Controller.class);
    private static final boolean LONG_FORM = false;
    private static final String TEMPLATE_FILENAME = "mau_n307_sang_che_giai_phap_huu_ich.xlsx";
    private static final String LONG_TEMPLATE_FILENAME = "mau_n307_sang_che_giai_phap_huu_ich_long.xlsx";

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private kpiExtend kpiExtendService;

    @Autowired(required = false)
    private KpiBatchLedgerService batchLedgerService;

    @PostConstruct
    public void initTable() {
        // Tables dbo.kpi_n307_patent_summary and dbo.kpi_n307_patent_details are managed via migration V55.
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

        String upper = clean.toUpperCase();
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

    private String normalizeIpType(String raw) {
        String norm = normalizeText(raw);
        if (norm.contains("giai phap") || norm.contains("gphi") || norm.contains("utility")) {
            return "Giải pháp hữu ích";
        }
        return "Sáng chế";
    }

    // -------------------------------------------------------------------------
    // 1. GET /kpi/n307/template
    // -------------------------------------------------------------------------
    @GetMapping("/template")
    public ResponseEntity<byte[]> downloadTemplate(
            @RequestParam(value = "long_form", required = false) Boolean longFormParam) {
        try {
            boolean useLongForm = Boolean.TRUE.equals(longFormParam) || LONG_FORM;
            String targetFilename = useLongForm ? LONG_TEMPLATE_FILENAME : TEMPLATE_FILENAME;
            String profile = useLongForm ? KpiTemplateProfileHelper.PROFILE_LONG : KpiTemplateProfileHelper.PROFILE_SHORT;
            byte[] data = KpiTemplateProfileHelper.loadCanonicalTemplate(TEMPLATE_FILENAME, profile, targetFilename);

            if (data == null) {
                data = useLongForm ? generateLongFallbackTemplateBytes() : generateShortFallbackTemplateBytes();
            }

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
            headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + targetFilename + "\"");
            headers.setContentLength(data.length);
            return ResponseEntity.ok().headers(headers).body(data);
        } catch (Exception e) {
            log.error("Error downloading N3.07 template", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    private byte[] generateShortFallbackTemplateBytes() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {

            // Sheet 1: Tong hop
            XSSFSheet wsSummary = wb.createSheet("Tong hop");
            wsSummary.addMergedRegion(new CellRangeAddress(0, 0, 0, 2));
            wsSummary.createRow(0).createCell(0).setCellValue("HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG");
            wsSummary.addMergedRegion(new CellRangeAddress(1, 1, 0, 2));
            wsSummary.createRow(1).createCell(0).setCellValue("Biểu mẫu nhập liệu KPI N3.07 — SỐ SÁNG CHẾ, GIẢI PHÁP HỮU ÍCH ĐƯỢC CẤP");
            Row sHeader = wsSummary.createRow(3);
            String[] sHeaders = {"STT", "Năm", "Tổng số sáng chế, giải pháp hữu ích được cấp"};
            for (int i = 0; i < sHeaders.length; i++) {
                sHeader.createCell(i).setCellValue(sHeaders[i]);
            }
            Row r = wsSummary.createRow(4);
            r.createCell(0).setCellValue(1);
            r.createCell(1).setCellValue("2026");
            r.createCell(2);

            // Sheet 2: Huongdan
            XSSFSheet wsInfo = wb.createSheet("Huongdan");
            wsInfo.createRow(0).createCell(0).setCellValue("HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG");
            wsInfo.createRow(1).createCell(0).setCellValue("HƯỚNG DẪN SỬ DỤNG BIỂU MẪU NHẬP LIỆU KPI N3.07 — SỐ SÁNG CHẾ, GIẢI PHÁP HỮU ÍCH ĐƯỢC CẤP");
            Row policyRow = wsInfo.createRow(12);
            policyRow.createCell(0).setCellValue("Quy tắc kỳ báo cáo");
            policyRow.createCell(1).setCellValue("Mỗi tệp Excel chỉ được khai báo dữ liệu cho đúng 1 kỳ báo cáo khớp với Kỳ dữ liệu đang chọn trên thẻ KPI.");

            wb.write(out);
            return out.toByteArray();
        }
    }

    private byte[] generateLongFallbackTemplateBytes() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {

            // Sheet 1: Danh sach sang che
            XSSFSheet wsDetail = wb.createSheet("Danh sach sang che");
            wsDetail.addMergedRegion(new CellRangeAddress(0, 0, 0, 10));
            wsDetail.createRow(0).createCell(0).setCellValue("BIỂU MẪU KPI N3.07: DANH SÁCH SÁNG CHẾ, GIẢI PHÁP HỮU ÍCH ĐƯỢC CẤP");
            wsDetail.addMergedRegion(new CellRangeAddress(1, 1, 0, 10));
            wsDetail.createRow(1).createCell(0).setCellValue("Điền danh sách các Bằng độc quyền sáng chế & Giải pháp hữu ích được cấp trong kỳ.");

            Row hRow = wsDetail.createRow(3);
            String[] headers = {
                "STT", "Năm / Kỳ (*)", "Tên sáng chế / Giải pháp hữu ích (*)", "Loại văn bằng (*)",
                "Số văn bằng độc quyền", "Số đơn", "Ngày cấp bằng", "Tác giả / Nhóm tác giả (*)",
                "Đơn vị / Khoa / Viện", "Chủ văn bằng", "Cơ quan cấp"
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
            wsSummary.addMergedRegion(new CellRangeAddress(0, 0, 0, 4));
            wsSummary.createRow(0).createCell(0).setCellValue("TỔNG HỢP SỐ SÁNG CHẾ, GIẢI PHÁP HỮU ÍCH ĐƯỢC CẤP (KPI N3.07)");
            Row sHeader = wsSummary.createRow(3);
            String[] sHeaders = {"STT", "Năm / Kỳ (*)", "Số bằng Sáng chế", "Số Giải pháp hữu ích", "Tổng số được cấp (N3.07)"};
            for (int i = 0; i < sHeaders.length; i++) {
                sHeader.createCell(i).setCellValue(sHeaders[i]);
            }
            String[] labels = {"2024", "2025", "2026", "2025-2026"};
            for (int i = 0; i < labels.length; i++) {
                Row r = wsSummary.createRow(4 + i);
                r.createCell(0).setCellValue(i + 1);
                r.createCell(1).setCellValue(labels[i]);
            }

            // Sheet 3: Huongdan
            XSSFSheet wsInfo = wb.createSheet("Huongdan");
            wsInfo.createRow(0).createCell(0).setCellValue("HƯỚNG DẪN NHẬP LIỆU BIỂU MẪU KPI N3.07 – SỐ SÁNG CHẾ, GIẢI PHÁP HỮU ÍCH ĐƯỢC CẤP");

            wb.write(out);
            return out.toByteArray();
        }
    }

    // -------------------------------------------------------------------------
    // 2. POST /kpi/n307/upload
    // -------------------------------------------------------------------------
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<String> uploadPatentData(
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
            Map<String, List<PatentDetailRow>> detailsByPeriod = new LinkedHashMap<>();
            Map<String, PeriodInfo> periodMeta = new LinkedHashMap<>();
            Map<String, PatentSummaryRow> summaryFromSheet = new LinkedHashMap<>();
            Sheet detailSheet;

            try (InputStream is = new ByteArrayInputStream(fileBytes);
                 Workbook workbook = WorkbookFactory.create(is)) {

                FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();

                detailSheet = findDetailSheet(workbook);
                Sheet summarySheet = findSummarySheet(workbook, detailSheet);

                if (detailSheet != null) {
                    parseDetailSheet(detailSheet, evaluator, defaultPeriod, batchId, detailsByPeriod, periodMeta);
                }

                if (summarySheet != null) {
                    parseSummarySheet(summarySheet, evaluator, defaultPeriod, originalFilename, batchId, summaryFromSheet, periodMeta);
                }
            }

            // Build final summaries: detail rows take priority for any period present in detailSheet
            Map<String, PatentSummaryRow> finalSummaries = new LinkedHashMap<>();
            int rowIdx = 1;

            for (Map.Entry<String, List<PatentDetailRow>> entry : detailsByPeriod.entrySet()) {
                String pCode = entry.getKey();
                List<PatentDetailRow> rawList = entry.getValue();
                if (rawList.isEmpty()) continue;

                // Deduplicate by non-empty patent_number within the same period
                Set<String> seenPatentNos = new HashSet<>();
                List<PatentDetailRow> deduped = new ArrayList<>();
                int patentCount = 0;
                int utilityCount = 0;

                for (PatentDetailRow dr : rawList) {
                    String pNoKey = dr.patentNumber != null ? dr.patentNumber.trim().toUpperCase(Locale.ROOT) : "";
                    if (!pNoKey.isEmpty()) {
                        if (!seenPatentNos.add(pNoKey)) {
                            continue;
                        }
                    }
                    deduped.add(dr);
                    if ("Giải pháp hữu ích".equals(dr.ipType)) {
                        utilityCount++;
                    } else {
                        patentCount++;
                    }
                }
                entry.setValue(deduped);

                PeriodInfo pi = periodMeta.getOrDefault(pCode, defaultPeriod);
                PatentSummaryRow sr = new PatentSummaryRow();
                sr.rowOrder = rowIdx++;
                sr.periodCode = pCode;
                sr.reportPeriodLabel = pi.label;
                sr.patentCount = patentCount;
                sr.utilitySolutionCount = utilityCount;
                sr.totalGranted = patentCount + utilityCount;
                sr.sourceMode = "EXCEL_UPLOAD";
                sr.validationStatus = "OK";
                PatentSummaryRow sheetNoteRow = summaryFromSheet.get(pCode);
                sr.notes = (sheetNoteRow != null && sheetNoteRow.notes != null && !sheetNoteRow.notes.isEmpty())
                        ? sheetNoteRow.notes
                        : String.format("Tổng hợp từ %d sáng chế & giải pháp hữu ích trong danh sách chi tiết.", sr.totalGranted);
                sr.fileName = originalFilename;
                sr.batchId = batchId;

                finalSummaries.put(pCode, sr);
            }

            // Also include periods entered only in Tong hop sheet (with totalGranted > 0, or explicit 0 in short form)
            for (Map.Entry<String, PatentSummaryRow> entry : summaryFromSheet.entrySet()) {
                String pCode = entry.getKey();
                if (!finalSummaries.containsKey(pCode) && (entry.getValue().totalGranted > 0 || detailSheet == null)) {
                    PatentSummaryRow sr = entry.getValue();
                    sr.rowOrder = rowIdx++;
                    finalSummaries.put(pCode, sr);
                }
            }

            if (finalSummaries.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", detailSheet == null
                        ? "Không tìm thấy dòng dữ liệu hợp lệ nào trong tệp Excel. Vui lòng điền số lượng tại sheet \"Tong hop\"."
                        : "Không tìm thấy dòng dữ liệu hợp lệ nào trong tệp Excel. Vui lòng điền ít nhất 1 sáng chế ở sheet \"Danh sach sang che\" hoặc số lượng > 0 ở sheet \"Tong hop\".");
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
                Map.Entry<String, PatentSummaryRow> only = finalSummaries.entrySet().iterator().next();
                return handleMultiBatchUploadN307(
                        only.getKey(),
                        only.getValue(),
                        detailsByPeriod.get(only.getKey()),
                        fileBytes,
                        originalFilename,
                        uploadedBy,
                        uploadedByName,
                        KpiBatchLedgerService.UploadMode.parse(uploadModeParam),
                        targetBatchId,
                        batchLabel,
                        sourceOrgId,
                        sourceOrgName,
                        duplicateStrategy,
                        dryRun,
                        confirmWarnings
                );
            }

            int totalDetailCount = 0;

            for (Map.Entry<String, PatentSummaryRow> entry : finalSummaries.entrySet()) {
                String pCode = entry.getKey();
                PatentSummaryRow sr = entry.getValue();

                // Replace existing summary for this period
                jdbcTemplate.update("DELETE FROM dbo.kpi_n307_patent_summary WHERE period_code = ?", pCode);
                jdbcTemplate.update(
                    "INSERT INTO dbo.kpi_n307_patent_summary " +
                    "(period_code, report_period_label, row_order, total_granted, patent_count, utility_solution_count, " +
                    "source_mode, validation_status, notes, file_name, uploaded_by, batch_id) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    sr.periodCode, sr.reportPeriodLabel, sr.rowOrder, sr.totalGranted,
                    sr.patentCount, sr.utilitySolutionCount, sr.sourceMode, sr.validationStatus,
                    sr.notes, sr.fileName, uploadedBy, sr.batchId
                );

                // Replace detail rows if present for this period
                List<PatentDetailRow> pDetails = detailsByPeriod.get(pCode);
                if (pDetails != null && !pDetails.isEmpty()) {
                    jdbcTemplate.update("DELETE FROM dbo.kpi_n307_patent_details WHERE period_code = ?", pCode);
                    String insertDetailSql =
                        "INSERT INTO dbo.kpi_n307_patent_details " +
                        "(period_code, report_period_label, row_order, invention_name, ip_type, patent_number, " +
                        "application_number, grant_date, authors, author_unit, owner_organization, issuing_authority, evidence_note, batch_id) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
                    jdbcTemplate.batchUpdate(insertDetailSql, new BatchPreparedStatementSetter() {
                        @Override
                        public void setValues(PreparedStatement ps, int i) throws SQLException {
                            PatentDetailRow d = pDetails.get(i);
                            ps.setString(1, d.periodCode);
                            ps.setString(2, d.reportPeriodLabel);
                            ps.setInt(3, d.rowOrder);
                            ps.setString(4, d.inventionName);
                            ps.setString(5, d.ipType);
                            setNullableString(ps, 6, d.patentNumber);
                            setNullableString(ps, 7, d.applicationNumber);
                            setNullableString(ps, 8, d.grantDate);
                            setNullableString(ps, 9, d.authors);
                            setNullableString(ps, 10, d.authorUnit);
                            setNullableString(ps, 11, d.ownerOrganization);
                            setNullableString(ps, 12, d.issuingAuthority);
                            setNullableString(ps, 13, d.evidenceNote);
                            ps.setString(14, d.batchId);
                        }

                        @Override
                        public int getBatchSize() {
                            return pDetails.size();
                        }
                    });
                    totalDetailCount += pDetails.size();
                }

                String syncNote = (sr.patentCount > 0 || sr.utilitySolutionCount > 0)
                        ? String.format(
                            "[Từ tệp \"%s\"]: Kỳ %s có %d sáng chế & giải pháp hữu ích được cấp (%d Sáng chế, %d Giải pháp hữu ích).",
                            originalFilename, sr.reportPeriodLabel, sr.totalGranted, sr.patentCount, sr.utilitySolutionCount
                        )
                        : String.format(
                            "[Từ tệp \"%s\"]: Kỳ %s có %d sáng chế, giải pháp hữu ích được cấp.",
                            originalFilename, sr.reportPeriodLabel, sr.totalGranted
                        );
                syncToKpiDataPoints(sr.periodCode, sr.reportPeriodLabel, sr.totalGranted, syncNote, "EXCEL_UPLOAD");
            }

            String targetPeriod = defaultPeriod.periodCode;
            if (!finalSummaries.containsKey(targetPeriod)) {
                targetPeriod = finalSummaries.keySet().iterator().next();
            }

            JSONObject dataRes = buildDataResponse(targetPeriod);
            dataRes.put("status", "SUCCESS");
            dataRes.put("message", String.format(
                "Đã tải lên thành công %d kỳ báo cáo (%d sáng chế/GPHI chi tiết).",
                finalSummaries.size(), totalDetailCount
            ));
            dataRes.put("parsed_period_count", finalSummaries.size());
            dataRes.put("parsed_detail_count", totalDetailCount);
            return ResponseEntity.ok(dataRes.toString());

        } catch (Exception e) {
            log.error("Error parsing N3.07 Excel file", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi khi đọc tệp Excel N3.07: " + e.getMessage());
            return ResponseEntity.internalServerError().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 3. POST /kpi/n307/save (Direct manual number entry)
    // -------------------------------------------------------------------------
    @PostMapping(value = "/save", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> saveManualCount(@RequestBody String body) {
        JSONObject result = new JSONObject();
        try {
            JSONObject payload = new JSONObject(body);
            PeriodInfo pi = normalizePeriod(payload.optString("period", null), null);

            Integer totalGranted = payload.has("total_granted") && !payload.isNull("total_granted")
                    ? payload.getInt("total_granted") : null;
            Integer patentCount = payload.has("patent_count") && !payload.isNull("patent_count")
                    ? payload.getInt("patent_count") : null;
            Integer utilityCount = payload.has("utility_solution_count") && !payload.isNull("utility_solution_count")
                    ? payload.getInt("utility_solution_count") : null;

            if (totalGranted == null) {
                if (patentCount != null || utilityCount != null) {
                    totalGranted = (patentCount != null ? patentCount : 0) + (utilityCount != null ? utilityCount : 0);
                } else {
                    result.put("status", "ERROR");
                    result.put("message", "Vui lòng nhập Tổng số sáng chế, giải pháp hữu ích được cấp.");
                    return ResponseEntity.badRequest().body(result.toString());
                }
            }

            if (totalGranted < 0) {
                result.put("status", "ERROR");
                result.put("message", "Số lượng sáng chế được cấp không được nhỏ hơn 0.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            if ((patentCount != null && patentCount < 0) || (utilityCount != null && utilityCount < 0)) {
                result.put("status", "ERROR");
                result.put("message", "Số bằng Sáng chế và Giải pháp hữu ích không được nhỏ hơn 0.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            int finalPatentCount = patentCount != null ? patentCount : 0;
            int finalUtilityCount = utilityCount != null ? utilityCount : 0;

            if ((finalPatentCount + finalUtilityCount) > totalGranted) {
                result.put("status", "ERROR");
                result.put("message", "Tổng số Sáng chế + Giải pháp hữu ích không được lớn hơn Tổng số được cấp.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            String notes = payload.optString("notes", "").trim();
            Integer uploadedBy = payload.has("uploaded_by") && !payload.isNull("uploaded_by")
                    ? payload.optInt("uploaded_by") : null;
            boolean clearDetails = payload.optBoolean("clear_details", false);
            String batchId = UUID.randomUUID().toString();

            jdbcTemplate.update("DELETE FROM dbo.kpi_n307_patent_summary WHERE period_code = ?", pi.periodCode);
            if (clearDetails) {
                jdbcTemplate.update("DELETE FROM dbo.kpi_n307_patent_details WHERE period_code = ?", pi.periodCode);
            }

            String summaryNote = notes.isEmpty()
                    ? String.format("Nhập trực tiếp: %d sáng chế & giải pháp hữu ích được cấp.", totalGranted)
                    : notes;

            jdbcTemplate.update(
                "INSERT INTO dbo.kpi_n307_patent_summary " +
                "(period_code, report_period_label, row_order, total_granted, patent_count, utility_solution_count, " +
                "source_mode, validation_status, notes, file_name, uploaded_by, batch_id) " +
                "VALUES (?, ?, 1, ?, ?, ?, N'MANUAL_DIRECT', N'OK', ?, N'Nhập trực tiếp', ?, ?)",
                pi.periodCode, pi.label, totalGranted, finalPatentCount, finalUtilityCount,
                summaryNote, uploadedBy, batchId
            );

            String syncNote = (finalPatentCount > 0 || finalUtilityCount > 0)
                    ? String.format(
                        "[Nhập trực tiếp]: Kỳ %s có %d sáng chế & giải pháp hữu ích được cấp (%d Sáng chế, %d Giải pháp hữu ích).",
                        pi.label, totalGranted, finalPatentCount, finalUtilityCount
                    )
                    : String.format(
                        "[Nhập trực tiếp]: Kỳ %s có %d sáng chế, giải pháp hữu ích được cấp.",
                        pi.label, totalGranted
                    );
            syncToKpiDataPoints(pi.periodCode, pi.label, totalGranted, syncNote, "MANUAL");

            JSONObject dataRes = buildDataResponse(pi.periodCode);
            dataRes.put("status", "SUCCESS");
            dataRes.put("message", "Đã lưu số liệu KPI N3.07 thành công.");
            return ResponseEntity.ok(dataRes.toString());

        } catch (Exception e) {
            log.error("Error saving N3.07 manual count", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi lưu số liệu N3.07: " + e.getMessage());
            return ResponseEntity.internalServerError().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 4. GET /kpi/n307/data
    // -------------------------------------------------------------------------
    @GetMapping("/data")
    public ResponseEntity<String> getPatentData(
            @RequestParam(value = "period", required = false) String period) {
        try {
            PeriodInfo pi = normalizePeriod(period, null);
            JSONObject dataRes = buildDataResponse(pi.periodCode);
            dataRes.put("status", "SUCCESS");
            return ResponseEntity.ok(dataRes.toString());
        } catch (Exception e) {
            log.error("Error retrieving N3.07 data", e);
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", "Không thể tải dữ liệu N3.07: " + e.getMessage());
            return ResponseEntity.internalServerError().body(err.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 5. DELETE /kpi/n307/data
    // -------------------------------------------------------------------------
    @DeleteMapping("/data")
    public ResponseEntity<String> deletePatentData(
            @RequestParam(value = "period") String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {
        JSONObject res = new JSONObject();
        try {
            PeriodInfo pi = normalizePeriod(period, null);
            if (batchLedgerService != null) {
                if (batchLedgerService.isPeriodApproved("N3.07", pi.periodCode)) {
                    return KpiBatchLedgerService.buildPeriodApprovedResponse("N3.07", pi.periodCode);
                }
                ensureLegacySeededN307(pi.periodCode);
                KpiBatchLedgerService.MutationOutcome del = batchLedgerService.deleteAllBatches(
                        "N3.07", pi.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                        KpiShortFormController.ShortShape.COUNT, actorId, actorName,
                        "Xóa toàn bộ các đợt dữ liệu N3.07 trong kỳ"
                );
                jdbcTemplate.update("DELETE FROM dbo.kpi_n307_patent_summary WHERE period_code = ?", pi.periodCode);
                JSONObject dataRes = buildDataResponse(pi.periodCode);
                dataRes.put("status", "SUCCESS");
                dataRes.put("period_code", pi.periodCode);
                dataRes.put("operation_id", del.operationId != null ? del.operationId : JSONObject.NULL);
                dataRes.put("message", "Đã xóa toàn bộ các đợt dữ liệu KPI N3.07 (có thể khôi phục từ Lịch sử).");
                return ResponseEntity.ok(dataRes.toString());
            }
            int deletedDetails = jdbcTemplate.update("DELETE FROM dbo.kpi_n307_patent_details WHERE period_code = ?", pi.periodCode);
            int deletedSummaries = jdbcTemplate.update("DELETE FROM dbo.kpi_n307_patent_summary WHERE period_code = ?", pi.periodCode);
            res.put("status", "SUCCESS");
            res.put("period_code", pi.periodCode);
            res.put("deleted_summaries", deletedSummaries);
            res.put("deleted_details", deletedDetails);
            return ResponseEntity.ok(res.toString());
        } catch (Exception e) {
            log.error("Error deleting N3.07 data", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi xóa dữ liệu N3.07: " + e.getMessage());
            return ResponseEntity.internalServerError().body(res.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 6. V109 Multi-Batch Lifecycle Endpoints (DELETE / PATCH / RESTORE)
    // -------------------------------------------------------------------------
    @DeleteMapping(value = "/batches/{batchId}", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteSingleBatchN307(
            @PathVariable("batchId") String batchId,
            @RequestParam("period") String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {
        if (batchLedgerService == null) {
            return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        }
        PeriodInfo pi = normalizePeriod(period, null);
        if (batchLedgerService.isPeriodApproved("N3.07", pi.periodCode)) {
            return KpiBatchLedgerService.buildPeriodApprovedResponse("N3.07", pi.periodCode);
        }
        ensureLegacySeededN307(pi.periodCode);
        KpiBatchLedgerService.MutationOutcome outcome = batchLedgerService.deleteBatch(
                "N3.07", pi.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                KpiShortFormController.ShortShape.COUNT, batchId, actorId, actorName, null
        );
        if (outcome.error != null) {
            return ResponseEntity.status(404).body(new JSONObject().put("status", "ERROR").put("message", outcome.error).toString());
        }
        recomputeSummaryFromActiveBatchesN307(pi, outcome.activeBatches, actorId);
        JSONObject dataRes = buildDataResponse(pi.periodCode);
        dataRes.put("status", "SUCCESS");
        dataRes.put("operation_id", outcome.operationId);
        dataRes.put("message", outcome.activeBatches.isEmpty()
                ? "Đã xóa đợt cuối cùng của kỳ " + pi.label + "."
                : "Đã xóa đợt dữ liệu và tự động tính lại tổng N3.07 từ " + outcome.activeBatches.size() + " đợt còn lại.");
        return ResponseEntity.ok(dataRes.toString());
    }

    @PatchMapping(value = "/batches/{batchId}", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> renameBatchN307(
            @PathVariable("batchId") String batchId,
            @RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) {
            return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        }
        PeriodInfo pi = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        String label = body != null && body.get("batch_label") != null ? String.valueOf(body.get("batch_label")) : null;
        String notes = body != null && body.get("notes") != null ? String.valueOf(body.get("notes")) : null;
        boolean ok = batchLedgerService.updateBatchMetadata("N3.07", pi.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, batchId, label, notes);
        if (!ok) {
            return ResponseEntity.status(404).body(new JSONObject().put("status", "ERROR").put("message", "Không tìm thấy đợt dữ liệu.").toString());
        }
        JSONObject dataRes = buildDataResponse(pi.periodCode);
        dataRes.put("status", "SUCCESS");
        return ResponseEntity.ok(dataRes.toString());
    }

    @PostMapping(value = "/batches/restore", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> restoreBatchN307(@RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) {
            return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        }
        PeriodInfo pi = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        if (batchLedgerService.isPeriodApproved("N3.07", pi.periodCode)) {
            return KpiBatchLedgerService.buildPeriodApprovedResponse("N3.07", pi.periodCode);
        }
        String opId = body != null && body.get("operation_id") != null ? String.valueOf(body.get("operation_id")) : null;
        String batchId = body != null && body.get("batch_id") != null ? String.valueOf(body.get("batch_id")) : null;
        Integer actorId = body != null && body.get("actor_id") instanceof Number ? ((Number) body.get("actor_id")).intValue() : null;
        String actorName = body != null && body.get("actor_name") != null ? String.valueOf(body.get("actor_name")) : null;

        KpiBatchLedgerService.MutationOutcome outcome = batchLedgerService.restoreBatchOrOperation(
                "N3.07", pi.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                KpiShortFormController.ShortShape.COUNT, opId, batchId, actorId, actorName
        );
        if (outcome.error != null) {
            return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", outcome.error).toString());
        }
        recomputeSummaryFromActiveBatchesN307(pi, outcome.activeBatches, actorId);
        JSONObject dataRes = buildDataResponse(pi.periodCode);
        dataRes.put("status", "SUCCESS");
        dataRes.put("operation_id", outcome.operationId);
        dataRes.put("message", "Đã khôi phục thành công dữ liệu N3.07 từ lịch sử (" + outcome.activeBatches.size() + " đợt đang hoạt động).");
        return ResponseEntity.ok(dataRes.toString());
    }

    private String patentNaturalKey(String patentNumber, String inventionName) {
        String pNo = patentNumber != null ? patentNumber.trim().toUpperCase(Locale.ROOT) : "";
        if (!pNo.isEmpty()) return "PATENT:" + pNo;
        String name = normalizeText(inventionName);
        return name.isEmpty() ? "" : ("NAME:" + name);
    }

    private Map<String, Set<String>> loadExistingPatentKeysByBatch(String periodCode, List<KpiBatchLedgerService.BatchRecord> activeBatches) {
        Map<String, Set<String>> map = new LinkedHashMap<>();
        List<String> ids = KpiBatchLedgerService.extractActiveBatchIds(activeBatches);
        if (ids.isEmpty()) return map;
        String sql = "SELECT batch_id, patent_number, invention_name FROM dbo.kpi_n307_patent_details "
                + "WHERE period_code = ? AND batch_id IN (" + KpiBatchLedgerService.buildInPlaceholders(ids.size()) + ")";
        Object[] args = new Object[ids.size() + 1];
        args[0] = periodCode;
        for (int i = 0; i < ids.size(); i++) args[i + 1] = ids.get(i);
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, args);
            for (Map<String, Object> r : rows) {
                String bId = Objects.toString(r.get("batch_id"), "");
                String key = patentNaturalKey(Objects.toString(r.get("patent_number"), ""), Objects.toString(r.get("invention_name"), ""));
                if (!bId.isEmpty() && !key.isEmpty()) {
                    map.computeIfAbsent(bId, k -> new HashSet<>()).add(key);
                }
            }
        } catch (Exception e) {
            log.debug("loadExistingPatentKeysByBatch notice: {}", e.getMessage());
        }
        return map;
    }

    private ResponseEntity<String> handleMultiBatchUploadN307(
            String pCode,
            PatentSummaryRow sr,
            List<PatentDetailRow> pDetails,
            byte[] fileBytes,
            String originalFilename,
            Integer uploadedBy,
            String uploadedByName,
            KpiBatchLedgerService.UploadMode requestedMode,
            String targetBatchId,
            String batchLabel,
            String sourceOrgId,
            String sourceOrgName,
            String duplicateStrategy,
            boolean dryRun,
            boolean confirmWarnings) {

        PeriodInfo pi = new PeriodInfo(pCode, sr.reportPeriodLabel);
        if (!dryRun && batchLedgerService.isPeriodApproved("N3.07", pCode)) {
            return KpiBatchLedgerService.buildPeriodApprovedResponse("N3.07", pCode);
        }

        ensureLegacySeededN307(pCode);
        List<KpiBatchLedgerService.BatchRecord> activeBatches = batchLedgerService.listBatches(
                "N3.07", pCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, false
        );

        boolean skipDuplicates = !"KEEP_NEW".equalsIgnoreCase(duplicateStrategy);
        KpiBatchLedgerService.RosterOverlapResult overlap = null;
        List<PatentDetailRow> effectiveDetails = pDetails != null ? new ArrayList<>(pDetails) : Collections.emptyList();

        if (!effectiveDetails.isEmpty() && !activeBatches.isEmpty()
                && requestedMode != KpiBatchLedgerService.UploadMode.REPLACE_ALL) {
            Map<String, String> incomingKeys = new LinkedHashMap<>();
            for (PatentDetailRow d : effectiveDetails) {
                String k = patentNaturalKey(d.patentNumber, d.inventionName);
                if (!k.isEmpty()) {
                    incomingKeys.put(k, d.patentNumber != null && !d.patentNumber.isEmpty() ? d.patentNumber : d.inventionName);
                }
            }
            Map<String, Set<String>> existingByBatch = loadExistingPatentKeysByBatch(pCode, activeBatches);
            String excludeId = requestedMode == KpiBatchLedgerService.UploadMode.REPLACE_BATCH ? targetBatchId : null;
            overlap = KpiBatchLedgerService.detectRosterOverlap(incomingKeys, existingByBatch, activeBatches, excludeId);
        }

        int effectiveTotal = sr.totalGranted;
        int effectivePatent = sr.patentCount;
        int effectiveUtility = sr.utilitySolutionCount;
        if (overlap != null && overlap.duplicateCount > 0 && skipDuplicates
                && (requestedMode == null || requestedMode == KpiBatchLedgerService.UploadMode.APPEND)) {
            List<PatentDetailRow> filtered = new ArrayList<>();
            int p = 0, u = 0;
            for (PatentDetailRow d : effectiveDetails) {
                String k = patentNaturalKey(d.patentNumber, d.inventionName);
                if (!overlap.duplicateKeys.contains(k)) {
                    filtered.add(d);
                    if ("Giải pháp hữu ích".equals(d.ipType)) u++; else p++;
                }
            }
            effectiveDetails = filtered;
            effectivePatent = p;
            effectiveUtility = u;
            effectiveTotal = p + u;
        }

        JSONObject metrics = new JSONObject();
        metrics.put("patent_count", effectivePatent);
        metrics.put("utility_solution_count", effectiveUtility);

        KpiBatchLedgerService.IncomingBatch incoming = new KpiBatchLedgerService.IncomingBatch();
        incoming.kpiCode = "N3.07";
        incoming.periodCode = pCode;
        incoming.reportPeriodLabel = sr.reportPeriodLabel;
        incoming.inputProfile = KpiSourcePrecedenceService.PROFILE_DEPT_LONG;
        incoming.shortShape = KpiShortFormController.ShortShape.COUNT;
        incoming.numerator = (double) effectiveTotal;
        incoming.computedValue = (double) effectiveTotal;
        incoming.rowCount = Math.max(effectiveDetails.size(), 1);
        incoming.metricsJson = metrics.toString();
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
        if (overlap != null && overlap.duplicateCount > 0
                && (requestedMode == null || requestedMode == KpiBatchLedgerService.UploadMode.APPEND)) {
            KpiBatchLedgerService.attachRosterOverlapWarning(preview, overlap, "sáng chế/GPHI");
        }

        if (dryRun) {
            return KpiBatchLedgerService.buildPreviewResponse(
                    "N3.07", pCode, sr.reportPeriodLabel, "văn bằng",
                    batchLedgerService.isPeriodApproved("N3.07", pCode), preview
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

        String committedBatchId = committed.createdBatch.batchId;
        if (!effectiveDetails.isEmpty()) {
            String insertDetailSql =
                "INSERT INTO dbo.kpi_n307_patent_details " +
                "(period_code, report_period_label, row_order, invention_name, ip_type, patent_number, " +
                "application_number, grant_date, authors, author_unit, owner_organization, issuing_authority, evidence_note, batch_id) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
            final List<PatentDetailRow> rowsToInsert = effectiveDetails;
            jdbcTemplate.batchUpdate(insertDetailSql, new BatchPreparedStatementSetter() {
                @Override
                public void setValues(PreparedStatement ps, int i) throws SQLException {
                    PatentDetailRow d = rowsToInsert.get(i);
                    ps.setString(1, d.periodCode);
                    ps.setString(2, d.reportPeriodLabel);
                    ps.setInt(3, d.rowOrder);
                    ps.setString(4, d.inventionName);
                    ps.setString(5, d.ipType);
                    setNullableString(ps, 6, d.patentNumber);
                    setNullableString(ps, 7, d.applicationNumber);
                    setNullableString(ps, 8, d.grantDate);
                    setNullableString(ps, 9, d.authors);
                    setNullableString(ps, 10, d.authorUnit);
                    setNullableString(ps, 11, d.ownerOrganization);
                    setNullableString(ps, 12, d.issuingAuthority);
                    setNullableString(ps, 13, d.evidenceNote);
                    ps.setString(14, committedBatchId);
                }
                @Override
                public int getBatchSize() {
                    return rowsToInsert.size();
                }
            });
        }

        recomputeSummaryFromActiveBatchesN307(pi, committed.activeBatches, uploadedBy);

        JSONObject dataRes = buildDataResponse(pCode);
        dataRes.put("status", "SUCCESS");
        dataRes.put("operation_id", committed.operationId);
        dataRes.put("upload_mode", committed.uploadMode.name());
        dataRes.put("active_batch_count", committed.activeBatches.size());
        dataRes.put("parsed_period_count", 1);
        dataRes.put("parsed_detail_count", effectiveDetails.size());
        dataRes.put("skipped_duplicates", overlap != null && skipDuplicates ? overlap.duplicateCount : 0);
        dataRes.put("message", committed.activeBatches.size() > 1
                ? String.format("Đã cập nhật Đợt #%d cho N3.07 (tổng hợp %d đợt = %d văn bằng).",
                    committed.createdBatch.batchNo, committed.activeBatches.size(), (int) Math.round(committed.aggregate.computedValue))
                : String.format("Đã tải lên thành công dữ liệu KPI N3.07 (%d văn bằng).", effectiveTotal));
        return ResponseEntity.ok(dataRes.toString());
    }

    private void ensureLegacySeededN307(String periodCode) {
        if (batchLedgerService == null) return;
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT TOP 1 period_code, report_period_label, total_granted, patent_count, utility_solution_count, "
                            + "source_mode, file_name, notes, uploaded_by, batch_id "
                            + "FROM dbo.kpi_n307_patent_summary WHERE period_code = ? ORDER BY id DESC",
                    periodCode
            );
            if (rows.isEmpty()) return;
            Map<String, Object> r = rows.get(0);
            int total = r.get("total_granted") instanceof Number ? ((Number) r.get("total_granted")).intValue() : 0;
            String existingBatchId = Objects.toString(r.get("batch_id"), "");
            batchLedgerService.ensureLegacyRosterSeeded(
                    "N3.07", periodCode,
                    Objects.toString(r.get("report_period_label"), periodCode),
                    KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                    existingBatchId,
                    KpiShortFormController.ShortShape.COUNT,
                    (double) total, null, (double) total, Math.max(total, 1),
                    Objects.toString(r.get("source_mode"), "EXCEL_UPLOAD"),
                    Objects.toString(r.get("file_name"), null),
                    Objects.toString(r.get("notes"), null),
                    r.get("uploaded_by") instanceof Number ? ((Number) r.get("uploaded_by")).intValue() : null
            );
        } catch (Exception e) {
            log.debug("ensureLegacySeededN307 notice: {}", e.getMessage());
        }
    }

    private void recomputeSummaryFromActiveBatchesN307(
            PeriodInfo pi,
            List<KpiBatchLedgerService.BatchRecord> activeBatches,
            Integer actorId) {
        jdbcTemplate.update("DELETE FROM dbo.kpi_n307_patent_summary WHERE period_code = ?", pi.periodCode);
        if (activeBatches == null || activeBatches.isEmpty()) {
            return;
        }
        int totalGranted = 0;
        int patentCount = 0;
        int utilityCount = 0;
        for (KpiBatchLedgerService.BatchRecord b : activeBatches) {
            int bTotal = b.numerator != null ? (int) Math.round(b.numerator) : (b.computedValue != null ? (int) Math.round(b.computedValue) : 0);
            totalGranted += bTotal;
            if (b.metricsJson != null && !b.metricsJson.isEmpty()) {
                try {
                    JSONObject m = new JSONObject(b.metricsJson);
                    patentCount += m.optInt("patent_count", 0);
                    utilityCount += m.optInt("utility_solution_count", 0);
                } catch (Exception ignore) {}
            }
        }
        KpiBatchLedgerService.BatchRecord latest = activeBatches.get(activeBatches.size() - 1);
        String fileSummary = activeBatches.size() == 1
                ? (latest.fileName != null ? latest.fileName : "Excel")
                : (activeBatches.size() + " đợt dữ liệu");
        String note = activeBatches.size() > 1
                ? String.format("Tổng hợp từ %d đợt dữ liệu (%d sáng chế & giải pháp hữu ích được cấp).", activeBatches.size(), totalGranted)
                : (latest.notes != null ? latest.notes : String.format("Tổng hợp %d sáng chế/GPHI.", totalGranted));

        jdbcTemplate.update(
                "INSERT INTO dbo.kpi_n307_patent_summary " +
                "(period_code, report_period_label, row_order, total_granted, patent_count, utility_solution_count, " +
                "source_mode, validation_status, notes, file_name, uploaded_by, batch_id) " +
                "VALUES (?, ?, 1, ?, ?, ?, ?, N'OK', ?, ?, ?, ?)",
                pi.periodCode, pi.label, totalGranted, patentCount, utilityCount,
                latest.sourceMode != null ? latest.sourceMode : "EXCEL_UPLOAD",
                note, fileSummary, actorId, latest.batchId
        );

        String syncNote = activeBatches.size() > 1
                ? String.format("[Tổng hợp từ %d đợt]: Kỳ %s có %d sáng chế & giải pháp hữu ích được cấp (%d Sáng chế, %d Giải pháp hữu ích).",
                    activeBatches.size(), pi.label, totalGranted, patentCount, utilityCount)
                : String.format("[Từ tệp \"%s\"]: Kỳ %s có %d sáng chế & giải pháp hữu ích được cấp (%d Sáng chế, %d Giải pháp hữu ích).",
                    fileSummary, pi.label, totalGranted, patentCount, utilityCount);
        syncToKpiDataPoints(pi.periodCode, pi.label, totalGranted, syncNote, "EXCEL_UPLOAD");
    }

    // -------------------------------------------------------------------------
    // Helpers: Sheet detection & parsing
    // -------------------------------------------------------------------------
    private Sheet findDetailSheet(Workbook workbook) {
        for (int i = 0; i < workbook.getNumberOfSheets(); i++) {
            Sheet s = workbook.getSheetAt(i);
            String name = normalizeText(s.getSheetName());
            if (name.contains("huong dan") || name.contains("huongdan") || name.contains("guide")) continue;
            if (name.contains("danh sach") || name.contains("sang che") || name.contains("chi tiet") || name.contains("patent")) {
                return s;
            }
        }
        // Fallback: inspect headers of first sheet
        if (workbook.getNumberOfSheets() > 0) {
            Sheet first = workbook.getSheetAt(0);
            if (hasHeaderMatching(first, "ten sang che", "tac gia")) {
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
            Map<String, List<PatentDetailRow>> detailsByPeriod,
            Map<String, PeriodInfo> periodMeta) {

        int headerRowIdx = -1;
        int colStt = 0;
        int colPeriod = 1;
        int colName = 2;
        int colType = 3;
        int colPatentNo = 4;
        int colAppNo = 5;
        int colGrantDate = 6;
        int colAuthors = 7;
        int colUnit = 8;
        int colOwner = 9;
        int colAuthority = 10;
        int colNote = -1;

        for (int r = 0; r <= Math.min(15, sheet.getLastRowNum()); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            boolean hasNameCol = false;
            boolean hasSecondaryCol = false;
            for (int c = 0; c < Math.min(16, row.getLastCellNum()); c++) {
                String txt = normalizeText(getCellString(row.getCell(c), evaluator));
                if (txt.contains("ten sang che") || txt.contains("ten giai phap")) {
                    hasNameCol = true;
                } else if (txt.equals("stt") || txt.contains("tac gia") || txt.contains("loai van bang")) {
                    hasSecondaryCol = true;
                }
            }
            if (hasNameCol && hasSecondaryCol) {
                headerRowIdx = r;
                // Map columns dynamically from header text
                for (int c = 0; c < Math.min(16, row.getLastCellNum()); c++) {
                    String h = normalizeText(getCellString(row.getCell(c), evaluator));
                    if (h.equals("stt")) colStt = c;
                    else if (h.contains("nam") || h.contains("ky")) colPeriod = c;
                    else if (h.contains("ten sang che") || h.contains("ten giai phap")) colName = c;
                    else if (h.contains("loai")) colType = c;
                    else if (h.contains("so van bang") || h.contains("so bang")) colPatentNo = c;
                    else if (h.contains("so don")) colAppNo = c;
                    else if (h.contains("ngay cap")) colGrantDate = c;
                    else if (h.contains("tac gia")) colAuthors = c;
                    else if (h.contains("don vi") || h.contains("khoa") || h.contains("vien")) colUnit = c;
                    else if (h.contains("chu van bang") || h.contains("so huu")) colOwner = c;
                    else if (h.contains("co quan cap")) colAuthority = c;
                    else if (h.contains("ghi chu") || h.contains("minh chung")) colNote = c;
                }
                break;
            }
        }

        if (headerRowIdx < 0) headerRowIdx = 3;

        for (int r = headerRowIdx + 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;

            String inventionName = getCellString(row.getCell(colName), evaluator);
            String patentNo = getCellString(row.getCell(colPatentNo), evaluator);
            String authors = getCellString(row.getCell(colAuthors), evaluator);

            if (inventionName.isEmpty() && patentNo.isEmpty()) {
                continue;
            }

            String rawPeriod = getCellString(row.getCell(colPeriod), evaluator);
            PeriodInfo pi = rawPeriod.isEmpty() ? defaultPeriod : normalizePeriod(rawPeriod, defaultPeriod.periodCode);
            periodMeta.putIfAbsent(pi.periodCode, pi);

            Integer sttVal = parseNonNegativeInt(row.getCell(colStt), evaluator);

            PatentDetailRow dr = new PatentDetailRow();
            dr.rowOrder = sttVal != null ? sttVal : (r - headerRowIdx);
            dr.periodCode = pi.periodCode;
            dr.reportPeriodLabel = pi.label;
            dr.inventionName = inventionName.isEmpty() ? ("Văn bằng " + patentNo) : inventionName;
            dr.ipType = normalizeIpType(getCellString(row.getCell(colType), evaluator));
            dr.patentNumber = patentNo;
            dr.applicationNumber = getCellString(row.getCell(colAppNo), evaluator);
            dr.grantDate = getCellString(row.getCell(colGrantDate), evaluator);
            dr.authors = authors;
            dr.authorUnit = getCellString(row.getCell(colUnit), evaluator);
            dr.ownerOrganization = getCellString(row.getCell(colOwner), evaluator);
            String auth = getCellString(row.getCell(colAuthority), evaluator);
            dr.issuingAuthority = auth.isEmpty() ? "Cục SHTT" : auth;
            dr.evidenceNote = colNote >= 0 ? getCellString(row.getCell(colNote), evaluator) : "";
            dr.batchId = batchId;

            detailsByPeriod.computeIfAbsent(pi.periodCode, k -> new ArrayList<>()).add(dr);
        }
    }

    private void parseSummarySheet(
            Sheet sheet,
            FormulaEvaluator evaluator,
            PeriodInfo defaultPeriod,
            String originalFilename,
            String batchId,
            Map<String, PatentSummaryRow> summaryFromSheet,
            Map<String, PeriodInfo> periodMeta) {

        int headerRowIdx = -1;
        int colPeriod = 1;
        int colPatent = -1;
        int colUtility = -1;
        int colTotal = 2;
        int colNote = -1;

        for (int r = 0; r <= Math.min(15, sheet.getLastRowNum()); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            int foundPeriodCol = -1;
            int foundMetricCol = -1;
            for (int c = 0; c < Math.min(10, row.getLastCellNum()); c++) {
                String txt = normalizeText(getCellString(row.getCell(c), evaluator));
                if (txt.isEmpty()) continue;
                if (foundPeriodCol < 0 && (txt.contains("nam") || txt.contains("ky"))) {
                    foundPeriodCol = c;
                } else if (foundMetricCol < 0 && (
                        txt.contains("so bang sang che")
                        || txt.contains("tong so duoc cap")
                        || txt.contains("tong so sang che")
                        || (txt.contains("tong") && (txt.contains("sang che") || txt.contains("duoc cap")))
                )) {
                    foundMetricCol = c;
                }
            }
            if (foundPeriodCol >= 0 && foundMetricCol >= 0) {
                headerRowIdx = r;
                colPeriod = -1;
                colPatent = -1;
                colUtility = -1;
                colTotal = -1;
                colNote = -1;
                for (int c = 0; c < Math.min(10, row.getLastCellNum()); c++) {
                    String h = normalizeText(getCellString(row.getCell(c), evaluator));
                    if (h.contains("nam") || h.contains("ky")) colPeriod = c;
                    else if (h.contains("tong")) colTotal = c;
                    else if (h.contains("sang che")) colPatent = c;
                    else if (h.contains("giai phap")) colUtility = c;
                    else if (h.contains("ghi chu")) colNote = c;
                }
                if (colPeriod < 0) colPeriod = 1;
                break;
            }
        }

        if (headerRowIdx < 0) headerRowIdx = 3;

        for (int r = headerRowIdx + 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;

            String rawPeriod = getCellString(row.getCell(colPeriod), evaluator);
            if (rawPeriod.isEmpty()) continue;

            Integer patentCount = colPatent >= 0 ? parseNonNegativeInt(row.getCell(colPatent), evaluator) : null;
            Integer utilityCount = colUtility >= 0 ? parseNonNegativeInt(row.getCell(colUtility), evaluator) : null;
            Integer totalCount = colTotal >= 0 ? parseNonNegativeInt(row.getCell(colTotal), evaluator) : null;
            if (patentCount == null && utilityCount == null && totalCount == null) {
                continue;
            }
            String notes = colNote >= 0 ? getCellString(row.getCell(colNote), evaluator) : "";

            int pCnt = patentCount != null ? patentCount : 0;
            int uCnt = utilityCount != null ? utilityCount : 0;
            int tot = totalCount != null ? totalCount : (pCnt + uCnt);

            PeriodInfo pi = normalizePeriod(rawPeriod, defaultPeriod.periodCode);
            periodMeta.putIfAbsent(pi.periodCode, pi);

            PatentSummaryRow sr = new PatentSummaryRow();
            sr.periodCode = pi.periodCode;
            sr.reportPeriodLabel = pi.label;
            sr.patentCount = pCnt;
            sr.utilitySolutionCount = uCnt;
            sr.totalGranted = tot;
            sr.sourceMode = "EXCEL_UPLOAD";
            sr.validationStatus = "OK";
            sr.notes = notes;
            sr.fileName = originalFilename;
            sr.batchId = batchId;

            summaryFromSheet.put(pi.periodCode, sr);
        }
    }

    private JSONObject buildDataResponse(String targetPeriod) {
        JSONObject res = new JSONObject();
        res.put("kpi_code", "N3.07");
        res.put("active_period", targetPeriod);

        List<Map<String, Object>> dbRows = jdbcTemplate.queryForList(
            "SELECT id, period_code, report_period_label, row_order, total_granted, patent_count, " +
            "utility_solution_count, source_mode, validation_status, notes, file_name, batch_id, uploaded_at " +
            "FROM dbo.kpi_n307_patent_summary ORDER BY report_period_label ASC, id ASC"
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
            int totalGranted = row.get("total_granted") != null ? ((Number) row.get("total_granted")).intValue() : 0;
            int patentCount = row.get("patent_count") != null ? ((Number) row.get("patent_count")).intValue() : 0;
            int utilityCount = row.get("utility_solution_count") != null ? ((Number) row.get("utility_solution_count")).intValue() : 0;

            jo.put("id", row.get("id"));
            jo.put("period_code", pCode);
            jo.put("report_period_label", label);
            jo.put("row_order", row.get("row_order"));
            jo.put("total_granted", totalGranted);
            jo.put("patent_count", patentCount);
            jo.put("utility_solution_count", utilityCount);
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
            int val = selected.getInt("total_granted");
            int pCnt = selected.getInt("patent_count");
            int uCnt = selected.getInt("utility_solution_count");
            String pCode = selected.getString("period_code");
            String label = selected.getString("report_period_label");
            String srcMode = selected.optString("source_mode", "EXCEL_UPLOAD");

            res.put("active_row", selected);
            res.put("active_report_label", label);
            res.put("active_value", val);
            String prefix = "MANUAL_DIRECT".equalsIgnoreCase(srcMode)
                    ? "Nhập trực tiếp"
                    : ("Từ tệp \"" + selected.optString("file_name", "Excel") + "\"");
            String calcNote = (pCnt > 0 || uCnt > 0)
                    ? String.format("[%s]: Kỳ %s có %d sáng chế & giải pháp hữu ích được cấp (%d Sáng chế, %d Giải pháp hữu ích).", prefix, label, val, pCnt, uCnt)
                    : String.format("[%s]: Kỳ %s có %d sáng chế, giải pháp hữu ích được cấp.", prefix, label, val);
            res.put("calc_note", calcNote);

            List<KpiBatchLedgerService.BatchRecord> activeLedgerBatches = Collections.emptyList();
            if (batchLedgerService != null) {
                ensureLegacySeededN307(pCode);
                activeLedgerBatches = batchLedgerService.appendBatchFieldsToDataResponse(
                        res, "N3.07", pCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG
                );
            }

            List<Map<String, Object>> detailRows;
            List<String> activeIds = KpiBatchLedgerService.extractActiveBatchIds(activeLedgerBatches);
            if (batchLedgerService != null && !activeIds.isEmpty()) {
                Object[] args = new Object[activeIds.size() + 1];
                args[0] = pCode;
                for (int i = 0; i < activeIds.size(); i++) args[i + 1] = activeIds.get(i);
                detailRows = jdbcTemplate.queryForList(
                    "SELECT TOP 500 id, period_code, report_period_label, row_order, invention_name, ip_type, " +
                    "patent_number, application_number, grant_date, authors, author_unit, owner_organization, " +
                    "issuing_authority, evidence_note, batch_id " +
                    "FROM dbo.kpi_n307_patent_details WHERE period_code = ? AND batch_id IN ("
                    + KpiBatchLedgerService.buildInPlaceholders(activeIds.size()) + ") ORDER BY row_order ASC, id ASC",
                    args
                );
            } else {
                detailRows = jdbcTemplate.queryForList(
                    "SELECT TOP 500 id, period_code, report_period_label, row_order, invention_name, ip_type, " +
                    "patent_number, application_number, grant_date, authors, author_unit, owner_organization, " +
                    "issuing_authority, evidence_note " +
                    "FROM dbo.kpi_n307_patent_details WHERE period_code = ? ORDER BY row_order ASC, id ASC",
                    pCode
                );
            }

            for (Map<String, Object> d : detailRows) {
                JSONObject dj = new JSONObject();
                dj.put("id", d.get("id"));
                dj.put("period_code", Objects.toString(d.get("period_code"), ""));
                dj.put("report_period_label", Objects.toString(d.get("report_period_label"), ""));
                dj.put("row_order", d.get("row_order"));
                dj.put("invention_name", Objects.toString(d.get("invention_name"), ""));
                dj.put("ip_type", Objects.toString(d.get("ip_type"), "Sáng chế"));
                dj.put("patent_number", Objects.toString(d.get("patent_number"), ""));
                dj.put("application_number", Objects.toString(d.get("application_number"), ""));
                dj.put("grant_date", Objects.toString(d.get("grant_date"), ""));
                dj.put("authors", Objects.toString(d.get("authors"), ""));
                dj.put("author_unit", Objects.toString(d.get("author_unit"), ""));
                dj.put("owner_organization", Objects.toString(d.get("owner_organization"), ""));
                dj.put("issuing_authority", Objects.toString(d.get("issuing_authority"), "Cục SHTT"));
                dj.put("evidence_note", Objects.toString(d.get("evidence_note"), ""));
                detailsArr.put(dj);
            }
        } else {
            res.put("active_value", JSONObject.NULL);
            if (batchLedgerService != null) {
                batchLedgerService.appendBatchFieldsToDataResponse(
                        res, "N3.07", targetInfo.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG
                );
            }
        }
        res.put("details", detailsArr);

        if (latestFileName != null && !latestFileName.isEmpty()) res.put("file_name", latestFileName);
        if (latestUploadedAt != null && !latestUploadedAt.isEmpty()) res.put("uploaded_at", latestUploadedAt);
        if (latestBatchId != null && !latestBatchId.isEmpty()) res.put("batch_id", latestBatchId);

        return res;
    }

    private void syncToKpiDataPoints(String periodCode, String reportLabel, int actualValue, String notes, String entrySource) {
        try {
            Integer kpiId = null;
            try {
                kpiId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 kpi_id FROM dbo.kpi_definitions WHERE kpi_code = 'N3.07' AND (is_deleted = 0 OR is_deleted IS NULL)",
                    Integer.class
                );
            } catch (Exception ignore) {}

            if (kpiId == null) {
                log.warn("KPI definition N3.07 not found in dbo.kpi_definitions; skipping kpi_data_points sync.");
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
                log.info("No matching period_id in dbo.period_instances for {}; skipping kpi_data_points sync for N3.07.", periodCode);
                return;
            }

            String checkSql = "SELECT TOP 1 data_id FROM dbo.kpi_data_points WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC";
            List<Map<String, Object>> existingRows = jdbcTemplate.queryForList(checkSql, kpiId, periodId);

            if (!existingRows.isEmpty()) {
                int dataId = ((Number) existingRows.get(0).get("data_id")).intValue();
                String updateSql = "UPDATE dbo.kpi_data_points SET actual_value = ?, updated_at = GETDATE(), notes = ?, entry_source = ?, updated_by_system = 'KpiN307Controller', is_auto_locked = 1 WHERE data_id = ?";
                jdbcTemplate.update(updateSql, actualValue, notes, entrySource, dataId);
            } else {
                String insertSql = "INSERT INTO dbo.kpi_data_points (kpi_id, period_id, actual_value, updated_at, status_id, notes, entry_source, updated_by_system, is_auto_locked) VALUES (?, ?, ?, GETDATE(), 5, ?, ?, 'KpiN307Controller', 1)";
                jdbcTemplate.update(insertSql, kpiId, periodId, actualValue, notes, entrySource);
            }
        } catch (Exception e) {
            log.warn("Could not sync KPI N3.07 ({}) to kpi_data_points: {}", periodCode, e.getMessage());
        }
    }

    private void setNullableString(PreparedStatement ps, int index, String val) throws SQLException {
        if (val == null || val.trim().isEmpty()) {
            ps.setNull(index, Types.NVARCHAR);
        } else {
            ps.setString(index, val.trim());
        }
    }

    private String getCellString(Cell cell, FormulaEvaluator evaluator) {
        if (cell == null) return "";
        try {
            if (cell.getCellType() == CellType.NUMERIC && DateUtil.isCellDateFormatted(cell)) {
                java.time.LocalDate ld = cell.getLocalDateTimeCellValue().toLocalDate();
                return String.format("%02d/%02d/%04d", ld.getDayOfMonth(), ld.getMonthValue(), ld.getYear());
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

    private static class PatentSummaryRow {
        int rowOrder;
        String periodCode;
        String reportPeriodLabel;
        int totalGranted;
        int patentCount;
        int utilitySolutionCount;
        String sourceMode;
        String validationStatus;
        String notes;
        String fileName;
        String batchId;
    }

    private static class PatentDetailRow {
        int rowOrder;
        String periodCode;
        String reportPeriodLabel;
        String inventionName;
        String ipType;
        String patentNumber;
        String applicationNumber;
        String grantDate;
        String authors;
        String authorUnit;
        String ownerOrganization;
        String issuingAuthority;
        String evidenceNote;
        String batchId;
    }
}
