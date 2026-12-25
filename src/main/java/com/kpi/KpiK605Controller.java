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
 * KpiK605Controller - REST endpoints for KPI K6.05
 * "Tỷ lệ minh chứng QA được số hóa" = Hồ sơ số hóa / Tổng hồ sơ QA × 100%
 * Unit: % | Source: IMS QA | Owner: TT KT&ĐBCLGD | Cycle: Hàng năm
 * Supports:
 *  - Excel upload with detailed list of QA evidence records & digitization status
 *  - Direct manual count entry (digitized_records / total_qa_records)
 *  - Live sync from IMS QA (kiemdinh.TBL_Minhchung via KpiK605CalculationService)
 */
@RestController
@RequestMapping({"/api/kpi/k605", "/kpi/k605"})
public class KpiK605Controller {

    private static final Logger log = LoggerFactory.getLogger(KpiK605Controller.class);
    private static final boolean LONG_FORM = false;
    private static final String TEMPLATE_FILENAME = "mau_k605_minh_chung_qa_so_hoa.xlsx";
    private static final String LONG_TEMPLATE_FILENAME = "mau_k605_minh_chung_qa_so_hoa_long.xlsx";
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
    private KpiK605CalculationService kpiK605CalculationService;

    @PostConstruct
    public void initTable() {
        // Tables dbo.kpi_k605_digitized_evidence_summary and dbo.kpi_k605_digitized_evidence_details are managed via migration V77.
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

    private String getCellString(Cell cell, DataFormatter formatter) {
        if (cell == null) return "";
        if (cell.getCellType() == CellType.FORMULA) {
            try {
                CellType cached = cell.getCachedFormulaResultType();
                if (cached == CellType.NUMERIC) {
                    double v = cell.getNumericCellValue();
                    if (v == Math.floor(v) && !Double.isInfinite(v)) {
                        return String.valueOf((long) v);
                    }
                    return String.valueOf(v);
                } else if (cached == CellType.STRING) {
                    return cell.getStringCellValue().trim();
                } else if (cached == CellType.BOOLEAN) {
                    return String.valueOf(cell.getBooleanCellValue());
                }
            } catch (Exception ignored) {}
        }
        return formatter.formatCellValue(cell).trim();
    }

    private Integer getCellInt(Cell cell, DataFormatter formatter) {
        if (cell == null) return null;
        try {
            if (cell.getCellType() == CellType.NUMERIC) {
                return (int) Math.round(cell.getNumericCellValue());
            }
            if (cell.getCellType() == CellType.FORMULA && cell.getCachedFormulaResultType() == CellType.NUMERIC) {
                return (int) Math.round(cell.getNumericCellValue());
            }
            String s = getCellString(cell, formatter).replaceAll("[^0-9.-]", "");
            if (s.isEmpty()) return null;
            return (int) Math.round(Double.parseDouble(s));
        } catch (Exception e) {
            return null;
        }
    }

    private LocalDate getCellLocalDate(Cell cell, DataFormatter formatter) {
        if (cell == null) return null;
        try {
            if (cell.getCellType() == CellType.NUMERIC && DateUtil.isCellDateFormatted(cell)) {
                return cell.getLocalDateTimeCellValue().toLocalDate();
            }
            String raw = getCellString(cell, formatter);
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

    private static class EvidenceDetailRow {
        String periodCode;
        String reportPeriodLabel;
        int rowOrder;
        String evidenceCode;
        String evidenceTitle;
        String standardGroup;
        String responsibleUnit;
        boolean isDigitized;
        String digitizationStatus;
        String storageFormat;
        String storageLink;
        LocalDate digitizedDate;
        String notes;
    }

    private static class EvidenceSummaryRow {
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

    /**
     * GET /api/kpi/k605/template
     * Download Excel template for KPI K6.05.
     */
    @GetMapping("/template")
    public ResponseEntity<byte[]> downloadTemplate(
            @RequestParam(value = "long_form", defaultValue = "false") boolean longForm) {
        try {
            boolean useLongForm = LONG_FORM || longForm;
            String targetFilename = useLongForm ? LONG_TEMPLATE_FILENAME : TEMPLATE_FILENAME;
            String[] candidatePaths = {
                "e:/eclipse-workspace/qa-ims/apps/qa-dashboard/public/templates/" + targetFilename,
                "e:/eclipse-workspace/qa-ims/apps/qa-ims/public/templates/" + targetFilename,
                "templates/" + targetFilename
            };
            for (String p : candidatePaths) {
                File f = new File(p);
                if (f.exists() && f.isFile()) {
                    byte[] bytes = Files.readAllBytes(Paths.get(f.getAbsolutePath()));
                    return ResponseEntity.ok()
                        .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + targetFilename + "\"")
                        .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                        .body(bytes);
                }
            }

            // Dynamic fallback generation using Apache POI
            byte[] bytes = useLongForm ? generateTemplateFallback() : generateShortTemplateFallback();
            return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + targetFilename + "\"")
                .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .body(bytes);
        } catch (Exception e) {
            log.error("Error downloading K6.05 template", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    private byte[] generateShortTemplateFallback() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            XSSFSheet wsSummary = wb.createSheet("Tong hop");
            wsSummary.addMergedRegion(new CellRangeAddress(0, 0, 0, 2));
            wsSummary.createRow(0).createCell(0).setCellValue("HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG");
            wsSummary.addMergedRegion(new CellRangeAddress(1, 1, 0, 2));
            wsSummary.createRow(1).createCell(0).setCellValue("Biểu mẫu nhập liệu KPI K6.05 — TỶ LỆ MINH CHỨNG QA ĐƯỢC SỐ HÓA");

            Row hdr = wsSummary.createRow(3);
            hdr.createCell(0).setCellValue("Năm");
            hdr.createCell(1).setCellValue("Tổng hồ sơ QA");
            hdr.createCell(2).setCellValue("Hồ sơ đã số hóa");
            wsSummary.createRow(4).createCell(0).setCellValue("2026");

            XSSFSheet wsGuide = wb.createSheet("Huongdan");
            wsGuide.createRow(0).createCell(0).setCellValue("HƯỚNG DẪN SỬ DỤNG BIỂU MẪU NHẬP LIỆU KPI K6.05 — TỶ LỆ MINH CHỨNG QA ĐƯỢC SỐ HÓA");
            wsGuide.createRow(1).createCell(0).setCellValue("Nhập Năm, Tổng hồ sơ QA và Hồ sơ đã số hóa trên sheet Tong hop.");

            wb.write(out);
            return out.toByteArray();
        }
    }

    private byte[] generateTemplateFallback() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            XSSFSheet ws = wb.createSheet("Danh sach minh chung QA");
            ws.createFreezePane(0, 4);

            Row orgRow = ws.createRow(0);
            orgRow.createCell(0).setCellValue("HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG");
            ws.addMergedRegion(new CellRangeAddress(0, 0, 0, 9));

            Row titleRow = ws.createRow(1);
            titleRow.setHeightInPoints(26);
            Cell titleCell = titleRow.createCell(0);
            titleCell.setCellValue("Biểu mẫu nhập liệu KPI K6.05 — TỶ LỆ MINH CHỨNG QA ĐƯỢC SỐ HÓA");
            ws.addMergedRegion(new CellRangeAddress(1, 1, 0, 9));

            Row headerRow = ws.createRow(3);
            headerRow.setHeightInPoints(28);
            String[] headers = {
                "STT", "Năm / Kỳ", "Mã minh chứng / Hồ sơ", "Tên minh chứng / Hồ sơ QA",
                "Tiêu chuẩn / Lĩnh vực QA", "Đơn vị lưu trữ / Cung cấp", "Trạng thái số hóa",
                "Định dạng lưu trữ", "Đường dẫn / Link IMS QA", "Ngày số hóa"
            };
            CellStyle hdrStyle = wb.createCellStyle();
            Font hdrFont = wb.createFont();
            hdrFont.setBold(true);
            hdrStyle.setFont(hdrFont);
            hdrStyle.setAlignment(HorizontalAlignment.CENTER);
            hdrStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            hdrStyle.setWrapText(true);
            for (int i = 0; i < headers.length; i++) {
                Cell c = headerRow.createCell(i);
                c.setCellValue(headers[i]);
                c.setCellStyle(hdrStyle);
                ws.setColumnWidth(i, i == 3 ? 11000 : (i == 0 ? 2200 : 5500));
            }
            for (int r = 1; r <= 30; r++) {
                Row row = ws.createRow(3 + r);
                row.createCell(0).setCellValue(r);
            }

            XSSFSheet wsSummary = wb.createSheet("Tong hop");
            wsSummary.addMergedRegion(new CellRangeAddress(0, 0, 0, 2));
            wsSummary.createRow(0).createCell(0).setCellValue("HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG");
            wsSummary.addMergedRegion(new CellRangeAddress(1, 1, 0, 2));
            wsSummary.createRow(1).createCell(0).setCellValue("Biểu mẫu tổng hợp KPI K6.05 — TỔNG HỢP MINH CHỨNG QA SỐ HÓA");
            Row sHdr = wsSummary.createRow(3);
            sHdr.createCell(0).setCellValue("Năm");
            sHdr.createCell(1).setCellValue("Tổng hồ sơ QA");
            sHdr.createCell(2).setCellValue("Hồ sơ đã số hóa");
            Row sRow = wsSummary.createRow(4);
            sRow.createCell(0).setCellValue("2026");
            sRow.createCell(1).setCellFormula("COUNTIFS('Danh sach minh chung QA'!$B$5:$B$64,A5,'Danh sach minh chung QA'!$D$5:$D$64,\"<>\")");
            sRow.createCell(2).setCellFormula("COUNTIFS('Danh sach minh chung QA'!$B$5:$B$64,A5,'Danh sach minh chung QA'!$G$5:$G$64,\"Đã số hóa\")");

            XSSFSheet wsGuide = wb.createSheet("Huongdan");
            wsGuide.createRow(0).createCell(0).setCellValue("HƯỚNG DẪN SỬ DỤNG BIỂU MẪU NHẬP LIỆU KPI K6.05 — TỶ LỆ MINH CHỨNG QA ĐƯỢC SỐ HÓA");

            wb.write(out);
            return out.toByteArray();
        }
    }

    /**
     * POST /api/kpi/k605/upload
     * Upload filled Excel file for KPI K6.05, parse detail list or summary, persist to DB.
     */
    @PostMapping("/upload")
    public ResponseEntity<String> uploadExcel(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "user_id", required = false) Integer userId
    ) {
        JSONObject res = new JSONObject();
        if (file == null || file.isEmpty()) {
            res.put("status", "ERROR");
            res.put("message", "Vui lòng chọn file Excel hợp lệ.");
            return ResponseEntity.badRequest().body(res.toString());
        }

        PeriodInfo requestedPeriod = normalizePeriod(period, null);
        String batchId = "K605_" + System.currentTimeMillis();
        String fileName = file.getOriginalFilename() != null ? file.getOriginalFilename() : TEMPLATE_FILENAME;

        try (InputStream is = file.getInputStream(); Workbook wb = WorkbookFactory.create(is)) {
            DataFormatter formatter = new DataFormatter();
            List<EvidenceDetailRow> parsedDetails = new ArrayList<>();
            Map<String, EvidenceSummaryRow> summaryMap = new LinkedHashMap<>();

            // 1. Try parsing Detail Sheet (ignoring Tong hop / Huongdan sheets)
            Sheet detailSheet = null;
            for (int s = 0; s < wb.getNumberOfSheets(); s++) {
                String sName = normalizeText(wb.getSheetName(s));
                if (sName.contains("tong hop") || sName.contains("summary")
                        || sName.contains("huong dan") || sName.contains("huongdan") || sName.contains("guide")) {
                    continue;
                }
                if (sName.contains("danh sach") || sName.contains("minh chung") || sName.contains("chi tiet")) {
                    detailSheet = wb.getSheetAt(s);
                    break;
                }
            }
            if (detailSheet == null) {
                for (int s = 0; s < wb.getNumberOfSheets(); s++) {
                    String sName = normalizeText(wb.getSheetName(s));
                    if (!sName.contains("tong hop") && !sName.contains("summary")
                            && !sName.contains("huong dan") && !sName.contains("huongdan") && !sName.contains("guide")) {
                        detailSheet = wb.getSheetAt(s);
                        break;
                    }
                }
            }

            if (detailSheet != null) {
                int headerRowIdx = findDetailHeaderRow(detailSheet, formatter);
                if (headerRowIdx >= 0) {
                    int seq = 0;
                    for (int r = headerRowIdx + 1; r <= detailSheet.getLastRowNum(); r++) {
                        Row row = detailSheet.getRow(r);
                        if (row == null) continue;

                        String rawPeriod = getCellString(row.getCell(1), formatter);
                        String evidenceCode = getCellString(row.getCell(2), formatter);
                        String evidenceTitle = getCellString(row.getCell(3), formatter);
                        String standardGroup = getCellString(row.getCell(4), formatter);
                        String responsibleUnit = getCellString(row.getCell(5), formatter);
                        String rawStatus = getCellString(row.getCell(6), formatter);
                        String storageFormat = getCellString(row.getCell(7), formatter);
                        String storageLink = getCellString(row.getCell(8), formatter);
                        LocalDate digitizedDate = getCellLocalDate(row.getCell(9), formatter);
                        String notes = getCellString(row.getCell(10), formatter);

                        if (evidenceTitle.isEmpty() && evidenceCode.isEmpty()) continue;

                        PeriodInfo pInfo = normalizePeriod(rawPeriod, requestedPeriod.periodCode);
                        String status = normalizeDigitizationStatus(rawStatus);
                        // Also treat non-empty storage link with blank status as DIGITIZED
                        if (rawStatus.isEmpty() && !storageLink.isEmpty()) {
                            status = "DIGITIZED";
                        }

                        EvidenceDetailRow d = new EvidenceDetailRow();
                        d.periodCode = pInfo.periodCode;
                        d.reportPeriodLabel = pInfo.label;
                        d.rowOrder = ++seq;
                        d.evidenceCode = evidenceCode.isEmpty() ? null : evidenceCode;
                        d.evidenceTitle = evidenceTitle.isEmpty() ? evidenceCode : evidenceTitle;
                        d.standardGroup = standardGroup.isEmpty() ? null : standardGroup;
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
            }

            // Aggregate details into summaryMap by periodCode
            if (!parsedDetails.isEmpty()) {
                int order = 0;
                for (EvidenceDetailRow d : parsedDetails) {
                    EvidenceSummaryRow sum = summaryMap.get(d.periodCode);
                    if (sum == null) {
                        sum = new EvidenceSummaryRow();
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
                for (EvidenceSummaryRow sum : summaryMap.values()) {
                    sum.digitizationRate = calcRate(sum.digitizedRecords, sum.totalQaRecords);
                }
            } else {
                // 2. Fallback: Parse Sheet "Tong hop" if detail sheet had no rows
                Sheet summarySheet = null;
                for (int s = 0; s < wb.getNumberOfSheets(); s++) {
                    String sName = normalizeText(wb.getSheetName(s));
                    if (sName.contains("tong hop") || sName.contains("summary")) {
                        summarySheet = wb.getSheetAt(s);
                        break;
                    }
                }
                if (summarySheet != null) {
                    int headerRowIdx = findSummaryHeaderRow(summarySheet, formatter);
                    if (headerRowIdx < 0) headerRowIdx = 3;

                    int colPeriod = 0;
                    int colTotal = 1;
                    int colDigitized = 2;
                    int colInProgress = -1;
                    int colNotes = -1;

                    Row hdr = summarySheet.getRow(headerRowIdx);
                    if (hdr != null) {
                        for (int c = 0; c < Math.max(hdr.getLastCellNum(), 0); c++) {
                            String h = normalizeText(getCellString(hdr.getCell(c), formatter));
                            if (h.contains("nam / ky") || h.contains("nam/ky") || h.contains("ky bao cao")
                                    || h.contains("nam hoc") || h.equals("nam") || h.startsWith("nam (")) {
                                colPeriod = c;
                            } else if (h.contains("tong ho so") || h.contains("tong so ho so")) {
                                colTotal = c;
                            } else if ((h.contains("da so hoa") || h.contains("ho so so hoa"))
                                    && !h.contains("ty le") && !h.contains("%")) {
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
                        String firstColNorm = normalizeText(getCellString(row.getCell(0), formatter));
                        if (firstColNorm.startsWith("ghi chu") || firstColNorm.startsWith("luu y") || firstColNorm.startsWith("tong")) {
                            break;
                        }
                        String rawPeriod = getCellString(row.getCell(colPeriod), formatter);
                        Integer total = getCellInt(row.getCell(colTotal), formatter);
                        Integer digitized = getCellInt(row.getCell(colDigitized), formatter);
                        Integer inProg = colInProgress >= 0 ? getCellInt(row.getCell(colInProgress), formatter) : Integer.valueOf(0);
                        String note = colNotes >= 0 ? getCellString(row.getCell(colNotes), formatter) : "";

                        if (rawPeriod.isEmpty() || (total == null && digitized == null)) continue;
                        int t = total != null ? Math.max(0, total) : 0;
                        int dig = digitized != null ? Math.max(0, digitized) : 0;
                        if (t == 0 && dig == 0) continue;
                        if (dig > t) t = dig;
                        int ip = inProg != null ? Math.max(0, Math.min(inProg, t - dig)) : 0;
                        int notDig = Math.max(0, t - dig - ip);

                        PeriodInfo pInfo = normalizePeriod(rawPeriod, requestedPeriod.periodCode);
                        EvidenceSummaryRow sum = new EvidenceSummaryRow();
                        sum.periodCode = pInfo.periodCode;
                        sum.reportPeriodLabel = pInfo.label;
                        sum.rowOrder = ++order;
                        sum.totalQaRecords = t;
                        sum.digitizedRecords = dig;
                        sum.inProgressRecords = ip;
                        sum.notDigitizedRecords = notDig;
                        sum.digitizationRate = calcRate(dig, t);
                        sum.sourceMode = "EXCEL_UPLOAD";
                        sum.validationStatus = "OK";
                        sum.notes = note.isEmpty() ? null : note;
                        summaryMap.put(pInfo.periodCode, sum);
                    }
                }
            }

            if (summaryMap.isEmpty()) {
                res.put("status", "ERROR");
                res.put("message", "Không tìm thấy dữ liệu hợp lệ trong file Excel. Vui lòng nhập ít nhất 1 dòng ở Sheet 'Danh sach minh chung QA' hoặc 'Tong hop'.");
                return ResponseEntity.badRequest().body(res.toString());
            }

            Set<String> uploadedPeriods = new LinkedHashSet<>();
            for (EvidenceDetailRow d : parsedDetails) {
                uploadedPeriods.add(d.periodCode);
            }
            uploadedPeriods.addAll(summaryMap.keySet());
            String periodMismatchErr = KpiPeriodValidationHelper.validateSingleCycle(period, uploadedPeriods);
            if (periodMismatchErr != null) {
                res.put("status", "ERROR");
                res.put("message", periodMismatchErr);
                return ResponseEntity.badRequest().body(res.toString());
            }

            // Persist per periodCode (replace existing data for uploaded periods)
            for (EvidenceSummaryRow sum : summaryMap.values()) {
                jdbcTemplate.update("DELETE FROM dbo.kpi_k605_digitized_evidence_summary WHERE period_code = ?", sum.periodCode);
                jdbcTemplate.update("DELETE FROM dbo.kpi_k605_digitized_evidence_details WHERE period_code = ?", sum.periodCode);

                jdbcTemplate.update(
                    "INSERT INTO dbo.kpi_k605_digitized_evidence_summary " +
                    "(period_code, report_period_label, row_order, total_qa_records, digitized_records, in_progress_records, not_digitized_records, digitization_rate, source_mode, validation_status, notes, file_name, uploaded_by, batch_id) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    sum.periodCode, sum.reportPeriodLabel, sum.rowOrder,
                    sum.totalQaRecords, sum.digitizedRecords, sum.inProgressRecords, sum.notDigitizedRecords,
                    sum.digitizationRate, sum.sourceMode, sum.validationStatus,
                    sum.notes, fileName, userId, batchId
                );
            }

            if (!parsedDetails.isEmpty()) {
                String insertDetailSql =
                    "INSERT INTO dbo.kpi_k605_digitized_evidence_details " +
                    "(period_code, report_period_label, row_order, evidence_code, evidence_title, standard_group, responsible_unit, is_digitized, digitization_status, storage_format, storage_link, digitized_date, notes, batch_id) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
                jdbcTemplate.batchUpdate(insertDetailSql, new BatchPreparedStatementSetter() {
                    @Override
                    public void setValues(PreparedStatement ps, int i) throws SQLException {
                        EvidenceDetailRow d = parsedDetails.get(i);
                        ps.setString(1, d.periodCode);
                        ps.setString(2, d.reportPeriodLabel);
                        ps.setInt(3, d.rowOrder);
                        if (d.evidenceCode != null) ps.setNString(4, d.evidenceCode); else ps.setNull(4, Types.NVARCHAR);
                        ps.setNString(5, d.evidenceTitle);
                        if (d.standardGroup != null) ps.setNString(6, d.standardGroup); else ps.setNull(6, Types.NVARCHAR);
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
                        return parsedDetails.size();
                    }
                });
            }

            String targetPeriod = summaryMap.containsKey(requestedPeriod.periodCode)
                ? requestedPeriod.periodCode
                : summaryMap.keySet().iterator().next();

            JSONObject payload = buildDataPayload(targetPeriod);
            payload.put("status", "SUCCESS");
            payload.put("batch_id", batchId);
            payload.put("file_name", fileName);
            payload.put("message", String.format("Đã nhập thành công %d kỳ báo cáo (%d hồ sơ minh chứng QA).", summaryMap.size(), parsedDetails.size()));
            return ResponseEntity.ok(payload.toString());

        } catch (Exception e) {
            log.error("Error uploading K6.05 Excel", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi xử lý file Excel K6.05: " + e.getMessage());
            return ResponseEntity.internalServerError().body(res.toString());
        }
    }

    private int findDetailHeaderRow(Sheet sheet, DataFormatter formatter) {
        for (int r = 0; r <= Math.min(10, sheet.getLastRowNum()); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            for (int c = 0; c < Math.min(12, Math.max(row.getLastCellNum(), 0)); c++) {
                String val = normalizeText(getCellString(row.getCell(c), formatter));
                if (val.contains("ten minh chung") || val.contains("ma minh chung")
                        || val.contains("trang thai so hoa") || val.contains("dinh dang luu tru")) {
                    return r;
                }
            }
        }
        return -1;
    }

    private int findSummaryHeaderRow(Sheet sheet, DataFormatter formatter) {
        for (int r = 0; r <= Math.min(10, sheet.getLastRowNum()); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            boolean hasTotal = false;
            boolean hasDigitized = false;
            for (int c = 0; c < Math.min(12, Math.max(row.getLastCellNum(), 0)); c++) {
                String val = normalizeText(getCellString(row.getCell(c), formatter));
                if (val.contains("tong ho so") || val.contains("tong so ho so")) {
                    hasTotal = true;
                } else if ((val.contains("da so hoa") || val.contains("ho so so hoa"))
                        && !val.contains("ty le") && !val.contains("%")) {
                    hasDigitized = true;
                }
            }
            if (hasTotal && hasDigitized) {
                return r;
            }
        }
        return -1;
    }

    /**
     * POST /api/kpi/k605/save
     * Save direct manual summary counts for KPI K6.05.
     */
    @PostMapping("/save")
    public ResponseEntity<String> saveManual(@RequestBody Map<String, Object> body) {
        JSONObject res = new JSONObject();
        try {
            String rawPeriod = body.get("period") != null ? String.valueOf(body.get("period")) : null;
            PeriodInfo pInfo = normalizePeriod(rawPeriod, null);

            int total = parseIntObj(body.get("total_qa_records"), 0);
            int digitized = parseIntObj(body.get("digitized_records"), 0);
            int inProgress = parseIntObj(body.get("in_progress_records"), 0);
            Integer userId = body.get("user_id") != null ? parseIntObj(body.get("user_id"), null) : null;
            String notes = body.get("notes") != null ? String.valueOf(body.get("notes")).trim() : null;

            if (total < 0 || digitized < 0 || inProgress < 0) {
                res.put("status", "ERROR");
                res.put("message", "Số lượng hồ sơ không được âm.");
                return ResponseEntity.badRequest().body(res.toString());
            }
            if (digitized > total) {
                res.put("status", "ERROR");
                res.put("message", "Số hồ sơ đã số hóa không thể lớn hơn tổng hồ sơ QA.");
                return ResponseEntity.badRequest().body(res.toString());
            }

            int notDigitized = Math.max(0, total - digitized - inProgress);
            BigDecimal rate = calcRate(digitized, total);
            String batchId = "K605_MANUAL_" + System.currentTimeMillis();

            jdbcTemplate.update("DELETE FROM dbo.kpi_k605_digitized_evidence_summary WHERE period_code = ?", pInfo.periodCode);
            jdbcTemplate.update(
                "INSERT INTO dbo.kpi_k605_digitized_evidence_summary " +
                "(period_code, report_period_label, row_order, total_qa_records, digitized_records, in_progress_records, not_digitized_records, digitization_rate, source_mode, validation_status, notes, file_name, uploaded_by, batch_id) " +
                "VALUES (?, ?, 1, ?, ?, ?, ?, ?, N'MANUAL_DIRECT', N'OK', ?, NULL, ?, ?)",
                pInfo.periodCode, pInfo.label, total, digitized, inProgress, notDigitized, rate,
                (notes != null && !notes.isEmpty()) ? notes : null, userId, batchId
            );

            JSONObject payload = buildDataPayload(pInfo.periodCode);
            payload.put("status", "SUCCESS");
            payload.put("message", String.format("Đã lưu số liệu K6.05 kỳ %s: %d/%d hồ sơ (%.2f%%).", pInfo.label, digitized, total, rate.doubleValue()));
            return ResponseEntity.ok(payload.toString());
        } catch (Exception e) {
            log.error("Error saving manual K6.05 data", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi lưu số liệu K6.05: " + e.getMessage());
            return ResponseEntity.internalServerError().body(res.toString());
        }
    }

    /**
     * POST /api/kpi/k605/sync
     * Sync live digitized evidence counts from IMS QA (kiemdinh.TBL_Minhchung) via KpiK605CalculationService.
     */
    @PostMapping("/sync")
    public ResponseEntity<String> syncFromImsQa(@RequestBody(required = false) Map<String, Object> body) {
        JSONObject res = new JSONObject();
        try {
            if (kpiK605CalculationService == null) {
                res.put("status", "ERROR");
                res.put("message", "Dịch vụ đồng bộ IMS QA (KpiK605CalculationService) chưa khả dụng.");
                return ResponseEntity.internalServerError().body(res.toString());
            }

            String rawPeriod = (body != null && body.get("period") != null) ? String.valueOf(body.get("period")) : null;
            Integer userId = (body != null && body.get("user_id") != null) ? parseIntObj(body.get("user_id"), null) : null;
            PeriodInfo pInfo = normalizePeriod(rawPeriod, null);

            JSONObject syncResult = kpiK605CalculationService.calculateAndSaveK605(null);
            if (!"SUCCESS".equalsIgnoreCase(syncResult.optString("status"))) {
                res.put("status", "ERROR");
                res.put("message", syncResult.optString("message", "Không thể đồng bộ từ IMS QA."));
                return ResponseEntity.internalServerError().body(res.toString());
            }

            int total = syncResult.optInt("total_proofs", 0);
            int digitized = syncResult.optInt("digitized_proofs", 0);
            int notDigitized = Math.max(0, total - digitized);
            BigDecimal rate = calcRate(digitized, total);
            String notes = syncResult.optString("notes", String.format("Đồng bộ trực tiếp từ IMS QA: %d/%d hồ sơ (%.2f%%)", digitized, total, rate.doubleValue()));
            String batchId = "K605_SYNC_" + System.currentTimeMillis();

            jdbcTemplate.update("DELETE FROM dbo.kpi_k605_digitized_evidence_summary WHERE period_code = ?", pInfo.periodCode);
            jdbcTemplate.update(
                "INSERT INTO dbo.kpi_k605_digitized_evidence_summary " +
                "(period_code, report_period_label, row_order, total_qa_records, digitized_records, in_progress_records, not_digitized_records, digitization_rate, source_mode, validation_status, notes, file_name, uploaded_by, batch_id) " +
                "VALUES (?, ?, 1, ?, ?, 0, ?, ?, N'IMS_QA_SYNC', N'OK', ?, NULL, ?, ?)",
                pInfo.periodCode, pInfo.label, total, digitized, notDigitized, rate, notes, userId, batchId
            );

            JSONObject payload = buildDataPayload(pInfo.periodCode);
            payload.put("status", "SUCCESS");
            payload.put("message", String.format("Đã đồng bộ từ IMS QA: %d/%d hồ sơ QA đã số hóa (%.2f%%).", digitized, total, rate.doubleValue()));
            return ResponseEntity.ok(payload.toString());
        } catch (Exception e) {
            log.error("Error syncing K6.05 from IMS QA", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi đồng bộ IMS QA: " + e.getMessage());
            return ResponseEntity.internalServerError().body(res.toString());
        }
    }

    /**
     * GET /api/kpi/k605/data?period=ANNUAL_2026
     * Retrieve summary & detail rows for KPI K6.05.
     */
    @GetMapping("/data")
    public ResponseEntity<String> getData(@RequestParam(value = "period", required = false) String period) {
        JSONObject res = new JSONObject();
        try {
            PeriodInfo pInfo = normalizePeriod(period, null);
            JSONObject payload = buildDataPayload(pInfo.periodCode);
            payload.put("status", "SUCCESS");
            return ResponseEntity.ok(payload.toString());
        } catch (Exception e) {
            log.error("Error fetching K6.05 data", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi tải dữ liệu K6.05: " + e.getMessage());
            return ResponseEntity.internalServerError().body(res.toString());
        }
    }

    /**
     * DELETE /api/kpi/k605/data?period=ANNUAL_2026
     * Delete summary & detail records for the specified period.
     */
    @DeleteMapping("/data")
    public ResponseEntity<String> deleteData(@RequestParam("period") String period) {
        JSONObject res = new JSONObject();
        try {
            PeriodInfo pInfo = normalizePeriod(period, null);
            int sumDeleted = jdbcTemplate.update("DELETE FROM dbo.kpi_k605_digitized_evidence_summary WHERE period_code = ?", pInfo.periodCode);
            int detDeleted = jdbcTemplate.update("DELETE FROM dbo.kpi_k605_digitized_evidence_details WHERE period_code = ?", pInfo.periodCode);

            res.put("status", "SUCCESS");
            res.put("period", pInfo.periodCode);
            res.put("deleted_summary", sumDeleted);
            res.put("deleted_details", detDeleted);
            res.put("message", "Đã xóa dữ liệu K6.05 cho kỳ " + pInfo.label + ".");
            return ResponseEntity.ok(res.toString());
        } catch (Exception e) {
            log.error("Error deleting K6.05 data", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi xóa dữ liệu K6.05: " + e.getMessage());
            return ResponseEntity.internalServerError().body(res.toString());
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

    private JSONObject buildDataPayload(String activePeriodCode) {
        JSONObject payload = new JSONObject();

        List<Map<String, Object>> summaryRows = jdbcTemplate.queryForList(
            "SELECT id, period_code, report_period_label, row_order, total_qa_records, digitized_records, " +
            "in_progress_records, not_digitized_records, digitization_rate, source_mode, validation_status, " +
            "notes, file_name, uploaded_by, uploaded_at, updated_at, batch_id " +
            "FROM dbo.kpi_k605_digitized_evidence_summary ORDER BY report_period_label DESC, id DESC"
        );

        JSONArray rowsArr = new JSONArray();
        JSONObject activeRowObj = null;
        String resolvedPeriod = activePeriodCode;
        String resolvedLabel = activePeriodCode;

        for (Map<String, Object> r : summaryRows) {
            JSONObject obj = new JSONObject();
            String pCode = String.valueOf(r.get("period_code"));
            String pLabel = String.valueOf(r.get("report_period_label"));
            obj.put("id", r.get("id"));
            obj.put("period_code", pCode);
            obj.put("report_period_label", pLabel);
            obj.put("row_order", r.get("row_order"));
            obj.put("total_qa_records", r.get("total_qa_records"));
            obj.put("digitized_records", r.get("digitized_records"));
            obj.put("in_progress_records", r.get("in_progress_records"));
            obj.put("not_digitized_records", r.get("not_digitized_records"));
            obj.put("digitization_rate", r.get("digitization_rate"));
            obj.put("source_mode", r.get("source_mode"));
            obj.put("validation_status", r.get("validation_status"));
            obj.put("notes", r.get("notes") != null ? r.get("notes") : JSONObject.NULL);
            obj.put("file_name", r.get("file_name") != null ? r.get("file_name") : JSONObject.NULL);
            obj.put("uploaded_at", r.get("uploaded_at") != null ? String.valueOf(r.get("uploaded_at")) : JSONObject.NULL);
            obj.put("batch_id", r.get("batch_id"));
            rowsArr.put(obj);

            if (activeRowObj == null && pCode.equalsIgnoreCase(activePeriodCode)) {
                activeRowObj = obj;
                resolvedPeriod = pCode;
                resolvedLabel = pLabel;
            }
        }

        List<Map<String, Object>> detailRows = jdbcTemplate.queryForList(
            "SELECT id, period_code, report_period_label, row_order, evidence_code, evidence_title, " +
            "standard_group, responsible_unit, is_digitized, digitization_status, storage_format, " +
            "storage_link, digitized_date, notes, batch_id " +
            "FROM dbo.kpi_k605_digitized_evidence_details WHERE period_code = ? ORDER BY row_order ASC, id ASC",
            resolvedPeriod
        );

        JSONArray detailsArr = new JSONArray();
        for (Map<String, Object> d : detailRows) {
            JSONObject obj = new JSONObject();
            obj.put("id", d.get("id"));
            obj.put("period_code", d.get("period_code"));
            obj.put("report_period_label", d.get("report_period_label"));
            obj.put("row_order", d.get("row_order"));
            obj.put("evidence_code", d.get("evidence_code") != null ? d.get("evidence_code") : "");
            obj.put("evidence_title", d.get("evidence_title") != null ? d.get("evidence_title") : "");
            obj.put("standard_group", d.get("standard_group") != null ? d.get("standard_group") : "");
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

        payload.put("active_period", resolvedPeriod);
        payload.put("active_report_label", resolvedLabel);
        payload.put("active_value", activeRowObj != null ? activeRowObj.optDouble("digitization_rate", 0.0) : JSONObject.NULL);
        payload.put("active_row", activeRowObj != null ? activeRowObj : JSONObject.NULL);
        payload.put("rows", rowsArr);
        payload.put("details", detailsArr);
        return payload;
    }
}
