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
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.text.Normalizer;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * KpiD808Controller - REST endpoints for KPI D8.08
 * "Tỷ lệ quy trình QA vận hành tự động" = (Quy trình tự động / Tổng quy trình QA) × 100%
 * Unit: % | Source: IMS QA | Owner: TT KT&ĐBCLGD | Cycle: Năm học
 * Supports both:
 *  - Excel upload with detailed inventory of QA processes & automation status
 *  - Direct manual count entry (automated_processes / total_processes)
 */
@RestController
@RequestMapping({"/api/kpi/d808", "/kpi/d808"})
public class KpiD808Controller {

    private static final Logger log = LoggerFactory.getLogger(KpiD808Controller.class);
    private static final boolean LONG_FORM = false;
    private static final String TEMPLATE_FILENAME = "mau_d808_quy_trinh_qa_tu_dong.xlsx";
    private static final String LONG_TEMPLATE_FILENAME = "mau_d808_quy_trinh_qa_tu_dong_long.xlsx";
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

    private static final String[][] DEFAULT_PTIT_PROCESSES = {
        {"QA-QT-01", "Khảo sát sinh viên đánh giá hoạt động giảng dạy cuối kỳ", "Khảo sát & Phản hồi", "TT KT&ĐBCLGD", "Tự động", "S-Link Survey / QA-IMS", "Tự động toàn phần (End-to-End)"},
        {"QA-QT-02", "Phân tích và phân loại ý kiến đóng góp khảo sát bằng AI", "Khảo sát & Phản hồi", "TT KT&ĐBCLGD", "Tự động", "QA-IMS (AI Pipeline)", "Tự động đồng bộ dữ liệu / Scheduler"},
        {"QA-QT-03", "Khảo sát tình hình việc làm cựu sinh viên sau tốt nghiệp", "Khảo sát & Phản hồi", "TT KT&ĐBCLGD / P. CT&CTSV", "Tự động", "S-Link Survey / QA-Dashboard", "Tự động toàn phần (End-to-End)"},
        {"QA-QT-04", "Khảo sát mức độ hài lòng của CBVC, giảng viên và người học", "Khảo sát & Phản hồi", "TT KT&ĐBCLGD", "Tự động", "S-Link Survey / QA-Dashboard", "Tự động toàn phần (End-to-End)"},
        {"QA-QT-05", "Quản lý yêu cầu hành động khắc phục và phòng ngừa (CAPA)", "CAPA & Cải tiến chất lượng", "TT KT&ĐBCLGD", "Tự động", "QA-IMS (CAPA Module)", "Workflow phê duyệt điện tử"},
        {"QA-QT-06", "Thu thập, phê duyệt và tổng hợp bộ chỉ số KPI đảm bảo chất lượng", "Quản lý KPI & Báo cáo", "TT KT&ĐBCLGD", "Tự động", "QA-Dashboard", "Tự động toàn phần (End-to-End)"},
        {"QA-QT-07", "Đồng bộ và tính toán tự động KPI từ các CSDL chuyên ngành", "Quản lý KPI & Báo cáo", "TT KT&ĐBCLGD", "Tự động", "kdAPIs / QA-Dashboard", "Tự động đồng bộ dữ liệu / Scheduler"},
        {"QA-QT-08", "Quản lý kho minh chứng và liên kết tiêu chuẩn/tiêu chí kiểm định", "Quản lý Văn bản & Minh chứng", "TT KT&ĐBCLGD", "Tự động", "QA-IMS / CSDL Kiểm định", "Tự động toàn phần (End-to-End)"},
        {"QA-QT-09", "Quản lý ban hành, lưu trữ và kiểm soát văn bản hệ thống QA", "Quản lý Văn bản & Minh chứng", "TT KT&ĐBCLGD", "Tự động", "QA-IMS (Document Management)", "Workflow phê duyệt điện tử"},
        {"QA-QT-10", "Lập kế hoạch và điều phối đoàn đánh giá ngoài (ĐGN)", "Kiểm định & Tự đánh giá", "TT KT&ĐBCLGD", "Tự động", "QA-EX", "Workflow phê duyệt điện tử"},
        {"QA-QT-11", "Viết và thẩm định Báo cáo Tự đánh giá (SAR) cấp CSGD & CTĐT", "Kiểm định & Tự đánh giá", "TT KT&ĐBCLGD", "Bán tự động", "QA-IMS (OnlyOffice) / Word", "Bán tự động (Excel/Email)"},
        {"QA-QT-12", "Rà soát, cập nhật chuẩn đầu ra (CĐR) và đề cương chi tiết học phần", "Đảm bảo chất lượng nội bộ (IQA)", "TT KT&ĐBCLGD / P. Đào tạo", "Bán tự động", "SIS / Email / Biểu mẫu điện tử", "Bán tự động (Excel/Email)"},
        {"QA-QT-13", "Phân tích phổ điểm, chất lượng đề thi và công tác khảo thí sau học kỳ", "Khảo thí & Đánh giá học phần", "TT KT&ĐBCLGD", "Bán tự động", "Hệ thống Khảo thí / Excel", "Bán tự động (Excel/Email)"},
        {"QA-QT-14", "Kiểm tra, đánh giá nội bộ (Internal Audit) định kỳ tại các đơn vị", "Đảm bảo chất lượng nội bộ (IQA)", "TT KT&ĐBCLGD", "Thủ công", "Biểu mẫu giấy / Checklist Word", "Thủ công"},
        {"QA-QT-15", "Khảo sát ý kiến nhà sử dụng lao động và đối tác doanh nghiệp", "Khảo sát & Phản hồi", "TT KT&ĐBCLGD / Các Khoa", "Bán tự động", "Google Forms / S-Link / Email", "Bán tự động (Excel/Email)"},
        {"QA-QT-16", "Đối sánh chất lượng (Benchmarking) với các cơ sở GDĐH trong và ngoài nước", "Đảm bảo chất lượng nội bộ (IQA)", "TT KT&ĐBCLGD", "Thủ công", "Báo cáo tổng hợp / Excel", "Thủ công"}
    };

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private kpiExtend kpiExtendService;

    @Autowired(required = false)
    private KpiBatchLedgerService batchLedgerService;

    @PostConstruct
    public void initTable() {
        // Tables dbo.kpi_d808_qa_process_summary and dbo.kpi_d808_qa_process_details are managed via migration V84.
    }

    private static class PeriodInfo {
        final String periodCode;
        final String label;

        PeriodInfo(String periodCode, String label) {
            this.periodCode = periodCode;
            this.label = label;
        }
    }

    private PeriodInfo defaultCurrentSchoolYear() {
        LocalDate now = LocalDate.now();
        int startYr = now.getMonthValue() >= 8 ? now.getYear() : now.getYear() - 1;
        String sy = startYr + "-" + (startYr + 1);
        return new PeriodInfo("SCHOOLYEAR_" + sy, sy);
    }

