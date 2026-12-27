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
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * KpiG205Controller - Dedicated REST endpoints for manual/Excel input of KPI G2.05 (P. QLKHCN & HTQT)
 * - G2.05: "Số bài báo bình quân mỗi GV" = Tổng bài báo / tổng GV cơ hữu (làm tròn 1 chữ số thập phân)
 * - Manual/Excel entries lock the period (is_auto_locked = 1) so automated OpenAlex sync will not overwrite them.
 * Period cycle: Năm học (School Year, cycle_id = 7, e.g. SCHOOLYEAR_2025-2026).
 */
@RestController
@RequestMapping({"/api/kpi/g205", "/kpi/g205"})
public class KpiG205Controller {

    private static final Logger log = LoggerFactory.getLogger(KpiG205Controller.class);
    private static final String TEMPLATE_FILENAME = "mau_g205_bai_bao_binh_quan_gv.xlsx";
    private static final String[] TEMPLATE_SCHOOL_YEARS = {
        "2022-2023", "2023-2024", "2024-2025", "2025-2026", "2026-2027"
    };

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private kpiExtend kpiExtendService;

    @Autowired(required = false)
    private KpiBatchLedgerService batchLedgerService;

    @PostConstruct
    public void initTable() {
        // Table dbo.kpi_g205_avg_papers_summary is managed via migration V83.
    }

    private String normalizeSchoolYear(String raw) {
        if (raw == null) return null;
        Matcher m = Pattern.compile("(\\d{4})\\s*[-_–]\\s*(\\d{4})").matcher(raw.trim());
        return m.find() ? (m.group(1) + "-" + m.group(2)) : null;
    }

