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
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * KpiD807Controller - REST endpoints for KPI D8.07
 * "Tỷ lệ hồ sơ QA được số hóa" = (Hồ sơ số hóa / Tổng hồ sơ QA) × 100%
 * Unit: % | Source: Kiểm định / IMS QA | Owner: TT KT&ĐBCLGD
 * Supports:
 *  - Excel upload with detailed list of QA records & digitization status ("Danh sach ho so QA")
 *    or summary sheet ("Tong hop") with Policy 1A single-cycle validation
 *  - Direct manual count entry (digitized_records / total_qa_records)
 *  - Live sync from kiemdinh.TBL_Minhchung via KpiD807CalculationService
 */
@RestController
@RequestMapping({"/api/kpi/d807", "/kpi/d807"})
@CrossOrigin(origins = "*")
public class KpiD807Controller {

    private static final Logger log = LoggerFactory.getLogger(KpiD807Controller.class);
    private static final boolean LONG_FORM = false;
    private static final String TEMPLATE_FILENAME = "mau_d807_ho_so_qa_so_hoa.xlsx";
    private static final String LONG_TEMPLATE_FILENAME = "mau_d807_ho_so_qa_so_hoa_long.xlsx";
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
    private KpiD807CalculationService kpiD807CalculationService;

    @Autowired(required = false)
    private kpiExtend kpiExtendService;

    @Autowired(required = false)
    private KpiBatchLedgerService batchLedgerService;

    @PostConstruct
    public void initTable() {
        // Tables dbo.kpi_d807_digitized_records_summary and dbo.kpi_d807_digitized_records_details
        // are managed via migration V96.
    }

    private static class PeriodInfo {
        final String periodCode;
        final String label;

        PeriodInfo(String periodCode, String label) {
            this.periodCode = periodCode;
            this.label = label;
        }
    }

    private static class RecordDetailRow {
        String periodCode;
        String reportPeriodLabel;
        int rowOrder;
        String recordCode;
        String recordTitle;
        String recordCategory;
        String responsibleUnit;
        boolean isDigitized;
        String digitizationStatus;
        String storageFormat;
        String storageLink;
        LocalDate digitizedDate;
        String notes;
    }

    private static class RecordSummaryRow {
        String periodCode;
        String reportPeriodLabel;
        int rowOrder;
        int totalQaRecords;
        int digitizedRecords;
        int inProgressRecords;
        int notDigitizedRecords;
        BigDecimal digitizationRate;
        String sourceMode;
        String validationStatus;
        String notes;
    }