    private PeriodInfo normalizePeriod(String raw, String fallbackPeriod) {
        String candidate = (raw != null && !raw.trim().isEmpty()) ? raw.trim() : fallbackPeriod;
        if (candidate == null || candidate.trim().isEmpty()) {
            return defaultCurrentSchoolYear();
        }

        String clean = candidate.trim();
        Matcher syMatcher = Pattern.compile("(\\d{4})\\s*[-_–/]\\s*(\\d{4})").matcher(clean);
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

    private String normalizeProcessGroup(String raw) {
        String norm = normalizeText(raw);
        if (norm.contains("khao sat") || norm.contains("phan hoi") || norm.contains("survey")) {
            return "Khảo sát & Phản hồi";
        }
        if (norm.contains("kiem dinh") || norm.contains("tu danh gia") || norm.contains("danh gia ngoai") || norm.contains("sar")) {
            return "Kiểm định & Tự đánh giá";
        }
        if (norm.contains("capa") || norm.contains("cai tien") || norm.contains("khac phuc")) {
            return "CAPA & Cải tiến chất lượng";
        }
        if (norm.contains("kpi") || norm.contains("bao cao") || norm.contains("chi so")) {
            return "Quản lý KPI & Báo cáo";
        }
        if (norm.contains("van ban") || norm.contains("minh chung") || norm.contains("ho so")) {
            return "Quản lý Văn bản & Minh chứng";
        }
        if (norm.contains("khao thi") || norm.contains("de thi") || norm.contains("hoc phan")) {
            return "Khảo thí & Đánh giá học phần";
        }
        if (norm.contains("khac") || norm.contains("other")) {
            return "Khác";
        }
        return "Đảm bảo chất lượng nội bộ (IQA)";
    }

    /**
     * Parses automation status into one of: AUTOMATED, SEMI_AUTOMATED, MANUAL.
     * Only AUTOMATED counts toward the D8.08 numerator (is_automated = true).
     */
    private String parseAutomationStatus(String raw, String automationLevel) {
        String norm = normalizeText(raw);
        if (!norm.isEmpty()) {
            if (norm.contains("ban tu dong") || norm.contains("semi") || norm.contains("mot phan") || norm.contains("partial")) {
                return "SEMI_AUTOMATED";
            }
            if (norm.contains("thu cong") || norm.contains("manual") || norm.contains("chua tu dong")
                    || norm.equals("chua") || norm.equals("khong") || norm.equals("no") || norm.equals("0") || norm.equals("false")) {
                return "MANUAL";
            }
            if (norm.contains("tu dong") || norm.equals("automated") || norm.equals("auto")
                    || norm.equals("co") || norm.equals("yes") || norm.equals("x") || norm.equals("1") || norm.equals("true")) {
                return "AUTOMATED";
            }
        }
        // Fallback from automation_level if status cell left blank
        String lvl = normalizeText(automationLevel);
        if (!lvl.isEmpty()) {
            if (lvl.contains("ban tu dong") || lvl.contains("semi")) return "SEMI_AUTOMATED";
            if (lvl.contains("thu cong") || lvl.contains("manual")) return "MANUAL";
            if (lvl.contains("tu dong") || lvl.contains("workflow") || lvl.contains("end-to-end") || lvl.contains("scheduler")) {
                return "AUTOMATED";
            }
        }
        return "MANUAL";
    }

    private double computeRate(int automated, int total) {
        if (total <= 0) return 0.0;
        return BigDecimal.valueOf((automated * 100.0) / total)
                .setScale(2, RoundingMode.HALF_UP)
                .doubleValue();
    }

    // -------------------------------------------------------------------------
    // 1. GET /kpi/d808/template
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
            log.error("Error downloading D8.08 template", e);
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
            wsSummary.createRow(1).createCell(0).setCellValue("Biểu mẫu nhập liệu KPI D8.08 — TỶ LỆ QUY TRÌNH QA VẬN HÀNH TỰ ĐỘNG");
            Row hdr = wsSummary.createRow(3);
            hdr.createCell(0).setCellValue("Năm học");
            hdr.createCell(1).setCellValue("Tổng số quy trình QA");
            hdr.createCell(2).setCellValue("Số quy trình tự động");
            wsSummary.createRow(4).createCell(0).setCellValue("2026-2027");

            XSSFSheet wsGuide = wb.createSheet("Huongdan");
            wsGuide.createRow(0).createCell(0).setCellValue("HƯỚNG DẪN SỬ DỤNG BIỂU MẪU NHẬP LIỆU KPI D8.08 — TỶ LỆ QUY TRÌNH QA VẬN HÀNH TỰ ĐỘNG");
            wsGuide.createRow(1).createCell(0).setCellValue("Nhập Năm học, Tổng số quy trình QA và Số quy trình tự động trên sheet Tong hop.");

            wb.write(out);
            return out.toByteArray();
        }
    }

    private byte[] generateFallbackTemplateBytes() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {

            XSSFSheet wsDetail = wb.createSheet("Danh_sach_quy_trinh_QA");
            wsDetail.addMergedRegion(new CellRangeAddress(0, 0, 0, 6));
            wsDetail.createRow(0).createCell(0).setCellValue("BIỂU MẪU KPI D8.08: DANH SÁCH QUY TRÌNH QA & TRẠNG THÁI VẬN HÀNH TỰ ĐỘNG");
            wsDetail.addMergedRegion(new CellRangeAddress(1, 1, 0, 6));
            wsDetail.createRow(1).createCell(0).setCellValue("D8.08 = (Quy trình tự động / Tổng quy trình QA) × 100% | TT KT&ĐBCLGD | Năm học");

            Row hRow = wsDetail.createRow(3);
            String[] headers = {
                "STT", "Năm học (*)", "Tên quy trình QA (*)",
                "Nhóm quy trình QA", "Đơn vị chủ trì / Vận hành", "Trạng thái vận hành (*)",
                "Hệ thống / Nền tảng vận hành"
            };
            for (int i = 0; i < headers.length; i++) {
                hRow.createCell(i).setCellValue(headers[i]);
            }
            for (int i = 1; i <= 60; i++) {
                Row r = wsDetail.createRow(3 + i);
                r.createCell(0).setCellValue(i);
                if (i <= DEFAULT_PTIT_PROCESSES.length) {
                    String[] p = DEFAULT_PTIT_PROCESSES[i - 1];
                    r.createCell(1).setCellValue("2025-2026");
                    r.createCell(2).setCellValue(p[1]);
                    r.createCell(3).setCellValue(p[2]);
                    r.createCell(4).setCellValue(p[3]);
                    r.createCell(5).setCellValue(p[4]);
                    r.createCell(6).setCellValue(p[5]);
                }
            }

            XSSFSheet wsSummary = wb.createSheet("Tong_hop_D808");
            wsSummary.addMergedRegion(new CellRangeAddress(0, 0, 0, 6));
            wsSummary.createRow(0).createCell(0).setCellValue("TỔNG HỢP TỶ LỆ QUY TRÌNH QA VẬN HÀNH TỰ ĐỘNG (KPI D8.08)");
            Row sHeader = wsSummary.createRow(3);
            String[] sHeaders = {
                "STT", "Năm học (*)", "Tổng số quy trình QA", "Số quy trình tự động",
                "Số quy trình bán tự động", "Số quy trình thủ công", "Tỷ lệ D8.08 (%)"
            };
            for (int i = 0; i < sHeaders.length; i++) {
                sHeader.createCell(i).setCellValue(sHeaders[i]);
            }
            String[] labels = {"2023-2024", "2024-2025", "2025-2026", "2026-2027"};
            for (int i = 0; i < labels.length; i++) {
                Row r = wsSummary.createRow(4 + i);
                r.createCell(0).setCellValue(i + 1);
                r.createCell(1).setCellValue(labels[i]);
            }

            XSSFSheet wsInfo = wb.createSheet("Huong_dan");
            wsInfo.createRow(0).createCell(0).setCellValue("HƯỚNG DẪN NHẬP LIỆU BIỂU MẪU KPI D8.08 – TỶ LỆ QUY TRÌNH QA VẬN HÀNH TỰ ĐỘNG");

            wb.write(out);
            return out.toByteArray();
        }
    }

    // -------------------------------------------------------------------------
    // 2. POST /kpi/d808/upload
    // -------------------------------------------------------------------------
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<String> uploadQaProcessesExcel(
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
        boolean hasExplicitPeriod = period != null && !period.trim().isEmpty();
        PeriodInfo defaultPeriod = normalizePeriod(period, null);

        try {
            byte[] fileBytes = file.getBytes();
            Map<String, List<QaProcessDetailRow>> detailsByPeriod = new LinkedHashMap<>();
            Map<String, PeriodInfo> periodMeta = new LinkedHashMap<>();
            List<String> validationErrors = new ArrayList<>();
            Map<String, QaProcessSummaryRow> summaryFromSheet = new LinkedHashMap<>();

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
            Map<String, QaProcessSummaryRow> finalSummaries = new LinkedHashMap<>();
            int rowIdx = 1;

            for (Map.Entry<String, List<QaProcessDetailRow>> entry : detailsByPeriod.entrySet()) {
                String pCode = entry.getKey();
                List<QaProcessDetailRow> rawList = entry.getValue();
                if (rawList.isEmpty()) continue;

                // Deduplicate by non-empty process_code or normalized process_name within the same period
                Set<String> seenCodes = new HashSet<>();
                Set<String> seenNames = new HashSet<>();
                List<QaProcessDetailRow> deduped = new ArrayList<>();
                int automatedCount = 0;
                int semiCount = 0;
                int manualCount = 0;

                for (QaProcessDetailRow dr : rawList) {
                    String codeKey = dr.processCode != null ? dr.processCode.trim().toUpperCase(Locale.ROOT) : "";
                    String nameKey = normalizeText(dr.processName);
                    if (!codeKey.isEmpty()) {
                        if (!seenCodes.add(codeKey)) continue;
                    } else if (!nameKey.isEmpty()) {
                        if (!seenNames.add(nameKey)) continue;
                    }
                    deduped.add(dr);
                    if ("AUTOMATED".equals(dr.automationStatus)) {
                        automatedCount++;
                    } else if ("SEMI_AUTOMATED".equals(dr.automationStatus)) {
                        semiCount++;
                    } else {
                        manualCount++;
                    }
                }
                entry.setValue(deduped);

                PeriodInfo pi = periodMeta.getOrDefault(pCode, defaultPeriod);
                QaProcessSummaryRow sr = new QaProcessSummaryRow();
                sr.rowOrder = rowIdx++;
                sr.periodCode = pCode;
                sr.reportPeriodLabel = pi.label;
                sr.totalProcesses = deduped.size();
                sr.automatedProcesses = automatedCount;
                sr.semiAutomatedProcesses = semiCount;
                sr.manualProcesses = manualCount;
                sr.automationRate = computeRate(automatedCount, deduped.size());
                sr.sourceMode = "EXCEL_UPLOAD";
                sr.validationStatus = "OK";
                QaProcessSummaryRow sheetNoteRow = summaryFromSheet.get(pCode);
                sr.notes = (sheetNoteRow != null && sheetNoteRow.notes != null && !sheetNoteRow.notes.isEmpty())
                        ? sheetNoteRow.notes
                        : String.format("Tổng hợp từ %d quy trình QA (%d tự động, %d bán tự động, %d thủ công; tỷ lệ %.2f%%).",
                                sr.totalProcesses, sr.automatedProcesses, sr.semiAutomatedProcesses, sr.manualProcesses, sr.automationRate);
                sr.fileName = originalFilename;
                sr.batchId = batchId;

                finalSummaries.put(pCode, sr);
            }

            // Also include periods entered only in Tong_hop_D808 sheet (with totalProcesses > 0)
            for (Map.Entry<String, QaProcessSummaryRow> entry : summaryFromSheet.entrySet()) {
                String pCode = entry.getKey();
                QaProcessSummaryRow candidate = entry.getValue();
                if (!finalSummaries.containsKey(pCode) && candidate.totalProcesses > 0) {
                    candidate.rowOrder = rowIdx++;
                    finalSummaries.put(pCode, candidate);
                }
            }

            if (finalSummaries.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", "Không tìm thấy dữ liệu quy trình QA hợp lệ trong tệp Excel. Vui lòng nhập danh sách tại Sheet \"Danh_sach_quy_trinh_QA\" hoặc số tổng hợp tại Sheet \"Tong_hop_D808\".");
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
                Map.Entry<String, QaProcessSummaryRow> only = finalSummaries.entrySet().iterator().next();
                return handleMultiBatchUploadD808(
                        only.getKey(), only.getValue(), detailsByPeriod.get(only.getKey()),
                        fileBytes, originalFilename, uploadedBy, uploadedByName,
                        KpiBatchLedgerService.UploadMode.parse(uploadModeParam),
                        targetBatchId, batchLabel, sourceOrgId, sourceOrgName,
                        duplicateStrategy, sharedDenominator, dryRun, confirmWarnings
                );
            }

            // Persist per period (replace existing records for uploaded periods)
            for (QaProcessSummaryRow sr : finalSummaries.values()) {
                jdbcTemplate.update("DELETE FROM dbo.kpi_d808_qa_process_summary WHERE period_code = ?", sr.periodCode);
                jdbcTemplate.update(
                    "INSERT INTO dbo.kpi_d808_qa_process_summary " +
                    "(period_code, report_period_label, row_order, total_processes, automated_processes, " +
                    " semi_automated_processes, manual_processes, automation_rate, source_mode, validation_status, " +
                    " notes, file_name, uploaded_by, uploaded_at, updated_at, batch_id) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, SYSDATETIME(), SYSDATETIME(), ?)",
                    sr.periodCode, sr.reportPeriodLabel, sr.rowOrder,
                    sr.totalProcesses, sr.automatedProcesses,
                    sr.semiAutomatedProcesses, sr.manualProcesses,
                    BigDecimal.valueOf(sr.automationRate), sr.sourceMode, sr.validationStatus,
                    sr.notes, sr.fileName, uploadedBy, sr.batchId
                );

                List<QaProcessDetailRow> pDetails = detailsByPeriod.get(sr.periodCode);
                jdbcTemplate.update("DELETE FROM dbo.kpi_d808_qa_process_details WHERE period_code = ?", sr.periodCode);
                if (pDetails != null && !pDetails.isEmpty()) {
                    batchInsertDetails(pDetails);
                }

                syncKpiDataPoint(sr.periodCode, sr.reportPeriodLabel, sr.automationRate, sr.notes, "EXCEL_UPLOAD");
            }

            String activePeriodCode = finalSummaries.containsKey(defaultPeriod.periodCode)
                    ? defaultPeriod.periodCode
                    : finalSummaries.keySet().iterator().next();
            QaProcessSummaryRow activeSummary = finalSummaries.get(activePeriodCode);

            JSONObject responsePayload = buildDataResponse(activePeriodCode);
            responsePayload.put("status", "SUCCESS");
            responsePayload.put("uploaded_periods", finalSummaries.size());
            responsePayload.put("file_name", originalFilename);
            responsePayload.put("calc_note", String.format(
                "[Từ tệp \"%s\"]: Chỉ số D8.08 năm học %s = %d/%d quy trình QA vận hành tự động (%.2f%%; %d bán tự động, %d thủ công).",
                originalFilename, activeSummary.reportPeriodLabel,
                activeSummary.automatedProcesses, activeSummary.totalProcesses, activeSummary.automationRate,
                activeSummary.semiAutomatedProcesses, activeSummary.manualProcesses
            ));
            responsePayload.put("message", String.format(
                "Đã tải lên thành công dữ liệu D8.08 cho %d kỳ báo cáo (Năm học %s: %.2f%% — %d/%d quy trình tự động).",
                finalSummaries.size(), activeSummary.reportPeriodLabel,
                activeSummary.automationRate, activeSummary.automatedProcesses, activeSummary.totalProcesses
            ));

            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(responsePayload.toString());

        } catch (Exception e) {
            log.error("Failed to upload D8.08 QA processes Excel", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi xử lý tệp Excel D8.08: " + e.getMessage());
            return ResponseEntity.internalServerError().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 3. POST /kpi/d808/save (Direct manual entry)
    // -------------------------------------------------------------------------
    @PostMapping(value = "/save", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> saveManualQaProcesses(@RequestBody Map<String, Object> body) {
        JSONObject result = new JSONObject();
        try {
            String rawPeriod = body.get("period") != null ? String.valueOf(body.get("period")) : null;
            PeriodInfo pi = normalizePeriod(rawPeriod, null);

            Integer automatedProcesses = parseJsonNonNegativeInt(body.get("automated_processes"));
            Integer totalProcesses = parseJsonNonNegativeInt(body.get("total_processes"));
            Integer semiAutomatedProcesses = parseJsonNonNegativeInt(body.get("semi_automated_processes"));

            if (totalProcesses == null || totalProcesses <= 0) {
                result.put("status", "ERROR");
                result.put("message", "Tổng số quy trình QA phải là số nguyên lớn hơn 0.");
                return ResponseEntity.badRequest().body(result.toString());
            }
            if (automatedProcesses == null || automatedProcesses < 0) {
                result.put("status", "ERROR");
                result.put("message", "Số quy trình QA vận hành tự động phải là số nguyên ≥ 0.");
                return ResponseEntity.badRequest().body(result.toString());
            }
            if (automatedProcesses > totalProcesses) {
                result.put("status", "ERROR");
                result.put("message", "Số quy trình QA vận hành tự động không được lớn hơn Tổng số quy trình QA.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            int semiCount = (semiAutomatedProcesses != null && semiAutomatedProcesses >= 0)
                    ? Math.min(semiAutomatedProcesses, totalProcesses - automatedProcesses)
                    : 0;
            int manualCount = Math.max(0, totalProcesses - automatedProcesses - semiCount);
            double rate = computeRate(automatedProcesses, totalProcesses);

            String notes = body.get("notes") != null ? String.valueOf(body.get("notes")).trim() : "";
            if (notes.isEmpty()) {
                notes = String.format("Nhập trực tiếp: %d/%d quy trình QA vận hành tự động (%.2f%%).",
                        automatedProcesses, totalProcesses, rate);
            }
            Integer uploadedBy = parseJsonNonNegativeInt(body.get("uploaded_by"));
            String batchId = UUID.randomUUID().toString();

            jdbcTemplate.update("DELETE FROM dbo.kpi_d808_qa_process_summary WHERE period_code = ?", pi.periodCode);
            jdbcTemplate.update("DELETE FROM dbo.kpi_d808_qa_process_details WHERE period_code = ?", pi.periodCode);

            jdbcTemplate.update(
                "INSERT INTO dbo.kpi_d808_qa_process_summary " +
                "(period_code, report_period_label, row_order, total_processes, automated_processes, " +
                " semi_automated_processes, manual_processes, automation_rate, source_mode, validation_status, " +
                " notes, file_name, uploaded_by, uploaded_at, updated_at, batch_id) " +
                "VALUES (?, ?, 1, ?, ?, ?, ?, ?, N'MANUAL_DIRECT', N'OK', ?, NULL, ?, SYSDATETIME(), SYSDATETIME(), ?)",
                pi.periodCode, pi.label, totalProcesses, automatedProcesses,
                semiCount, manualCount, BigDecimal.valueOf(rate), notes, uploadedBy, batchId
            );

            syncKpiDataPoint(pi.periodCode, pi.label, rate, notes, "MANUAL_DIRECT");

            JSONObject responsePayload = buildDataResponse(pi.periodCode);
            responsePayload.put("status", "SUCCESS");
            responsePayload.put("calc_note", String.format(
                "[Nhập trực tiếp]: Chỉ số D8.08 năm học %s = %d/%d quy trình QA vận hành tự động (%.2f%%).",
                pi.label, automatedProcesses, totalProcesses, rate
            ));
            responsePayload.put("message", String.format(
                "Đã lưu thành công dữ liệu D8.08 năm học %s (%.2f%% — %d/%d quy trình QA tự động).",
                pi.label, rate, automatedProcesses, totalProcesses
            ));

            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(responsePayload.toString());

        } catch (Exception e) {
            log.error("Failed to save manual D8.08 data", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi lưu dữ liệu D8.08: " + e.getMessage());
            return ResponseEntity.internalServerError().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 4. GET /kpi/d808/data
    // -------------------------------------------------------------------------
    @GetMapping("/data")
    public ResponseEntity<String> getQaProcesses(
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
            log.error("Error fetching D8.08 data", e);
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", "Lỗi truy vấn dữ liệu D8.08: " + e.getMessage());
            return ResponseEntity.internalServerError().body(err.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 5. DELETE /kpi/d808/data
    // -------------------------------------------------------------------------
    @DeleteMapping("/data")
    public ResponseEntity<String> deleteQaProcesses(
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
                if (batchLedgerService.isPeriodApproved("D8.08", pi.periodCode)) return KpiBatchLedgerService.buildPeriodApprovedResponse("D8.08", pi.periodCode);
                ensureLegacySeededD808(pi.periodCode);
                batchLedgerService.deleteAllBatches("D8.08", pi.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, KpiShortFormController.ShortShape.RATIO, actorId, actorName, "Xóa toàn bộ các đợt dữ liệu D8.08 trong kỳ");
                jdbcTemplate.update("DELETE FROM dbo.kpi_d808_qa_process_summary WHERE period_code = ? OR report_period_label = ?", pi.periodCode, pi.label);
                if (kpiExtendService != null) { try { kpiExtendService.invalidateKpisWithAssignmentsCache(); } catch (Exception ignore) {} }
                JSONObject payload = buildDataResponse(pi.periodCode);
                payload.put("status", "SUCCESS").put("message", "Đã xóa toàn bộ các đợt dữ liệu D8.08 (có thể khôi phục từ Lịch sử).");
                return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(payload.toString());
            }
            int deletedSummary = jdbcTemplate.update(
                "DELETE FROM dbo.kpi_d808_qa_process_summary WHERE period_code = ? OR report_period_label = ?",
                pi.periodCode, pi.label
            );
            int deletedDetails = jdbcTemplate.update(
                "DELETE FROM dbo.kpi_d808_qa_process_details WHERE period_code = ? OR report_period_label = ?",
                pi.periodCode, pi.label
            );

            if (kpiExtendService != null) {
                try {
                    kpiExtendService.invalidateKpisWithAssignmentsCache();
                } catch (Exception ignore) {}
            }

            JSONObject payload = buildDataResponse(pi.periodCode);
            payload.put("status", "SUCCESS");
            payload.put("deleted_summary", deletedSummary);
            payload.put("deleted_details", deletedDetails);
            payload.put("message", String.format("Đã xóa dữ liệu D8.08 của kỳ %s.", pi.label));
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload.toString());
        } catch (Exception e) {
            log.error("Error deleting D8.08 data", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi xóa dữ liệu D8.08: " + e.getMessage());
            return ResponseEntity.internalServerError().body(result.toString());
        }
    }

    @DeleteMapping(value = "/batches/{batchId}", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteSingleBatchD808(@PathVariable("batchId") String batchId, @RequestParam("period") String period, @RequestParam(value = "actor_id", required = false) Integer actorId, @RequestParam(value = "actor_name", required = false) String actorName) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        PeriodInfo pi = normalizePeriod(period, null);
        if (batchLedgerService.isPeriodApproved("D8.08", pi.periodCode)) return KpiBatchLedgerService.buildPeriodApprovedResponse("D8.08", pi.periodCode);
        ensureLegacySeededD808(pi.periodCode);
        KpiBatchLedgerService.MutationOutcome outcome = batchLedgerService.deleteBatch("D8.08", pi.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, KpiShortFormController.ShortShape.RATIO, batchId, actorId, actorName, null);
        if (outcome.error != null) return ResponseEntity.status(404).body(new JSONObject().put("status", "ERROR").put("message", outcome.error).toString());
        recomputeSummaryFromActiveBatchesD808(pi, outcome.activeBatches, outcome.aggregate, actorId);
        JSONObject payload = buildDataResponse(pi.periodCode);
        payload.put("status", "SUCCESS").put("operation_id", outcome.operationId).put("message", outcome.activeBatches.isEmpty() ? "Đã xóa đợt cuối cùng." : "Đã xóa đợt dữ liệu và tính lại tỷ lệ D8.08.");
        return ResponseEntity.ok(payload.toString());
    }

    @PatchMapping(value = "/batches/{batchId}", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> renameBatchD808(@PathVariable("batchId") String batchId, @RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        PeriodInfo pi = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        boolean ok = batchLedgerService.updateBatchMetadata("D8.08", pi.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, batchId,
                body != null && body.get("batch_label") != null ? String.valueOf(body.get("batch_label")) : null,
                body != null && body.get("notes") != null ? String.valueOf(body.get("notes")) : null);
        if (!ok) return ResponseEntity.status(404).body(new JSONObject().put("status", "ERROR").put("message", "Không tìm thấy đợt dữ liệu.").toString());
        JSONObject payload = buildDataResponse(pi.periodCode); payload.put("status", "SUCCESS");
        return ResponseEntity.ok(payload.toString());
    }

    @PostMapping(value = "/batches/restore", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> restoreBatchD808(@RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        PeriodInfo pi = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        if (batchLedgerService.isPeriodApproved("D8.08", pi.periodCode)) return KpiBatchLedgerService.buildPeriodApprovedResponse("D8.08", pi.periodCode);
        String opId = body != null && body.get("operation_id") != null ? String.valueOf(body.get("operation_id")) : null;
        String batchId = body != null && body.get("batch_id") != null ? String.valueOf(body.get("batch_id")) : null;
        Integer actorId = body != null && body.get("actor_id") instanceof Number ? ((Number) body.get("actor_id")).intValue() : null;
        String actorName = body != null && body.get("actor_name") != null ? String.valueOf(body.get("actor_name")) : null;
        KpiBatchLedgerService.MutationOutcome outcome = batchLedgerService.restoreBatchOrOperation("D8.08", pi.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, KpiShortFormController.ShortShape.RATIO, opId, batchId, actorId, actorName);
        if (outcome.error != null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", outcome.error).toString());
        recomputeSummaryFromActiveBatchesD808(pi, outcome.activeBatches, outcome.aggregate, actorId);
        JSONObject payload = buildDataResponse(pi.periodCode);
        payload.put("status", "SUCCESS").put("operation_id", outcome.operationId).put("message", "Đã khôi phục thành công dữ liệu D8.08 từ lịch sử.");
        return ResponseEntity.ok(payload.toString());
    }

    private String processNaturalKey(String code, String name) {
        String c = code != null ? code.trim().toUpperCase(Locale.ROOT) : "";
        if (!c.isEmpty()) return "CODE:" + c;
        String n = normalizeText(name);
        return n.isEmpty() ? "" : ("NAME:" + n);
    }

    private Map<String, Set<String>> loadExistingProcessKeysByBatch(String pCode, List<KpiBatchLedgerService.BatchRecord> activeBatches) {
        Map<String, Set<String>> map = new LinkedHashMap<>();
        List<String> ids = KpiBatchLedgerService.extractActiveBatchIds(activeBatches);
        if (ids.isEmpty()) return map;
        Object[] args = new Object[ids.size() + 1]; args[0] = pCode;
        for (int i = 0; i < ids.size(); i++) args[i + 1] = ids.get(i);
        try {
            for (Map<String, Object> r : jdbcTemplate.queryForList(
                    "SELECT batch_id, process_code, process_name FROM dbo.kpi_d808_qa_process_details WHERE period_code = ? AND batch_id IN ("
                            + KpiBatchLedgerService.buildInPlaceholders(ids.size()) + ")", args)) {
                String bId = Objects.toString(r.get("batch_id"), "");
                String k = processNaturalKey(Objects.toString(r.get("process_code"), ""), Objects.toString(r.get("process_name"), ""));
                if (!bId.isEmpty() && !k.isEmpty()) map.computeIfAbsent(bId, x -> new HashSet<>()).add(k);
            }
        } catch (Exception e) { log.debug("loadExistingProcessKeysByBatch notice: {}", e.getMessage()); }
        return map;
    }

    private void ensureLegacySeededD808(String periodCode) {
        if (batchLedgerService == null) return;
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT TOP 1 period_code, report_period_label, total_processes, automated_processes, semi_automated_processes, automation_rate, source_mode, file_name, notes, uploaded_by, batch_id "
                            + "FROM dbo.kpi_d808_qa_process_summary WHERE period_code = ? ORDER BY id DESC", periodCode);
            if (rows.isEmpty()) return;
            Map<String, Object> r = rows.get(0);
            int total = r.get("total_processes") instanceof Number ? ((Number) r.get("total_processes")).intValue() : 0;
            int auto = r.get("automated_processes") instanceof Number ? ((Number) r.get("automated_processes")).intValue() : 0;
            int semi = r.get("semi_automated_processes") instanceof Number ? ((Number) r.get("semi_automated_processes")).intValue() : 0;
            double rate = r.get("automation_rate") instanceof Number ? ((Number) r.get("automation_rate")).doubleValue() : 0.0;
            batchLedgerService.ensureLegacyRosterSeeded("D8.08", periodCode, Objects.toString(r.get("report_period_label"), periodCode),
                    KpiSourcePrecedenceService.PROFILE_DEPT_LONG, Objects.toString(r.get("batch_id"), ""), KpiShortFormController.ShortShape.RATIO,
                    (double) auto, (double) total, rate, Math.max(total, 1), Objects.toString(r.get("source_mode"), "EXCEL_UPLOAD"),
                    Objects.toString(r.get("file_name"), null), Objects.toString(r.get("notes"), null),
                    r.get("uploaded_by") instanceof Number ? ((Number) r.get("uploaded_by")).intValue() : null);
            jdbcTemplate.update("UPDATE dbo.kpi_upload_batches SET metrics_json = ? WHERE kpi_code = N'D8.08' AND period_code = ? AND input_profile = N'DEPT_LONG' AND upload_mode = N'LEGACY_SEED' AND metrics_json IS NULL",
                    new JSONObject().put("semi_automated_processes", semi).toString(), periodCode);
        } catch (Exception e) { log.debug("ensureLegacySeededD808 notice: {}", e.getMessage()); }
    }

    private ResponseEntity<String> handleMultiBatchUploadD808(
            String pCode, QaProcessSummaryRow sr, List<QaProcessDetailRow> pDetails, byte[] fileBytes, String originalFilename,
            Integer uploadedBy, String uploadedByName, KpiBatchLedgerService.UploadMode requestedMode, String targetBatchId,
            String batchLabel, String sourceOrgId, String sourceOrgName, String duplicateStrategy, boolean sharedDenominator, boolean dryRun, boolean confirmWarnings) {
        PeriodInfo pi = new PeriodInfo(pCode, sr.reportPeriodLabel);
        if (!dryRun && batchLedgerService.isPeriodApproved("D8.08", pCode)) return KpiBatchLedgerService.buildPeriodApprovedResponse("D8.08", pCode);
        ensureLegacySeededD808(pCode);
        List<KpiBatchLedgerService.BatchRecord> activeBatches = batchLedgerService.listBatches("D8.08", pCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, false);
        boolean skipDuplicates = !"KEEP_NEW".equalsIgnoreCase(duplicateStrategy);
        KpiBatchLedgerService.RosterOverlapResult overlap = null;
        List<QaProcessDetailRow> effectiveDetails = pDetails != null ? new ArrayList<>(pDetails) : Collections.emptyList();

        if (!effectiveDetails.isEmpty() && !activeBatches.isEmpty() && requestedMode != KpiBatchLedgerService.UploadMode.REPLACE_ALL) {
            Map<String, String> incomingKeys = new LinkedHashMap<>();
            for (QaProcessDetailRow d : effectiveDetails) {
                String k = processNaturalKey(d.processCode, d.processName);
                if (!k.isEmpty()) incomingKeys.put(k, d.processName);
            }
            String excludeId = requestedMode == KpiBatchLedgerService.UploadMode.REPLACE_BATCH ? targetBatchId : null;
            overlap = KpiBatchLedgerService.detectRosterOverlap(incomingKeys, loadExistingProcessKeysByBatch(pCode, activeBatches), activeBatches, excludeId);
        }

        int effTotal = sr.totalProcesses, effAuto = sr.automatedProcesses, effSemi = sr.semiAutomatedProcesses;
        if (overlap != null && overlap.duplicateCount > 0 && skipDuplicates && (requestedMode == null || requestedMode == KpiBatchLedgerService.UploadMode.APPEND)) {
            List<QaProcessDetailRow> filtered = new ArrayList<>();
            int au = 0, sm = 0;
            for (QaProcessDetailRow d : effectiveDetails) {
                if (!overlap.duplicateKeys.contains(processNaturalKey(d.processCode, d.processName))) {
                    filtered.add(d);
                    if ("AUTOMATED".equals(d.automationStatus)) au++; else if ("SEMI_AUTOMATED".equals(d.automationStatus)) sm++;
                }
            }
            effectiveDetails = filtered; effTotal = filtered.size(); effAuto = au; effSemi = sm;
        }
        double effRate = computeRate(effAuto, Math.max(effTotal, 1));

        KpiBatchLedgerService.IncomingBatch incoming = new KpiBatchLedgerService.IncomingBatch();
        incoming.kpiCode = "D8.08"; incoming.periodCode = pCode; incoming.reportPeriodLabel = sr.reportPeriodLabel;
        incoming.inputProfile = KpiSourcePrecedenceService.PROFILE_DEPT_LONG; incoming.shortShape = KpiShortFormController.ShortShape.RATIO;
        incoming.numerator = (double) effAuto; incoming.denominator = (double) Math.max(effTotal, 1);
        incoming.sharedDenominator = sharedDenominator; incoming.computedValue = effRate;
        incoming.rowCount = Math.max(effectiveDetails.size(), 1);
        incoming.metricsJson = new JSONObject().put("semi_automated_processes", effSemi).toString();
        incoming.sourceMode = "EXCEL_UPLOAD"; incoming.batchLabel = batchLabel; incoming.sourceOrgId = sourceOrgId;
        incoming.sourceOrgName = sourceOrgName; incoming.fileName = originalFilename;
        incoming.fileSha256 = KpiBatchLedgerService.computeSha256(fileBytes); incoming.notes = sr.notes;
        incoming.uploadedBy = uploadedBy; incoming.uploadedByName = uploadedByName;

        KpiBatchLedgerService.PreviewReport preview = batchLedgerService.evaluatePreview(incoming, requestedMode, targetBatchId, activeBatches);
        if (overlap != null && overlap.duplicateCount > 0 && (requestedMode == null || requestedMode == KpiBatchLedgerService.UploadMode.APPEND)) {
            KpiBatchLedgerService.attachRosterOverlapWarning(preview, overlap, "quy trình QA");
        }
        if (dryRun) return KpiBatchLedgerService.buildPreviewResponse("D8.08", pCode, sr.reportPeriodLabel, "%", batchLedgerService.isPeriodApproved("D8.08", pCode), preview);
        if (preview.requiresModeSelection) return KpiBatchLedgerService.buildModeRequiredResponse(pCode, activeBatches.size(), preview);
        if (preview.hasHardErrors()) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", preview.hardErrors.get(0).message).put("preview", KpiBatchLedgerService.previewToJson(preview)).toString());
        if (preview.hasWarnings() && !confirmWarnings) return KpiBatchLedgerService.buildWarningsConflictResponse(pCode, preview);

        List<String> ackCodes = new ArrayList<>();
        for (KpiBatchLedgerService.GuardrailIssue w : preview.warnings) ackCodes.add(w.code);
        KpiBatchLedgerService.CommitOutcome committed = batchLedgerService.commitBatch(incoming, preview.effectiveMode, targetBatchId, ackCodes);
        String committedBatchId = committed.createdBatch.batchId;

        if (!effectiveDetails.isEmpty()) {
            for (QaProcessDetailRow d : effectiveDetails) d.batchId = committedBatchId;
            batchInsertDetails(effectiveDetails);
        }

        recomputeSummaryFromActiveBatchesD808(pi, committed.activeBatches, committed.aggregate, uploadedBy);
        JSONObject responsePayload = buildDataResponse(pCode);
        responsePayload.put("status", "SUCCESS").put("operation_id", committed.operationId).put("upload_mode", committed.uploadMode.name())
                .put("active_batch_count", committed.activeBatches.size()).put("file_name", originalFilename)
                .put("message", committed.activeBatches.size() > 1
                        ? String.format("Đã cập nhật Đợt #%d cho D8.08 (tổng hợp %d đợt = %.2f%%).", committed.createdBatch.batchNo, committed.activeBatches.size(), committed.aggregate.computedValue)
                        : String.format("Đã tải lên thành công dữ liệu D8.08 (%.2f%%).", effRate));
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(responsePayload.toString());
    }

    private void recomputeSummaryFromActiveBatchesD808(PeriodInfo pi, List<KpiBatchLedgerService.BatchRecord> activeBatches, KpiBatchLedgerService.AggregateSnapshot agg, Integer actorId) {
        jdbcTemplate.update("DELETE FROM dbo.kpi_d808_qa_process_summary WHERE period_code = ?", pi.periodCode);
        if (activeBatches == null || activeBatches.isEmpty() || agg == null || agg.computedValue == null) return;
        int auto = agg.numerator != null ? (int) Math.round(agg.numerator) : 0;
        int total = agg.denominator != null ? (int) Math.round(agg.denominator) : 0;
        int semi = 0;
        for (KpiBatchLedgerService.BatchRecord b : activeBatches) {
            if (b.metricsJson != null && !b.metricsJson.isEmpty()) {
                try { semi += new JSONObject(b.metricsJson).optInt("semi_automated_processes", 0); } catch (Exception ignore) {}
            }
        }
        int manual = Math.max(0, total - auto - semi);
        double rate = agg.computedValue;
        KpiBatchLedgerService.BatchRecord latest = activeBatches.get(activeBatches.size() - 1);
        String fileSummary = activeBatches.size() == 1 ? (latest.fileName != null ? latest.fileName : "Excel") : (activeBatches.size() + " đợt dữ liệu");
        String note = activeBatches.size() > 1
                ? String.format("Tổng hợp từ %d đợt (%d/%d quy trình QA tự động = %.2f%%).", activeBatches.size(), auto, total, rate)
                : (latest.notes != null ? latest.notes : "");
        jdbcTemplate.update(
                "INSERT INTO dbo.kpi_d808_qa_process_summary " +
                "(period_code, report_period_label, row_order, total_processes, automated_processes, " +
                " semi_automated_processes, manual_processes, automation_rate, source_mode, validation_status, " +
                " notes, file_name, uploaded_by, uploaded_at, updated_at, batch_id) " +
                "VALUES (?, ?, 1, ?, ?, ?, ?, ?, ?, N'OK', ?, ?, ?, SYSDATETIME(), SYSDATETIME(), ?)",
                pi.periodCode, pi.label, total, auto, semi, manual, BigDecimal.valueOf(rate),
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
            "SELECT id, period_code, report_period_label, row_order, total_processes, automated_processes, " +
            "       semi_automated_processes, manual_processes, automation_rate, source_mode, validation_status, " +
            "       notes, file_name, uploaded_by, uploaded_at, updated_at, batch_id " +
            "FROM dbo.kpi_d808_qa_process_summary " +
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
            obj.put("total_processes", r.get("total_processes"));
            obj.put("automated_processes", r.get("automated_processes"));
            obj.put("semi_automated_processes", r.get("semi_automated_processes"));
            obj.put("manual_processes", r.get("manual_processes"));
            obj.put("automation_rate", r.get("automation_rate"));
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
                : (requestedPeriodCode != null ? requestedPeriodCode : defaultCurrentSchoolYear().periodCode);

        List<KpiBatchLedgerService.BatchRecord> activeLedgerBatches = Collections.emptyList();
        if (batchLedgerService != null) {
            if (activeRowMap != null) ensureLegacySeededD808(activePeriodCode);
            activeLedgerBatches = batchLedgerService.appendBatchFieldsToDataResponse(payload, "D8.08", activePeriodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG);
        }

        JSONArray detailsArr = new JSONArray();
        if (activeRowMap != null) {
            List<String> activeIds = KpiBatchLedgerService.extractActiveBatchIds(activeLedgerBatches);
            List<Map<String, Object>> detailRows;
            if (batchLedgerService != null && !activeIds.isEmpty()) {
                Object[] args = new Object[activeIds.size() + 1]; args[0] = activePeriodCode;
                for (int i = 0; i < activeIds.size(); i++) args[i + 1] = activeIds.get(i);
                detailRows = jdbcTemplate.queryForList(
                    "SELECT id, period_code, report_period_label, row_order, process_code, process_name, process_group, " +
                    "       owner_unit, is_automated, automation_status, platform_system, automation_level, " +
                    "       go_live_date, notes " +
                    "FROM dbo.kpi_d808_qa_process_details " +
                    "WHERE period_code = ? AND batch_id IN (" + KpiBatchLedgerService.buildInPlaceholders(activeIds.size()) + ") " +
                    "ORDER BY row_order ASC, id ASC",
                    args
                );
            } else {
                detailRows = jdbcTemplate.queryForList(
                    "SELECT id, period_code, report_period_label, row_order, process_code, process_name, process_group, " +
                    "       owner_unit, is_automated, automation_status, platform_system, automation_level, " +
                    "       go_live_date, notes " +
                    "FROM dbo.kpi_d808_qa_process_details " +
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
                dobj.put("process_code", d.get("process_code") != null ? d.get("process_code") : "");
                dobj.put("process_name", d.get("process_name") != null ? d.get("process_name") : "");
                dobj.put("process_group", d.get("process_group") != null ? d.get("process_group") : "Đảm bảo chất lượng nội bộ (IQA)");
                dobj.put("owner_unit", d.get("owner_unit") != null ? d.get("owner_unit") : "");
                Object isAutoObj = d.get("is_automated");
                boolean isAutomated = (isAutoObj instanceof Boolean)
                        ? (Boolean) isAutoObj
                        : (isAutoObj instanceof Number && ((Number) isAutoObj).intValue() != 0);
                dobj.put("is_automated", isAutomated);
                dobj.put("automation_status", d.get("automation_status") != null ? d.get("automation_status") : (isAutomated ? "AUTOMATED" : "MANUAL"));
                dobj.put("platform_system", d.get("platform_system") != null ? d.get("platform_system") : "");
                dobj.put("automation_level", d.get("automation_level") != null ? d.get("automation_level") : "");
                dobj.put("go_live_date", formatSqlDate(d.get("go_live_date")));
                dobj.put("notes", d.get("notes") != null ? d.get("notes") : "");
                detailsArr.put(dobj);
            }
        }

        payload.put("has_data", activeRowMap != null);
        payload.put("active_period", activePeriodCode);
        payload.put("active_report_label", activeRowMap != null
                ? activeRowMap.get("report_period_label")
                : normalizePeriod(activePeriodCode, null).label);
        payload.put("active_value", activeRowMap != null ? activeRowMap.get("automation_rate") : JSONObject.NULL);

        if (activeRowMap != null) {
            JSONObject activeObj = new JSONObject();
            activeObj.put("id", activeRowMap.get("id"));
            activeObj.put("period_code", activeRowMap.get("period_code"));
            activeObj.put("report_period_label", activeRowMap.get("report_period_label"));
            activeObj.put("total_processes", activeRowMap.get("total_processes"));
            activeObj.put("automated_processes", activeRowMap.get("automated_processes"));
            activeObj.put("semi_automated_processes", activeRowMap.get("semi_automated_processes"));
            activeObj.put("manual_processes", activeRowMap.get("manual_processes"));
            activeObj.put("automation_rate", activeRowMap.get("automation_rate"));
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
            if (name.contains("danh sach") || name.contains("quy trinh") || name.contains("process") || name.contains("qa")) {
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
            Map<String, List<QaProcessDetailRow>> detailsByPeriod,
            Map<String, PeriodInfo> periodMeta,
            List<String> validationErrors) {

        int headerRowIdx = -1;
        int colPeriod = -1, colCode = -1, colName = -1, colGroup = -1, colUnit = -1;
        int colStatus = -1, colPlatform = -1, colLevel = -1, colDate = -1, colNotes = -1;

        int maxScan = Math.min(12, sheet.getLastRowNum());
        for (int r = 0; r <= maxScan; r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            boolean hasProcessName = false;
            boolean hasStatus = false;
            int rPeriod = -1, rCode = -1, rName = -1, rGroup = -1, rUnit = -1;
            int rStatus = -1, rPlatform = -1, rLevel = -1, rDate = -1, rNotes = -1;
            for (int c = 0; c < row.getLastCellNum(); c++) {
                String txt = normalizeText(getCellString(row.getCell(c), evaluator));
                if (txt.isEmpty()) continue;
                if (txt.contains("ten quy trinh")) {
                    hasProcessName = true;
                    rName = c;
                } else if (txt.contains("nam hoc") || txt.contains("nam") || txt.contains("ky")) {
                    rPeriod = c;
                } else if (txt.contains("ma quy trinh") || txt.equals("ma qt")) {
                    rCode = c;
                } else if (txt.contains("nhom quy trinh") || txt.contains("nhom")) {
                    rGroup = c;
                } else if (txt.contains("don vi")) {
                    rUnit = c;
                } else if (txt.contains("trang thai")) {
                    hasStatus = true;
                    rStatus = c;
                } else if (txt.contains("he thong") || txt.contains("nen tang")) {
                    rPlatform = c;
                } else if (txt.contains("hinh thuc") || txt.contains("muc do")) {
                    rLevel = c;
                } else if (txt.contains("ngay")) {
                    rDate = c;
                } else if (txt.contains("ghi chu")) {
                    rNotes = c;
                }
            }
            if (hasProcessName && hasStatus) {
                headerRowIdx = r;
                colPeriod = rPeriod;
                colCode = rCode;
                colName = rName;
                colGroup = rGroup;
                colUnit = rUnit;
                colStatus = rStatus;
                colPlatform = rPlatform;
                colLevel = rLevel;
                colDate = rDate;
                colNotes = rNotes;
                break;
            }
        }

        if (headerRowIdx < 0) {
            headerRowIdx = 3; // Default Row 4 (0-based 3), 7-column layout
            colPeriod = 1;
            colCode = -1;
            colName = 2;
            colGroup = 3;
            colUnit = 4;
            colStatus = 5;
            colPlatform = 6;
            colLevel = -1;
            colDate = -1;
            colNotes = -1;
        }

        int orderCounter = 1;
        for (int r = headerRowIdx + 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;

            String processName = colName >= 0 ? getCellString(row.getCell(colName), evaluator) : "";
            String processCode = colCode >= 0 ? getCellString(row.getCell(colCode), evaluator) : "";
            String statusStr = colStatus >= 0 ? getCellString(row.getCell(colStatus), evaluator) : "";

            if (processName.isEmpty() && processCode.isEmpty() && statusStr.isEmpty()) {
                continue;
            }

            if (processName.isEmpty()) {
                validationErrors.add("Dòng " + (r + 1) + ": Thiếu Tên quy trình QA.");
                continue;
            }

            String periodRaw = colPeriod >= 0 ? getCellString(row.getCell(colPeriod), evaluator) : "";
            PeriodInfo pi = normalizePeriod(periodRaw, defaultPeriod.periodCode);
            periodMeta.putIfAbsent(pi.periodCode, pi);

            String automationLevel = colLevel >= 0 ? getCellString(row.getCell(colLevel), evaluator) : "";
            String status = parseAutomationStatus(statusStr, automationLevel);
            LocalDate goLiveDate = colDate >= 0 ? parseLocalDate(row.getCell(colDate), evaluator) : null;

            QaProcessDetailRow dr = new QaProcessDetailRow();
            dr.rowOrder = orderCounter++;
            dr.periodCode = pi.periodCode;
            dr.reportPeriodLabel = pi.label;
            dr.processCode = processCode;
            dr.processName = processName;
            dr.processGroup = normalizeProcessGroup(colGroup >= 0 ? getCellString(row.getCell(colGroup), evaluator) : "");
            dr.ownerUnit = colUnit >= 0 ? getCellString(row.getCell(colUnit), evaluator) : "";
            dr.automationStatus = status;
            dr.isAutomated = "AUTOMATED".equals(status);
            dr.platformSystem = colPlatform >= 0 ? getCellString(row.getCell(colPlatform), evaluator) : "";
            dr.automationLevel = automationLevel;
            dr.goLiveDate = goLiveDate;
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
            Map<String, QaProcessSummaryRow> outMap,
            Map<String, PeriodInfo> periodMeta) {

        int headerRowIdx = 3;
        int colPeriod = 1, colTotal = 2, colAuto = 3, colSemi = -1, colManual = -1, colNotes = -1;

        int maxScan = Math.min(10, sheet.getLastRowNum());
        for (int r = 0; r <= maxScan; r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            boolean hasTotal = false;
            boolean hasAuto = false;
            for (int c = 0; c < row.getLastCellNum(); c++) {
                String txt = normalizeText(getCellString(row.getCell(c), evaluator));
                if (txt.contains("nam") || txt.contains("ky")) {
                    colPeriod = c;
                } else if (txt.contains("tong so")) {
                    colTotal = c;
                    hasTotal = true;
                } else if (txt.contains("ban tu dong")) {
                    colSemi = c;
                } else if (txt.contains("thu cong")) {
                    colManual = c;
                } else if (txt.contains("tu dong")) {
                    colAuto = c;
                    hasAuto = true;
                } else if (txt.contains("ghi chu")) {
                    colNotes = c;
                }
            }
            if (hasTotal && hasAuto) {
                headerRowIdx = r;
                break;
            }
        }

        int orderIdx = 1;
        for (int r = headerRowIdx + 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;

            String pRaw = getCellString(row.getCell(colPeriod), evaluator);
            Integer total = parseNonNegativeInt(row.getCell(colTotal), evaluator);
            Integer auto = parseNonNegativeInt(row.getCell(colAuto), evaluator);
            if (pRaw.isEmpty() && total == null && auto == null) continue;
            if (total == null || total <= 0) continue;

            int autoCount = auto != null ? Math.min(auto, total) : 0;
            Integer semiParsed = colSemi >= 0 ? parseNonNegativeInt(row.getCell(colSemi), evaluator) : null;
            int semiCount = semiParsed != null ? Math.min(semiParsed, Math.max(0, total - autoCount)) : 0;
            Integer manualParsed = colManual >= 0 ? parseNonNegativeInt(row.getCell(colManual), evaluator) : null;
            int manualCount = manualParsed != null
                    ? Math.min(manualParsed, Math.max(0, total - autoCount))
                    : Math.max(0, total - autoCount - semiCount);

            PeriodInfo pi = normalizePeriod(pRaw, defaultPeriod.periodCode);
            periodMeta.putIfAbsent(pi.periodCode, pi);

            QaProcessSummaryRow sr = new QaProcessSummaryRow();
            sr.rowOrder = orderIdx++;
            sr.periodCode = pi.periodCode;
            sr.reportPeriodLabel = pi.label;
            sr.totalProcesses = total;
            sr.automatedProcesses = autoCount;
            sr.semiAutomatedProcesses = semiCount;
            sr.manualProcesses = manualCount;
            sr.automationRate = computeRate(autoCount, total);
            sr.sourceMode = "EXCEL_UPLOAD";
            sr.validationStatus = "OK";
            sr.notes = colNotes >= 0 ? getCellString(row.getCell(colNotes), evaluator) : "";
            sr.fileName = fileName;
            sr.batchId = batchId;

            outMap.put(pi.periodCode, sr);
        }
    }

    private void batchInsertDetails(List<QaProcessDetailRow> details) {
        String sql =
            "INSERT INTO dbo.kpi_d808_qa_process_details " +
            "(period_code, report_period_label, row_order, process_code, process_name, process_group, " +
            " owner_unit, is_automated, automation_status, platform_system, automation_level, " +
            " go_live_date, notes, batch_id, uploaded_at) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, SYSDATETIME())";

        jdbcTemplate.batchUpdate(sql, new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                QaProcessDetailRow dr = details.get(i);
                ps.setString(1, dr.periodCode);
                ps.setString(2, dr.reportPeriodLabel);
                ps.setInt(3, dr.rowOrder);
                setNullableString(ps, 4, dr.processCode);
                ps.setString(5, dr.processName);
                ps.setString(6, dr.processGroup);
                setNullableString(ps, 7, dr.ownerUnit);
                ps.setBoolean(8, dr.isAutomated);
                ps.setString(9, dr.automationStatus);
                setNullableString(ps, 10, dr.platformSystem);
                setNullableString(ps, 11, dr.automationLevel);
                if (dr.goLiveDate != null) {
                    ps.setDate(12, Date.valueOf(dr.goLiveDate));
                } else {
                    ps.setNull(12, Types.DATE);
                }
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
                    "SELECT TOP 1 kpi_id FROM dbo.kpi_definitions WHERE kpi_code = 'D8.08' AND (is_deleted = 0 OR is_deleted IS NULL)",
                    Integer.class
                );
            } catch (Exception ignore) {}

            if (kpiId == null) {
                log.warn("KPI definition D8.08 not found in dbo.kpi_definitions; skipping kpi_data_points sync.");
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
                log.info("No matching period_id in dbo.period_instances for {}; skipping kpi_data_points sync for D8.08.", periodCode);
                return;
            }

            String checkSql = "SELECT TOP 1 data_id FROM dbo.kpi_data_points WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC";
            List<Map<String, Object>> existingRows = jdbcTemplate.queryForList(checkSql, kpiId, periodId);

            if (!existingRows.isEmpty()) {
                int dataId = ((Number) existingRows.get(0).get("data_id")).intValue();
                String updateSql = "UPDATE dbo.kpi_data_points SET actual_value = ?, updated_at = GETDATE(), notes = ?, entry_source = ?, updated_by_system = 'KpiD808Controller', is_auto_locked = 1 WHERE data_id = ?";
                jdbcTemplate.update(updateSql, actualValue, notes, entrySource, dataId);
            } else {
                String insertSql = "INSERT INTO dbo.kpi_data_points (kpi_id, period_id, actual_value, updated_at, status_id, notes, entry_source, updated_by_system, is_auto_locked) VALUES (?, ?, ?, GETDATE(), 5, ?, ?, 'KpiD808Controller', 1)";
                jdbcTemplate.update(insertSql, kpiId, periodId, actualValue, notes, entrySource);
            }

            if (kpiExtendService != null) {
                try {
                    kpiExtendService.invalidateKpisWithAssignmentsCache();
                } catch (Exception ignore) {}
            }
        } catch (Exception e) {
            log.warn("Could not sync KPI D8.08 ({}) to kpi_data_points: {}", periodCode, e.getMessage());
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

    private static class QaProcessSummaryRow {
        int rowOrder;
        String periodCode;
        String reportPeriodLabel;
        int totalProcesses;
        int automatedProcesses;
        int semiAutomatedProcesses;
        int manualProcesses;
        double automationRate;
        String sourceMode;
        String validationStatus;
        String notes;
        String fileName;
        String batchId;
    }

    private static class QaProcessDetailRow {
        int rowOrder;
        String periodCode;
        String reportPeriodLabel;
        String processCode;
        String processName;
        String processGroup;
        String ownerUnit;
        boolean isAutomated;
        String automationStatus;
        String platformSystem;
        String automationLevel;
        LocalDate goLiveDate;
        String notes;
        String batchId;
    }
}