    private String normalizePeriod(String period, String fallbackPeriodCode) {
        if (period != null && !period.trim().isEmpty()) {
            String sy = normalizeSchoolYear(period);
            if (sy != null) {
                return "SCHOOLYEAR_" + sy;
            }
            return period.trim().toUpperCase();
        }
        if (fallbackPeriodCode != null && !fallbackPeriodCode.isEmpty()) {
            return fallbackPeriodCode;
        }
        return "SCHOOLYEAR_2025-2026";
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

    private double round1(double val) {
        return Math.round(val * 10.0) / 10.0;
    }

    // -------------------------------------------------------------------------
    // 1. GET /kpi/g205/template
    //    Serves the static Excel template first, falling back to dynamic generation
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
                    return buildXlsxDownloadResponse(data);
                }
            }
            byte[] dynamicData = buildDynamicTemplateWorkbook();
            return buildXlsxDownloadResponse(dynamicData);
        } catch (Exception e) {
            log.error("Error downloading G2.05 template", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    private ResponseEntity<byte[]> buildXlsxDownloadResponse(byte[] data) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
        headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + TEMPLATE_FILENAME + "\"");
        headers.setContentLength(data.length);
        return ResponseEntity.ok().headers(headers).body(data);
    }

    private void applyThinBorders(XSSFCellStyle style) {
        XSSFColor borderColor = new XSSFColor(new byte[]{(byte) 0xFF, (byte) 203, (byte) 213, (byte) 225}, null);
        style.setBorderTop(BorderStyle.THIN);
        style.setBorderBottom(BorderStyle.THIN);
        style.setBorderLeft(BorderStyle.THIN);
        style.setBorderRight(BorderStyle.THIN);
        style.setTopBorderColor(borderColor);
        style.setBottomBorderColor(borderColor);
        style.setLeftBorderColor(borderColor);
        style.setRightBorderColor(borderColor);
    }

    private byte[] buildDynamicTemplateWorkbook() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            XSSFSheet sheet = wb.createSheet("G2.05 - Tong so bai bao");
            sheet.createFreezePane(0, 4);

            int[] widths = {18 * 256, 28 * 256, 28 * 256};
            for (int i = 0; i < widths.length; i++) {
                sheet.setColumnWidth(i, widths[i]);
            }

            // Styles (PTIT institutional theme matching standard templates)
            XSSFColor navyColor = new XSSFColor(new byte[]{(byte) 0xFF, (byte) 30, (byte) 58, (byte) 138}, null);
            XSSFColor tealColor = new XSSFColor(new byte[]{(byte) 0xFF, (byte) 15, (byte) 118, (byte) 110}, null);
            XSSFColor titleBgColor = new XSSFColor(new byte[]{(byte) 0xFF, (byte) 239, (byte) 246, (byte) 255}, null);
            XSSFColor sectionBgColor = new XSSFColor(new byte[]{(byte) 0xFF, (byte) 219, (byte) 234, (byte) 254}, null);
            XSSFColor darkTextColor = new XSSFColor(new byte[]{(byte) 0xFF, (byte) 15, (byte) 23, (byte) 42}, null);

            XSSFCellStyle orgStyle = wb.createCellStyle();
            XSSFFont orgFont = wb.createFont();
            orgFont.setFontName("Calibri");
            orgFont.setBold(true);
            orgFont.setFontHeightInPoints((short) 11);
            orgFont.setColor(navyColor);
            orgStyle.setFont(orgFont);
            orgStyle.setAlignment(HorizontalAlignment.LEFT);
            orgStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            orgStyle.setIndention((short) 1);

            XSSFCellStyle titleStyle = wb.createCellStyle();
            XSSFFont titleFont = wb.createFont();
            titleFont.setFontName("Calibri");
            titleFont.setBold(true);
            titleFont.setFontHeightInPoints((short) 13);
            titleFont.setColor(navyColor);
            titleStyle.setFont(titleFont);
            titleStyle.setFillForegroundColor(titleBgColor);
            titleStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            titleStyle.setAlignment(HorizontalAlignment.LEFT);
            titleStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            titleStyle.setIndention((short) 1);
            titleStyle.setWrapText(true);
            titleStyle.setBorderBottom(BorderStyle.MEDIUM);
            titleStyle.setBottomBorderColor(navyColor);

            XSSFCellStyle headerStyle = wb.createCellStyle();
            XSSFFont headerFont = wb.createFont();
            headerFont.setFontName("Calibri");
            headerFont.setBold(true);
            headerFont.setFontHeightInPoints((short) 10);
            headerFont.setColor(IndexedColors.WHITE.getIndex());
            headerStyle.setFont(headerFont);
            headerStyle.setFillForegroundColor(tealColor);
            headerStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            headerStyle.setAlignment(HorizontalAlignment.CENTER);
            headerStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            headerStyle.setWrapText(true);
            applyThinBorders(headerStyle);

            XSSFFont baseFont = wb.createFont();
            baseFont.setFontName("Calibri");
            baseFont.setFontHeightInPoints((short) 10);
            baseFont.setColor(darkTextColor);

            XSSFCellStyle yearStyle = wb.createCellStyle();
            XSSFFont yearFont = wb.createFont();
            yearFont.setFontName("Calibri");
            yearFont.setBold(true);
            yearFont.setFontHeightInPoints((short) 10);
            yearFont.setColor(darkTextColor);
            yearStyle.setFont(yearFont);
            yearStyle.setAlignment(HorizontalAlignment.CENTER);
            yearStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            yearStyle.setDataFormat(wb.createDataFormat().getFormat("@"));
            applyThinBorders(yearStyle);

            XSSFCellStyle inputNumStyle = wb.createCellStyle();
            inputNumStyle.setFont(baseFont);
            inputNumStyle.setAlignment(HorizontalAlignment.RIGHT);
            inputNumStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            inputNumStyle.setDataFormat(wb.createDataFormat().getFormat("#,##0"));
            applyThinBorders(inputNumStyle);

            // Row 1: Institution name
            Row r0 = sheet.createRow(0);
            r0.setHeightInPoints(22);
            Cell c0 = r0.createCell(0);
            c0.setCellValue("HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG");
            c0.setCellStyle(orgStyle);
            sheet.addMergedRegion(new CellRangeAddress(0, 0, 0, 2));

            // Row 2: KPI Form Title
            Row r1 = sheet.createRow(1);
            r1.setHeightInPoints(28);
            Cell c1 = r1.createCell(0);
            c1.setCellValue("Biểu mẫu nhập liệu KPI G2.05 — SỐ BÀI BÁO BÌNH QUÂN MỖI GIẢNG VIÊN");
            c1.setCellStyle(titleStyle);
            c1 = r1.createCell(1);
            c1.setCellStyle(titleStyle);
            c1 = r1.createCell(2);
            c1.setCellStyle(titleStyle);
            sheet.addMergedRegion(new CellRangeAddress(1, 1, 0, 2));

            sheet.createRow(2).setHeightInPoints(8);

            // Row 4: Headers
            Row hdr = sheet.createRow(3);
            hdr.setHeightInPoints(30);
            String[] headers = {
                "Năm học",
                "Tổng số bài báo",
                "Tổng GV cơ hữu"
            };
            for (int i = 0; i < headers.length; i++) {
                Cell hc = hdr.createCell(i);
                hc.setCellValue(headers[i]);
                hc.setCellStyle(headerStyle);
            }

            // Row 5: Single default school year row
            String[] singleYear = { "2026-2027" };
            for (int i = 0; i < singleYear.length; i++) {
                int rIdx = 4 + i;
                Row r = sheet.createRow(rIdx);
                r.setHeightInPoints(22);

                Cell syCell = r.createCell(0);
                syCell.setCellValue(singleYear[i]);
                syCell.setCellStyle(yearStyle);

                Cell papersCell = r.createCell(1);
                papersCell.setCellStyle(inputNumStyle);

                Cell totalCell = r.createCell(2);
                totalCell.setCellStyle(inputNumStyle);
            }

            DataValidationHelper dvHelper = sheet.getDataValidationHelper();
            DataValidationConstraint syConstraint = dvHelper.createCustomConstraint(
                "IFERROR(AND(LEN(A5)=9,MID(A5,5,1)=\"-\",VALUE(LEFT(A5,4))>=2000,VALUE(LEFT(A5,4))<=2099,VALUE(RIGHT(A5,4))=VALUE(LEFT(A5,4))+1),FALSE)"
            );
            CellRangeAddressList syRange = new CellRangeAddressList(4, 4, 0, 0);
            DataValidation syValidation = dvHelper.createValidation(syConstraint, syRange);
            syValidation.setEmptyCellAllowed(false);
            syValidation.setErrorStyle(DataValidation.ErrorStyle.STOP);
            syValidation.setShowErrorBox(true);
            syValidation.createErrorBox("Định dạng Năm học không hợp lệ", "Vui lòng nhập Năm học theo đúng định dạng yyyy-yyyy (ví dụ: 2025-2026).");
            syValidation.setShowPromptBox(true);
            syValidation.createPromptBox("Định dạng Năm học", "Nhập đúng định dạng yyyy-yyyy (ví dụ: 2025-2026).");
            sheet.addValidationData(syValidation);

            // Sheet 2: Huongdan
            XSSFSheet info = wb.createSheet("Huongdan");
            info.setColumnWidth(0, 32 * 256);
            info.setColumnWidth(1, 88 * 256);

            Row g0 = info.createRow(0);
            g0.setHeightInPoints(22);
            Cell gc0 = g0.createCell(0);
            gc0.setCellValue("HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG");
            gc0.setCellStyle(orgStyle);
            info.addMergedRegion(new CellRangeAddress(0, 0, 0, 1));

            XSSFCellStyle guideBannerStyle = wb.createCellStyle();
            XSSFFont guideBannerFont = wb.createFont();
            guideBannerFont.setFontName("Calibri");
            guideBannerFont.setBold(true);
            guideBannerFont.setFontHeightInPoints((short) 12);
            guideBannerFont.setColor(IndexedColors.WHITE.getIndex());
            guideBannerStyle.setFont(guideBannerFont);
            guideBannerStyle.setFillForegroundColor(navyColor);
            guideBannerStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            guideBannerStyle.setAlignment(HorizontalAlignment.LEFT);
            guideBannerStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            guideBannerStyle.setIndention((short) 1);

            Row g1 = info.createRow(1);
            g1.setHeightInPoints(28);
            Cell gc1 = g1.createCell(0);
            gc1.setCellValue("HƯỚNG DẪN SỬ DỤNG BIỂU MẪU KPI G2.05 — SỐ BÀI BÁO BÌNH QUÂN MỖI GIẢNG VIÊN");
            gc1.setCellStyle(guideBannerStyle);
            info.addMergedRegion(new CellRangeAddress(1, 1, 0, 1));

            info.createRow(2).setHeightInPoints(8);

            XSSFCellStyle secStyle = wb.createCellStyle();
            XSSFFont secFont = wb.createFont();
            secFont.setFontName("Calibri");
            secFont.setBold(true);
            secFont.setFontHeightInPoints((short) 10);
            secFont.setColor(navyColor);
            secStyle.setFont(secFont);
            secStyle.setFillForegroundColor(sectionBgColor);
            secStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            secStyle.setAlignment(HorizontalAlignment.LEFT);
            secStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            secStyle.setIndention((short) 1);
            applyThinBorders(secStyle);

            Row g3 = info.createRow(3);
            g3.setHeightInPoints(24);
            Cell gs = g3.createCell(0);
            gs.setCellValue("1. HƯỚNG DẪN NHẬP LIỆU & QUY ĐỊNH CHUNG");
            gs.setCellStyle(secStyle);
            g3.createCell(1).setCellStyle(secStyle);
            info.addMergedRegion(new CellRangeAddress(3, 3, 0, 1));

            XSSFCellStyle kvLabelStyle = wb.createCellStyle();
            XSSFFont kvLabelFont = wb.createFont();
            kvLabelFont.setFontName("Calibri");
            kvLabelFont.setBold(true);
            kvLabelFont.setFontHeightInPoints((short) 10);
            kvLabelFont.setColor(darkTextColor);
            kvLabelStyle.setFont(kvLabelFont);
            kvLabelStyle.setAlignment(HorizontalAlignment.LEFT);
            kvLabelStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            kvLabelStyle.setWrapText(true);
            kvLabelStyle.setIndention((short) 1);
            applyThinBorders(kvLabelStyle);

            XSSFCellStyle kvValStyle = wb.createCellStyle();
            kvValStyle.setFont(baseFont);
            kvValStyle.setAlignment(HorizontalAlignment.LEFT);
            kvValStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            kvValStyle.setWrapText(true);
            applyThinBorders(kvValStyle);

            String[][] kvRows = {
                {"1. Tên chỉ số", "G2.05 — Số bài báo bình quân mỗi GV (Bài / bài/GV)."},
                {"2. Công thức tính", "Tổng số bài báo ÷ Tổng GV cơ hữu (làm tròn 1 chữ số thập phân)."},
                {"Mục 3", "Hướng dẫn nhập liệu tại sheet \"G2.05 - Tong so bai bao\":"},
                {"Cột A (Năm học)", "Giữ đúng định dạng YYYY-YYYY (ví dụ: 2025-2026)."},
                {"Cột B (Tổng số bài báo)", "Bắt buộc nhập số nguyên không âm (≥ 0) cho năm học cần kê khai."},
                {"Cột C (Tổng GV cơ hữu)", "Bắt buộc nhập số nguyên dương (> 0) cho năm học cần kê khai."},
                {"Mục 4", "Những năm học chưa có dữ liệu có thể để trống cả Cột B và Cột C — hệ thống sẽ tự động bỏ qua dòng trống."}
            };
            for (int i = 0; i < kvRows.length; i++) {
                Row gr = info.createRow(4 + i);
                gr.setHeightInPoints(22);
                Cell gl = gr.createCell(0);
                gl.setCellValue(kvRows[i][0]);
                gl.setCellStyle(kvLabelStyle);
                Cell gv = gr.createCell(1);
                gv.setCellValue(kvRows[i][1]);
                gv.setCellStyle(kvValStyle);
            }

            wb.write(out);
            return out.toByteArray();
        }
    }

    // -------------------------------------------------------------------------
    // 2. POST /kpi/g205/upload
    // -------------------------------------------------------------------------
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<String> uploadExcel(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "uploaded_by", required = false) Integer uploadedBy,
            @RequestParam(value = "uploaded_by_name", required = false) String uploadedByName,
            @RequestParam(value = "upload_mode", required = false) String uploadModeParam,
            @RequestParam(value = "target_batch_id", required = false) String targetBatchId,
            @RequestParam(value = "batch_label", required = false) String batchLabel,
            @RequestParam(value = "source_org_id", required = false) String sourceOrgId,
            @RequestParam(value = "source_org_name", required = false) String sourceOrgName,
            @RequestParam(value = "shared_denominator", required = false, defaultValue = "false") boolean sharedDenominator,
            @RequestParam(value = "dry_run", required = false, defaultValue = "false") boolean dryRun,
            @RequestParam(value = "confirm_warnings", required = false, defaultValue = "false") boolean confirmWarnings) {
        JSONObject result = new JSONObject();
        try {
            if (file == null || file.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", "Vui lòng chọn tệp Excel (.xlsx) hợp lệ.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            String originalFilename = file.getOriginalFilename() != null ? file.getOriginalFilename() : TEMPLATE_FILENAME;
            String batchId = UUID.randomUUID().toString();
            byte[] fileBytes = file.getBytes();

            Map<String, SummaryRecord> parsedMap = new LinkedHashMap<>();
            List<String> validationErrors = new ArrayList<>();

            try (InputStream is = new ByteArrayInputStream(fileBytes); Workbook workbook = WorkbookFactory.create(is)) {
                FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();
                Sheet dataSheet = findDataSheet(workbook);
                if (dataSheet == null) {
                    result.put("status", "ERROR");
                    result.put("message", "Không tìm thấy sheet dữ liệu hợp lệ cho KPI G2.05.");
                    return ResponseEntity.badRequest().body(result.toString());
                }
                parseSheet(dataSheet, evaluator, parsedMap, validationErrors);
            }

            if (!validationErrors.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", String.join(" ", validationErrors));
                result.put("errors", new JSONArray(validationErrors));
                return ResponseEntity.badRequest().body(result.toString());
            }

            if (parsedMap.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", "Không tìm thấy dòng số liệu hợp lệ nào trong tệp Excel KPI G2.05.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            String periodMismatchErr = KpiPeriodValidationHelper.validateSingleCycle(period, parsedMap.keySet());
            if (periodMismatchErr != null) {
                result.put("status", "ERROR");
                result.put("message", periodMismatchErr);
                return ResponseEntity.badRequest().body(result.toString());
            }

            if (batchLedgerService != null && parsedMap.size() == 1) {
                SummaryRecord rec = parsedMap.values().iterator().next();
                KpiBatchLedgerService.IncomingBatch incoming = new KpiBatchLedgerService.IncomingBatch();
                incoming.kpiCode = "G2.05";
                incoming.periodCode = rec.periodCode;
                incoming.reportPeriodLabel = rec.schoolYear;
                incoming.inputProfile = KpiSourcePrecedenceService.PROFILE_DEPT_LONG;
                incoming.shortShape = KpiShortFormController.ShortShape.AVG_RATIO;
                incoming.numerator = (double) rec.totalPapers;
                incoming.denominator = (double) rec.totalFulltimeLecturers;
                incoming.sharedDenominator = sharedDenominator;
                incoming.computedValue = rec.avgPapersPerLecturer;
                incoming.rowCount = 1;
                incoming.sourceMode = "EXCEL_UPLOAD";
                incoming.batchLabel = batchLabel;
                incoming.sourceOrgId = sourceOrgId;
                incoming.sourceOrgName = sourceOrgName;
                incoming.fileName = originalFilename;
                incoming.fileSha256 = KpiBatchLedgerService.computeSha256(fileBytes);
                incoming.notes = rec.notes;
                incoming.uploadedBy = uploadedBy;
                incoming.uploadedByName = uploadedByName;
                return batchLedgerService.executeSummaryMultiBatchUpload(
                    incoming, KpiBatchLedgerService.UploadMode.parse(uploadModeParam), targetBatchId,
                    dryRun, confirmWarnings, "bài/GV",
                    () -> ensureLegacySeededG205(rec.periodCode),
                    committed -> recomputeG205FromActiveBatches(rec.periodCode, committed.activeBatches, committed.aggregate, uploadedBy),
                    () -> buildDataResponse(rec.periodCode)
                );
            }

            String lastPeriodCode = null;
            for (SummaryRecord rec : parsedMap.values()) {
                rec.fileName = originalFilename;
                rec.batchId = batchId;
                upsertRecord(rec, "EXCEL_UPLOAD", uploadedBy);
                syncRecordToKpiDataPoints(rec, "EXCEL_UPLOAD", originalFilename);
                lastPeriodCode = rec.periodCode;
            }

            invalidateKpiCache();

            String targetPeriod = normalizePeriod(period, lastPeriodCode);
            JSONObject responsePayload = buildDataResponse(targetPeriod);
            responsePayload.put("status", "SUCCESS");
            responsePayload.put("message", "Tải lên và đồng bộ dữ liệu KPI G2.05 thành công (" + parsedMap.size() + " năm học).");
            responsePayload.put("uploaded_count", parsedMap.size());
            responsePayload.put("batch_id", batchId);
            responsePayload.put("file_name", originalFilename);

            return ResponseEntity.ok(responsePayload.toString());
        } catch (Exception e) {
            log.error("Error processing G2.05 Excel upload", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi đọc tệp Excel: " + e.getMessage());
            return ResponseEntity.badRequest().body(result.toString());
        }
    }

    private Sheet findDataSheet(Workbook wb) {
        for (int i = 0; i < wb.getNumberOfSheets(); i++) {
            String norm = normalizeText(wb.getSheetName(i));
            if (norm.contains("huong dan") || norm.contains("huongdan")) continue;
            if (norm.contains("g2.05") || norm.contains("g205") || norm.contains("bai bao")
                    || norm.contains("binh quan") || norm.contains("tong hop")) {
                return wb.getSheetAt(i);
            }
        }
        for (int i = 0; i < wb.getNumberOfSheets(); i++) {
            String norm = normalizeText(wb.getSheetName(i));
            if (!norm.contains("huong dan") && !norm.contains("huongdan")) {
                return wb.getSheetAt(i);
            }
        }
        return null;
    }

    private void parseSheet(Sheet sheet, FormulaEvaluator evaluator,
                            Map<String, SummaryRecord> parsedMap, List<String> errors) {
        int headerRowIdx = -1;
        int colStt = -1, colYear = 0, colPapers = 1, colTotal = 2, colNotes = -1;

        for (int r = 0; r <= Math.min(12, sheet.getLastRowNum()); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            int foundYearCol = -1;
            int foundMetricCol = -1;
            for (int c = 0; c < row.getLastCellNum(); c++) {
                String text = normalizeText(getCellString(row.getCell(c), evaluator));
                if (text.isEmpty() || text.length() > 80) continue;
                if (text.contains("nam hoc")) {
                    foundYearCol = c;
                } else if (text.contains("bai bao") || text.contains("co huu") || text.contains("gv")) {
                    foundMetricCol = c;
                }
            }
            if (foundYearCol >= 0 && foundMetricCol >= 0) {
                headerRowIdx = r;
                colTotal = -1;
                for (int c = 0; c < row.getLastCellNum(); c++) {
                    String h = normalizeText(getCellString(row.getCell(c), evaluator));
                    if (h.equals("stt")) colStt = c;
                    else if (h.contains("nam hoc")) colYear = c;
                    else if (h.contains("bai bao") && !h.contains("binh quan") && !h.contains("/gv")) colPapers = c;
                    else if ((h.contains("co huu") || h.contains("giang vien") || h.contains("gv")) && !h.contains("binh quan") && !h.contains("/gv")) colTotal = c;
                    else if (h.contains("ghi chu")) colNotes = c;
                }
                break;
            }
        }

        if (headerRowIdx < 0) headerRowIdx = 3;

        int order = 0;
        for (int r = headerRowIdx + 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;

            String yearRaw = getCellString(row.getCell(colYear), evaluator);
            String sy = normalizeSchoolYear(yearRaw);
            if (sy == null) continue;

            Integer totalPapers = parseNonNegativeInt(row.getCell(colPapers), evaluator);
            Integer excelTotalLecturers = colTotal >= 0 ? parseNonNegativeInt(row.getCell(colTotal), evaluator) : null;
            String note = colNotes >= 0 ? getCellString(row.getCell(colNotes), evaluator) : "";

            if (totalPapers == null && excelTotalLecturers == null) {
                continue;
            }

            String periodCode = "SCHOOLYEAR_" + sy;
            Integer resolvedTotal = excelTotalLecturers;

            String label = "Năm học " + sy;
            if (resolvedTotal == null || resolvedTotal <= 0) {
                errors.add(label + ": Vui lòng nhập Tổng GV cơ hữu hợp lệ (> 0) vào cột Tổng GV cơ hữu.");
                continue;
            }
            if (totalPapers == null || totalPapers < 0) {
                errors.add(label + ": Tổng số bài báo không hợp lệ (phải ≥ 0).");
                continue;
            }

            order++;
            Integer stt = colStt >= 0 ? parseNonNegativeInt(row.getCell(colStt), evaluator) : null;

            SummaryRecord rec = new SummaryRecord();
            rec.rowOrder = (stt != null && stt > 0) ? stt : order;
            rec.periodCode = periodCode;
            rec.schoolYear = sy;
            rec.totalPapers = totalPapers;
            rec.totalFulltimeLecturers = resolvedTotal;
            rec.avgPapersPerLecturer = round1((double) totalPapers / resolvedTotal);
            rec.notes = note;
            parsedMap.put(periodCode, rec);
        }
    }

    // -------------------------------------------------------------------------
    // 3. POST /kpi/g205/save (Quick Manual Entry)
    // -------------------------------------------------------------------------
    @PostMapping("/save")
    public ResponseEntity<String> saveManual(@RequestBody String body) {
        JSONObject res = new JSONObject();
        try {
            JSONObject payload = new JSONObject(body);
            String periodCode = normalizePeriod(payload.optString("period", ""), null);
            String sy = normalizeSchoolYear(periodCode);
            String schoolYear = sy != null ? sy : "2025-2026";

            Integer totalLecturers = payload.has("total_fulltime_lecturers") && !payload.isNull("total_fulltime_lecturers") && !payload.optString("total_fulltime_lecturers").isBlank()
                    ? payload.optInt("total_fulltime_lecturers", -1) : null;
            Integer totalPapers = payload.has("total_papers") && !payload.isNull("total_papers") && !payload.optString("total_papers").isBlank()
                    ? payload.optInt("total_papers", -1) : null;

            if (totalLecturers == null || totalLecturers <= 0 || totalPapers == null || totalPapers < 0) {
                res.put("status", "ERROR");
                res.put("message", "Số liệu G2.05 không hợp lệ: Tổng GV cơ hữu > 0 và Tổng số bài báo ≥ 0.");
                return ResponseEntity.badRequest().body(res.toString());
            }

            Integer uploadedBy = payload.has("uploaded_by") && !payload.isNull("uploaded_by") ? payload.optInt("uploaded_by") : null;
            String batchId = UUID.randomUUID().toString();

            SummaryRecord rec = new SummaryRecord();
            rec.periodCode = periodCode;
            rec.schoolYear = schoolYear;
            rec.rowOrder = 1;
            rec.totalPapers = totalPapers;
            rec.totalFulltimeLecturers = totalLecturers;
            rec.avgPapersPerLecturer = round1((double) totalPapers / totalLecturers);
            rec.notes = payload.optString("notes", "");
            rec.fileName = "Nhập trực tiếp trên hệ thống";
            rec.batchId = batchId;

            upsertRecord(rec, "MANUAL_SUMMARY", uploadedBy);
            syncRecordToKpiDataPoints(rec, "MANUAL_SUMMARY", null);
            invalidateKpiCache();

            JSONObject responsePayload = buildDataResponse(periodCode);
            responsePayload.put("status", "SUCCESS");
            responsePayload.put("message", "Đã lưu và đồng bộ số liệu KPI G2.05 thành công.");
            return ResponseEntity.ok(responsePayload.toString());
        } catch (Exception e) {
            log.error("Error saving manual G2.05 data", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi lưu số liệu G2.05: " + e.getMessage());
            return ResponseEntity.badRequest().body(res.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 4. GET /kpi/g205/data
    // -------------------------------------------------------------------------
    @GetMapping("/data")
    public ResponseEntity<String> getData(@RequestParam(value = "period", required = false) String period) {
        try {
            String normalizedPeriod = normalizePeriod(period, null);
            JSONObject response = buildDataResponse(normalizedPeriod);
            response.put("status", "SUCCESS");
            return ResponseEntity.ok(response.toString());
        } catch (Exception e) {
            log.error("Error fetching G2.05 data", e);
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", "Lỗi tải dữ liệu G2.05: " + e.getMessage());
            return ResponseEntity.internalServerError().body(err.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 5. DELETE /kpi/g205/data
    // -------------------------------------------------------------------------
    @DeleteMapping("/data")
    public ResponseEntity<String> deleteData(
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {
        JSONObject res = new JSONObject();
        try {
            String normalizedPeriod = normalizePeriod(period, null);
            if (batchLedgerService != null) {
                return batchLedgerService.executeDeleteAllBatches(
                    "G2.05", normalizedPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                    KpiShortFormController.ShortShape.AVG_RATIO, actorId, actorName,
                    () -> ensureLegacySeededG205(normalizedPeriod),
                    () -> { jdbcTemplate.update("DELETE FROM dbo.kpi_g205_avg_papers_summary WHERE period_code = ?", normalizedPeriod); invalidateKpiCache(); },
                    () -> buildDataResponse(normalizedPeriod)
                );
            }
            int deleted = jdbcTemplate.update("DELETE FROM dbo.kpi_g205_avg_papers_summary WHERE period_code = ?", normalizedPeriod);
            res.put("status", "SUCCESS");
            res.put("deleted", deleted);
            res.put("period_code", normalizedPeriod);
            return ResponseEntity.ok(res.toString());
        } catch (Exception e) {
            log.error("Error deleting G2.05 data", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi xóa dữ liệu G2.05: " + e.getMessage());
            return ResponseEntity.internalServerError().body(res.toString());
        }
    }

    @DeleteMapping(value = "/batches/{batchId}", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteSingleBatchG205(@PathVariable("batchId") String batchId, @RequestParam("period") String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId, @RequestParam(value = "actor_name", required = false) String actorName) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        String p = normalizePeriod(period, null);
        return batchLedgerService.executeDeleteSingleBatch("G2.05", p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, KpiShortFormController.ShortShape.AVG_RATIO,
            batchId, actorId, actorName, () -> ensureLegacySeededG205(p),
            outcome -> recomputeG205FromActiveBatches(p, outcome.activeBatches, outcome.aggregate, actorId), () -> buildDataResponse(p));
    }

    @PatchMapping(value = "/batches/{batchId}", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> renameBatchG205(@PathVariable("batchId") String batchId, @RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        String p = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        return batchLedgerService.executeRenameBatch("G2.05", p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, batchId, body, () -> buildDataResponse(p));
    }

    @PostMapping(value = "/batches/restore", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> restoreBatchG205(@RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        String p = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : null, null);
        Integer actorId = body != null && body.get("actor_id") instanceof Number ? ((Number) body.get("actor_id")).intValue() : null;
        return batchLedgerService.executeRestoreBatch("G2.05", p, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, KpiShortFormController.ShortShape.AVG_RATIO,
            body, outcome -> recomputeG205FromActiveBatches(p, outcome.activeBatches, outcome.aggregate, actorId), () -> buildDataResponse(p));
    }

    private void ensureLegacySeededG205(String periodCode) {
        if (batchLedgerService == null) return;
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT TOP 1 period_code, school_year, total_papers, total_fulltime_lecturers, avg_papers_per_lecturer, source_mode, file_name, notes, uploaded_by, batch_id " +
                "FROM dbo.kpi_g205_avg_papers_summary WHERE period_code = ? ORDER BY id DESC", periodCode);
            if (rows.isEmpty()) return;
            Map<String, Object> r = rows.get(0);
            int papers = r.get("total_papers") instanceof Number ? ((Number) r.get("total_papers")).intValue() : 0;
            int tot = r.get("total_fulltime_lecturers") instanceof Number ? ((Number) r.get("total_fulltime_lecturers")).intValue() : 0;
            double avg = r.get("avg_papers_per_lecturer") instanceof Number ? ((Number) r.get("avg_papers_per_lecturer")).doubleValue() : 0.0;
            batchLedgerService.ensureLegacyRosterSeeded("G2.05", periodCode, Objects.toString(r.get("school_year"), periodCode),
                KpiSourcePrecedenceService.PROFILE_DEPT_LONG, Objects.toString(r.get("batch_id"), "LEGACY_G205_" + periodCode),
                KpiShortFormController.ShortShape.AVG_RATIO, (double) papers, (double) tot, avg, 1,
                Objects.toString(r.get("source_mode"), "EXCEL_UPLOAD"), Objects.toString(r.get("file_name"), null),
                Objects.toString(r.get("notes"), null), r.get("uploaded_by") instanceof Number ? ((Number) r.get("uploaded_by")).intValue() : null);
        } catch (Exception e) { log.debug("ensureLegacySeededG205 notice: {}", e.getMessage()); }
    }

    private void recomputeG205FromActiveBatches(String periodCode, List<KpiBatchLedgerService.BatchRecord> activeBatches,
            KpiBatchLedgerService.AggregateSnapshot agg, Integer actorId) {
        if (activeBatches == null || activeBatches.isEmpty() || agg == null || agg.computedValue == null) {
            jdbcTemplate.update("DELETE FROM dbo.kpi_g205_avg_papers_summary WHERE period_code = ?", periodCode);
            invalidateKpiCache();
            return;
        }
        KpiBatchLedgerService.BatchRecord latest = activeBatches.get(activeBatches.size() - 1);
        String sy = normalizeSchoolYear(periodCode);
        SummaryRecord rec = new SummaryRecord();
        rec.periodCode = periodCode;
        rec.schoolYear = sy != null ? sy : "2025-2026";
        rec.rowOrder = 1;
        rec.totalPapers = agg.numerator != null ? (int) Math.round(agg.numerator) : 0;
        rec.totalFulltimeLecturers = agg.denominator != null ? (int) Math.round(agg.denominator) : 0;
        rec.avgPapersPerLecturer = rec.totalFulltimeLecturers > 0 ? round1((double) rec.totalPapers / rec.totalFulltimeLecturers) : 0.0;
        rec.fileName = activeBatches.size() == 1 ? (latest.fileName != null ? latest.fileName : "Excel") : (activeBatches.size() + " đợt dữ liệu");
        rec.batchId = latest.batchId;
        rec.notes = activeBatches.size() > 1
            ? String.format("Tổng hợp từ %d đợt: %d bài báo / %d GV cơ hữu = %.1f bài/GV.", activeBatches.size(), rec.totalPapers, rec.totalFulltimeLecturers, rec.avgPapersPerLecturer)
            : (latest.notes != null ? latest.notes : "");
        upsertRecord(rec, latest.sourceMode != null ? latest.sourceMode : "EXCEL_UPLOAD", actorId);
        syncRecordToKpiDataPoints(rec, "EXCEL_UPLOAD", rec.fileName);
        invalidateKpiCache();
    }

    private void upsertRecord(SummaryRecord rec, String sourceMode, Integer uploadedBy) {
        List<Map<String, Object>> existing = jdbcTemplate.queryForList(
            "SELECT TOP 1 id FROM dbo.kpi_g205_avg_papers_summary WHERE period_code = ?",
            rec.periodCode
        );

        if (!existing.isEmpty()) {
            long id = ((Number) existing.get(0).get("id")).longValue();
            jdbcTemplate.update(
                "UPDATE dbo.kpi_g205_avg_papers_summary SET " +
                "school_year = ?, row_order = ?, total_papers = ?, total_fulltime_lecturers = ?, avg_papers_per_lecturer = ?, " +
                "source_mode = ?, validation_status = N'OK', notes = ?, file_name = ?, " +
                "uploaded_by = ?, updated_at = SYSDATETIME(), batch_id = ? " +
                "WHERE id = ?",
                ps -> {
                    ps.setString(1, rec.schoolYear);
                    ps.setInt(2, rec.rowOrder);
                    setNullableInt(ps, 3, rec.totalPapers);
                    setNullableInt(ps, 4, rec.totalFulltimeLecturers);
                    setNullableDecimal(ps, 5, rec.avgPapersPerLecturer);
                    ps.setString(6, sourceMode);
                    ps.setString(7, rec.notes != null ? rec.notes : "");
                    ps.setString(8, rec.fileName);
                    setNullableInt(ps, 9, uploadedBy);
                    ps.setString(10, rec.batchId);
                    ps.setLong(11, id);
                }
            );
        } else {
            jdbcTemplate.update(
                "INSERT INTO dbo.kpi_g205_avg_papers_summary " +
                "(period_code, school_year, row_order, total_papers, total_fulltime_lecturers, avg_papers_per_lecturer, " +
                "source_mode, validation_status, notes, file_name, uploaded_by, batch_id) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, N'OK', ?, ?, ?, ?)",
                ps -> {
                    ps.setString(1, rec.periodCode);
                    ps.setString(2, rec.schoolYear);
                    ps.setInt(3, rec.rowOrder);
                    setNullableInt(ps, 4, rec.totalPapers);
                    setNullableInt(ps, 5, rec.totalFulltimeLecturers);
                    setNullableDecimal(ps, 6, rec.avgPapersPerLecturer);
                    ps.setString(7, sourceMode);
                    ps.setString(8, rec.notes != null ? rec.notes : "");
                    ps.setString(9, rec.fileName);
                    setNullableInt(ps, 10, uploadedBy);
                    ps.setString(11, rec.batchId);
                }
            );
        }
    }

    private void syncRecordToKpiDataPoints(SummaryRecord rec, String entrySource, String fileName) {
        if (rec.avgPapersPerLecturer == null || rec.totalFulltimeLecturers == null || rec.totalPapers == null) return;
        String prefix = fileName != null ? String.format("[Từ tệp \"%s\"]: ", fileName) : "[Nhập trực tiếp]: ";
        String note = String.format(
            "%sNăm học %s có %d/%d bài báo trên tổng số GV cơ hữu → Bình quân G2.05: %.1f bài/GV.",
            prefix, rec.schoolYear, rec.totalPapers, rec.totalFulltimeLecturers, rec.avgPapersPerLecturer
        );
        syncToKpiDataPoints(rec.periodCode, rec.schoolYear, rec.avgPapersPerLecturer, note, entrySource);
    }

    private void syncToKpiDataPoints(String periodCode, String schoolYear, double actualValue, String notes, String entrySource) {
        try {
            Integer kpiId = null;
            try {
                kpiId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 kpi_id FROM dbo.kpi_definitions WHERE kpi_code = 'G2.05' AND (is_deleted = 0 OR is_deleted IS NULL)",
                    Integer.class
                );
            } catch (Exception ignore) {}

            if (kpiId == null) {
                log.warn("KPI definition G2.05 not found in dbo.kpi_definitions; skipping kpi_data_points sync.");
                return;
            }

            Integer periodId = null;
            try {
                periodId = jdbcTemplate.queryForObject(
                    "SELECT TOP 1 period_id FROM dbo.period_instances WHERE cycle_id = 7 AND (period_code = ? OR period_code = ?)",
                    Integer.class, periodCode, schoolYear
                );
            } catch (Exception ignore) {}

            if (periodId == null) {
                log.info("No matching period_id in dbo.period_instances for {} ({}); skipping kpi_data_points sync for G2.05.", periodCode, schoolYear);
                return;
            }

            String checkSql = "SELECT TOP 1 data_id FROM dbo.kpi_data_points WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC";
            List<Map<String, Object>> existingRows = jdbcTemplate.queryForList(checkSql, kpiId, periodId);

            if (!existingRows.isEmpty()) {
                int dataId = ((Number) existingRows.get(0).get("data_id")).intValue();
                jdbcTemplate.update(
                    "UPDATE dbo.kpi_data_points SET actual_value = ?, updated_at = GETDATE(), notes = ?, entry_source = ?, updated_by_system = 'KpiG205Controller', is_auto_locked = 1 WHERE data_id = ?",
                    actualValue, notes, entrySource, dataId
                );
            } else {
                jdbcTemplate.update(
                    "INSERT INTO dbo.kpi_data_points (kpi_id, period_id, actual_value, updated_at, status_id, notes, entry_source, updated_by_system, is_auto_locked) VALUES (?, ?, ?, GETDATE(), 5, ?, ?, 'KpiG205Controller', 1)",
                    kpiId, periodId, actualValue, notes, entrySource
                );
            }
        } catch (Exception e) {
            log.warn("Could not sync KPI G2.05 ({}) to kpi_data_points: {}", periodCode, e.getMessage());
        }
    }

    private JSONObject buildDataResponse(String targetPeriod) {
        JSONObject res = new JSONObject();
        res.put("kpi_code", "G2.05");
        res.put("active_period", targetPeriod);

        List<Map<String, Object>> dbRows = jdbcTemplate.queryForList(
            "SELECT id, period_code, school_year, row_order, total_papers, total_fulltime_lecturers, avg_papers_per_lecturer, " +
            "source_mode, validation_status, notes, file_name, batch_id, uploaded_at " +
            "FROM dbo.kpi_g205_avg_papers_summary ORDER BY school_year ASC"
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
            jo.put("id", row.get("id"));
            jo.put("period_code", pCode);
            jo.put("school_year", Objects.toString(row.get("school_year"), ""));
            jo.put("row_order", row.get("row_order"));

            putNullableInt(jo, "total_papers", row.get("total_papers"));
            putNullableInt(jo, "total_fulltime_lecturers", row.get("total_fulltime_lecturers"));
            putNullableDouble(jo, "avg_papers_per_lecturer", row.get("avg_papers_per_lecturer"));

            jo.put("source_mode", Objects.toString(row.get("source_mode"), "EXCEL_UPLOAD"));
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
            Object avg = selected.opt("avg_papers_per_lecturer");
            res.put("active_row", selected);
            res.put("active_period_code", selected.getString("period_code"));
            res.put("active_avg", avg != null ? avg : JSONObject.NULL);

            if (avg != null && avg != JSONObject.NULL) {
                String fileSrc = selected.optString("file_name", "Excel");
                res.put("calc_note", String.format(
                    "[Từ \"%s\"]: Năm học %s có %d/%d bài báo trên tổng số GV cơ hữu → Bình quân G2.05: %.1f bài/GV.",
                    fileSrc, selected.getString("school_year"),
                    selected.optInt("total_papers", 0), selected.optInt("total_fulltime_lecturers", 0),
                    selected.optDouble("avg_papers_per_lecturer", 0.0)
                ));
            }
        } else {
            res.put("active_avg", JSONObject.NULL);
        }

        if (latestFileName != null && !latestFileName.isEmpty()) res.put("file_name", latestFileName);
        if (latestUploadedAt != null && !latestUploadedAt.isEmpty()) res.put("uploaded_at", latestUploadedAt);
        if (latestBatchId != null && !latestBatchId.isEmpty()) res.put("batch_id", latestBatchId);

        if (batchLedgerService != null && targetPeriod != null && !targetPeriod.isEmpty()) {
            ensureLegacySeededG205(targetPeriod);
            batchLedgerService.appendBatchFieldsToDataResponse(res, "G2.05", targetPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG);
        }

        return res;
    }

    private void invalidateKpiCache() {
        if (kpiExtendService != null) {
            try {
                kpiExtendService.invalidateKpisWithAssignmentsCache();
            } catch (Exception ignore) {}
        }
    }

    private void setNullableInt(PreparedStatement ps, int idx, Integer val) throws SQLException {
        if (val != null) ps.setInt(idx, val);
        else ps.setNull(idx, Types.INTEGER);
    }

    private void setNullableDecimal(PreparedStatement ps, int idx, Double val) throws SQLException {
        if (val != null) ps.setBigDecimal(idx, BigDecimal.valueOf(val));
        else ps.setNull(idx, Types.DECIMAL);
    }

    private void putNullableInt(JSONObject jo, String key, Object val) {
        if (val != null) jo.put(key, ((Number) val).intValue());
        else jo.put(key, JSONObject.NULL);
    }

    private void putNullableDouble(JSONObject jo, String key, Object val) {
        if (val != null) jo.put(key, ((Number) val).doubleValue());
        else jo.put(key, JSONObject.NULL);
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
                    yield (d == Math.floor(d)) ? String.valueOf((long) d) : String.valueOf(d);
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
                return d < 0 ? null : (int) Math.round(d);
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

    private static class SummaryRecord {
        int rowOrder;
        String periodCode;
        String schoolYear;
        Integer totalPapers;
        Integer totalFulltimeLecturers;
        Double avgPapersPerLecturer;
        String notes;
        String fileName;
        String batchId;
    }
}