    PeriodInfo normalizePeriod(String raw, String fallbackPeriod) {
        String candidate = (raw != null && !raw.trim().isEmpty()) ? raw.trim() : fallbackPeriod;
        if (candidate == null || candidate.trim().isEmpty()) {
            String yr = String.valueOf(Year.now().getValue());
            return new PeriodInfo("ANNUAL_" + yr, yr);
        }

        String clean = candidate.trim();

        Matcher syMatcher = Pattern.compile("(\\d{4})\\s*[-_–]\\s*(\\d{4})").matcher(clean);
        boolean hasSy = syMatcher.find();
        String sy = hasSy ? (syMatcher.group(1) + "-" + syMatcher.group(2)) : null;

        Matcher termMatcher = Pattern.compile(
            "(?:HK|SEMESTER|HOC\\s*KY|HỌC\\s*KỲ)[_\\s-]*([123])",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
        ).matcher(clean);
        boolean hasTerm = termMatcher.find();
        String hk = hasTerm ? ("HK" + termMatcher.group(1)) : null;

        if (hasSy && hasTerm) {
            return new PeriodInfo("TERM_" + sy + "_" + hk, hk + " " + sy);
        }
        if (hasSy) {
            return new PeriodInfo("SCHOOLYEAR_" + sy, sy);
        }

        Matcher ymMatcher = Pattern.compile("(?:MONTH(?:LY)?[_\\s-]*)?(20\\d{2}|19\\d{2})\\s*[-/_]\\s*(0?[1-9]|1[0-2])\\b", Pattern.CASE_INSENSITIVE).matcher(clean);
        if (ymMatcher.find()) {
            int m = Integer.parseInt(ymMatcher.group(2));
            String y = ymMatcher.group(1);
            return new PeriodInfo(String.format("%s-%02d", y, m), String.format("%02d/%s", m, y));
        }

        Matcher myMatcher = Pattern.compile("(?:MONTH(?:LY)?[_\\s-]*|THANG\\s*|THÁNG\\s*)?(0?[1-9]|1[0-2])\\s*[-/_]\\s*(20\\d{2}|19\\d{2})\\b", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(clean);
        if (myMatcher.find()) {
            int m = Integer.parseInt(myMatcher.group(1));
            String y = myMatcher.group(2);
            return new PeriodInfo(String.format("%s-%02d", y, m), String.format("%02d/%s", m, y));
        }

        Matcher yrMatcher = Pattern.compile("(20\\d{2}|19\\d{2})").matcher(clean);
        if (yrMatcher.find()) {
            String yr = yrMatcher.group(1);
            return new PeriodInfo("ANNUAL_" + yr, yr);
        }

        return new PeriodInfo(clean.toUpperCase(Locale.ROOT), clean);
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

    private String normalizeDigitizationStatus(String raw) {
        String norm = normalizeText(raw);
        if (norm.isEmpty()) return "NOT_DIGITIZED";
        if (norm.equals("digitized") || norm.contains("da so hoa") || norm.contains("hoan thanh")
                || norm.equals("co") || norm.equals("yes") || norm.equals("true") || norm.equals("1")
                || norm.equals("x") || norm.equals("✓")) {
            return "DIGITIZED";
        }
        if (norm.equals("in_progress") || norm.contains("dang so hoa") || norm.contains("dang thuc hien")
                || norm.contains("mot phan")) {
            return "IN_PROGRESS";
        }
        return "NOT_DIGITIZED";
    }

    private String getCellString(Cell cell, FormulaEvaluator evaluator) {
        if (cell == null) return "";
        try {
            CellType type = cell.getCellType();
            if (type == CellType.FORMULA) {
                CellValue cv = evaluator != null ? evaluator.evaluate(cell) : null;
                if (cv == null) {
                    CellType cached = cell.getCachedFormulaResultType();
                    if (cached == CellType.NUMERIC) {
                        double v = cell.getNumericCellValue();
                        if (v == Math.floor(v) && !Double.isInfinite(v)) {
                            return String.valueOf((long) v);
                        }
                        return BigDecimal.valueOf(v).stripTrailingZeros().toPlainString();
                    } else if (cached == CellType.STRING) {
                        return cell.getStringCellValue().trim();
                    } else if (cached == CellType.BOOLEAN) {
                        return String.valueOf(cell.getBooleanCellValue());
                    }
                    return "";
                }
                switch (cv.getCellType()) {
                    case STRING:
                        return cv.getStringValue().trim();
                    case NUMERIC:
                        double d = cv.getNumberValue();
                        if (d == Math.floor(d) && !Double.isInfinite(d)) {
                            return String.valueOf((long) d);
                        }
                        return BigDecimal.valueOf(d).stripTrailingZeros().toPlainString();
                    case BOOLEAN:
                        return String.valueOf(cv.getBooleanValue());
                    default:
                        return "";
                }
            }
            if (type == CellType.STRING) {
                return cell.getStringCellValue().trim();
            }
            if (type == CellType.NUMERIC) {
                if (DateUtil.isCellDateFormatted(cell)) {
                    return cell.getLocalDateTimeCellValue().toLocalDate().format(DISPLAY_DATE_FMT);
                }
                double d = cell.getNumericCellValue();
                if (d == Math.floor(d) && !Double.isInfinite(d)) {
                    return String.valueOf((long) d);
                }
                return BigDecimal.valueOf(d).stripTrailingZeros().toPlainString();
            }
            if (type == CellType.BOOLEAN) {
                return String.valueOf(cell.getBooleanCellValue());
            }
            return "";
        } catch (Exception e) {
            return "";
        }
    }

    private Integer getCellInt(Cell cell, FormulaEvaluator evaluator) {
        if (cell == null) return null;
        try {
            if (cell.getCellType() == CellType.NUMERIC && !DateUtil.isCellDateFormatted(cell)) {
                double d = cell.getNumericCellValue();
                if (d != Math.floor(d)) return null;
                return (int) d;
            }
            if (cell.getCellType() == CellType.FORMULA) {
                CellValue cv = evaluator != null ? evaluator.evaluate(cell) : null;
                if (cv != null && cv.getCellType() == CellType.NUMERIC) {
                    double d = cv.getNumberValue();
                    if (d != Math.floor(d)) return null;
                    return (int) d;
                }
                if (cell.getCachedFormulaResultType() == CellType.NUMERIC) {
                    double d = cell.getNumericCellValue();
                    if (d != Math.floor(d)) return null;
                    return (int) d;
                }
            }
            String s = getCellString(cell, evaluator).replace(",", "").replace(" ", "").trim();
            if (s.isEmpty()) return null;
            BigDecimal bd = new BigDecimal(s);
            if (bd.stripTrailingZeros().scale() > 0) return null;
            return bd.intValueExact();
        } catch (Exception e) {
            return null;
        }
    }

    private LocalDate getCellLocalDate(Cell cell, FormulaEvaluator evaluator) {
        if (cell == null) return null;
        try {
            if (cell.getCellType() == CellType.NUMERIC && DateUtil.isCellDateFormatted(cell)) {
                return cell.getLocalDateTimeCellValue().toLocalDate();
            }
            String raw = getCellString(cell, evaluator);
            if (raw.isEmpty()) return null;
            for (DateTimeFormatter fmt : PARSE_DATE_FMTS) {
                try {
                    return LocalDate.parse(raw, fmt);
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
        return null;
    }

    private BigDecimal calcRate(int digitized, int total) {
        if (total <= 0) return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        double pct = (digitized * 100.0) / total;
        if (pct > 100.0) pct = 100.0;
        if (pct < 0.0) pct = 0.0;
        return BigDecimal.valueOf(pct).setScale(2, RoundingMode.HALF_UP);
    }

    private boolean isGuideSheet(String name) {
        String n = normalizeText(name);
        return n.contains("huong dan") || n.contains("huongdan") || n.contains("guide");
    }

    private boolean isFooterOrTotalRow(String firstCellText) {
        String n = normalizeText(firstCellText);
        return n.startsWith("ghi chu") || n.startsWith("luu y") || n.startsWith("huong dan") || n.startsWith("tong cong");
    }

    // -------------------------------------------------------------------------
    // 1. GET /kpi/d807/template
    // -------------------------------------------------------------------------
    @GetMapping("/template")
    public ResponseEntity<byte[]> downloadTemplate(
            @RequestParam(value = "long_form", defaultValue = "false") boolean longForm) {
        try {
            boolean useLongForm = LONG_FORM || longForm;
            String targetFilename = useLongForm ? LONG_TEMPLATE_FILENAME : TEMPLATE_FILENAME;
            String profile = useLongForm ? KpiTemplateProfileHelper.PROFILE_LONG : KpiTemplateProfileHelper.PROFILE_SHORT;
            byte[] canonicalBytes = KpiTemplateProfileHelper.loadCanonicalTemplate(TEMPLATE_FILENAME, profile, targetFilename);
            if (canonicalBytes != null) {
                return buildXlsxDownloadResponse(canonicalBytes, TEMPLATE_FILENAME);
            }
            byte[] fallback = useLongForm ? generateTemplateFallback() : generateShortTemplateFallback();
            return buildXlsxDownloadResponse(fallback, targetFilename);
        } catch (Exception e) {
            log.error("Error downloading D8.07 template", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    private ResponseEntity<byte[]> buildXlsxDownloadResponse(byte[] bytes, String filename) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType(
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        ));
        headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"");
        headers.setContentLength(bytes.length);
        return ResponseEntity.ok().headers(headers).body(bytes);
    }

    private byte[] generateShortTemplateFallback() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            XSSFSheet wsSummary = wb.createSheet("Tong hop");
            wsSummary.addMergedRegion(new CellRangeAddress(0, 0, 0, 2));
            wsSummary.createRow(0).createCell(0).setCellValue("HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG");
            wsSummary.addMergedRegion(new CellRangeAddress(1, 1, 0, 2));
            wsSummary.createRow(1).createCell(0).setCellValue("Biểu mẫu nhập liệu KPI D8.07 — TỶ LỆ HỒ SƠ QA ĐƯỢC SỐ HÓA");
            Row hdr = wsSummary.createRow(3);
            hdr.createCell(0).setCellValue("Năm học");
            hdr.createCell(1).setCellValue("Tổng hồ sơ QA");
            hdr.createCell(2).setCellValue("Hồ sơ đã số hóa");
            wsSummary.createRow(4).createCell(0).setCellValue("2026-2027");

            XSSFSheet wsGuide = wb.createSheet("Huongdan");
            wsGuide.createRow(0).createCell(0).setCellValue("HƯỚNG DẪN SỬ DỤNG BIỂU MẪU NHẬP LIỆU KPI D8.07");
            wsGuide.createRow(1).createCell(0).setCellValue("Nhập Năm học, Tổng hồ sơ QA và Hồ sơ đã số hóa trên sheet Tong hop.");

            wb.write(out);
            return out.toByteArray();
        }
    }

    private byte[] generateTemplateFallback() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            // Sheet 1: Danh sach ho so QA
            XSSFSheet wsDetail = wb.createSheet("Danh sach ho so QA");
            wsDetail.createFreezePane(0, 4);
            wsDetail.addMergedRegion(new CellRangeAddress(0, 0, 0, 10));
            wsDetail.createRow(0).createCell(0).setCellValue("HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG");
            wsDetail.addMergedRegion(new CellRangeAddress(1, 1, 0, 10));
            wsDetail.createRow(1).createCell(0).setCellValue("Biểu mẫu nhập liệu KPI D8.07 — DANH SÁCH HỒ SƠ QA ĐƯỢC SỐ HÓA");

            Row detailHdr = wsDetail.createRow(3);
            String[] detailHeaders = {
                "STT", "Kỳ báo cáo (*)", "Mã hồ sơ QA", "Tên hồ sơ QA (*)",
                "Nhóm hồ sơ / Lĩnh vực QA", "Đơn vị lưu trữ / Cung cấp", "Trạng thái số hóa (*)",
                "Định dạng lưu trữ", "Đường dẫn / Link lưu trữ", "Ngày số hóa", "Ghi chú"
            };
            for (int i = 0; i < detailHeaders.length; i++) {
                detailHdr.createCell(i).setCellValue(detailHeaders[i]);
                wsDetail.setColumnWidth(i, i == 3 ? 11000 : (i == 0 ? 2200 : 5500));
            }
            for (int r = 1; r <= 60; r++) {
                wsDetail.createRow(3 + r).createCell(0).setCellValue(r);
            }

            DataValidationHelper dvHelper = wsDetail.getDataValidationHelper();
            DataValidationConstraint statusConstraint = dvHelper.createExplicitListConstraint(
                new String[]{"Đã số hóa", "Đang số hóa", "Chưa số hóa"}
            );
            DataValidation statusValidation = dvHelper.createValidation(statusConstraint, new CellRangeAddressList(4, 63, 6, 6));
            statusValidation.setErrorStyle(DataValidation.ErrorStyle.STOP);
            statusValidation.setShowErrorBox(true);
            wsDetail.addValidationData(statusValidation);

            // Sheet 2: Tong hop
            XSSFSheet wsSummary = wb.createSheet("Tong hop");
            wsSummary.createFreezePane(0, 4);
            wsSummary.addMergedRegion(new CellRangeAddress(0, 0, 0, 7));
            wsSummary.createRow(0).createCell(0).setCellValue("HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG");
            wsSummary.addMergedRegion(new CellRangeAddress(1, 1, 0, 7));
            wsSummary.createRow(1).createCell(0).setCellValue("Biểu mẫu nhập liệu KPI D8.07 — TỔNG HỢP TỶ LỆ HỒ SƠ QA ĐƯỢC SỐ HÓA");

            Row sumHdr = wsSummary.createRow(3);
            String[] sumHeaders = {
                "STT", "Kỳ báo cáo (*)", "Tổng hồ sơ QA (*)", "Hồ sơ đã số hóa (*)",
                "Đang số hóa", "Chưa số hóa", "Tỷ lệ D8.07 (%)", "Ghi chú"
            };
            for (int i = 0; i < sumHeaders.length; i++) {
                sumHdr.createCell(i).setCellValue(sumHeaders[i]);
                wsSummary.setColumnWidth(i, i == 0 ? 2200 : 5600);
            }
            Row sRow = wsSummary.createRow(4);
            sRow.createCell(0).setCellValue(1);
            sRow.createCell(1).setCellValue(String.valueOf(Year.now().getValue()));
            sRow.createCell(2).setCellFormula("COUNTIFS('Danh sach ho so QA'!$B$5:$B$64,B5,'Danh sach ho so QA'!$D$5:$D$64,\"<>\")");
            sRow.createCell(3).setCellFormula("COUNTIFS('Danh sach ho so QA'!$B$5:$B$64,B5,'Danh sach ho so QA'!$G$5:$G$64,\"Đã số hóa\")");
            sRow.createCell(4).setCellFormula("COUNTIFS('Danh sach ho so QA'!$B$5:$B$64,B5,'Danh sach ho so QA'!$G$5:$G$64,\"Đang số hóa\")");
            sRow.createCell(5).setCellFormula("MAX(0,C5-D5-E5)");
            sRow.createCell(6).setCellFormula("IF(C5>0,ROUND(D5/C5*100,2),0)");

            // Sheet 3: Huongdan
            XSSFSheet wsGuide = wb.createSheet("Huongdan");
            wsGuide.setColumnWidth(0, 24000);
            wsGuide.createRow(0).createCell(0).setCellValue("HƯỚNG DẪN SỬ DỤNG BIỂU MẪU NHẬP LIỆU KPI D8.07 — TỶ LỆ HỒ SƠ QA ĐƯỢC SỐ HÓA");
            wsGuide.createRow(1).createCell(0).setCellValue("1. Công thức: D8.07 (%) = (Hồ sơ QA đã số hóa / Tổng hồ sơ QA) × 100%.");
            wsGuide.createRow(2).createCell(0).setCellValue("2. Nhập danh sách chi tiết tại Sheet 'Danh sach ho so QA' hoặc nhập trực tiếp tổng số tại Sheet 'Tong hop'.");

            wb.write(out);
            return out.toByteArray();
        }
    }

    // -------------------------------------------------------------------------
    // 2. POST /kpi/d807/upload
    // -------------------------------------------------------------------------
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> uploadExcel(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "uploaded_by", required = false) Integer uploadedBy,
            @RequestParam(value = "user_id", required = false) Integer userId,
            @RequestParam(value = "uploaded_by_name", required = false) String uploadedByName,
            @RequestParam(value = "upload_mode", required = false) String uploadModeParam,
            @RequestParam(value = "target_batch_id", required = false) String targetBatchId,
            @RequestParam(value = "batch_label", required = false) String batchLabel,
            @RequestParam(value = "source_org_id", required = false) String sourceOrgId,
            @RequestParam(value = "source_org_name", required = false) String sourceOrgName,
            @RequestParam(value = "duplicate_strategy", required = false, defaultValue = "SKIP_DUPLICATES") String duplicateStrategy,
            @RequestParam(value = "shared_denominator", required = false, defaultValue = "false") boolean sharedDenominator,
            @RequestParam(value = "dry_run", required = false, defaultValue = "false") boolean dryRun,
            @RequestParam(value = "confirm_warnings", required = false, defaultValue = "false") boolean confirmWarnings) {

        JSONObject res = new JSONObject();
        if (file == null || file.isEmpty()) {
            res.put("status", "ERROR");
            res.put("message", "Vui lòng chọn tệp Excel (.xlsx) hợp lệ.");
            return ResponseEntity.badRequest().body(res.toString());
        }

        String fileName = file.getOriginalFilename() != null ? file.getOriginalFilename() : TEMPLATE_FILENAME;
        String lowerName = fileName.toLowerCase(Locale.ROOT);
        if (!lowerName.endsWith(".xlsx") && !lowerName.endsWith(".xls")) {
            res.put("status", "ERROR");
            res.put("message", "Chỉ hỗ trợ định dạng tệp Excel (.xlsx hoặc .xls).");
            return ResponseEntity.badRequest().body(res.toString());
        }

        Integer actorId = uploadedBy != null ? uploadedBy : userId;
        PeriodInfo requestedPeriod = normalizePeriod(period, null);
        String batchId = "D807_" + System.currentTimeMillis();

        List<RecordDetailRow> parsedDetails = new ArrayList<>();
        Map<String, RecordSummaryRow> summaryMap = new LinkedHashMap<>();
        List<String> validationErrors = new ArrayList<>();

        byte[] fileBytes;
        try {
            fileBytes = file.getBytes();
        } catch (Exception e) {
            res.put("status", "ERROR");
            res.put("message", "Không thể đọc dữ liệu tệp Excel: " + e.getMessage());
            return ResponseEntity.badRequest().body(res.toString());
        }

        try (InputStream is = new ByteArrayInputStream(fileBytes); Workbook wb = WorkbookFactory.create(is)) {
            FormulaEvaluator evaluator = wb.getCreationHelper().createFormulaEvaluator();

            // 1. Locate detail sheet & summary sheet
            Sheet detailSheet = findDetailSheet(wb, evaluator);
            Sheet summarySheet = findSummarySheet(wb, evaluator);

            if (detailSheet != null) {
                parseDetailSheet(detailSheet, evaluator, requestedPeriod, parsedDetails, validationErrors);
            }

            if (!validationErrors.isEmpty()) {
                res.put("status", "ERROR");
                res.put("message", String.join(" ", validationErrors));
                res.put("errors", new JSONArray(validationErrors));
                return ResponseEntity.badRequest().body(res.toString());
            }

            if (!parsedDetails.isEmpty()) {
                int order = 0;
                for (RecordDetailRow d : parsedDetails) {
                    RecordSummaryRow sum = summaryMap.get(d.periodCode);
                    if (sum == null) {
                        sum = new RecordSummaryRow();
                        sum.periodCode = d.periodCode;
                        sum.reportPeriodLabel = d.reportPeriodLabel;
                        sum.rowOrder = ++order;
                        sum.sourceMode = "EXCEL_UPLOAD";
                        sum.validationStatus = "OK";
                        summaryMap.put(d.periodCode, sum);
                    }
                    sum.totalQaRecords++;
                    if ("DIGITIZED".equals(d.digitizationStatus)) {
                        sum.digitizedRecords++;
                    } else if ("IN_PROGRESS".equals(d.digitizationStatus)) {
                        sum.inProgressRecords++;
                    } else {
                        sum.notDigitizedRecords++;
                    }
                }
                for (RecordSummaryRow sum : summaryMap.values()) {
                    sum.digitizationRate = calcRate(sum.digitizedRecords, sum.totalQaRecords);
                }
            } else if (summarySheet != null) {
                parseSummarySheet(summarySheet, evaluator, requestedPeriod, summaryMap, validationErrors);
            }

            if (!validationErrors.isEmpty()) {
                res.put("status", "ERROR");
                res.put("message", String.join(" ", validationErrors));
                res.put("errors", new JSONArray(validationErrors));
                return ResponseEntity.badRequest().body(res.toString());
            }

            if (summaryMap.isEmpty()) {
                res.put("status", "ERROR");
                res.put("message", "Không tìm thấy dữ liệu hợp lệ trong tệp Excel D8.07. Vui lòng nhập ít nhất 1 dòng ở Sheet 'Danh sach ho so QA' hoặc nhập Tổng hồ sơ QA và Hồ sơ đã số hóa ở Sheet 'Tong hop'.");
                return ResponseEntity.badRequest().body(res.toString());
            }

            // Enforce Policy 1A: strict single-cycle validation against selected KPI card period
            Set<String> uploadedPeriods = new LinkedHashSet<>();
            for (RecordDetailRow d : parsedDetails) {
                uploadedPeriods.add(d.periodCode);
            }
            uploadedPeriods.addAll(summaryMap.keySet());
            String periodMismatchErr = KpiPeriodValidationHelper.validateSingleCycle(period, uploadedPeriods);
            if (periodMismatchErr != null) {
                res.put("status", "ERROR");
                res.put("message", periodMismatchErr);
                return ResponseEntity.badRequest().body(res.toString());
            }

            if (batchLedgerService != null && summaryMap.size() == 1) {
                RecordSummaryRow singleSum = summaryMap.values().iterator().next();
                return handleMultiBatchUploadD807(
                    singleSum, parsedDetails, fileBytes, fileName, actorId, uploadedByName,
                    KpiBatchLedgerService.UploadMode.parse(uploadModeParam), targetBatchId,
                    batchLabel, sourceOrgId, sourceOrgName, duplicateStrategy, sharedDenominator,
                    dryRun, confirmWarnings
                );
            }

            // Persist per periodCode (replace existing data for uploaded period)
            for (RecordSummaryRow sum : summaryMap.values()) {
                deleteExistingPeriodRows(sum.periodCode);

                jdbcTemplate.update(
                    "INSERT INTO dbo.kpi_d807_digitized_records_summary " +
                    "(period_code, report_period_label, row_order, total_qa_records, digitized_records, in_progress_records, not_digitized_records, digitization_rate, source_mode, validation_status, notes, file_name, uploaded_by, uploaded_at, updated_at, batch_id) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, SYSDATETIME(), SYSDATETIME(), ?)",
                    sum.periodCode, sum.reportPeriodLabel, sum.rowOrder,
                    sum.totalQaRecords, sum.digitizedRecords, sum.inProgressRecords, sum.notDigitizedRecords,
                    sum.digitizationRate, sum.sourceMode, sum.validationStatus,
                    sum.notes, fileName, actorId, batchId
                );

                String syncNote = String.format(
                    "[Từ tệp \"%s\"]: Kỳ %s — %d/%d hồ sơ QA đã số hóa → Tỷ lệ D8.07: %.2f%%.",
                    fileName, sum.reportPeriodLabel, sum.digitizedRecords, sum.totalQaRecords, sum.digitizationRate.doubleValue()
                );
                syncToKpiDataPoints(sum.periodCode, sum.reportPeriodLabel, sum.digitizationRate, syncNote, "EXCEL_UPLOAD");
            }

            if (!parsedDetails.isEmpty()) {
                batchInsertDetailsD807(parsedDetails, batchId);
            }

            invalidateKpiCache();

            String targetPeriod = summaryMap.containsKey(requestedPeriod.periodCode)
                ? requestedPeriod.periodCode
                : summaryMap.keySet().iterator().next();

            JSONObject payload = buildDataPayload(targetPeriod, true);
            payload.put("status", "SUCCESS");
            payload.put("batch_id", batchId);
            payload.put("file_name", fileName);
            payload.put("uploaded_details", parsedDetails.size());
            payload.put("message", parsedDetails.isEmpty()
                ? String.format("Đã tải lên và lưu số liệu tổng hợp D8.07 thành công (%d kỳ báo cáo).", summaryMap.size())
                : String.format("Đã nhập thành công %d hồ sơ QA cho KPI D8.07.", parsedDetails.size()));
            return ResponseEntity.ok(payload.toString());

        } catch (Exception e) {
            log.error("Error uploading D8.07 Excel", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi xử lý tệp Excel D8.07: " + e.getMessage());
            return ResponseEntity.internalServerError().body(res.toString());
        }
    }

    private Sheet findDetailSheet(Workbook wb, FormulaEvaluator evaluator) {
        for (int i = 0; i < wb.getNumberOfSheets(); i++) {
            Sheet s = wb.getSheetAt(i);
            String n = normalizeText(s.getSheetName());
            if (isGuideSheet(n)) continue;
            if (n.contains("danh sach") || n.contains("chi tiet") || n.contains("ho so qa")) {
                if (findDetailHeaderRow(s, evaluator) >= 0) {
                    return s;
                }
            }
        }
        // Fallback: inspect headers of non-guide sheets
        for (int i = 0; i < wb.getNumberOfSheets(); i++) {
            Sheet s = wb.getSheetAt(i);
            if (isGuideSheet(s.getSheetName())) continue;
            if (findDetailHeaderRow(s, evaluator) >= 0) {
                return s;
            }
        }
        return null;
    }

    private Sheet findSummarySheet(Workbook wb, FormulaEvaluator evaluator) {
        for (int i = 0; i < wb.getNumberOfSheets(); i++) {
            Sheet s = wb.getSheetAt(i);
            String n = normalizeText(s.getSheetName());
            if (isGuideSheet(n)) continue;
            if (n.contains("tong hop") || n.contains("summary")) {
                return s;
            }
        }
        for (int i = 0; i < wb.getNumberOfSheets(); i++) {
            Sheet s = wb.getSheetAt(i);
            if (isGuideSheet(s.getSheetName())) continue;
            if (findSummaryHeaderRow(s, evaluator) >= 0) {
                return s;
            }
        }
        return null;
    }

    private int findDetailHeaderRow(Sheet sheet, FormulaEvaluator evaluator) {
        for (int r = 0; r <= Math.min(10, sheet.getLastRowNum()); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            boolean hasTitle = false;
            boolean hasStatus = false;
            for (int c = 0; c < Math.min(14, Math.max(row.getLastCellNum(), 0)); c++) {
                String val = normalizeText(getCellString(row.getCell(c), evaluator));
                if (val.contains("ten ho so") || val.contains("ten minh chung") || val.contains("ma ho so")) {
                    hasTitle = true;
                }
                if (val.contains("trang thai so hoa") || val.contains("trang thai")) {
                    hasStatus = true;
                }
            }
            if (hasTitle && hasStatus) {
                return r;
            }
        }
        return -1;
    }

    private int findSummaryHeaderRow(Sheet sheet, FormulaEvaluator evaluator) {
        for (int r = 0; r <= Math.min(10, sheet.getLastRowNum()); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            boolean hasTotal = false;
            boolean hasDigitized = false;
            for (int c = 0; c < Math.min(12, Math.max(row.getLastCellNum(), 0)); c++) {
                String val = normalizeText(getCellString(row.getCell(c), evaluator));
                if (val.contains("tong ho so") || val.contains("tong so ho so")) {
                    hasTotal = true;
                }
                if ((val.contains("da so hoa") || val.contains("ho so so hoa")) && !val.contains("ty le") && !val.contains("%")) {
                    hasDigitized = true;
                }
            }
            if (hasTotal && hasDigitized) {
                return r;
            }
        }
        return -1;
    }

    private void parseDetailSheet(Sheet detailSheet, FormulaEvaluator evaluator, PeriodInfo requestedPeriod,
                                  List<RecordDetailRow> parsedDetails, List<String> validationErrors) {
        int headerRowIdx = findDetailHeaderRow(detailSheet, evaluator);
        if (headerRowIdx < 0) return;

        int colPeriod = 1;
        int colCode = 2;
        int colTitle = 3;
        int colCategory = 4;
        int colUnit = 5;
        int colStatus = 6;
        int colFormat = 7;
        int colLink = 8;
        int colDate = 9;
        int colNotes = 10;

        Row hdr = detailSheet.getRow(headerRowIdx);
        if (hdr != null) {
            for (int c = 0; c < Math.max(hdr.getLastCellNum(), 0); c++) {
                String h = normalizeText(getCellString(hdr.getCell(c), evaluator));
                if (h.contains("ky bao cao") || h.contains("nam / ky") || h.contains("nam/ky") || h.contains("nam hoc")) {
                    colPeriod = c;
                } else if (h.contains("ma ho so") || h.contains("ma minh chung")) {
                    colCode = c;
                } else if (h.contains("ten ho so") || h.contains("ten minh chung")) {
                    colTitle = c;
                } else if (h.contains("nhom ho so") || h.contains("tieu chuan") || h.contains("linh vuc")) {
                    colCategory = c;
                } else if (h.contains("don vi")) {
                    colUnit = c;
                } else if (h.contains("trang thai")) {
                    colStatus = c;
                } else if (h.contains("dinh dang")) {
                    colFormat = c;
                } else if (h.contains("duong dan") || h.contains("link")) {
                    colLink = c;
                } else if (h.contains("ngay so hoa") || h.contains("ngay")) {
                    colDate = c;
                } else if (h.contains("ghi chu") || h.contains("note")) {
                    colNotes = c;
                }
            }
        }

        int seq = 0;
        for (int r = headerRowIdx + 1; r <= detailSheet.getLastRowNum(); r++) {
            Row row = detailSheet.getRow(r);
            if (row == null) continue;
            if (isFooterOrTotalRow(getCellString(row.getCell(0), evaluator))) break;

            String rawPeriod = getCellString(row.getCell(colPeriod), evaluator);
            String recordCode = getCellString(row.getCell(colCode), evaluator);
            String recordTitle = getCellString(row.getCell(colTitle), evaluator);
            String recordCategory = getCellString(row.getCell(colCategory), evaluator);
            String responsibleUnit = getCellString(row.getCell(colUnit), evaluator);
            String rawStatus = getCellString(row.getCell(colStatus), evaluator);
            String storageFormat = getCellString(row.getCell(colFormat), evaluator);
            String storageLink = getCellString(row.getCell(colLink), evaluator);
            LocalDate digitizedDate = getCellLocalDate(row.getCell(colDate), evaluator);
            String notes = getCellString(row.getCell(colNotes), evaluator);

            if (recordTitle.isEmpty() && recordCode.isEmpty()) continue;

            PeriodInfo pInfo = normalizePeriod(rawPeriod, requestedPeriod.periodCode);
            String status = normalizeDigitizationStatus(rawStatus);
            if (rawStatus.isEmpty() && !storageLink.isEmpty()) {
                status = "DIGITIZED";
            }

            RecordDetailRow d = new RecordDetailRow();
            d.periodCode = pInfo.periodCode;
            d.reportPeriodLabel = pInfo.label;
            d.rowOrder = ++seq;
            d.recordCode = recordCode.isEmpty() ? null : recordCode;
            d.recordTitle = recordTitle.isEmpty() ? recordCode : recordTitle;
            d.recordCategory = recordCategory.isEmpty() ? null : recordCategory;
            d.responsibleUnit = responsibleUnit.isEmpty() ? null : responsibleUnit;
            d.digitizationStatus = status;
            d.isDigitized = "DIGITIZED".equals(status);
            d.storageFormat = storageFormat.isEmpty() ? null : storageFormat;
            d.storageLink = storageLink.isEmpty() ? null : storageLink;
            d.digitizedDate = digitizedDate;
            d.notes = notes.isEmpty() ? null : notes;
            parsedDetails.add(d);
        }
    }

    private void parseSummarySheet(Sheet summarySheet, FormulaEvaluator evaluator, PeriodInfo requestedPeriod,
                                   Map<String, RecordSummaryRow> summaryMap, List<String> validationErrors) {
        int headerRowIdx = findSummaryHeaderRow(summarySheet, evaluator);
        if (headerRowIdx < 0) headerRowIdx = 3;

        int colPeriod = 1;
        int colTotal = 2;
        int colDigitized = 3;
        int colInProgress = -1;
        int colNotes = -1;

        Row hdr = summarySheet.getRow(headerRowIdx);
        if (hdr != null) {
            for (int c = 0; c < Math.max(hdr.getLastCellNum(), 0); c++) {
                String h = normalizeText(getCellString(hdr.getCell(c), evaluator));
                if (h.contains("ky bao cao") || h.contains("nam / ky") || h.contains("nam/ky") || h.contains("nam hoc") || h.equals("nam")) {
                    colPeriod = c;
                } else if (h.contains("tong ho so") || h.contains("tong so ho so")) {
                    colTotal = c;
                } else if ((h.contains("da so hoa") || h.contains("ho so so hoa")) && !h.contains("ty le") && !h.contains("%")) {
                    colDigitized = c;
                } else if (h.contains("dang so hoa")) {
                    colInProgress = c;
                } else if (h.contains("ghi chu") || h.contains("note")) {
                    colNotes = c;
                }
            }
        }

        int order = 0;
        for (int r = headerRowIdx + 1; r <= summarySheet.getLastRowNum(); r++) {
            Row row = summarySheet.getRow(r);
            if (row == null) continue;
            if (isFooterOrTotalRow(getCellString(row.getCell(0), evaluator))) break;

            String rawPeriod = getCellString(row.getCell(colPeriod), evaluator);
            String rawTotalText = getCellString(row.getCell(colTotal), evaluator);
            String rawDigitizedText = getCellString(row.getCell(colDigitized), evaluator);

            if (rawPeriod.isEmpty() && rawTotalText.isEmpty() && rawDigitizedText.isEmpty()) continue;

            Integer total = getCellInt(row.getCell(colTotal), evaluator);
            Integer digitized = getCellInt(row.getCell(colDigitized), evaluator);
            Integer inProg = colInProgress >= 0 ? getCellInt(row.getCell(colInProgress), evaluator) : Integer.valueOf(0);
            String note = colNotes >= 0 ? getCellString(row.getCell(colNotes), evaluator) : "";

            // Skip unfilled or zero-evaluated formula rows from template
            if ((total == null || total == 0) && (digitized == null || digitized == 0) && (inProg == null || inProg == 0)) {
                continue;
            }

            int excelRow = r + 1;
            if (total == null || digitized == null) {
                validationErrors.add("Dòng " + excelRow + ": Tổng hồ sơ QA và Hồ sơ đã số hóa phải là số nguyên không âm.");
                continue;
            }
            if (total < 0 || digitized < 0 || (inProg != null && inProg < 0)) {
                validationErrors.add("Dòng " + excelRow + ": Số lượng hồ sơ QA không được âm.");
                continue;
            }
            if (total == 0) {
                validationErrors.add("Dòng " + excelRow + ": Tổng hồ sơ QA phải lớn hơn 0.");
                continue;
            }
            if (digitized > total) {
                validationErrors.add("Dòng " + excelRow + ": Số hồ sơ đã số hóa (" + digitized + ") không được vượt quá Tổng hồ sơ QA (" + total + ").");
                continue;
            }
            int ip = inProg != null ? inProg : 0;
            if (digitized + ip > total) {
                validationErrors.add("Dòng " + excelRow + ": Tổng số hồ sơ đã số hóa và đang số hóa (" + (digitized + ip) + ") không được vượt quá Tổng hồ sơ QA (" + total + ").");
                continue;
            }

            int notDig = Math.max(0, total - digitized - ip);
            PeriodInfo pInfo = normalizePeriod(rawPeriod, requestedPeriod.periodCode);

            RecordSummaryRow sum = new RecordSummaryRow();
            sum.periodCode = pInfo.periodCode;
            sum.reportPeriodLabel = pInfo.label;
            sum.rowOrder = ++order;
            sum.totalQaRecords = total;
            sum.digitizedRecords = digitized;
            sum.inProgressRecords = ip;
            sum.notDigitizedRecords = notDig;
            sum.digitizationRate = calcRate(digitized, total);
            sum.sourceMode = "EXCEL_UPLOAD";
            sum.validationStatus = "OK";
            sum.notes = note.isEmpty() ? null : note;
            summaryMap.put(pInfo.periodCode, sum);
        }
    }

    // -------------------------------------------------------------------------
    // 3. POST /kpi/d807/save
    // -------------------------------------------------------------------------
    @PostMapping(value = "/save", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> saveManual(@RequestBody Map<String, Object> body) {
        JSONObject res = new JSONObject();
        try {
            String rawPeriod = body.get("period") != null ? String.valueOf(body.get("period")) : null;
            PeriodInfo pInfo = normalizePeriod(rawPeriod, null);

            Integer totalObj = parseIntObj(body.get("total_qa_records"), null);
            Integer digitizedObj = parseIntObj(body.get("digitized_records"), null);
            int inProgress = parseIntObj(body.get("in_progress_records"), 0);
            Integer userId = body.get("uploaded_by") != null
                ? parseIntObj(body.get("uploaded_by"), null)
                : parseIntObj(body.get("user_id"), null);
            String notes = body.get("notes") != null ? String.valueOf(body.get("notes")).trim() : null;

            if (totalObj == null || digitizedObj == null || totalObj <= 0 || digitizedObj < 0 || inProgress < 0) {
                res.put("status", "ERROR");
                res.put("message", "Số liệu không hợp lệ: Tổng hồ sơ QA phải > 0 và số lượng hồ sơ không được âm.");
                return ResponseEntity.badRequest().body(res.toString());
            }
            int total = totalObj;
            int digitized = digitizedObj;
            if (digitized > total) {
                res.put("status", "ERROR");
                res.put("message", "Số hồ sơ đã số hóa không thể lớn hơn Tổng hồ sơ QA.");
                return ResponseEntity.badRequest().body(res.toString());
            }
            if (digitized + inProgress > total) {
                res.put("status", "ERROR");
                res.put("message", "Tổng hồ sơ đã số hóa và đang số hóa không thể lớn hơn Tổng hồ sơ QA.");
                return ResponseEntity.badRequest().body(res.toString());
            }

            int notDigitized = Math.max(0, total - digitized - inProgress);
            BigDecimal rate = calcRate(digitized, total);
            String batchId = "D807_MANUAL_" + System.currentTimeMillis();

            deleteExistingSummaryRows(pInfo.periodCode);
            jdbcTemplate.update(
                "INSERT INTO dbo.kpi_d807_digitized_records_summary " +
                "(period_code, report_period_label, row_order, total_qa_records, digitized_records, in_progress_records, not_digitized_records, digitization_rate, source_mode, validation_status, notes, file_name, uploaded_by, uploaded_at, updated_at, batch_id) " +
                "VALUES (?, ?, 1, ?, ?, ?, ?, ?, N'MANUAL_DIRECT', N'OK', ?, NULL, ?, SYSDATETIME(), SYSDATETIME(), ?)",
                pInfo.periodCode, pInfo.label, total, digitized, inProgress, notDigitized, rate,
                (notes != null && !notes.isEmpty()) ? notes : null, userId, batchId
            );

            String syncNote = (notes != null && !notes.isEmpty())
                ? notes
                : String.format("[Nhập trực tiếp]: Kỳ %s — %d/%d hồ sơ QA đã số hóa → Tỷ lệ D8.07: %.2f%%.",
                    pInfo.label, digitized, total, rate.doubleValue());
            syncToKpiDataPoints(pInfo.periodCode, pInfo.label, rate, syncNote, "MANUAL_DIRECT");
            invalidateKpiCache();

            JSONObject payload = buildDataPayload(pInfo.periodCode, true);
            payload.put("status", "SUCCESS");
            payload.put("message", String.format("Đã lưu số liệu D8.07 kỳ %s: %d/%d hồ sơ (%.2f%%).",
                pInfo.label, digitized, total, rate.doubleValue()));
            return ResponseEntity.ok(payload.toString());
        } catch (Exception e) {
            log.error("Error saving manual D8.07 data", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi lưu số liệu D8.07: " + e.getMessage());
            return ResponseEntity.internalServerError().body(res.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 4. POST /kpi/d807/sync
    // -------------------------------------------------------------------------
    @PostMapping(value = "/sync", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> syncFromImsQa(@RequestBody(required = false) Map<String, Object> body) {
        JSONObject res = new JSONObject();
        try {
            if (kpiD807CalculationService == null) {
                res.put("status", "ERROR");
                res.put("message", "Dịch vụ đồng bộ Kiểm định (KpiD807CalculationService) chưa khả dụng.");
                return ResponseEntity.internalServerError().body(res.toString());
            }

            String rawPeriod = (body != null && body.get("period") != null) ? String.valueOf(body.get("period")) : null;
            Integer userId = (body != null && body.get("uploaded_by") != null)
                ? parseIntObj(body.get("uploaded_by"), null)
                : ((body != null && body.get("user_id") != null) ? parseIntObj(body.get("user_id"), null) : null);
            PeriodInfo pInfo = normalizePeriod(rawPeriod, null);

            JSONObject syncResult = kpiD807CalculationService.calculateAndSaveD807(null);
            if (!"SUCCESS".equalsIgnoreCase(syncResult.optString("status"))) {
                res.put("status", "ERROR");
                res.put("message", syncResult.optString("message", "Không thể đồng bộ từ hệ thống Kiểm định."));
                return ResponseEntity.internalServerError().body(res.toString());
            }

            int total = syncResult.optInt("total_proofs", 0);
            int digitized = syncResult.optInt("digitized_proofs", 0);
            int notDigitized = Math.max(0, total - digitized);
            BigDecimal rate = calcRate(digitized, total);
            String notes = syncResult.optString("notes",
                String.format("Đồng bộ trực tiếp từ hệ thống Kiểm định: %d/%d hồ sơ QA đã số hóa (%.2f%%)",
                    digitized, total, rate.doubleValue()));
            String batchId = "D807_SYNC_" + System.currentTimeMillis();

            deleteExistingSummaryRows(pInfo.periodCode);
            jdbcTemplate.update(
                "INSERT INTO dbo.kpi_d807_digitized_records_summary " +
                "(period_code, report_period_label, row_order, total_qa_records, digitized_records, in_progress_records, not_digitized_records, digitization_rate, source_mode, validation_status, notes, file_name, uploaded_by, uploaded_at, updated_at, batch_id) " +
                "VALUES (?, ?, 1, ?, ?, 0, ?, ?, N'IMS_QA_SYNC', N'OK', ?, NULL, ?, SYSDATETIME(), SYSDATETIME(), ?)",
                pInfo.periodCode, pInfo.label, total, digitized, notDigitized, rate, notes, userId, batchId
            );

            invalidateKpiCache();

            JSONObject payload = buildDataPayload(pInfo.periodCode, true);
            payload.put("status", "SUCCESS");
            payload.put("message", String.format("Đã đồng bộ từ Kiểm định: %d/%d hồ sơ QA đã số hóa (%.2f%%).",
                digitized, total, rate.doubleValue()));
            return ResponseEntity.ok(payload.toString());
        } catch (Exception e) {
            log.error("Error syncing D8.07 from Kiểm định", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi đồng bộ Kiểm định: " + e.getMessage());
            return ResponseEntity.internalServerError().body(res.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 5. GET /kpi/d807/data
    // -------------------------------------------------------------------------
    @GetMapping(value = "/data", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> getData(
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "exact_period", required = false, defaultValue = "true") boolean exactPeriod) {
        JSONObject res = new JSONObject();
        try {
            String targetPeriod = (period != null && !period.trim().isEmpty())
                ? normalizePeriod(period, null).periodCode
                : null;
            JSONObject payload = buildDataPayload(targetPeriod, exactPeriod && targetPeriod != null);
            payload.put("status", "SUCCESS");
            return ResponseEntity.ok(payload.toString());
        } catch (Exception e) {
            log.error("Error fetching D8.07 data", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi tải dữ liệu D8.07: " + e.getMessage());
            return ResponseEntity.internalServerError().body(res.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 6. DELETE /kpi/d807/data
    // -------------------------------------------------------------------------
    @DeleteMapping(value = "/data", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteData(
            @RequestParam("period") String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {
        JSONObject res = new JSONObject();
        try {
            if (period == null || period.trim().isEmpty()) {
                res.put("status", "ERROR");
                res.put("message", "Vui lòng cung cấp kỳ báo cáo cần xóa.");
                return ResponseEntity.badRequest().body(res.toString());
            }

            PeriodInfo pInfo = normalizePeriod(period, null);
            if (batchLedgerService != null) {
                if (batchLedgerService.isPeriodApproved("D8.07", pInfo.periodCode)) {
                    return KpiBatchLedgerService.buildPeriodApprovedResponse("D8.07", pInfo.periodCode);
                }
                ensureLegacySeededD807(pInfo.periodCode);
                batchLedgerService.deleteAllBatches(
                    "D8.07", pInfo.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                    KpiShortFormController.ShortShape.RATIO, actorId, actorName,
                    "Xóa toàn bộ các đợt dữ liệu D8.07 trong kỳ"
                );
                deleteExistingSummaryRows(pInfo.periodCode);
                invalidateKpiCache();
                JSONObject payload = buildDataPayload(pInfo.periodCode, true);
                payload.put("status", "SUCCESS");
                payload.put("period", pInfo.periodCode);
                payload.put("message", "Đã xóa toàn bộ các đợt dữ liệu D8.07 (có thể khôi phục từ Lịch sử).");
                return ResponseEntity.ok(payload.toString());
            }

            int[] deleted = deleteExistingPeriodRows(pInfo.periodCode);
            invalidateKpiCache();

            JSONObject payload = buildDataPayload(pInfo.periodCode, true);
            payload.put("status", "SUCCESS");
            payload.put("period", pInfo.periodCode);
            payload.put("deleted_summary", deleted[0]);
            payload.put("deleted_details", deleted[1]);
            payload.put("message", "Đã xóa dữ liệu D8.07 cho kỳ " + pInfo.label + ".");
            return ResponseEntity.ok(payload.toString());
        } catch (Exception e) {
            log.error("Error deleting D8.07 data", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi xóa dữ liệu D8.07: " + e.getMessage());
            return ResponseEntity.internalServerError().body(res.toString());
        }
    }

    @DeleteMapping(value = "/batches/{batchId}", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteSingleBatchD807(
            @PathVariable("batchId") String batchId,
            @RequestParam("period") String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {
        if (batchLedgerService == null) {
            return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        }
        PeriodInfo pi = normalizePeriod(period, null);
        if (batchLedgerService.isPeriodApproved("D8.07", pi.periodCode)) {
            return KpiBatchLedgerService.buildPeriodApprovedResponse("D8.07", pi.periodCode);
        }
        ensureLegacySeededD807(pi.periodCode);
        KpiBatchLedgerService.MutationOutcome outcome = batchLedgerService.deleteBatch(
            "D8.07", pi.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
            KpiShortFormController.ShortShape.RATIO, batchId, actorId, actorName, null
        );
        if (outcome.error != null) {
            return ResponseEntity.status(404).body(new JSONObject().put("status", "ERROR").put("message", outcome.error).toString());
        }
        recomputeSummaryFromActiveBatchesD807(pi, outcome.activeBatches, outcome.aggregate, actorId);
        JSONObject payload = buildDataPayload(pi.periodCode, true);
        payload.put("status", "SUCCESS").put("operation_id", outcome.operationId)
            .put("message", outcome.activeBatches.isEmpty() ? "Đã xóa đợt cuối cùng." : "Đã xóa đợt dữ liệu và tính lại tỷ lệ D8.07.");
        return ResponseEntity.ok(payload.toString());
    }

    @PatchMapping(value = "/batches/{batchId}", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> renameBatchD807(@PathVariable("batchId") String batchId, @RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) {
            return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        }
        PeriodInfo pi = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        boolean ok = batchLedgerService.updateBatchMetadata(
            "D8.07", pi.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, batchId,
            body != null && body.get("batch_label") != null ? String.valueOf(body.get("batch_label")) : null,
            body != null && body.get("notes") != null ? String.valueOf(body.get("notes")) : null
        );
        if (!ok) {
            return ResponseEntity.status(404).body(new JSONObject().put("status", "ERROR").put("message", "Không tìm thấy đợt dữ liệu.").toString());
        }
        JSONObject payload = buildDataPayload(pi.periodCode, true);
        payload.put("status", "SUCCESS");
        return ResponseEntity.ok(payload.toString());
    }

    @PostMapping(value = "/batches/restore", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> restoreBatchD807(@RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) {
            return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        }
        PeriodInfo pi = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        if (batchLedgerService.isPeriodApproved("D8.07", pi.periodCode)) {
            return KpiBatchLedgerService.buildPeriodApprovedResponse("D8.07", pi.periodCode);
        }
        String opId = body != null && body.get("operation_id") != null ? String.valueOf(body.get("operation_id")) : null;
        String batchId = body != null && body.get("batch_id") != null ? String.valueOf(body.get("batch_id")) : null;
        Integer actorId = body != null && body.get("actor_id") instanceof Number ? ((Number) body.get("actor_id")).intValue() : null;
        String actorName = body != null && body.get("actor_name") != null ? String.valueOf(body.get("actor_name")) : null;
        KpiBatchLedgerService.MutationOutcome outcome = batchLedgerService.restoreBatchOrOperation(
            "D8.07", pi.periodCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
            KpiShortFormController.ShortShape.RATIO, opId, batchId, actorId, actorName
        );
        if (outcome.error != null) {
            return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", outcome.error).toString());
        }
        recomputeSummaryFromActiveBatchesD807(pi, outcome.activeBatches, outcome.aggregate, actorId);
        JSONObject payload = buildDataPayload(pi.periodCode, true);
        payload.put("status", "SUCCESS").put("operation_id", outcome.operationId)
            .put("message", "Đã khôi phục thành công dữ liệu D8.07 từ lịch sử.");
        return ResponseEntity.ok(payload.toString());
    }

    private void batchInsertDetailsD807(List<RecordDetailRow> rows, String batchId) {
        String insertDetailSql =
            "INSERT INTO dbo.kpi_d807_digitized_records_details " +
            "(period_code, report_period_label, row_order, record_code, record_title, record_category, responsible_unit, is_digitized, digitization_status, storage_format, storage_link, digitized_date, notes, batch_id) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        jdbcTemplate.batchUpdate(insertDetailSql, new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                RecordDetailRow d = rows.get(i);
                ps.setString(1, d.periodCode);
                ps.setString(2, d.reportPeriodLabel);
                ps.setInt(3, d.rowOrder);
                if (d.recordCode != null) ps.setNString(4, d.recordCode); else ps.setNull(4, Types.NVARCHAR);
                ps.setNString(5, d.recordTitle);
                if (d.recordCategory != null) ps.setNString(6, d.recordCategory); else ps.setNull(6, Types.NVARCHAR);
                if (d.responsibleUnit != null) ps.setNString(7, d.responsibleUnit); else ps.setNull(7, Types.NVARCHAR);
                ps.setBoolean(8, d.isDigitized);
                ps.setNString(9, d.digitizationStatus);
                if (d.storageFormat != null) ps.setNString(10, d.storageFormat); else ps.setNull(10, Types.NVARCHAR);
                if (d.storageLink != null) ps.setNString(11, d.storageLink); else ps.setNull(11, Types.NVARCHAR);
                if (d.digitizedDate != null) ps.setDate(12, Date.valueOf(d.digitizedDate)); else ps.setNull(12, Types.DATE);
                if (d.notes != null) ps.setNString(13, d.notes); else ps.setNull(13, Types.NVARCHAR);
                ps.setString(14, batchId);
            }

            @Override
            public int getBatchSize() {
                return rows.size();
            }
        });
    }

    private String recordNaturalKeyD807(String code, String title) {
        String c = code != null ? code.trim().toUpperCase(Locale.ROOT) : "";
        if (!c.isEmpty()) return "CODE:" + c;
        String t = normalizeText(title);
        return t.isEmpty() ? "" : ("TITLE:" + t);
    }

    private Map<String, Set<String>> loadExistingRecordKeysByBatchD807(String pCode, List<KpiBatchLedgerService.BatchRecord> activeBatches) {
        Map<String, Set<String>> map = new LinkedHashMap<>();
        List<String> ids = KpiBatchLedgerService.extractActiveBatchIds(activeBatches);
        if (ids.isEmpty()) return map;
        Object[] args = new Object[ids.size() + 1];
        args[0] = pCode;
        for (int i = 0; i < ids.size(); i++) args[i + 1] = ids.get(i);
        try {
            for (Map<String, Object> r : jdbcTemplate.queryForList(
                    "SELECT batch_id, record_code, record_title FROM dbo.kpi_d807_digitized_records_details WHERE period_code = ? AND batch_id IN ("
                            + KpiBatchLedgerService.buildInPlaceholders(ids.size()) + ")", args)) {
                String bId = Objects.toString(r.get("batch_id"), "");
                String k = recordNaturalKeyD807(Objects.toString(r.get("record_code"), ""), Objects.toString(r.get("record_title"), ""));
                if (!bId.isEmpty() && !k.isEmpty()) map.computeIfAbsent(bId, x -> new HashSet<>()).add(k);
            }
        } catch (Exception e) {
            log.debug("loadExistingRecordKeysByBatchD807 notice: {}", e.getMessage());
        }
        return map;
    }

    private void ensureLegacySeededD807(String periodCode) {
        if (batchLedgerService == null) return;
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT TOP 1 period_code, report_period_label, total_qa_records, digitized_records, in_progress_records, " +
                "digitization_rate, source_mode, file_name, notes, uploaded_by, batch_id " +
                "FROM dbo.kpi_d807_digitized_records_summary WHERE period_code = ? ORDER BY id DESC", periodCode);
            if (rows.isEmpty()) return;
            Map<String, Object> r = rows.get(0);
            int total = r.get("total_qa_records") instanceof Number ? ((Number) r.get("total_qa_records")).intValue() : 0;
            int digitized = r.get("digitized_records") instanceof Number ? ((Number) r.get("digitized_records")).intValue() : 0;
            int inProg = r.get("in_progress_records") instanceof Number ? ((Number) r.get("in_progress_records")).intValue() : 0;
            double rate = r.get("digitization_rate") instanceof Number ? ((Number) r.get("digitization_rate")).doubleValue() : 0.0;
            batchLedgerService.ensureLegacyRosterSeeded(
                "D8.07", periodCode, Objects.toString(r.get("report_period_label"), periodCode),
                KpiSourcePrecedenceService.PROFILE_DEPT_LONG, Objects.toString(r.get("batch_id"), ""),
                KpiShortFormController.ShortShape.RATIO, (double) digitized, (double) total, rate, Math.max(total, 1),
                Objects.toString(r.get("source_mode"), "EXCEL_UPLOAD"), Objects.toString(r.get("file_name"), null),
                Objects.toString(r.get("notes"), null),
                r.get("uploaded_by") instanceof Number ? ((Number) r.get("uploaded_by")).intValue() : null
            );
            jdbcTemplate.update(
                "UPDATE dbo.kpi_upload_batches SET metrics_json = ? WHERE kpi_code = N'D8.07' AND period_code = ? AND input_profile = N'DEPT_LONG' AND upload_mode = N'LEGACY_SEED' AND metrics_json IS NULL",
                new JSONObject().put("in_progress_records", inProg).toString(), periodCode);
        } catch (Exception e) {
            log.debug("ensureLegacySeededD807 notice: {}", e.getMessage());
        }
    }

    private ResponseEntity<String> handleMultiBatchUploadD807(
            RecordSummaryRow sum, List<RecordDetailRow> pDetails, byte[] fileBytes, String originalFilename,
            Integer uploadedBy, String uploadedByName, KpiBatchLedgerService.UploadMode requestedMode, String targetBatchId,
            String batchLabel, String sourceOrgId, String sourceOrgName, String duplicateStrategy,
            boolean sharedDenominator, boolean dryRun, boolean confirmWarnings) {
        String pCode = sum.periodCode;
        PeriodInfo pi = new PeriodInfo(pCode, sum.reportPeriodLabel);
        if (!dryRun && batchLedgerService.isPeriodApproved("D8.07", pCode)) {
            return KpiBatchLedgerService.buildPeriodApprovedResponse("D8.07", pCode);
        }
        ensureLegacySeededD807(pCode);
        List<KpiBatchLedgerService.BatchRecord> activeBatches = batchLedgerService.listBatches(
            "D8.07", pCode, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, false);
        boolean skipDuplicates = !"KEEP_NEW".equalsIgnoreCase(duplicateStrategy);
        KpiBatchLedgerService.RosterOverlapResult overlap = null;
        List<RecordDetailRow> effectiveDetails = pDetails != null ? new ArrayList<>(pDetails) : Collections.emptyList();

        if (!effectiveDetails.isEmpty() && !activeBatches.isEmpty() && requestedMode != KpiBatchLedgerService.UploadMode.REPLACE_ALL) {
            Map<String, String> incomingKeys = new LinkedHashMap<>();
            for (RecordDetailRow d : effectiveDetails) {
                String k = recordNaturalKeyD807(d.recordCode, d.recordTitle);
                if (!k.isEmpty()) incomingKeys.put(k, d.recordTitle);
            }
            String excludeId = requestedMode == KpiBatchLedgerService.UploadMode.REPLACE_BATCH ? targetBatchId : null;
            overlap = KpiBatchLedgerService.detectRosterOverlap(incomingKeys, loadExistingRecordKeysByBatchD807(pCode, activeBatches), activeBatches, excludeId);
        }

        int effTotal = sum.totalQaRecords, effDigitized = sum.digitizedRecords, effInProgress = sum.inProgressRecords;
        if (overlap != null && overlap.duplicateCount > 0 && skipDuplicates && (requestedMode == null || requestedMode == KpiBatchLedgerService.UploadMode.APPEND)) {
            List<RecordDetailRow> filtered = new ArrayList<>();
            int dig = 0, inp = 0;
            for (RecordDetailRow d : effectiveDetails) {
                if (!overlap.duplicateKeys.contains(recordNaturalKeyD807(d.recordCode, d.recordTitle))) {
                    filtered.add(d);
                    if ("DIGITIZED".equals(d.digitizationStatus)) dig++;
                    else if ("IN_PROGRESS".equals(d.digitizationStatus)) inp++;
                }
            }
            effectiveDetails = filtered;
            effTotal = filtered.size();
            effDigitized = dig;
            effInProgress = inp;
        }
        double effRate = calcRate(effDigitized, effTotal).doubleValue();

        KpiBatchLedgerService.IncomingBatch incoming = new KpiBatchLedgerService.IncomingBatch();
        incoming.kpiCode = "D8.07";
        incoming.periodCode = pCode;
        incoming.reportPeriodLabel = sum.reportPeriodLabel;
        incoming.inputProfile = KpiSourcePrecedenceService.PROFILE_DEPT_LONG;
        incoming.shortShape = KpiShortFormController.ShortShape.RATIO;
        incoming.numerator = (double) effDigitized;
        incoming.denominator = (double) effTotal;
        incoming.sharedDenominator = sharedDenominator;
        incoming.computedValue = effRate;
        incoming.rowCount = Math.max(effectiveDetails.size(), 1);
        incoming.metricsJson = new JSONObject().put("in_progress_records", effInProgress).toString();
        incoming.sourceMode = "EXCEL_UPLOAD";
        incoming.batchLabel = batchLabel;
        incoming.sourceOrgId = sourceOrgId;
        incoming.sourceOrgName = sourceOrgName;
        incoming.fileName = originalFilename;
        incoming.fileSha256 = KpiBatchLedgerService.computeSha256(fileBytes);
        incoming.notes = sum.notes;
        incoming.uploadedBy = uploadedBy;
        incoming.uploadedByName = uploadedByName;

        KpiBatchLedgerService.PreviewReport preview = batchLedgerService.evaluatePreview(incoming, requestedMode, targetBatchId, activeBatches);
        if (overlap != null && overlap.duplicateCount > 0 && (requestedMode == null || requestedMode == KpiBatchLedgerService.UploadMode.APPEND)) {
            KpiBatchLedgerService.attachRosterOverlapWarning(preview, overlap, "hồ sơ QA");
        }
        if (dryRun) {
            return KpiBatchLedgerService.buildPreviewResponse("D8.07", pCode, sum.reportPeriodLabel, "%", batchLedgerService.isPeriodApproved("D8.07", pCode), preview);
        }
        if (preview.requiresModeSelection) {
            return KpiBatchLedgerService.buildModeRequiredResponse(pCode, activeBatches.size(), preview);
        }
        if (preview.hasHardErrors()) {
            return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", preview.hardErrors.get(0).message).put("preview", KpiBatchLedgerService.previewToJson(preview)).toString());
        }
        if (preview.hasWarnings() && !confirmWarnings) {
            return KpiBatchLedgerService.buildWarningsConflictResponse(pCode, preview);
        }

        List<String> ackCodes = new ArrayList<>();
        for (KpiBatchLedgerService.GuardrailIssue w : preview.warnings) ackCodes.add(w.code);
        KpiBatchLedgerService.CommitOutcome committed = batchLedgerService.commitBatch(incoming, preview.effectiveMode, targetBatchId, ackCodes);
        String committedBatchId = committed.createdBatch.batchId;

        if (!effectiveDetails.isEmpty()) {
            batchInsertDetailsD807(effectiveDetails, committedBatchId);
        }

        recomputeSummaryFromActiveBatchesD807(pi, committed.activeBatches, committed.aggregate, uploadedBy);
        JSONObject payload = buildDataPayload(pCode, true);
        payload.put("status", "SUCCESS")
            .put("operation_id", committed.operationId)
            .put("upload_mode", committed.uploadMode.name())
            .put("active_batch_count", committed.activeBatches.size())
            .put("batch_id", committedBatchId)
            .put("file_name", originalFilename)
            .put("uploaded_details", effectiveDetails.size())
            .put("message", committed.activeBatches.size() > 1
                ? String.format("Đã cập nhật Đợt #%d cho D8.07 (tổng hợp %d đợt = %.2f%%).", committed.createdBatch.batchNo, committed.activeBatches.size(), committed.aggregate.computedValue)
                : String.format("Đã nhập thành công dữ liệu KPI D8.07 (%.2f%%).", effRate));
        return ResponseEntity.ok(payload.toString());
    }

    private void recomputeSummaryFromActiveBatchesD807(PeriodInfo pi, List<KpiBatchLedgerService.BatchRecord> activeBatches,
                                                       KpiBatchLedgerService.AggregateSnapshot agg, Integer actorId) {
        deleteExistingSummaryRows(pi.periodCode);
        if (activeBatches == null || activeBatches.isEmpty() || agg == null || agg.computedValue == null) {
            invalidateKpiCache();
            return;
        }
        int digitized = agg.numerator != null ? (int) Math.round(agg.numerator) : 0;
        int total = agg.denominator != null ? (int) Math.round(agg.denominator) : 0;
        int inProg = 0;
        for (KpiBatchLedgerService.BatchRecord b : activeBatches) {
            if (b.metricsJson != null && !b.metricsJson.isEmpty()) {
                try { inProg += new JSONObject(b.metricsJson).optInt("in_progress_records", 0); } catch (Exception ignore) {}
            }
        }
        int notDigitized = Math.max(0, total - digitized - inProg);
        BigDecimal rate = BigDecimal.valueOf(agg.computedValue).setScale(2, RoundingMode.HALF_UP);
        KpiBatchLedgerService.BatchRecord latest = activeBatches.get(activeBatches.size() - 1);
        String fileSummary = activeBatches.size() == 1 ? (latest.fileName != null ? latest.fileName : "Excel") : (activeBatches.size() + " đợt dữ liệu");
        String note = activeBatches.size() > 1
            ? String.format("Tổng hợp từ %d đợt (%d/%d hồ sơ QA đã số hóa = %.2f%%).", activeBatches.size(), digitized, total, rate.doubleValue())
            : (latest.notes != null ? latest.notes : String.format("[Từ tệp \"%s\"]: Kỳ %s — %d/%d hồ sơ QA đã số hóa → Tỷ lệ D8.07: %.2f%%.", fileSummary, pi.label, digitized, total, rate.doubleValue()));
        jdbcTemplate.update(
            "INSERT INTO dbo.kpi_d807_digitized_records_summary " +
            "(period_code, report_period_label, row_order, total_qa_records, digitized_records, in_progress_records, not_digitized_records, digitization_rate, source_mode, validation_status, notes, file_name, uploaded_by, uploaded_at, updated_at, batch_id) " +
            "VALUES (?, ?, 1, ?, ?, ?, ?, ?, ?, N'OK', ?, ?, ?, SYSDATETIME(), SYSDATETIME(), ?)",
            pi.periodCode, pi.label, total, digitized, inProg, notDigitized, rate,
            latest.sourceMode != null ? latest.sourceMode : "EXCEL_UPLOAD", note, fileSummary, actorId, latest.batchId
        );
        syncToKpiDataPoints(pi.periodCode, pi.label, rate, note, "EXCEL_UPLOAD");
        invalidateKpiCache();
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------
    private int deleteExistingSummaryRows(String periodCode) {
        String targetKey = KpiPeriodValidationHelper.canonicalKey(periodCode);
        List<Map<String, Object>> existing = jdbcTemplate.queryForList(
            "SELECT id, period_code FROM dbo.kpi_d807_digitized_records_summary"
        );
        int deleted = 0;
        for (Map<String, Object> row : existing) {
            String rowCode = Objects.toString(row.get("period_code"), "");
            if (rowCode.equalsIgnoreCase(periodCode)
                    || (!targetKey.isEmpty() && targetKey.equals(KpiPeriodValidationHelper.canonicalKey(rowCode)))) {
                deleted += jdbcTemplate.update(
                    "DELETE FROM dbo.kpi_d807_digitized_records_summary WHERE id = ?",
                    row.get("id")
                );
            }
        }
        return deleted;
    }

    private int[] deleteExistingPeriodRows(String periodCode) {
        int sumDeleted = deleteExistingSummaryRows(periodCode);
        String targetKey = KpiPeriodValidationHelper.canonicalKey(periodCode);
        List<Map<String, Object>> existingDetails = jdbcTemplate.queryForList(
            "SELECT DISTINCT period_code FROM dbo.kpi_d807_digitized_records_details"
        );
        int detDeleted = 0;
        for (Map<String, Object> row : existingDetails) {
            String rowCode = Objects.toString(row.get("period_code"), "");
            if (rowCode.equalsIgnoreCase(periodCode)
                    || (!targetKey.isEmpty() && targetKey.equals(KpiPeriodValidationHelper.canonicalKey(rowCode)))) {
                detDeleted += jdbcTemplate.update(
                    "DELETE FROM dbo.kpi_d807_digitized_records_details WHERE period_code = ?",
                    rowCode
                );
            }
        }
        return new int[]{sumDeleted, detDeleted};
    }

    private void syncToKpiDataPoints(String periodCode, String reportLabel, BigDecimal actualValue,
                                     String notes, String entrySource) {
        try {
            Integer kpiId = null;
            try {
                kpiId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 kpi_id FROM dbo.kpi_definitions WHERE kpi_code = 'D8.07' AND (is_deleted = 0 OR is_deleted IS NULL)",
                    Integer.class
                );
            } catch (Exception ignore) {}

            if (kpiId == null) {
                log.warn("KPI definition D8.07 not found in dbo.kpi_definitions; skipping kpi_data_points sync.");
                return;
            }

            Integer periodId = null;
            try {
                periodId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 period_id FROM dbo.period_instances WHERE period_code = ? OR period_code = ? OR period_code LIKE ?",
                    Integer.class, periodCode, reportLabel, "%" + reportLabel.replace(" ", "%") + "%"
                );
            } catch (Exception ignore) {}

            if (periodId == null) {
                log.info("No matching period_id in dbo.period_instances for {}; skipping kpi_data_points sync for D8.07.", periodCode);
                return;
            }

            List<Map<String, Object>> existingRows = jdbcTemplate.queryForList(
                "SELECT TOP 1 data_id FROM dbo.kpi_data_points WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC",
                kpiId, periodId
            );

            if (!existingRows.isEmpty()) {
                int dataId = ((Number) existingRows.get(0).get("data_id")).intValue();
                jdbcTemplate.update(
                    "UPDATE dbo.kpi_data_points SET actual_value = ?, updated_at = GETDATE(), notes = ?, entry_source = ?, updated_by_system = 'KpiD807Controller', is_auto_locked = 1 WHERE data_id = ?",
                    actualValue, notes, entrySource, dataId
                );
            } else {
                jdbcTemplate.update(
                    "INSERT INTO dbo.kpi_data_points (kpi_id, period_id, actual_value, updated_at, status_id, notes, entry_source, updated_by_system, is_auto_locked) VALUES (?, ?, ?, GETDATE(), 5, ?, ?, 'KpiD807Controller', 1)",
                    kpiId, periodId, actualValue, notes, entrySource
                );
            }
        } catch (Exception e) {
            log.warn("Could not sync KPI D8.07 ({}) to kpi_data_points: {}", periodCode, e.getMessage());
        }
    }

    private void invalidateKpiCache() {
        if (kpiExtendService != null) {
            try {
                kpiExtendService.invalidateKpisWithAssignmentsCache();
            } catch (Exception e) {
                log.warn("Could not invalidate KPI cache after D8.07 update: {}", e.getMessage());
            }
        }
    }

    private Integer parseIntObj(Object val, Integer defaultVal) {
        if (val == null) return defaultVal;
        try {
            if (val instanceof Number) return ((Number) val).intValue();
            String s = String.valueOf(val).trim();
            if (s.isEmpty()) return defaultVal;
            return (int) Math.round(Double.parseDouble(s));
        } catch (Exception e) {
            return defaultVal;
        }
    }

    private JSONObject buildDataPayload(String targetPeriod, boolean exactOnly) {
        JSONObject payload = new JSONObject();
        payload.put("kpi_code", "D8.07");

        List<Map<String, Object>> summaryRows = jdbcTemplate.queryForList(
            "SELECT id, period_code, report_period_label, row_order, total_qa_records, digitized_records, " +
            "in_progress_records, not_digitized_records, digitization_rate, source_mode, validation_status, " +
            "notes, file_name, uploaded_by, uploaded_at, updated_at, batch_id " +
            "FROM dbo.kpi_d807_digitized_records_summary ORDER BY report_period_label DESC, id DESC"
        );

        String targetKey = targetPeriod != null ? KpiPeriodValidationHelper.canonicalKey(targetPeriod) : "";
        JSONArray rowsArr = new JSONArray();
        JSONObject activeRowObj = null;
        JSONObject latestRowObj = null;

        for (Map<String, Object> r : summaryRows) {
            JSONObject obj = new JSONObject();
            String pCode = Objects.toString(r.get("period_code"), "");
            String pLabel = Objects.toString(r.get("report_period_label"), "");
            obj.put("id", r.get("id"));
            obj.put("period_code", pCode);
            obj.put("report_period_label", pLabel);
            obj.put("row_order", r.get("row_order"));
            obj.put("total_qa_records", r.get("total_qa_records"));
            obj.put("digitized_records", r.get("digitized_records"));
            obj.put("in_progress_records", r.get("in_progress_records"));
            obj.put("not_digitized_records", r.get("not_digitized_records"));
            obj.put("digitization_rate", r.get("digitization_rate"));
            obj.put("source_mode", Objects.toString(r.get("source_mode"), "EXCEL_UPLOAD"));
            obj.put("validation_status", Objects.toString(r.get("validation_status"), "OK"));
            obj.put("notes", r.get("notes") != null ? r.get("notes") : JSONObject.NULL);
            obj.put("file_name", r.get("file_name") != null ? r.get("file_name") : JSONObject.NULL);
            obj.put("uploaded_at", r.get("uploaded_at") != null ? String.valueOf(r.get("uploaded_at")) : JSONObject.NULL);
            obj.put("batch_id", Objects.toString(r.get("batch_id"), ""));
            rowsArr.put(obj);

            if (latestRowObj == null) {
                latestRowObj = obj;
            }
            if (activeRowObj == null && !targetKey.isEmpty()) {
                if (pCode.equalsIgnoreCase(targetPeriod)
                        || targetKey.equals(KpiPeriodValidationHelper.canonicalKey(pCode))
                        || targetKey.equals(KpiPeriodValidationHelper.canonicalKey(pLabel))) {
                    activeRowObj = obj;
                }
            }
        }

        JSONObject selected = activeRowObj != null ? activeRowObj : (exactOnly ? null : latestRowObj);
        String resolvedPeriod = selected != null ? selected.getString("period_code") : targetPeriod;

        List<String> activeBatchIds = Collections.emptyList();
        if (batchLedgerService != null && resolvedPeriod != null && !resolvedPeriod.isEmpty()) {
            ensureLegacySeededD807(resolvedPeriod);
            batchLedgerService.appendBatchFieldsToDataResponse(
                payload, "D8.07", resolvedPeriod,
                KpiSourcePrecedenceService.PROFILE_DEPT_LONG
            );
            activeBatchIds = KpiBatchLedgerService.extractActiveBatchIds(
                batchLedgerService.listBatches("D8.07", resolvedPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, false)
            );
        }

        JSONArray detailsArr = new JSONArray();
        if (resolvedPeriod != null && !resolvedPeriod.isEmpty()) {
            List<Map<String, Object>> detailRows;
            if (batchLedgerService != null && !activeBatchIds.isEmpty()) {
                Object[] args = new Object[activeBatchIds.size() + 1];
                args[0] = resolvedPeriod;
                for (int i = 0; i < activeBatchIds.size(); i++) args[i + 1] = activeBatchIds.get(i);
                detailRows = jdbcTemplate.queryForList(
                    "SELECT id, period_code, report_period_label, row_order, record_code, record_title, " +
                    "record_category, responsible_unit, is_digitized, digitization_status, storage_format, " +
                    "storage_link, digitized_date, notes, batch_id " +
                    "FROM dbo.kpi_d807_digitized_records_details WHERE period_code = ? AND batch_id IN (" +
                    KpiBatchLedgerService.buildInPlaceholders(activeBatchIds.size()) + ") ORDER BY row_order ASC, id ASC",
                    args
                );
            } else if (batchLedgerService != null && selected == null) {
                detailRows = Collections.emptyList();
            } else {
                detailRows = jdbcTemplate.queryForList(
                    "SELECT id, period_code, report_period_label, row_order, record_code, record_title, " +
                    "record_category, responsible_unit, is_digitized, digitization_status, storage_format, " +
                    "storage_link, digitized_date, notes, batch_id " +
                    "FROM dbo.kpi_d807_digitized_records_details WHERE period_code = ? ORDER BY row_order ASC, id ASC",
                    resolvedPeriod
                );
            }

            for (Map<String, Object> d : detailRows) {
                JSONObject obj = new JSONObject();
                obj.put("id", d.get("id"));
                obj.put("period_code", d.get("period_code"));
                obj.put("report_period_label", d.get("report_period_label"));
                obj.put("row_order", d.get("row_order"));
                obj.put("record_code", d.get("record_code") != null ? d.get("record_code") : "");
                obj.put("record_title", d.get("record_title") != null ? d.get("record_title") : "");
                obj.put("record_category", d.get("record_category") != null ? d.get("record_category") : "");
                obj.put("responsible_unit", d.get("responsible_unit") != null ? d.get("responsible_unit") : "");
                obj.put("is_digitized", Boolean.TRUE.equals(d.get("is_digitized")) || "1".equals(String.valueOf(d.get("is_digitized"))));
                obj.put("digitization_status", d.get("digitization_status") != null ? d.get("digitization_status") : "NOT_DIGITIZED");
                obj.put("storage_format", d.get("storage_format") != null ? d.get("storage_format") : "");
                obj.put("storage_link", d.get("storage_link") != null ? d.get("storage_link") : "");
                if (d.get("digitized_date") instanceof Date) {
                    obj.put("digitized_date", ((Date) d.get("digitized_date")).toLocalDate().format(DISPLAY_DATE_FMT));
                } else {
                    obj.put("digitized_date", d.get("digitized_date") != null ? String.valueOf(d.get("digitized_date")) : "");
                }
                obj.put("notes", d.get("notes") != null ? d.get("notes") : "");
                detailsArr.put(obj);
            }
        }

        payload.put("active_period", resolvedPeriod != null ? resolvedPeriod : JSONObject.NULL);
        payload.put("rows", rowsArr);
        payload.put("details", detailsArr);

        if (selected != null) {
            double rateVal = selected.optDouble("digitization_rate", 0.0);
            int digitized = selected.optInt("digitized_records", 0);
            int total = selected.optInt("total_qa_records", 0);
            String label = selected.optString("report_period_label", "");
            String sourceMode = selected.optString("source_mode", "EXCEL_UPLOAD");
            String fName = selected.optString("file_name", "");

            payload.put("active_row", selected);
            payload.put("active_report_label", label);
            payload.put("active_value", rateVal);
            payload.put("calc_note", !fName.isEmpty()
                ? String.format("[Từ tệp \"%s\"]: Kỳ %s — %d/%d hồ sơ QA đã số hóa → Tỷ lệ D8.07: %.2f%%.", fName, label, digitized, total, rateVal)
                : String.format("D8.07 (%s): Kỳ %s — %d/%d hồ sơ QA đã số hóa (%.2f%%).", sourceMode, label, digitized, total, rateVal));
        } else {
            payload.put("active_row", JSONObject.NULL);
            payload.put("active_report_label", targetPeriod != null ? KpiPeriodValidationHelper.formatDisplayLabel(targetPeriod) : "");
            payload.put("active_value", JSONObject.NULL);
        }

        return payload;
    }
}
