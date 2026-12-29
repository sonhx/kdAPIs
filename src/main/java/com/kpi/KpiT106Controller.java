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
 * KpiT106Controller - REST endpoints for KPI T1.06
 * "Tỷ lệ học phần được đánh giá CLO đầy đủ"
 *
 * Short form (default, LONG_FORM = false):
 *   - Single school-wide value per semester: Học kỳ, Năm học, Số học phần có CLO đánh giá, Tổng học phần
 *   - Template: mau_t106_danh_gia_clo.xlsx (sheets: "T1.06 - Danh gia CLO", "Huongdan")
 *   - Table: dbo.kpi_t106_clo_summary
 *   - Chu kỳ: Học kỳ (Semester, cycle_id = 6, e.g. TERM_2025-2026_HK1)
 *
 * Long form (flag long_form=true or LONG_FORM = true):
 *   - Preserved per-course CLO assessment form using dbo.kpi_t106_clo_assessment_data
 */
@RestController
@RequestMapping({"/api/kpi/t106", "/kpi/t106"})
@CrossOrigin(origins = "*")
public class KpiT106Controller {

    private static final Logger log = LoggerFactory.getLogger(KpiT106Controller.class);

    // Feature flag: set to true to re-enable the detailed per-course T1.06 long form by default
    private static final boolean LONG_FORM = false;

    private static final String T106_TEMPLATE_FILENAME = "mau_t106_danh_gia_clo.xlsx";
    private static final String[] VALID_SEMESTERS = { "HK1", "HK2", "HK3" };
    private static final String[] VALID_ASSESSMENT_STATUSES = {
        "Có", "Không"
    };

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private kpiExtend kpiExtendService;

    @Autowired(required = false)
    private KpiBatchLedgerService batchLedgerService;

    @PostConstruct
    public void initTable() {
        // Tables dbo.kpi_t106_clo_summary (V105) and dbo.kpi_t106_clo_assessment_data (V25)
        // are managed via SQL migrations. Startup DDL bypassed to prevent lock contention.
    }

    // -------------------------------------------------------------------------
    // Helpers: Vietnamese normalization & period parsing
    // -------------------------------------------------------------------------
    private static String stripAccentsUpper(String raw) {
        if (raw == null) return "";
        String normalized = Normalizer.normalize(raw, Normalizer.Form.NFD)
                .replaceAll("\\p{InCombiningDiacriticalMarks}+", "")
                .replace('Đ', 'D')
                .replace('đ', 'd');
        return normalized.trim().replaceAll("\\s+", " ").toUpperCase(Locale.ROOT);
    }

    String normalizeSchoolYear(String raw) {
        if (raw == null) return null;
        Matcher m = Pattern.compile("(20\\d{2}|19\\d{2})\\s*[-_–/]\\s*(20\\d{2}|19\\d{2})").matcher(raw.trim());
        if (!m.find()) return null;
        int y1 = Integer.parseInt(m.group(1));
        int y2 = Integer.parseInt(m.group(2));
        if (y2 != y1 + 1) return null;
        return y1 + "-" + y2;
    }

    String normalizeSemester(String raw) {
        if (raw == null) return null;
        String ascii = stripAccentsUpper(raw);
        if (ascii.isEmpty()) return null;

        String stripped = ascii
                .replaceAll("(?:NAM(?:\\s*HOC)?\\s*)?(?:20\\d{2}|19\\d{2})\\s*[-_–/]\\s*(?:20\\d{2}|19\\d{2})", " ")
                .replaceAll("^TERM[_\\s-]*", "")
                .replaceAll("[_\\-]+", " ")
                .trim()
                .replaceAll("\\s+", " ");

        if (stripped.isEmpty()) return null;

        if (stripped.matches("^(?:(?:HOC\\s*KY|HOC\\s*KI|KY|KI|HK|SEMESTER|SEM)\\s*)?(?:3|III|HE|SUMMER)$")) {
            return "HK3";
        }
        if (stripped.matches("^(?:(?:HOC\\s*KY|HOC\\s*KI|KY|KI|HK|SEMESTER|SEM)\\s*)?(?:2|II)$")) {
            return "HK2";
        }
        if (stripped.matches("^(?:(?:HOC\\s*KY|HOC\\s*KI|KY|KI|HK|SEMESTER|SEM)\\s*)?(?:1|I)$")) {
            return "HK1";
        }

        return null;
    }

    private String normalizeTermPeriod(String period, String fallbackPeriodCode) {
        if (period != null && !period.trim().isEmpty()) {
            String clean = period.trim().toUpperCase(Locale.ROOT);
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

    private String[] extractSemesterAndYear(String periodCode) {
        String sem = normalizeSemester(periodCode);
        String sy = normalizeSchoolYear(periodCode);
        return new String[] { sem != null ? sem : "HK1", sy != null ? sy : "2025-2026" };
    }

    private String toLegacySemesterCode(String termPeriodCode) {
        String[] parts = extractSemesterAndYear(termPeriodCode);
        String semNum = parts[0].replace("HK", "");
        return "SEMESTER_" + semNum + "_" + parts[1];
    }

    /**
     * Standardize period string to SEMESTER_X_YYYY-YYYY (used by preserved long form)
     */
    private String normalizePeriod(String period) {
        if (period == null || period.trim().isEmpty()) {
            return "SEMESTER_1_2025-2026";
        }
        String clean = period.trim();

        Matcher mTermHk = Pattern.compile("(?i)TERM[\\s_]*(20\\d\\d)[-_](20\\d\\d)[\\s_]*HK([123]|he|summer)").matcher(clean);
        if (mTermHk.find()) {
            return "SEMESTER_" + mTermHk.group(3).toUpperCase() + "_" + mTermHk.group(1) + "-" + mTermHk.group(2);
        }

        Matcher mSem = Pattern.compile("(?i)(?:SEMESTER|HK|Hoc[\\s_]*Ky)[\\s_]*([123]|he|summer)[\\s_]*[-_]?\\s*(20\\d\\d)[-_](20\\d\\d)").matcher(clean);
        if (mSem.find()) {
            String semNum = mSem.group(1).toUpperCase();
            return "SEMESTER_" + semNum + "_" + mSem.group(2) + "-" + mSem.group(3);
        }

        Matcher mVn = Pattern.compile("(?i)H[ọo]c\\s*k[ỳy]\\s*([123]|h[èe])\\s*(?:n[ăa]m\\s*)?(20\\d\\d)(?:[-_](20\\d\\d))?").matcher(clean);
        if (mVn.find()) {
            String semNum = mVn.group(1).toUpperCase();
            String y1 = mVn.group(2);
            String y2 = mVn.group(3) != null ? mVn.group(3) : String.valueOf(Integer.parseInt(y1) + 1);
            return "SEMESTER_" + semNum + "_" + y1 + "-" + y2;
        }

        Matcher mSy = Pattern.compile("(20\\d\\d)[-_](20\\d\\d)").matcher(clean);
        if (mSy.find()) {
            return "SEMESTER_1_" + mSy.group(1) + "-" + mSy.group(2);
        }

        Matcher mYr = Pattern.compile("(20\\d\\d)").matcher(clean);
        if (mYr.find()) {
            int y = Integer.parseInt(mYr.group(1));
            return "SEMESTER_1_" + y + "-" + (y + 1);
        }

        return clean;
    }

    private ResponseEntity<byte[]> buildXlsxDownloadResponse(byte[] data, String filename) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
        headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"");
        headers.setContentLength(data.length);
        return ResponseEntity.ok().headers(headers).body(data);
    }

    // -------------------------------------------------------------------------
    // 1. GET /kpi/t106/template
    // -------------------------------------------------------------------------
    @GetMapping("/template")
    public ResponseEntity<byte[]> downloadTemplate(
            @RequestParam(value = "long_form", defaultValue = "false") boolean longForm) {
        boolean useLongForm = LONG_FORM || longForm;
        if (useLongForm) {
            return downloadLongFormTemplate();
        }
        return downloadShortFormTemplate();
    }

    private ResponseEntity<byte[]> downloadShortFormTemplate() {
        try {
            byte[] canonical = KpiTemplateProfileHelper.loadCanonicalTemplate(
                    T106_TEMPLATE_FILENAME, KpiTemplateProfileHelper.PROFILE_SHORT, T106_TEMPLATE_FILENAME);
            if (canonical != null) {
                return buildXlsxDownloadResponse(canonical, T106_TEMPLATE_FILENAME);
            }
            byte[] fallback = KpiTemplateProfileHelper.stampKeywordsIfMissing(
                    buildShortFallbackWorkbook(), KpiTemplateProfileHelper.PROFILE_SHORT, "T1.06", T106_TEMPLATE_FILENAME);
            return buildXlsxDownloadResponse(fallback, T106_TEMPLATE_FILENAME);
        } catch (Exception e) {
            log.error("Error generating T1.06 short-form template", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    private byte[] buildShortFallbackWorkbook() throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            String[][] semesters = {
                    { "1", "HK1", "2024-2025" }, { "2", "HK2", "2024-2025" },
                    { "3", "HK1", "2025-2026" }, { "4", "HK2", "2025-2026" }, { "5", "HK3", "2025-2026" },
                    { "6", "HK1", "2026-2027" }, { "7", "HK2", "2026-2027" }, { "8", "HK3", "2026-2027" }
            };

            XSSFSheet sheet = wb.createSheet("T1.06 - Danh gia CLO");
            sheet.addMergedRegion(new CellRangeAddress(0, 0, 0, 4));
            sheet.createRow(0).createCell(0).setCellValue("HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG");
            sheet.addMergedRegion(new CellRangeAddress(1, 1, 0, 4));
            sheet.createRow(1).createCell(0).setCellValue("Biểu mẫu nhập liệu KPI T1.06 — TỶ LỆ HỌC PHẦN ĐƯỢC ĐÁNH GIÁ CLO ĐẦY ĐỦ");

            Row hdr = sheet.createRow(3);
            String[] headers = {
                    "STT", "Học kỳ", "Năm học",
                    "Số học phần có CLO đánh giá", "Tổng học phần"
            };
            for (int i = 0; i < headers.length; i++) {
                hdr.createCell(i).setCellValue(headers[i]);
            }

            for (int i = 0; i < semesters.length; i++) {
                int rIdx = 4 + i;
                Row r = sheet.createRow(rIdx);
                r.createCell(0).setCellValue(Integer.parseInt(semesters[i][0]));
                r.createCell(1).setCellValue(semesters[i][1]);
                r.createCell(2).setCellValue(semesters[i][2]);
            }

            // Strict dropdown validation on Học kỳ (*) column (Col B, rows 5..12)
            DataValidationHelper dvHelper = sheet.getDataValidationHelper();
            DataValidationConstraint semConstraint = dvHelper.createExplicitListConstraint(VALID_SEMESTERS);
            CellRangeAddressList semRange = new CellRangeAddressList(4, 4 + semesters.length - 1, 1, 1);
            DataValidation semValidation = dvHelper.createValidation(semConstraint, semRange);
            semValidation.setErrorStyle(DataValidation.ErrorStyle.STOP);
            semValidation.setShowErrorBox(true);
            semValidation.createErrorBox("Học kỳ không hợp lệ", "Vui lòng chọn đúng Học kỳ trong danh sách: HK1, HK2 hoặc HK3.");
            semValidation.setShowPromptBox(true);
            semValidation.createPromptBox("Chọn Học kỳ", "Chỉ chọn HK1, HK2 hoặc HK3.");
            sheet.addValidationData(semValidation);

            XSSFSheet info = wb.createSheet("Huongdan");
            info.setColumnWidth(0, 24000);
            String[] lines = {
                    "HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG",
                    "HƯỚNG DẪN SỬ DỤNG BIỂU MẪU NHẬP LIỆU KPI T1.06 — TỶ LỆ HỌC PHẦN ĐƯỢC ĐÁNH GIÁ CLO ĐẦY ĐỦ",
                    "1. Nhập Số học phần có CLO đánh giá và Tổng học phần theo Học kỳ (HK1, HK2, HK3) và Năm học (YYYY-YYYY) tại sheet 'T1.06 - Danh gia CLO'.",
                    "2. Mỗi tệp Excel chỉ được khai báo dữ liệu cho đúng 1 học kỳ khớp với kỳ đang chọn trên thẻ KPI.",
                    "3. Công thức: T1.06 (%) = (Số học phần có CLO đánh giá / Tổng học phần) × 100%."
            };
            for (int i = 0; i < lines.length; i++) {
                info.createRow(i).createCell(0).setCellValue(lines[i]);
            }

            wb.setActiveSheet(0);
            wb.write(out);
            return out.toByteArray();
        }
    }

    private ResponseEntity<byte[]> downloadLongFormTemplate() {
        try {
            byte[] canonical = KpiTemplateProfileHelper.loadCanonicalTemplate(
                    T106_TEMPLATE_FILENAME, KpiTemplateProfileHelper.PROFILE_LONG, null);
            if (canonical != null) {
                KpiTemplateProfileHelper.TemplateMetadata meta = KpiTemplateProfileHelper.readMetadata(canonical);
                if (meta != null && KpiTemplateProfileHelper.PROFILE_LONG.equals(meta.profile)) {
                    return buildXlsxDownloadResponse(canonical, T106_TEMPLATE_FILENAME);
                }
            }
            byte[] fallback = KpiTemplateProfileHelper.stampKeywordsIfMissing(
                    buildLongFallbackWorkbook(), KpiTemplateProfileHelper.PROFILE_LONG, "T1.06", T106_TEMPLATE_FILENAME);
            return buildXlsxDownloadResponse(fallback, T106_TEMPLATE_FILENAME);
        } catch (Exception e) {
            log.error("Error generating T1.06 long-form template", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    private byte[] buildLongFallbackWorkbook() throws Exception {
        try (XSSFWorkbook workbook = new XSSFWorkbook(); ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            // Sheet 1: Danh sach CLO Hoc phan (4 columns, 50 blank input rows, no sample data)
            XSSFSheet dataSheet = workbook.createSheet("Danh sach CLO Hoc phan");
            dataSheet.setColumnWidth(0, 4800);  // Mã học phần
            dataSheet.setColumnWidth(1, 12000); // Tên học phần
            dataSheet.setColumnWidth(2, 13000); // Chương trình đào tạo
            dataSheet.setColumnWidth(3, 6000);  // Có đánh giá CLO

            XSSFCellStyle navyHeaderStyle = workbook.createCellStyle();
            XSSFFont headerFont = workbook.createFont();
            headerFont.setBold(true);
            headerFont.setFontHeightInPoints((short) 11);
            headerFont.setColor(IndexedColors.WHITE.getIndex());
            navyHeaderStyle.setFont(headerFont);
            navyHeaderStyle.setFillForegroundColor(new XSSFColor(new byte[]{(byte) 30, (byte) 58, (byte) 138}, null));
            navyHeaderStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            navyHeaderStyle.setAlignment(HorizontalAlignment.CENTER);
            navyHeaderStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            navyHeaderStyle.setWrapText(true);
            navyHeaderStyle.setBorderTop(BorderStyle.THIN);
            navyHeaderStyle.setBorderBottom(BorderStyle.THIN);
            navyHeaderStyle.setBorderLeft(BorderStyle.THIN);
            navyHeaderStyle.setBorderRight(BorderStyle.THIN);

            XSSFCellStyle tealHeaderStyle = workbook.createCellStyle();
            tealHeaderStyle.cloneStyleFrom(navyHeaderStyle);
            tealHeaderStyle.setFillForegroundColor(new XSSFColor(new byte[]{(byte) 15, (byte) 118, (byte) 110}, null));

            XSSFCellStyle textCenterStyle = workbook.createCellStyle();
            textCenterStyle.setAlignment(HorizontalAlignment.CENTER);
            textCenterStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            textCenterStyle.setDataFormat(workbook.createDataFormat().getFormat("@"));
            textCenterStyle.setBorderTop(BorderStyle.THIN);
            textCenterStyle.setBorderBottom(BorderStyle.THIN);
            textCenterStyle.setBorderLeft(BorderStyle.THIN);
            textCenterStyle.setBorderRight(BorderStyle.THIN);

            XSSFCellStyle textLeftStyle = workbook.createCellStyle();
            textLeftStyle.setAlignment(HorizontalAlignment.LEFT);
            textLeftStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            textLeftStyle.setWrapText(true);
            textLeftStyle.setBorderTop(BorderStyle.THIN);
            textLeftStyle.setBorderBottom(BorderStyle.THIN);
            textLeftStyle.setBorderLeft(BorderStyle.THIN);
            textLeftStyle.setBorderRight(BorderStyle.THIN);

            XSSFCellStyle inputStyle = workbook.createCellStyle();
            inputStyle.setAlignment(HorizontalAlignment.CENTER);
            inputStyle.setVerticalAlignment(VerticalAlignment.CENTER);
            inputStyle.setFillForegroundColor(new XSSFColor(new byte[]{(byte) 254, (byte) 249, (byte) 195}, null));
            inputStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            inputStyle.setBorderTop(BorderStyle.THIN);
            inputStyle.setBorderBottom(BorderStyle.THIN);
            inputStyle.setBorderLeft(BorderStyle.THIN);
            inputStyle.setBorderRight(BorderStyle.THIN);

            Row headerRow = dataSheet.createRow(0);
            headerRow.setHeightInPoints(28);
            String[] headers = {
                "Mã học phần",
                "Tên học phần",
                "Chương trình đào tạo",
                "Có đánh giá CLO"
            };
            for (int col = 0; col < headers.length; col++) {
                Cell cell = headerRow.createCell(col);
                cell.setCellValue(headers[col]);
                cell.setCellStyle(col == 3 ? tealHeaderStyle : navyHeaderStyle);
            }

            // 50 blank styled input rows (rows 2..51 in Excel)
            for (int rIdx = 1; rIdx <= 50; rIdx++) {
                Row row = dataSheet.createRow(rIdx);
                row.setHeightInPoints(22);

                Cell cCode = row.createCell(0);
                cCode.setBlank();
                cCode.setCellStyle(textCenterStyle);

                Cell cName = row.createCell(1);
                cName.setBlank();
                cName.setCellStyle(textLeftStyle);

                Cell cProgram = row.createCell(2);
                cProgram.setBlank();
                cProgram.setCellStyle(textLeftStyle);

                Cell cHasClo = row.createCell(3);
                cHasClo.setBlank();
                cHasClo.setCellStyle(inputStyle);
            }

            // Strict dropdown validation on Column D ("Có đánh giá CLO"), D2:D1001
            XSSFDataValidationHelper dvHelper = new XSSFDataValidationHelper(dataSheet);
            XSSFDataValidationConstraint dvConstraint = (XSSFDataValidationConstraint)
                dvHelper.createExplicitListConstraint(VALID_ASSESSMENT_STATUSES);
            CellRangeAddressList addressList = new CellRangeAddressList(1, 1000, 3, 3);
            XSSFDataValidation validation = (XSSFDataValidation)
                dvHelper.createValidation(dvConstraint, addressList);
            validation.setErrorStyle(DataValidation.ErrorStyle.STOP);
            validation.setShowErrorBox(true);
            validation.createErrorBox("Giá trị không hợp lệ", "Cột \"Có đánh giá CLO\" chỉ chấp nhận giá trị chuẩn: \"Có\" hoặc \"Không\".");
            validation.setShowPromptBox(true);
            validation.createPromptBox("Chọn giá trị chuẩn", "Chỉ chọn một trong hai giá trị chuẩn: \"Có\" hoặc \"Không\".");
            dataSheet.addValidationData(validation);

            dataSheet.createFreezePane(0, 1);

            // Sheet 2: Huongdan (last sheet)
            XSSFSheet infoSheet = workbook.createSheet("Huongdan");
            infoSheet.setColumnWidth(0, 9000);
            infoSheet.setColumnWidth(1, 24000);
            String[][] guideRows = {
                {"HỌC VIỆN CÔNG NGHỆ BƯU CHÍNH VIỄN THÔNG", ""},
                {"HƯỚNG DẪN SỬ DỤNG BIỂU MẪU NHẬP LIỆU KPI T1.06 — TỶ LỆ HỌC PHẦN ĐƯỢC ĐÁNH GIÁ CLO ĐẦY ĐỦ", ""},
                {"", ""},
                {"1. THÔNG TIN CHUNG", ""},
                {"Tên chỉ số", "T1.06 — Tỷ lệ học phần được đánh giá CLO đầy đủ (%)"},
                {"Công thức tính", "(Số học phần có đánh giá CLO ÷ Tổng số học phần) × 100%"},
                {"Đơn vị cung cấp dữ liệu", "Phòng Đào tạo — Nguồn: Hệ thống LMS / Đào tạo"},
                {"Sheet dữ liệu", "Danh sach CLO Hoc phan (giữ nguyên tên sheet và dòng tiêu đề ở dòng 1)"},
                {"2. MÔ TẢ CÁC CỘT TẠI SHEET \"Danh sach CLO Hoc phan\"", ""},
                {"Cột A — Mã học phần", "Mã học phần theo danh mục chương trình đào tạo (ví dụ: BAS1203, INT1306)."},
                {"Cột B — Tên học phần", "Tên đầy đủ của học phần."},
                {"Cột C — Chương trình đào tạo", "Mã và/hoặc tên chương trình đào tạo quản lý học phần."},
                {"Cột D — Có đánh giá CLO (*)", "Cột bắt buộc nhập (ô màu vàng): chọn giá trị chuẩn từ danh sách xổ xuống — \"Có\" (học phần có đánh giá CLO) hoặc \"Không\" (chưa đánh giá CLO). Không nhập giá trị ngoài danh sách chuẩn."},
                {"3. LƯU Ý NHẬP LIỆU & TẢI LÊN HỆ THỐNG", ""},
                {"Quy tắc cấu trúc", "Tệp mẫu không chứa dữ liệu mẫu — nhập danh sách học phần bắt đầu từ dòng 2. Giữ nguyên tên sheet \"Danh sach CLO Hoc phan\" và dòng tiêu đề ở dòng 1 (4 cột: Mã học phần, Tên học phần, Chương trình đào tạo, Có đánh giá CLO)."},
                {"Giá trị chuẩn cột D", "Cột \"Có đánh giá CLO\" áp dụng kiểm tra dữ liệu bắt buộc (Data Validation) chỉ chấp nhận đúng 2 giá trị chuẩn: \"Có\" hoặc \"Không\". Các giá trị khác sẽ bị từ chối khi nhập liệu và khi tải lên hệ thống."},
                {"Tải lên hệ thống", "Sau khi điền xong, lưu tệp .xlsx và tải lên qua nút \"Tải lên tệp đã điền\" trên modal KPI T1.06."}
            };
            for (int i = 0; i < guideRows.length; i++) {
                Row r = infoSheet.createRow(i);
                r.createCell(0).setCellValue(guideRows[i][0]);
                if (!guideRows[i][1].isEmpty()) {
                    r.createCell(1).setCellValue(guideRows[i][1]);
                }
            }
            infoSheet.addMergedRegion(new CellRangeAddress(0, 0, 0, 1));
            infoSheet.addMergedRegion(new CellRangeAddress(1, 1, 0, 1));
            infoSheet.addMergedRegion(new CellRangeAddress(3, 3, 0, 1));
            infoSheet.addMergedRegion(new CellRangeAddress(8, 8, 0, 1));
            infoSheet.addMergedRegion(new CellRangeAddress(13, 13, 0, 1));

            workbook.setActiveSheet(0);
            workbook.write(baos);
            return baos.toByteArray();
        }
    }

    // -------------------------------------------------------------------------
    // 2. GET /kpi/t106/courses (used by preserved long form)
    // -------------------------------------------------------------------------
    @GetMapping("/courses")
    public ResponseEntity<String> getCatalogCourses() {
        JSONObject result = new JSONObject();
        try {
            List<Map<String, Object>> list = jdbcTemplate.queryForList(
                "SELECT c.id AS course_id, " +
                "       COALESCE(NULLIF(RTRIM(LTRIM(c.course_code)), ''), CONCAT('HP', RIGHT(CONCAT('0000', c.id), 5))) AS course_code, " +
                "       c.course_name, c.credits, " +
                "       p.id AS program_id, p.code AS program_code, p.name AS program_name " +
                "FROM dbo.courses c " +
                "LEFT JOIN dbo.training_programs p ON c.program_id = p.id " +
                "ORDER BY p.code, c.course_name"
            );

            JSONArray arr = new JSONArray();
            for (Map<String, Object> m : list) {
                JSONObject o = new JSONObject();
                o.put("courseId", m.get("course_id"));
                o.put("courseCode", m.get("course_code") != null ? m.get("course_code").toString() : "");
                o.put("courseName", m.get("course_name") != null ? m.get("course_name").toString() : "");
                o.put("credits", m.get("credits") != null ? m.get("credits") : 0);
                o.put("programId", m.get("program_id"));
                o.put("programCode", m.get("program_code") != null ? m.get("program_code").toString() : "");
                o.put("programName", m.get("program_name") != null ? m.get("program_name").toString() : "");
                arr.put(o);
            }

            result.put("status", "SUCCESS");
            result.put("total", arr.length());
            result.put("data", arr);
            return ResponseEntity.ok(result.toString());
        } catch (Exception e) {
            log.error("Error fetching catalog courses", e);
            result.put("status", "ERROR");
            result.put("message", e.getMessage());
            return ResponseEntity.badRequest().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 3. POST /kpi/t106/upload
    // -------------------------------------------------------------------------
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> uploadCloAssessmentData(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "period_code", required = false) String periodCodeParam,
            @RequestParam(value = "uploaded_by", required = false) Integer uploadedBy,
            @RequestParam(value = "uploaded_by_name", required = false) String uploadedByName,
            @RequestParam(value = "long_form", defaultValue = "false") boolean longForm,
            @RequestParam(value = "upload_mode", required = false) String uploadModeParam,
            @RequestParam(value = "target_batch_id", required = false) String targetBatchId,
            @RequestParam(value = "batch_label", required = false) String batchLabel,
            @RequestParam(value = "source_org_id", required = false) String sourceOrgId,
            @RequestParam(value = "source_org_name", required = false) String sourceOrgName,
            @RequestParam(value = "duplicate_strategy", defaultValue = "SKIP") String duplicateStrategy,
            @RequestParam(value = "shared_denominator", defaultValue = "true") boolean sharedDenominator,
            @RequestParam(value = "dry_run", defaultValue = "false") boolean dryRun,
            @RequestParam(value = "confirm_warnings", defaultValue = "false") boolean confirmWarnings) {

        boolean useLongForm = LONG_FORM || longForm;
        if (useLongForm) {
            String effective = (periodCodeParam != null && !periodCodeParam.isBlank())
                    ? periodCodeParam
                    : (period != null && !period.isBlank() ? period : "SEMESTER_1_2025-2026");
            return uploadLongFormExcel(
                    file, effective, uploadedBy, uploadedByName,
                    KpiBatchLedgerService.UploadMode.parse(uploadModeParam),
                    targetBatchId, batchLabel, sourceOrgId, sourceOrgName,
                    duplicateStrategy, sharedDenominator, dryRun, confirmWarnings
            );
        }
        return uploadShortFormExcel(file, period, periodCodeParam, uploadedBy);
    }

    private ResponseEntity<String> uploadShortFormExcel(
            MultipartFile file,
            String period,
            String periodCodeParam,
            Integer uploadedBy) {

        JSONObject result = new JSONObject();

        if (file == null || file.isEmpty()) {
            result.put("status", "ERROR");
            result.put("message", "Vui lòng chọn tệp Excel (.xlsx) hợp lệ.");
            return ResponseEntity.badRequest().body(result.toString());
        }

        String effectivePeriodParam = (period != null && !period.isBlank()) ? period : periodCodeParam;
        String originalFilename = file.getOriginalFilename() != null ? file.getOriginalFilename() : T106_TEMPLATE_FILENAME;
        String batchId = UUID.randomUUID().toString();

        Map<String, CloSummaryRecord> parsedMap = new LinkedHashMap<>();
        List<String> validationErrors = new ArrayList<>();

        try (InputStream is = file.getInputStream();
             Workbook workbook = WorkbookFactory.create(is)) {

            FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();
            Sheet targetSheet = findShortTargetSheet(workbook);
            if (targetSheet == null) {
                result.put("status", "ERROR");
                result.put("message", "Không tìm thấy sheet dữ liệu hợp lệ cho KPI T1.06. Vui lòng sử dụng tệp mẫu KPI T1.06.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            parseShortSummarySheet(targetSheet, evaluator, parsedMap, validationErrors);

        } catch (Exception e) {
            log.error("Error reading T1.06 Excel upload", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi đọc tệp Excel T1.06: " + e.getMessage());
            return ResponseEntity.badRequest().body(result.toString());
        }

        if (!validationErrors.isEmpty()) {
            result.put("status", "ERROR");
            result.put("message", String.join(" ", validationErrors));
            result.put("errors", new JSONArray(validationErrors));
            return ResponseEntity.badRequest().body(result.toString());
        }

        if (parsedMap.isEmpty()) {
            result.put("status", "ERROR");
            result.put("message", "Không tìm thấy dòng số liệu hợp lệ nào trong tệp Excel KPI T1.06. Vui lòng nhập Số học phần có CLO đánh giá và Tổng học phần.");
            return ResponseEntity.badRequest().body(result.toString());
        }

        // Policy 1A: strict single-cycle match against the KPI card's selected period
        String periodMismatchErr = KpiPeriodValidationHelper.validateSingleCycle(effectivePeriodParam, parsedMap.keySet());
        if (periodMismatchErr != null) {
            result.put("status", "ERROR");
            result.put("message", periodMismatchErr);
            return ResponseEntity.badRequest().body(result.toString());
        }

        try {
            String lastPeriodCode = null;
            for (CloSummaryRecord rec : parsedMap.values()) {
                String calcNote = buildShortCalcNote(rec, originalFilename);
                upsertShortSummaryRecord(rec, "EXCEL_UPLOAD", calcNote, uploadedBy);
                syncToKpiDataPoints(rec.periodCode, rec.ratio, calcNote, "EXCEL_UPLOAD");
                lastPeriodCode = rec.periodCode;
            }

            invalidateKpiCache();

            String targetPeriod = normalizeTermPeriod(effectivePeriodParam, lastPeriodCode);
            JSONObject responsePayload = buildShortDataResponse(targetPeriod);
            responsePayload.put("status", "SUCCESS");
            responsePayload.put("message", "Tải lên và đồng bộ dữ liệu KPI T1.06 thành công (" + parsedMap.size() + " học kỳ).");
            responsePayload.put("uploaded_count", parsedMap.size());
            responsePayload.put("batch_id", batchId);
            responsePayload.put("file_name", originalFilename);

            return ResponseEntity.ok(responsePayload.toString());
        } catch (Exception e) {
            log.error("Error persisting T1.06 short-form upload", e);
            result.put("status", "ERROR");
            result.put("message", "Lỗi lưu dữ liệu KPI T1.06: " + e.getMessage());
            return ResponseEntity.internalServerError().body(result.toString());
        }
    }

    private Sheet findShortTargetSheet(Workbook wb) {
        String[] preferredKeywords = { "t1.06", "t106", "danh gia clo", "đánh giá clo" };

        for (int i = 0; i < wb.getNumberOfSheets(); i++) {
            String name = wb.getSheetName(i).toLowerCase(Locale.ROOT);
            if (isGuideSheet(name)) continue;
            for (String kw : preferredKeywords) {
                if (name.contains(kw)) {
                    return wb.getSheetAt(i);
                }
            }
        }
        for (int i = 0; i < wb.getNumberOfSheets(); i++) {
            String name = wb.getSheetName(i).toLowerCase(Locale.ROOT);
            if (!isGuideSheet(name)) {
                return wb.getSheetAt(i);
            }
        }
        return null;
    }

    private boolean isGuideSheet(String lowerName) {
        return lowerName.contains("huong dan") || lowerName.contains("hướng dẫn") || lowerName.contains("huongdan");
    }

    private void parseShortSummarySheet(Sheet sheet, FormulaEvaluator evaluator,
                                        Map<String, CloSummaryRecord> parsedMap,
                                        List<String> validationErrors) {
        int headerRowIdx = -1;
        int colStt = 0;
        int colSem = 1;
        int colYear = -1;
        int colAssessed = 3;
        int colTotal = 4;
        int colNotes = -1;

        for (int r = 0; r <= Math.min(15, sheet.getLastRowNum()); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            boolean foundSem = false;
            boolean foundNumericHeader = false;
            for (int c = 0; c < row.getLastCellNum(); c++) {
                String val = stripAccentsUpper(getCellString(row.getCell(c), evaluator));
                if (val.contains("HOC KY") || val.contains("HOC KI") || val.equals("KY")) {
                    foundSem = true;
                }
                if (val.contains("CO CLO") || val.contains("CLO DANH GIA") || val.contains("DANH GIA CLO")
                        || val.contains("TONG HOC PHAN") || val.contains("TONG SO HOC PHAN") || val.contains("TONG HP")) {
                    foundNumericHeader = true;
                }
            }
            if (foundSem && foundNumericHeader) {
                headerRowIdx = r;
                for (int c = 0; c < row.getLastCellNum(); c++) {
                    String val = stripAccentsUpper(getCellString(row.getCell(c), evaluator));
                    if (val.contains("STT")) {
                        colStt = c;
                    } else if (val.contains("HOC KY") || val.contains("HOC KI") || val.equals("KY")) {
                        colSem = c;
                    } else if (val.contains("NAM HOC") || val.equals("NAM")) {
                        colYear = c;
                    } else if ((val.contains("CLO") || val.contains("DANH GIA"))
                            && !val.contains("TY LE") && !val.contains("%") && !val.contains("TONG")) {
                        colAssessed = c;
                    } else if (val.contains("TONG") && !val.contains("TY LE") && !val.contains("%")) {
                        colTotal = c;
                    } else if (val.contains("GHI CHU") || val.contains("NOTES")) {
                        colNotes = c;
                    }
                }
                break;
            }
        }

        if (headerRowIdx < 0) {
            headerRowIdx = 3;
            colYear = 2;
        }

        for (int r = headerRowIdx + 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;

            int excelRowNum = r + 1;
            String sttRaw = getCellString(row.getCell(colStt), evaluator);
            String semRaw = getCellString(row.getCell(colSem), evaluator);
            String yearRaw = colYear >= 0 ? getCellString(row.getCell(colYear), evaluator) : "";

            String sttUpper = stripAccentsUpper(sttRaw);
            String semUpper = stripAccentsUpper(semRaw);
            if (sttUpper.startsWith("GHI CHU") || sttUpper.startsWith("LUU Y") || sttUpper.startsWith("TONG CONG")
                    || semUpper.startsWith("GHI CHU") || semUpper.startsWith("LUU Y")) {
                break;
            }

            String assessedStr = getCellString(row.getCell(colAssessed), evaluator);
            String totalStr = getCellString(row.getCell(colTotal), evaluator);
            String rowNote = colNotes >= 0 ? getCellString(row.getCell(colNotes), evaluator) : "";

            if (assessedStr.isEmpty() && totalStr.isEmpty()) {
                continue;
            }

            String semester = normalizeSemester(semRaw);
            String schoolYear = colYear >= 0 ? normalizeSchoolYear(yearRaw) : null;
            if (schoolYear == null) {
                schoolYear = normalizeSchoolYear(semRaw);
            }

            boolean periodInvalid = false;
            if (semester == null) {
                validationErrors.add("Dòng " + excelRowNum + ": Học kỳ \"" + semRaw
                        + "\" không hợp lệ. Vui lòng chọn hoặc nhập đúng định dạng HK1, HK2 hoặc HK3.");
                periodInvalid = true;
            }
            if (schoolYear == null) {
                String shownYear = colYear >= 0 ? yearRaw : semRaw;
                validationErrors.add("Dòng " + excelRowNum + ": Năm học \"" + shownYear
                        + "\" không hợp lệ. Vui lòng nhập theo định dạng YYYY-YYYY (ví dụ: 2025-2026).");
                periodInvalid = true;
            }
            if (periodInvalid) {
                continue;
            }

            Integer assessedVal = parseNonNegativeInt(row.getCell(colAssessed), evaluator);
            Integer totalVal = parseNonNegativeInt(row.getCell(colTotal), evaluator);

            if (assessedVal == null || totalVal == null) {
                validationErrors.add("Dòng " + excelRowNum + " (" + semester + " " + schoolYear
                        + "): Số học phần có CLO đánh giá và Tổng học phần phải là số nguyên không âm.");
                continue;
            }
            if (totalVal <= 0) {
                validationErrors.add("Dòng " + excelRowNum + " (" + semester + " " + schoolYear
                        + "): Tổng học phần phải lớn hơn 0.");
                continue;
            }
            if (assessedVal > totalVal) {
                validationErrors.add("Dòng " + excelRowNum + " (" + semester + " " + schoolYear
                        + "): Số học phần có CLO đánh giá (" + assessedVal + ") không được vượt quá Tổng học phần (" + totalVal + ").");
                continue;
            }

            String periodCode = "TERM_" + schoolYear + "_" + semester;
            if (parsedMap.containsKey(periodCode)) {
                validationErrors.add("Dòng " + excelRowNum + ": Học kỳ " + semester + " (" + schoolYear
                        + ") bị trùng lặp trong tệp Excel.");
                continue;
            }

            double ratio = Math.round(((double) assessedVal / totalVal) * 10000.0) / 100.0;
            CloSummaryRecord rec = new CloSummaryRecord();
            rec.periodCode = periodCode;
            rec.semester = semester;
            rec.schoolYear = schoolYear;
            rec.assessedCourses = assessedVal;
            rec.totalCourses = totalVal;
            rec.ratio = ratio;
            rec.notes = rowNote;
            parsedMap.put(periodCode, rec);
        }
    }

    private ResponseEntity<String> uploadLongFormExcel(
            MultipartFile file,
            String periodCode,
            Integer uploadedBy,
            String uploadedByName,
            KpiBatchLedgerService.UploadMode requestedMode,
            String targetBatchId,
            String batchLabel,
            String sourceOrgId,
            String sourceOrgName,
            String duplicateStrategy,
            boolean sharedDenominator,
            boolean dryRun,
            boolean confirmWarnings) {

        JSONObject result = new JSONObject();

        if (file == null || file.isEmpty()) {
            result.put("status", "ERROR");
            result.put("message", "File khong hop le hoac trong.");
            return ResponseEntity.badRequest().body(result.toString());
        }

        try {
            byte[] fileBytes = file.getBytes();
            String originalFilename = file.getOriginalFilename() != null ? file.getOriginalFilename() : T106_TEMPLATE_FILENAME;
            String normalizedPeriod = normalizePeriod(periodCode);

            Map<Long, Long> existingCourseIdMap = new HashMap<>();
            Map<String, Long> codeToCourseIdMap = new HashMap<>();
            List<Map<String, Object>> dbCourses = jdbcTemplate.queryForList("SELECT id, course_code FROM dbo.courses");
            for (Map<String, Object> c : dbCourses) {
                Long cid = Long.parseLong(c.get("id").toString());
                existingCourseIdMap.put(cid, cid);
                if (c.get("course_code") != null) {
                    codeToCourseIdMap.put(c.get("course_code").toString().trim().toUpperCase(), cid);
                }
            }
            int totalCurriculumCourses = dbCourses.size();

            List<Map<String, Object>> rowsToInsert = new ArrayList<>();
            List<String> validationErrors = new ArrayList<>();
            int fullyAssessedCount = 0;
            int partiallyAssessedCount = 0;
            int unassessedCount = 0;
            JSONArray previewRows = new JSONArray();

            try (InputStream is = new ByteArrayInputStream(fileBytes);
                 Workbook workbook = WorkbookFactory.create(is)) {

                Sheet sheet = workbook.getSheet("Danh sach CLO Hoc phan");
                if (sheet == null) sheet = workbook.getSheetAt(0);
                DataFormatter formatter = new DataFormatter();

                int headerRowIdx = 0;
                int colId = -1;
                int colCode = -1;
                int colName = -1;
                int colProgram = -1;
                int colHasClo = -1;
                int colLegacyStatus = -1;
                int colTotalClos = -1;
                int colAssessedClos = -1;
                int colMethod = -1;
                int colEvaluatedBy = -1;
                int colNotes = -1;

                for (int r = 0; r <= Math.min(5, sheet.getLastRowNum()); r++) {
                    Row candidate = sheet.getRow(r);
                    if (candidate == null) continue;
                    boolean hasKeyHeader = false;
                    for (int ci = 0; ci < candidate.getLastCellNum(); ci++) {
                        String hAscii = stripAccentsUpper(formatter.formatCellValue(candidate.getCell(ci)));
                        if (hAscii.contains("MA HOC PHAN") || hAscii.equals("MA HP")
                                || hAscii.contains("CO DANH GIA CLO") || hAscii.contains("DANH GIA CLO DAY DU")) {
                            hasKeyHeader = true;
                            break;
                        }
                    }
                    if (hasKeyHeader) {
                        headerRowIdx = r;
                        for (int ci = 0; ci < candidate.getLastCellNum(); ci++) {
                            String hAscii = stripAccentsUpper(formatter.formatCellValue(candidate.getCell(ci)));
                            if (hAscii.isEmpty()) continue;
                            if (colId < 0 && (hAscii.equals("ID HP") || hAscii.equals("ID"))) {
                                colId = ci;
                            } else if (colCode < 0 && (hAscii.contains("MA HOC PHAN") || hAscii.equals("MA HP"))) {
                                colCode = ci;
                            } else if (colName < 0 && (hAscii.contains("TEN HOC PHAN") || hAscii.equals("TEN HP"))) {
                                colName = ci;
                            } else if (colProgram < 0 && (hAscii.contains("CHUONG TRINH DAO TAO") || hAscii.equals("CTDT"))) {
                                colProgram = ci;
                            } else if (colHasClo < 0 && hAscii.contains("CO DANH GIA CLO")) {
                                colHasClo = ci;
                            } else if (colLegacyStatus < 0 && hAscii.contains("DANH GIA CLO")) {
                                colLegacyStatus = ci;
                            } else if (colTotalClos < 0 && hAscii.contains("TONG SO CLO")) {
                                colTotalClos = ci;
                            } else if (colAssessedClos < 0 && hAscii.contains("SO CLO DA DANH GIA")) {
                                colAssessedClos = ci;
                            } else if (colMethod < 0 && hAscii.contains("HINH THUC DANH GIA")) {
                                colMethod = ci;
                            } else if (colEvaluatedBy < 0 && (hAscii.contains("GIANG VIEN") || hAscii.contains("BO MON"))) {
                                colEvaluatedBy = ci;
                            } else if (colNotes < 0 && (hAscii.contains("GHI CHU") || hAscii.contains("MINH CHUNG"))) {
                                colNotes = ci;
                            }
                        }
                        break;
                    }
                }

                // Backward-compatible fallback for legacy 10-column sheets without recognized headers
                if (colCode < 0 && colName < 0 && colHasClo < 0 && colLegacyStatus < 0) {
                    colId = 0;
                    colCode = 1;
                    colName = 2;
                    colLegacyStatus = 5;
                    colTotalClos = 6;
                    colAssessedClos = 7;
                    colMethod = 8;
                    colEvaluatedBy = 9;
                }

                boolean strictHasCloMode = colHasClo >= 0;

                for (int rowIdx = headerRowIdx + 1; rowIdx <= sheet.getLastRowNum(); rowIdx++) {
                    Row row = sheet.getRow(rowIdx);
                    if (row == null) continue;

                    String rawId           = colId >= 0 ? formatter.formatCellValue(row.getCell(colId)).trim() : "";
                    String courseCode      = colCode >= 0 ? formatter.formatCellValue(row.getCell(colCode)).trim() : "";
                    String courseName      = colName >= 0 ? formatter.formatCellValue(row.getCell(colName)).trim() : "";
                    String rawProgram      = colProgram >= 0 ? formatter.formatCellValue(row.getCell(colProgram)).trim() : "";
                    String rawStatus       = strictHasCloMode
                            ? formatter.formatCellValue(row.getCell(colHasClo)).trim()
                            : (colLegacyStatus >= 0 ? formatter.formatCellValue(row.getCell(colLegacyStatus)).trim() : "");
                    String rawTotalClos    = colTotalClos >= 0 ? formatter.formatCellValue(row.getCell(colTotalClos)).trim() : "";
                    String rawAssessedClos = colAssessedClos >= 0 ? formatter.formatCellValue(row.getCell(colAssessedClos)).trim() : "";
                    String method          = colMethod >= 0 ? formatter.formatCellValue(row.getCell(colMethod)).trim() : "";
                    String evaluatedBy     = colEvaluatedBy >= 0 ? formatter.formatCellValue(row.getCell(colEvaluatedBy)).trim() : "";
                    String notes           = colNotes >= 0 ? formatter.formatCellValue(row.getCell(colNotes)).trim() : "";

                    if (rawId.isEmpty() && courseCode.isEmpty() && courseName.isEmpty()
                            && rawProgram.isEmpty() && rawStatus.isEmpty()) {
                        continue;
                    }

                    boolean isFullyAssessed = false;
                    Integer totalClos = null;
                    Integer assessedClos = null;

                    if (strictHasCloMode) {
                        String stAscii = stripAccentsUpper(rawStatus);
                        if ("CO".equals(stAscii)) {
                            isFullyAssessed = true;
                        } else if ("KHONG".equals(stAscii)) {
                            isFullyAssessed = false;
                        } else {
                            int excelRow = rowIdx + 1;
                            if (rawStatus.isEmpty()) {
                                validationErrors.add("Dòng " + excelRow + ": Thiếu giá trị ở cột \"Có đánh giá CLO\". Vui lòng chọn \"Có\" hoặc \"Không\".");
                            } else {
                                validationErrors.add("Dòng " + excelRow + ": Giá trị \"" + rawStatus
                                        + "\" ở cột \"Có đánh giá CLO\" không hợp lệ. Chỉ chấp nhận \"Có\" hoặc \"Không\".");
                            }
                            continue;
                        }
                    } else {
                        if (!rawTotalClos.isEmpty()) {
                            try { totalClos = Integer.parseInt(rawTotalClos); } catch (NumberFormatException ignored) {}
                        }
                        if (!rawAssessedClos.isEmpty()) {
                            try { assessedClos = Integer.parseInt(rawAssessedClos); } catch (NumberFormatException ignored) {}
                        }

                        String stUpper = rawStatus.toUpperCase();
                        if (stUpper.contains("DAY DU") || stUpper.contains("ĐẦY ĐỦ") || stUpper.contains("YES") ||
                            stUpper.contains("DAT") || stUpper.contains("ĐẠT") || stUpper.equals("1") || stUpper.equals("TRUE")) {
                            isFullyAssessed = true;
                        } else if (totalClos != null && assessedClos != null && totalClos > 0 && assessedClos >= totalClos) {
                            isFullyAssessed = true;
                        }
                    }

                    Long resolvedCourseId = null;
                    if (!rawId.isEmpty()) {
                        try {
                            long parsedId = Long.parseLong(rawId);
                            if (existingCourseIdMap.containsKey(parsedId)) {
                                resolvedCourseId = parsedId;
                            }
                        } catch (NumberFormatException ignored) {}
                    }
                    if (resolvedCourseId == null && !courseCode.isEmpty()) {
                        resolvedCourseId = codeToCourseIdMap.get(courseCode.toUpperCase());
                    }
                    if (resolvedCourseId == null && !courseName.isEmpty()) {
                        List<Long> matched = jdbcTemplate.queryForList(
                            "SELECT TOP 1 id FROM dbo.courses WHERE course_name = ?", Long.class, courseName
                        );
                        if (!matched.isEmpty()) resolvedCourseId = matched.get(0);
                    }
                    if (resolvedCourseId == null) continue;

                    if (isFullyAssessed) fullyAssessedCount++;
                    else if (assessedClos != null && assessedClos > 0) partiallyAssessedCount++;
                    else unassessedCount++;

                    Map<String, Object> rowMap = new HashMap<>();
                    rowMap.put("courseId", resolvedCourseId);
                    rowMap.put("courseCode", courseCode);
                    rowMap.put("courseName", courseName);
                    rowMap.put("isFullyAssessed", isFullyAssessed);
                    rowMap.put("totalClos", totalClos);
                    rowMap.put("assessedClos", assessedClos);
                    rowMap.put("method", method.isEmpty() ? null : method);
                    rowMap.put("evaluatedBy", evaluatedBy.isEmpty() ? null : evaluatedBy);
                    rowMap.put("notes", notes.isEmpty() ? null : notes);
                    rowsToInsert.add(rowMap);

                    if (previewRows.length() < 200) {
                        JSONObject pr = new JSONObject();
                        pr.put("courseId", resolvedCourseId);
                        pr.put("courseCode", courseCode);
                        pr.put("courseName", courseName);
                        pr.put("isFullyAssessed", isFullyAssessed);
                        pr.put("totalClos", totalClos != null ? totalClos : 0);
                        pr.put("assessedClos", assessedClos != null ? assessedClos : 0);
                        pr.put("assessmentMethod", method);
                        pr.put("evaluatedBy", evaluatedBy);
                        pr.put("notes", notes);
                        previewRows.put(pr);
                    }
                }
            }

            if (!validationErrors.isEmpty()) {
                result.put("status", "ERROR");
                result.put("message", String.join(" ", validationErrors));
                result.put("errors", new JSONArray(validationErrors));
                return ResponseEntity.badRequest().body(result.toString());
            }

            if (batchLedgerService != null) {
                return handleMultiBatchLongFormUploadT106(
                        normalizedPeriod, totalCurriculumCourses, rowsToInsert, fileBytes, originalFilename,
                        uploadedBy, uploadedByName, requestedMode, targetBatchId, batchLabel,
                        sourceOrgId, sourceOrgName, duplicateStrategy, sharedDenominator, dryRun, confirmWarnings
                );
            }

            UUID batchId = UUID.randomUUID();
            jdbcTemplate.update(
                "DELETE FROM dbo.kpi_t106_clo_assessment_data WHERE period_code = ? OR period_code = ?",
                normalizedPeriod, periodCode
            );

            if (!rowsToInsert.isEmpty()) {
                insertCloRowsBatch(normalizedPeriod, rowsToInsert, uploadedBy, batchId.toString());
            }

            int denominator = Math.max(totalCurriculumCourses, rowsToInsert.size());
            double ratio = denominator > 0
                ? Math.round((fullyAssessedCount * 100.0 / denominator) * 100.0) / 100.0
                : 0.0;

            result.put("status", "SUCCESS");
            result.put("period_code", normalizedPeriod);
            result.put("batch_id", batchId.toString());
            result.put("total_courses", denominator);
            result.put("total_evaluated", rowsToInsert.size());
            result.put("fully_assessed", fullyAssessedCount);
            result.put("partially_assessed", partiallyAssessedCount);
            result.put("unassessed", denominator - fullyAssessedCount);
            result.put("ratio", ratio);
            result.put("rows", previewRows);
            result.put("message", "Da xu ly danh gia CLO cho " + rowsToInsert.size() + " hoc phan. Day du: " +
                fullyAssessedCount + "/" + denominator + " (" + ratio + "%).");

            return ResponseEntity.ok(result.toString());

        } catch (Exception e) {
            log.error("Error processing T1.06 long-form Excel upload", e);
            result.put("status", "ERROR");
            result.put("message", "Loi xu ly file Excel: " + e.getMessage());
            return ResponseEntity.badRequest().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 4. POST /kpi/t106/save & POST /kpi/t106/manual-summary
    // -------------------------------------------------------------------------
    @PostMapping({ "/save", "/manual-summary" })
    public ResponseEntity<String> saveCloData(
            @RequestBody String payload,
            @RequestParam(value = "long_form", defaultValue = "false") boolean longForm) {
        try {
            JSONObject body = new JSONObject(payload != null && !payload.isBlank() ? payload : "{}");
            boolean useLongForm = LONG_FORM || longForm || body.optBoolean("long_form", false);
            if (useLongForm) {
                if (body.has("items")) {
                    return saveLongFormItems(body);
                }
                return saveLongFormManualSummary(body);
            }
            return saveShortSummary(body);
        } catch (Exception e) {
            log.error("Error saving T1.06 data", e);
            JSONObject res = new JSONObject();
            res.put("status", "ERROR");
            res.put("message", "Lỗi lưu số liệu T1.06: " + e.getMessage());
            return ResponseEntity.badRequest().body(res.toString());
        }
    }

    private ResponseEntity<String> saveShortSummary(JSONObject body) {
        JSONObject res = new JSONObject();
        try {
            String rawPeriod = body.optString("period", "").trim();
            if (rawPeriod.isEmpty()) {
                rawPeriod = body.optString("period_code", "TERM_2025-2026_HK1").trim();
            }
            String periodCode = normalizeTermPeriod(rawPeriod, "TERM_2025-2026_HK1");
            String[] parts = extractSemesterAndYear(periodCode);

            Integer assessed = extractOptionalInt(body, "assessed_courses", "fully_assessed");
            Integer total = extractOptionalInt(body, "total_courses");

            if (total == null || assessed == null || total <= 0 || assessed < 0 || assessed > total) {
                res.put("status", "ERROR");
                res.put("message", "Số liệu T1.06 không hợp lệ: Tổng học phần > 0 và 0 ≤ Số học phần có CLO đánh giá ≤ Tổng học phần.");
                return ResponseEntity.badRequest().body(res.toString());
            }

            double ratio = Math.round(((double) assessed / total) * 10000.0) / 100.0;

            CloSummaryRecord rec = new CloSummaryRecord();
            rec.periodCode = periodCode;
            rec.semester = parts[0];
            rec.schoolYear = parts[1];
            rec.assessedCourses = assessed;
            rec.totalCourses = total;
            rec.ratio = ratio;

            String customNotes = body.optString("notes", "").trim();
            String calcNote = !customNotes.isEmpty() ? customNotes : buildShortCalcNote(rec, null);
            Integer updatedBy = extractOptionalInt(body, "uploaded_by", "updated_by");

            upsertShortSummaryRecord(rec, "MANUAL_SUMMARY", calcNote, updatedBy);
            syncToKpiDataPoints(periodCode, ratio, calcNote, "MANUAL_SUMMARY");
            invalidateKpiCache();

            JSONObject responsePayload = buildShortDataResponse(periodCode);
            responsePayload.put("status", "SUCCESS");
            responsePayload.put("message", "Đã lưu và đồng bộ số liệu KPI T1.06 thành công.");
            return ResponseEntity.ok(responsePayload.toString());
        } catch (Exception e) {
            log.error("Error saving T1.06 short summary", e);
            res.put("status", "ERROR");
            res.put("message", "Lỗi lưu số liệu T1.06: " + e.getMessage());
            return ResponseEntity.badRequest().body(res.toString());
        }
    }

    private ResponseEntity<String> saveLongFormItems(JSONObject json) {
        JSONObject result = new JSONObject();
        try {
            String rawPeriod = json.optString("period_code", "SEMESTER_1_2025-2026");
            String normalizedPeriod = normalizePeriod(rawPeriod);
            Integer uploadedBy = json.has("uploaded_by") && !json.isNull("uploaded_by") ? json.getInt("uploaded_by") : null;
            JSONArray items = json.optJSONArray("items");

            if (items == null || items.length() == 0) {
                result.put("status", "ERROR");
                result.put("message", "Danh sach hoc phan danh gia khong duoc trong.");
                return ResponseEntity.badRequest().body(result.toString());
            }

            UUID batchId = UUID.randomUUID();

            jdbcTemplate.update(
                "DELETE FROM dbo.kpi_t106_clo_assessment_data WHERE period_code = ? OR period_code = ?",
                normalizedPeriod, rawPeriod
            );

            int fullyAssessed = 0;
            String insertSql = "INSERT INTO dbo.kpi_t106_clo_assessment_data " +
                "(period_code, course_id, is_fully_assessed, total_clos, assessed_clos, assessment_method, evaluated_by, notes, uploaded_by, batch_id) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

            for (int i = 0; i < items.length(); i++) {
                JSONObject it = items.getJSONObject(i);
                long courseId = it.getLong("courseId");
                boolean isFull = it.optBoolean("isFullyAssessed", true);
                if (isFull) fullyAssessed++;

                Integer totalClos = it.has("totalClos") && !it.isNull("totalClos") ? it.getInt("totalClos") : null;
                Integer assessedClos = it.has("assessedClos") && !it.isNull("assessedClos") ? it.getInt("assessedClos") : null;
                String method = it.optString("assessmentMethod", null);
                String evaluatedBy = it.optString("evaluatedBy", null);
                String notes = it.optString("notes", null);

                jdbcTemplate.update(insertSql, ps -> {
                    ps.setString(1, normalizedPeriod);
                    ps.setLong(2, courseId);
                    ps.setBoolean(3, isFull);

                    if (totalClos != null) ps.setInt(4, totalClos);
                    else ps.setNull(4, Types.INTEGER);

                    if (assessedClos != null) ps.setInt(5, assessedClos);
                    else ps.setNull(5, Types.INTEGER);

                    if (method != null && !method.isEmpty()) ps.setNString(6, method);
                    else ps.setNull(6, Types.NVARCHAR);

                    if (evaluatedBy != null && !evaluatedBy.isEmpty()) ps.setNString(7, evaluatedBy);
                    else ps.setNull(7, Types.NVARCHAR);

                    if (notes != null && !notes.isEmpty()) ps.setNString(8, notes);
                    else ps.setNull(8, Types.NVARCHAR);

                    if (uploadedBy != null) ps.setInt(9, uploadedBy);
                    else ps.setNull(9, Types.INTEGER);

                    ps.setString(10, batchId.toString());
                });
            }

            Integer totalCurriculumCourses = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM dbo.courses", Integer.class);
            if (totalCurriculumCourses == null) totalCurriculumCourses = items.length();

            int denominator = Math.max(totalCurriculumCourses, items.length());
            double ratio = denominator > 0
                ? Math.round((fullyAssessed * 100.0 / denominator) * 100.0) / 100.0
                : 0.0;

            result.put("status", "SUCCESS");
            result.put("period_code", normalizedPeriod);
            result.put("batch_id", batchId.toString());
            result.put("total_courses", denominator);
            result.put("fully_assessed", fullyAssessed);
            result.put("ratio", ratio);
            result.put("message", "Da luu thong tin danh gia CLO cho " + items.length() + " hoc phan thanh cong.");

            return ResponseEntity.ok(result.toString());
        } catch (Exception e) {
            log.error("Error saving T1.06 long-form CLO assessment data", e);
            result.put("status", "ERROR");
            result.put("message", e.getMessage());
            return ResponseEntity.badRequest().body(result.toString());
        }
    }

    private ResponseEntity<String> saveLongFormManualSummary(JSONObject json) {
        JSONObject result = new JSONObject();
        try {
            String rawPeriod = json.optString("period_code", "SEMESTER_1_2025-2026");
            String normalizedPeriod = normalizePeriod(rawPeriod);
            int fullyAssessed = json.optInt("fully_assessed", 0);
            Integer customTotal = json.has("total_courses") && !json.isNull("total_courses") ? json.getInt("total_courses") : null;
            Integer uploadedBy = json.has("uploaded_by") && !json.isNull("uploaded_by") ? json.getInt("uploaded_by") : null;
            String note = json.optString("notes", "Kê khai thủ công số lượng học phần đánh giá CLO");

            List<Long> allCourseIds = jdbcTemplate.queryForList("SELECT id FROM dbo.courses ORDER BY id ASC", Long.class);
            int totalCourses = customTotal != null && customTotal > 0 ? customTotal : (allCourseIds.isEmpty() ? 2854 : allCourseIds.size());
            if (fullyAssessed < 0) fullyAssessed = 0;
            if (fullyAssessed > totalCourses) fullyAssessed = totalCourses;

            UUID batchId = UUID.randomUUID();

            jdbcTemplate.update(
                "DELETE FROM dbo.kpi_t106_clo_assessment_data WHERE period_code = ? OR period_code = ?",
                normalizedPeriod, rawPeriod
            );

            if (!allCourseIds.isEmpty()) {
                final int finalFully = fullyAssessed;
                String insertSql = "INSERT INTO dbo.kpi_t106_clo_assessment_data " +
                    "(period_code, course_id, is_fully_assessed, total_clos, assessed_clos, assessment_method, evaluated_by, notes, uploaded_by, batch_id) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

                jdbcTemplate.batchUpdate(insertSql, new BatchPreparedStatementSetter() {
                    @Override
                    public void setValues(PreparedStatement ps, int i) throws SQLException {
                        Long cId = allCourseIds.get(i);
                        boolean isFull = i < finalFully;
                        ps.setString(1, normalizedPeriod);
                        ps.setLong(2, cId);
                        ps.setBoolean(3, isFull);
                        ps.setInt(4, 4);
                        ps.setInt(5, isFull ? 4 : 0);
                        ps.setNString(6, isFull ? "Kê khai hoàn thành CLO" : null);
                        ps.setNull(7, Types.NVARCHAR);
                        ps.setNString(8, note);
                        if (uploadedBy != null) ps.setInt(9, uploadedBy);
                        else ps.setNull(9, Types.INTEGER);
                        ps.setString(10, batchId.toString());
                    }

                    @Override
                    public int getBatchSize() {
                        return allCourseIds.size();
                    }
                });
            }

            int denominator = Math.max(totalCourses, 1);
            double ratio = Math.round((fullyAssessed * 100.0 / denominator) * 100.0) / 100.0;

            result.put("status", "SUCCESS");
            result.put("period_code", normalizedPeriod);
            result.put("batch_id", batchId.toString());
            result.put("total_courses", totalCourses);
            result.put("fully_assessed", fullyAssessed);
            result.put("unassessed", Math.max(0, totalCourses - fullyAssessed));
            result.put("ratio", ratio);
            result.put("message", "Đã lưu số lượng học phần đánh giá CLO: " + fullyAssessed + "/" + totalCourses + " (" + ratio + "%).");

            return ResponseEntity.ok(result.toString());
        } catch (Exception e) {
            log.error("Error saving long-form manual summary for T1.06", e);
            result.put("status", "ERROR");
            result.put("message", e.getMessage());
            return ResponseEntity.badRequest().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 5. GET /kpi/t106/data
    // -------------------------------------------------------------------------
    @GetMapping("/data")
    public ResponseEntity<String> getCloAssessmentData(
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "raw_period", required = false) String rawPeriodParam,
            @RequestParam(value = "long_form", defaultValue = "false") boolean longForm) {

        boolean useLongForm = LONG_FORM || longForm;
        if (useLongForm) {
            String effective = (period != null && !period.isBlank())
                    ? period
                    : (rawPeriodParam != null && !rawPeriodParam.isBlank() ? rawPeriodParam : "SEMESTER_1_2025-2026");
            return getLongFormData(effective);
        }

        try {
            String effectivePeriod = (period != null && !period.isBlank()) ? period : rawPeriodParam;
            String targetPeriod = normalizeTermPeriod(effectivePeriod, "TERM_2025-2026_HK1");
            JSONObject res = buildShortDataResponse(targetPeriod);
            res.put("status", "SUCCESS");
            return ResponseEntity.ok(res.toString());
        } catch (Exception e) {
            log.error("Error retrieving T1.06 short-form data", e);
            return ResponseEntity.internalServerError()
                    .body("{\"status\":\"ERROR\",\"message\":\"" + e.getMessage() + "\"}");
        }
    }

    private ResponseEntity<String> getLongFormData(String period) {
        JSONObject result = new JSONObject();
        try {
            String normalizedPeriod = normalizePeriod(period);

            String sql =
                "SELECT a.id, a.period_code, a.course_id, " +
                "       COALESCE(NULLIF(RTRIM(LTRIM(c.course_code)), ''), CONCAT('HP', RIGHT(CONCAT('0000', c.id), 5))) AS course_code, " +
                "       c.course_name, c.credits, " +
                "       p.id AS program_id, p.code AS program_code, p.name AS program_name, " +
                "       a.is_fully_assessed, a.total_clos, a.assessed_clos, a.assessment_method, " +
                "       a.evaluated_by, a.notes, a.uploaded_by, a.uploaded_at, a.batch_id " +
                "FROM dbo.kpi_t106_clo_assessment_data a " +
                "INNER JOIN dbo.courses c ON a.course_id = c.id " +
                "LEFT JOIN dbo.training_programs p ON c.program_id = p.id " +
                "WHERE a.period_code = ? OR a.period_code = ? " +
                "ORDER BY p.code, c.course_name";

            List<KpiBatchLedgerService.BatchRecord> activeLedgerBatches = Collections.emptyList();
            if (batchLedgerService != null) {
                ensureLegacySeededLongT106(normalizedPeriod);
                activeLedgerBatches = batchLedgerService.appendBatchFieldsToDataResponse(
                        result, "T1.06", normalizedPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG
                );
            }

            List<String> activeIds = KpiBatchLedgerService.extractActiveBatchIds(activeLedgerBatches);
            List<Map<String, Object>> rows;
            if (batchLedgerService != null && !activeIds.isEmpty()) {
                String activeSql = sql.replace(
                        "WHERE a.period_code = ? OR a.period_code = ?",
                        "WHERE (a.period_code = ? OR a.period_code = ?) AND a.batch_id IN ("
                                + KpiBatchLedgerService.buildInPlaceholders(activeIds.size()) + ")"
                );
                Object[] args = new Object[activeIds.size() + 2];
                args[0] = normalizedPeriod;
                args[1] = period;
                for (int i = 0; i < activeIds.size(); i++) args[i + 2] = activeIds.get(i);
                rows = jdbcTemplate.queryForList(activeSql, args);
            } else if (batchLedgerService != null && activeIds.isEmpty() && !result.optJSONArray("archived_batches").isEmpty()) {
                rows = Collections.emptyList();
            } else {
                rows = jdbcTemplate.queryForList(sql, normalizedPeriod, period);
            }

            if (rows.isEmpty()) {
                Matcher syM = Pattern.compile("(20\\d\\d)[-_](20\\d\\d)").matcher(period);
                if (syM.find()) {
                    String syPattern = "%" + syM.group(1) + "-" + syM.group(2) + "%";
                    String sySql = sql.replace("WHERE a.period_code = ? OR a.period_code = ?", "WHERE a.period_code LIKE ?");
                    rows = jdbcTemplate.queryForList(sySql, syPattern);
                }
            }

            if (rows.isEmpty()) {
                String latestSql = "SELECT TOP 1 period_code FROM dbo.kpi_t106_clo_assessment_data ORDER BY id DESC";
                List<String> latestPeriods = jdbcTemplate.queryForList(latestSql, String.class);
                if (!latestPeriods.isEmpty()) {
                    rows = jdbcTemplate.queryForList(sql, latestPeriods.get(0), latestPeriods.get(0));
                }
            }

            Integer totalCurriculumCourses = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM dbo.courses", Integer.class);
            if (totalCurriculumCourses == null) totalCurriculumCourses = rows.size();

            int fullyAssessed = 0;
            int partiallyAssessed = 0;

            JSONArray arr = new JSONArray();
            for (Map<String, Object> r : rows) {
                JSONObject obj = new JSONObject();
                obj.put("id", r.get("id"));
                obj.put("periodCode", r.get("period_code"));
                obj.put("courseId", r.get("course_id"));
                obj.put("courseCode", r.get("course_code") != null ? r.get("course_code").toString() : "");
                obj.put("courseName", r.get("course_name") != null ? r.get("course_name").toString() : "");
                obj.put("credits", r.get("credits") != null ? r.get("credits") : 0);
                obj.put("programId", r.get("program_id"));
                obj.put("programCode", r.get("program_code") != null ? r.get("program_code").toString() : "");
                obj.put("programName", r.get("program_name") != null ? r.get("program_name").toString() : "");

                boolean isFull = Boolean.TRUE.equals(r.get("is_fully_assessed"));
                obj.put("isFullyAssessed", isFull);

                Integer tClos = r.get("total_clos") != null ? (Integer) r.get("total_clos") : null;
                Integer aClos = r.get("assessed_clos") != null ? (Integer) r.get("assessed_clos") : null;
                obj.put("totalClos", tClos != null ? tClos : 0);
                obj.put("assessedClos", aClos != null ? aClos : 0);
                obj.put("assessmentMethod", r.get("assessment_method") != null ? r.get("assessment_method").toString() : "");
                obj.put("evaluatedBy", r.get("evaluated_by") != null ? r.get("evaluated_by").toString() : "");
                obj.put("notes", r.get("notes") != null ? r.get("notes").toString() : "");
                obj.put("uploadedAt", r.get("uploaded_at") != null ? r.get("uploaded_at").toString() : "");
                obj.put("batchId", r.get("batch_id") != null ? r.get("batch_id").toString() : "");

                if (isFull) fullyAssessed++;
                else if (aClos != null && aClos > 0) partiallyAssessed++;

                arr.put(obj);
            }

            int denominator = Math.max(totalCurriculumCourses, rows.size());
            double ratio = denominator > 0
                ? Math.round((fullyAssessed * 100.0 / denominator) * 100.0) / 100.0
                : 0.0;

            result.put("status", "SUCCESS");
            result.put("period_code", normalizedPeriod);
            result.put("total_curriculum_courses", denominator);
            result.put("total_evaluated", rows.size());
            result.put("fully_assessed", fullyAssessed);
            result.put("partially_assessed", partiallyAssessed);
            result.put("unassessed", denominator - fullyAssessed);
            result.put("ratio", ratio);
            result.put("rows", arr);
            result.put("data", arr);

            return ResponseEntity.ok(result.toString());

        } catch (Exception e) {
            log.error("Error fetching T1.06 long-form data for period {}", period, e);
            result.put("status", "ERROR");
            result.put("message", e.getMessage());
            return ResponseEntity.badRequest().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 6. GET /kpi/t106/ratio
    // -------------------------------------------------------------------------
    @GetMapping("/ratio")
    public ResponseEntity<String> getCloAssessmentRatio(
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "long_form", defaultValue = "false") boolean longForm) {

        boolean useLongForm = LONG_FORM || longForm;
        if (useLongForm) {
            return getLongFormRatio(period != null && !period.isBlank() ? period : "SEMESTER_1_2025-2026");
        }

        try {
            String normPeriod = normalizeTermPeriod(period, "TERM_2025-2026_HK1");
            String legacyPeriod = toLegacySemesterCode(normPeriod);
            String rawPeriod = period != null ? period.trim() : normPeriod;

            List<Map<String, Object>> summaries = jdbcTemplate.queryForList(
                    "SELECT TOP 1 total_courses, assessed_courses, ratio FROM dbo.kpi_t106_clo_summary " +
                            "WHERE period_code = ? OR period_code = ? OR period_code = ? ORDER BY updated_at DESC",
                    normPeriod, legacyPeriod, rawPeriod);

            int assessedCount = 0;
            int totalCourses = 0;
            double ratio = 0.0;

            if (!summaries.isEmpty()) {
                Map<String, Object> sm = summaries.get(0);
                totalCourses = sm.get("total_courses") != null ? ((Number) sm.get("total_courses")).intValue() : 0;
                assessedCount = sm.get("assessed_courses") != null ? ((Number) sm.get("assessed_courses")).intValue() : 0;
                ratio = sm.get("ratio") != null ? ((Number) sm.get("ratio")).doubleValue() : 0.0;
            }

            JSONObject res = new JSONObject();
            res.put("status", "SUCCESS");
            res.put("period_code", normPeriod);
            res.put("total_courses", totalCourses);
            res.put("assessed_courses", assessedCount);
            res.put("fully_assessed", assessedCount);
            res.put("ratio", ratio);

            return ResponseEntity.ok(res.toString());
        } catch (Exception e) {
            log.error("Error retrieving T1.06 short-form ratio", e);
            return ResponseEntity.internalServerError()
                    .body("{\"status\":\"ERROR\",\"message\":\"" + e.getMessage() + "\"}");
        }
    }

    private ResponseEntity<String> getLongFormRatio(String period) {
        JSONObject result = new JSONObject();
        try {
            String normalizedPeriod = normalizePeriod(period);

            Integer fullyAssessed = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM dbo.kpi_t106_clo_assessment_data " +
                "WHERE (period_code = ? OR period_code = ?) AND is_fully_assessed = 1",
                Integer.class, normalizedPeriod, period
            );
            if (fullyAssessed == null) fullyAssessed = 0;

            Integer evaluatedCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM dbo.kpi_t106_clo_assessment_data " +
                "WHERE period_code = ? OR period_code = ?",
                Integer.class, normalizedPeriod, period
            );
            if (evaluatedCount == null) evaluatedCount = 0;

            if (evaluatedCount == 0) {
                Matcher syM = Pattern.compile("(20\\d\\d)[-_](20\\d\\d)").matcher(period);
                if (syM.find()) {
                    String syPattern = "%" + syM.group(1) + "-" + syM.group(2) + "%";
                    fullyAssessed = jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM dbo.kpi_t106_clo_assessment_data WHERE period_code LIKE ? AND is_fully_assessed = 1",
                        Integer.class, syPattern
                    );
                    if (fullyAssessed == null) fullyAssessed = 0;

                    evaluatedCount = jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM dbo.kpi_t106_clo_assessment_data WHERE period_code LIKE ?",
                        Integer.class, syPattern
                    );
                    if (evaluatedCount == null) evaluatedCount = 0;
                }
            }

            if (evaluatedCount == 0) {
                String latestSql = "SELECT TOP 1 period_code FROM dbo.kpi_t106_clo_assessment_data ORDER BY id DESC";
                List<String> latestPeriods = jdbcTemplate.queryForList(latestSql, String.class);
                if (!latestPeriods.isEmpty()) {
                    String lp = latestPeriods.get(0);
                    fullyAssessed = jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM dbo.kpi_t106_clo_assessment_data WHERE period_code = ? AND is_fully_assessed = 1",
                        Integer.class, lp
                    );
                    if (fullyAssessed == null) fullyAssessed = 0;

                    evaluatedCount = jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM dbo.kpi_t106_clo_assessment_data WHERE period_code = ?",
                        Integer.class, lp
                    );
                    if (evaluatedCount == null) evaluatedCount = 0;
                }
            }

            Integer totalCurriculumCourses = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM dbo.courses", Integer.class);
            if (totalCurriculumCourses == null) totalCurriculumCourses = evaluatedCount;

            int denominator = Math.max(totalCurriculumCourses, evaluatedCount);
            double ratio = denominator > 0
                ? Math.round((fullyAssessed * 100.0 / denominator) * 100.0) / 100.0
                : 0.0;

            result.put("status", evaluatedCount > 0 ? "SUCCESS" : "EMPTY");
            result.put("period_code", normalizedPeriod);
            result.put("total_courses", denominator);
            result.put("total_evaluated", evaluatedCount);
            result.put("fully_assessed", fullyAssessed);
            result.put("ratio", ratio);
            if (evaluatedCount == 0) {
                result.put("message", "Chua co du lieu danh gia CLO cho ky " + period);
            }

            return ResponseEntity.ok(result.toString());

        } catch (Exception e) {
            log.error("Error calculating T1.06 long-form ratio for period {}", period, e);
            result.put("status", "ERROR");
            result.put("message", e.getMessage());
            return ResponseEntity.badRequest().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 7. DELETE /kpi/t106/data
    // -------------------------------------------------------------------------
    @DeleteMapping("/data")
    public ResponseEntity<String> deleteCloAssessmentData(
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "long_form", defaultValue = "false") boolean longForm,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {

        boolean useLongForm = LONG_FORM || longForm;
        JSONObject result = new JSONObject();
        try {
            String normPeriod = normalizeTermPeriod(period, "TERM_2025-2026_HK1");
            String legacyPeriod = toLegacySemesterCode(normPeriod);
            String rawPeriod = period != null ? period.trim() : normPeriod;

            if (useLongForm && batchLedgerService != null) {
                String lp = normalizePeriod(period != null ? period : normPeriod);
                if (batchLedgerService.isPeriodApproved("T1.06", lp)) {
                    return KpiBatchLedgerService.buildPeriodApprovedResponse("T1.06", lp);
                }
                ensureLegacySeededLongT106(lp);
                batchLedgerService.deleteAllBatches(
                        "T1.06", lp, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                        KpiShortFormController.ShortShape.RATIO, actorId, actorName,
                        "Xóa toàn bộ các đợt dữ liệu T1.06 trong kỳ"
                );
                jdbcTemplate.update(
                    "DELETE FROM dbo.kpi_t106_clo_summary WHERE period_code = ? OR period_code = ? OR period_code = ?",
                    normPeriod, legacyPeriod, rawPeriod
                );
                return getLongFormData(lp);
            }

            int rowsDeleted = 0;
            if (useLongForm) {
                rowsDeleted += jdbcTemplate.update(
                    "DELETE FROM dbo.kpi_t106_clo_assessment_data WHERE period_code = ? OR period_code = ? OR period_code = ?",
                    legacyPeriod, normPeriod, rawPeriod
                );
            }
            rowsDeleted += jdbcTemplate.update(
                "DELETE FROM dbo.kpi_t106_clo_summary WHERE period_code = ? OR period_code = ? OR period_code = ?",
                normPeriod, legacyPeriod, rawPeriod
            );

            result.put("status", "SUCCESS");
            result.put("rows_deleted", rowsDeleted);
            result.put("message", "Đã xóa dữ liệu T1.06 cho kỳ " + normPeriod);
            return ResponseEntity.ok(result.toString());

        } catch (Exception e) {
            log.error("Error deleting T1.06 data for period {}", period, e);
            result.put("status", "ERROR");
            result.put("message", e.getMessage());
            return ResponseEntity.badRequest().body(result.toString());
        }
    }

    // -------------------------------------------------------------------------
    // 7b. V109 Multi-Batch Lifecycle Endpoints for T1.06 Long-Form
    // -------------------------------------------------------------------------
    @DeleteMapping(value = "/batches/{batchId}", produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> deleteSingleBatchT106(
            @PathVariable("batchId") String batchId,
            @RequestParam("period") String period,
            @RequestParam(value = "actor_id", required = false) Integer actorId,
            @RequestParam(value = "actor_name", required = false) String actorName) {
        if (batchLedgerService == null) {
            return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        }
        String lp = normalizePeriod(period);
        if (batchLedgerService.isPeriodApproved("T1.06", lp)) {
            return KpiBatchLedgerService.buildPeriodApprovedResponse("T1.06", lp);
        }
        ensureLegacySeededLongT106(lp);
        KpiBatchLedgerService.MutationOutcome outcome = batchLedgerService.deleteBatch(
                "T1.06", lp, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                KpiShortFormController.ShortShape.RATIO, batchId, actorId, actorName, null
        );
        if (outcome.error != null) {
            return ResponseEntity.status(404).body(new JSONObject().put("status", "ERROR").put("message", outcome.error).toString());
        }
        return getLongFormData(lp);
    }

    @PatchMapping(value = "/batches/{batchId}", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> renameBatchT106(
            @PathVariable("batchId") String batchId,
            @RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) {
            return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        }
        String lp = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : "");
        String label = body != null && body.get("batch_label") != null ? String.valueOf(body.get("batch_label")) : null;
        String notes = body != null && body.get("notes") != null ? String.valueOf(body.get("notes")) : null;
        boolean ok = batchLedgerService.updateBatchMetadata("T1.06", lp, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, batchId, label, notes);
        if (!ok) {
            return ResponseEntity.status(404).body(new JSONObject().put("status", "ERROR").put("message", "Không tìm thấy đợt dữ liệu.").toString());
        }
        return getLongFormData(lp);
    }

    @PostMapping(value = "/batches/restore", consumes = MediaType.APPLICATION_JSON_VALUE, produces = "application/json;charset=UTF-8")
    public ResponseEntity<String> restoreBatchT106(@RequestBody Map<String, Object> body) {
        if (batchLedgerService == null) {
            return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", "Batch ledger chưa sẵn sàng.").toString());
        }
        String lp = normalizePeriod(body != null && body.get("period") != null ? String.valueOf(body.get("period")) : "");
        if (batchLedgerService.isPeriodApproved("T1.06", lp)) {
            return KpiBatchLedgerService.buildPeriodApprovedResponse("T1.06", lp);
        }
        String opId = body != null && body.get("operation_id") != null ? String.valueOf(body.get("operation_id")) : null;
        String batchId = body != null && body.get("batch_id") != null ? String.valueOf(body.get("batch_id")) : null;
        Integer actorId = body != null && body.get("actor_id") instanceof Number ? ((Number) body.get("actor_id")).intValue() : null;
        String actorName = body != null && body.get("actor_name") != null ? String.valueOf(body.get("actor_name")) : null;

        KpiBatchLedgerService.MutationOutcome outcome = batchLedgerService.restoreBatchOrOperation(
                "T1.06", lp, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                KpiShortFormController.ShortShape.RATIO, opId, batchId, actorId, actorName
        );
        if (outcome.error != null) {
            return ResponseEntity.badRequest().body(new JSONObject().put("status", "ERROR").put("message", outcome.error).toString());
        }
        return getLongFormData(lp);
    }

    private void insertCloRowsBatch(String normalizedPeriod, List<Map<String, Object>> rowsToInsert, Integer uploadedBy, String batchIdStr) {
        String insertSql = "INSERT INTO dbo.kpi_t106_clo_assessment_data " +
            "(period_code, course_id, is_fully_assessed, total_clos, assessed_clos, assessment_method, evaluated_by, notes, uploaded_by, batch_id) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        jdbcTemplate.batchUpdate(insertSql, new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                Map<String, Object> r = rowsToInsert.get(i);
                ps.setString(1, normalizedPeriod);
                ps.setLong(2, (Long) r.get("courseId"));
                ps.setBoolean(3, (Boolean) r.get("isFullyAssessed"));
                if (r.get("totalClos") != null) ps.setInt(4, (Integer) r.get("totalClos"));
                else ps.setNull(4, Types.INTEGER);
                if (r.get("assessedClos") != null) ps.setInt(5, (Integer) r.get("assessedClos"));
                else ps.setNull(5, Types.INTEGER);
                if (r.get("method") != null) ps.setNString(6, r.get("method").toString());
                else ps.setNull(6, Types.NVARCHAR);
                if (r.get("evaluatedBy") != null) ps.setNString(7, r.get("evaluatedBy").toString());
                else ps.setNull(7, Types.NVARCHAR);
                if (r.get("notes") != null) ps.setNString(8, r.get("notes").toString());
                else ps.setNull(8, Types.NVARCHAR);
                if (uploadedBy != null) ps.setInt(9, uploadedBy);
                else ps.setNull(9, Types.INTEGER);
                ps.setString(10, batchIdStr);
            }
            @Override
            public int getBatchSize() {
                return rowsToInsert.size();
            }
        });
    }

    private Map<String, Set<String>> loadExistingCourseKeysByBatch(String normalizedPeriod, List<KpiBatchLedgerService.BatchRecord> activeBatches) {
        Map<String, Set<String>> map = new LinkedHashMap<>();
        List<String> ids = KpiBatchLedgerService.extractActiveBatchIds(activeBatches);
        if (ids.isEmpty()) return map;
        String sql = "SELECT batch_id, course_id FROM dbo.kpi_t106_clo_assessment_data "
                + "WHERE period_code = ? AND batch_id IN (" + KpiBatchLedgerService.buildInPlaceholders(ids.size()) + ")";
        Object[] args = new Object[ids.size() + 1];
        args[0] = normalizedPeriod;
        for (int i = 0; i < ids.size(); i++) args[i + 1] = ids.get(i);
        try {
            for (Map<String, Object> r : jdbcTemplate.queryForList(sql, args)) {
                String bId = Objects.toString(r.get("batch_id"), "");
                Object cId = r.get("course_id");
                if (!bId.isEmpty() && cId != null) {
                    map.computeIfAbsent(bId, k -> new HashSet<>()).add("COURSE:" + cId);
                }
            }
        } catch (Exception e) {
            log.debug("loadExistingCourseKeysByBatch notice: {}", e.getMessage());
        }
        return map;
    }

    private void ensureLegacySeededLongT106(String normalizedPeriod) {
        if (batchLedgerService == null) return;
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT TOP 1 batch_id, COUNT(*) AS total_rows, SUM(CASE WHEN is_fully_assessed = 1 THEN 1 ELSE 0 END) AS full_cnt "
                            + "FROM dbo.kpi_t106_clo_assessment_data WHERE period_code = ? GROUP BY batch_id",
                    normalizedPeriod
            );
            if (rows.isEmpty()) return;
            Map<String, Object> r = rows.get(0);
            int fullCnt = r.get("full_cnt") instanceof Number ? ((Number) r.get("full_cnt")).intValue() : 0;
            int totalRows = r.get("total_rows") instanceof Number ? ((Number) r.get("total_rows")).intValue() : 0;
            Integer totalCatalog = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM dbo.courses", Integer.class);
            int den = Math.max(totalCatalog != null ? totalCatalog : 0, Math.max(totalRows, 1));
            double ratio = Math.round((fullCnt * 100.0 / den) * 100.0) / 100.0;
            batchLedgerService.ensureLegacyRosterSeeded(
                    "T1.06", normalizedPeriod, normalizedPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG,
                    Objects.toString(r.get("batch_id"), ""),
                    KpiShortFormController.ShortShape.RATIO,
                    (double) fullCnt, (double) den, ratio, Math.max(totalRows, 1),
                    "EXCEL_UPLOAD", null, "Dữ liệu CLO đã lưu trước đó", null
            );
        } catch (Exception e) {
            log.debug("ensureLegacySeededLongT106 notice: {}", e.getMessage());
        }
    }

    private ResponseEntity<String> handleMultiBatchLongFormUploadT106(
            String normalizedPeriod,
            int totalCurriculumCourses,
            List<Map<String, Object>> rowsToInsert,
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
            boolean sharedDenominator,
            boolean dryRun,
            boolean confirmWarnings) {

        if (!dryRun && batchLedgerService.isPeriodApproved("T1.06", normalizedPeriod)) {
            return KpiBatchLedgerService.buildPeriodApprovedResponse("T1.06", normalizedPeriod);
        }

        ensureLegacySeededLongT106(normalizedPeriod);
        List<KpiBatchLedgerService.BatchRecord> activeBatches = batchLedgerService.listBatches(
                "T1.06", normalizedPeriod, KpiSourcePrecedenceService.PROFILE_DEPT_LONG, false
        );

        boolean skipDuplicates = !"KEEP_NEW".equalsIgnoreCase(duplicateStrategy);
        KpiBatchLedgerService.RosterOverlapResult overlap = null;
        List<Map<String, Object>> effectiveRows = new ArrayList<>(rowsToInsert);

        if (!effectiveRows.isEmpty() && !activeBatches.isEmpty()
                && requestedMode != KpiBatchLedgerService.UploadMode.REPLACE_ALL) {
            Map<String, String> incomingKeys = new LinkedHashMap<>();
            for (Map<String, Object> r : effectiveRows) {
                String k = "COURSE:" + r.get("courseId");
                String label = Objects.toString(r.get("courseCode"), "") + " " + Objects.toString(r.get("courseName"), "");
                incomingKeys.put(k, label.trim());
            }
            Map<String, Set<String>> existingByBatch = loadExistingCourseKeysByBatch(normalizedPeriod, activeBatches);
            String excludeId = requestedMode == KpiBatchLedgerService.UploadMode.REPLACE_BATCH ? targetBatchId : null;
            overlap = KpiBatchLedgerService.detectRosterOverlap(incomingKeys, existingByBatch, activeBatches, excludeId);

            if (overlap.duplicateCount > 0 && skipDuplicates
                    && (requestedMode == null || requestedMode == KpiBatchLedgerService.UploadMode.APPEND)) {
                List<Map<String, Object>> filtered = new ArrayList<>();
                for (Map<String, Object> r : effectiveRows) {
                    if (!overlap.duplicateKeys.contains("COURSE:" + r.get("courseId"))) {
                        filtered.add(r);
                    }
                }
                effectiveRows = filtered;
            }
        }

        int fullyAssessed = 0;
        for (Map<String, Object> r : effectiveRows) {
            if (Boolean.TRUE.equals(r.get("isFullyAssessed"))) fullyAssessed++;
        }
        int denominator = Math.max(totalCurriculumCourses, Math.max(effectiveRows.size(), 1));
        double ratio = Math.round((fullyAssessed * 100.0 / denominator) * 100.0) / 100.0;

        KpiBatchLedgerService.IncomingBatch incoming = new KpiBatchLedgerService.IncomingBatch();
        incoming.kpiCode = "T1.06";
        incoming.periodCode = normalizedPeriod;
        incoming.reportPeriodLabel = normalizedPeriod;
        incoming.inputProfile = KpiSourcePrecedenceService.PROFILE_DEPT_LONG;
        incoming.shortShape = KpiShortFormController.ShortShape.RATIO;
        incoming.numerator = (double) fullyAssessed;
        incoming.denominator = (double) denominator;
        incoming.sharedDenominator = sharedDenominator;
        incoming.computedValue = ratio;
        incoming.rowCount = Math.max(effectiveRows.size(), 1);
        incoming.sourceMode = "EXCEL_UPLOAD";
        incoming.batchLabel = batchLabel;
        incoming.sourceOrgId = sourceOrgId;
        incoming.sourceOrgName = sourceOrgName;
        incoming.fileName = originalFilename;
        incoming.fileSha256 = KpiBatchLedgerService.computeSha256(fileBytes);
        incoming.uploadedBy = uploadedBy;
        incoming.uploadedByName = uploadedByName;

        KpiBatchLedgerService.PreviewReport preview = batchLedgerService.evaluatePreview(
                incoming, requestedMode, targetBatchId, activeBatches
        );
        if (overlap != null && overlap.duplicateCount > 0
                && (requestedMode == null || requestedMode == KpiBatchLedgerService.UploadMode.APPEND)) {
            KpiBatchLedgerService.attachRosterOverlapWarning(preview, overlap, "học phần CLO");
        }

        if (dryRun) {
            return KpiBatchLedgerService.buildPreviewResponse(
                    "T1.06", normalizedPeriod, normalizedPeriod, "%",
                    batchLedgerService.isPeriodApproved("T1.06", normalizedPeriod), preview
            );
        }
        if (preview.requiresModeSelection) {
            return KpiBatchLedgerService.buildModeRequiredResponse(normalizedPeriod, activeBatches.size(), preview);
        }
        if (preview.hasHardErrors()) {
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", preview.hardErrors.get(0).message);
            err.put("preview", KpiBatchLedgerService.previewToJson(preview));
            return ResponseEntity.badRequest().body(err.toString());
        }
        if (preview.hasWarnings() && !confirmWarnings) {
            return KpiBatchLedgerService.buildWarningsConflictResponse(normalizedPeriod, preview);
        }

        List<String> ackCodes = new ArrayList<>();
        for (KpiBatchLedgerService.GuardrailIssue w : preview.warnings) ackCodes.add(w.code);
        KpiBatchLedgerService.CommitOutcome committed = batchLedgerService.commitBatch(
                incoming, preview.effectiveMode, targetBatchId, ackCodes
        );

        if (!effectiveRows.isEmpty()) {
            insertCloRowsBatch(normalizedPeriod, effectiveRows, uploadedBy, committed.createdBatch.batchId);
        }

        ResponseEntity<String> dataResp = getLongFormData(normalizedPeriod);
        JSONObject out = new JSONObject(dataResp.getBody());
        out.put("operation_id", committed.operationId);
        out.put("upload_mode", committed.uploadMode.name());
        out.put("skipped_duplicates", overlap != null && skipDuplicates ? overlap.duplicateCount : 0);
        out.put("message", committed.activeBatches.size() > 1
                ? String.format("Đã cập nhật Đợt #%d cho KPI T1.06 (tổng hợp %d đợt = %.2f%%).",
                    committed.createdBatch.batchNo, committed.activeBatches.size(), out.optDouble("ratio", ratio))
                : String.format("Đã tải lên thành công dữ liệu CLO cho %d học phần.", effectiveRows.size()));
        return ResponseEntity.ok(out.toString());
    }

    // -------------------------------------------------------------------------
    // Short-form persistence, KPI sync & response builders
    // -------------------------------------------------------------------------
    private void upsertShortSummaryRecord(CloSummaryRecord rec, String inputMethod, String calcNote, Integer updatedBy) {
        jdbcTemplate.update(
                "MERGE dbo.kpi_t106_clo_summary AS target " +
                        "USING (SELECT ? AS period_code) AS source ON target.period_code = source.period_code " +
                        "WHEN MATCHED THEN UPDATE SET total_courses = ?, assessed_courses = ?, ratio = ?, input_method = ?, notes = ?, updated_by = ?, updated_at = SYSDATETIME() " +
                        "WHEN NOT MATCHED THEN INSERT (period_code, total_courses, assessed_courses, ratio, input_method, notes, updated_by, updated_at) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?, SYSDATETIME());",
                rec.periodCode, rec.totalCourses, rec.assessedCourses, rec.ratio, inputMethod, calcNote, updatedBy,
                rec.periodCode, rec.totalCourses, rec.assessedCourses, rec.ratio, inputMethod, calcNote, updatedBy);
    }

    private String buildShortCalcNote(CloSummaryRecord rec, String fileName) {
        String prefix = fileName != null
                ? String.format("[Từ tệp \"%s\"]: ", fileName)
                : "[Nhập trực tiếp]: ";
        return String.format(
                "%s%s (%s) có %,d / %,d học phần được đánh giá CLO → Tỷ lệ T1.06: %.2f%%.",
                prefix, rec.semester, rec.schoolYear, rec.assessedCourses, rec.totalCourses, rec.ratio);
    }

    private void syncToKpiDataPoints(String periodCode, double actualValue, String notes, String entrySource) {
        try {
            Integer kpiId = null;
            try {
                kpiId = jdbcTemplate.queryForObject(
                        "SELECT TOP 1 kpi_id FROM dbo.kpi_definitions WHERE kpi_code = 'T1.06' AND (is_deleted = 0 OR is_deleted IS NULL)",
                        Integer.class);
            } catch (Exception ignore) {}

            if (kpiId == null) {
                log.warn("KPI definition T1.06 not found in dbo.kpi_definitions; skipping kpi_data_points sync.");
                return;
            }

            Integer periodId = null;
            try {
                periodId = jdbcTemplate.queryForObject(
                        "SELECT TOP 1 period_id FROM dbo.period_instances WHERE period_code = ? AND cycle_id = 6",
                        Integer.class, periodCode);
            } catch (Exception ignore) {}

            if (periodId == null) {
                log.info("No matching period_id in dbo.period_instances for {}; skipping kpi_data_points sync for T1.06.", periodCode);
                return;
            }

            String checkSql = "SELECT TOP 1 data_id FROM dbo.kpi_data_points WHERE kpi_id = ? AND period_id = ? AND department_id IS NULL ORDER BY data_id DESC";
            List<Map<String, Object>> existingRows = jdbcTemplate.queryForList(checkSql, kpiId, periodId);

            if (!existingRows.isEmpty()) {
                int dataId = ((Number) existingRows.get(0).get("data_id")).intValue();
                jdbcTemplate.update(
                        "UPDATE dbo.kpi_data_points SET actual_value = ?, updated_at = GETDATE(), notes = ?, entry_source = ?, updated_by_system = 'KpiT106Controller', is_auto_locked = 1 WHERE data_id = ?",
                        actualValue, notes, entrySource, dataId);
            } else {
                jdbcTemplate.update(
                        "INSERT INTO dbo.kpi_data_points (kpi_id, period_id, actual_value, updated_at, status_id, notes, entry_source, updated_by_system, is_auto_locked) VALUES (?, ?, ?, GETDATE(), 5, ?, ?, 'KpiT106Controller', 1)",
                        kpiId, periodId, actualValue, notes, entrySource);
            }
        } catch (Exception e) {
            log.warn("Could not sync KPI T1.06 ({}) to kpi_data_points: {}", periodCode, e.getMessage());
        }
    }

    private JSONObject buildShortDataResponse(String targetPeriod) {
        JSONObject res = new JSONObject();
        res.put("kpi_code", "T1.06");
        res.put("active_period", targetPeriod);
        res.put("period_code", targetPeriod);

        List<Map<String, Object>> dbRows = jdbcTemplate.queryForList(
                "SELECT id, period_code, total_courses, assessed_courses, ratio, input_method, notes, updated_at " +
                        "FROM dbo.kpi_t106_clo_summary ORDER BY period_code ASC");

        String targetCanonical = KpiPeriodValidationHelper.canonicalKey(targetPeriod);

        List<JSONObject> parsedRows = new ArrayList<>();
        JSONObject activeRow = null;

        for (Map<String, Object> row : dbRows) {
            String pCode = Objects.toString(row.get("period_code"), "");
            String[] semYear = extractSemesterAndYear(pCode);
            int total = row.get("total_courses") != null ? ((Number) row.get("total_courses")).intValue() : 0;
            int assessed = row.get("assessed_courses") != null ? ((Number) row.get("assessed_courses")).intValue() : 0;
            double ratio = row.get("ratio") != null ? ((Number) row.get("ratio")).doubleValue() : 0.0;

            JSONObject jo = new JSONObject();
            jo.put("id", row.get("id"));
            jo.put("period_code", pCode);
            jo.put("semester", semYear[0]);
            jo.put("school_year", semYear[1]);
            jo.put("assessed_courses", assessed);
            jo.put("fully_assessed", assessed);
            jo.put("total_courses", total);
            jo.put("unassessed_courses", Math.max(0, total - assessed));
            jo.put("ratio", ratio);
            jo.put("input_method", Objects.toString(row.get("input_method"), "EXCEL_UPLOAD"));
            jo.put("notes", Objects.toString(row.get("notes"), ""));
            jo.put("updated_at", row.get("updated_at") != null ? row.get("updated_at").toString() : "");
            parsedRows.add(jo);

            if (KpiPeriodValidationHelper.canonicalKey(pCode).equals(targetCanonical)) {
                activeRow = jo;
            }
        }

        parsedRows.sort(Comparator
                .comparing((JSONObject o) -> o.optString("school_year", ""))
                .thenComparing(o -> o.optString("semester", "")));

        JSONArray rowsArr = new JSONArray();
        for (JSONObject jo : parsedRows) {
            rowsArr.put(jo);
        }

        res.put("rows", rowsArr);
        if (activeRow != null) {
            int assessed = activeRow.optInt("assessed_courses", 0);
            int total = activeRow.optInt("total_courses", 0);
            double ratio = activeRow.optDouble("ratio", 0.0);
            String note = activeRow.optString("notes", "");
            if (note.isEmpty() && total > 0) {
                note = String.format(
                        "[Kê khai học phần CLO]: %s (%s) có %,d / %,d học phần được đánh giá CLO → Tỷ lệ T1.06: %.2f%%.",
                        activeRow.optString("semester", ""), activeRow.optString("school_year", ""),
                        assessed, total, ratio);
            }

            res.put("active_row", activeRow);
            res.put("active_period_code", activeRow.getString("period_code"));
            res.put("active_rate", ratio);
            res.put("total_courses", total);
            res.put("assessed_courses", assessed);
            res.put("fully_assessed", assessed);
            res.put("partially_assessed", 0);
            res.put("unassessed", Math.max(0, total - assessed));
            res.put("ratio", ratio);
            res.put("calc_note", note);
        } else {
            res.put("active_rate", JSONObject.NULL);
            res.put("total_courses", 0);
            res.put("assessed_courses", 0);
            res.put("fully_assessed", 0);
            res.put("partially_assessed", 0);
            res.put("unassessed", 0);
            res.put("ratio", 0.0);
            res.put("calc_note", "");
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

    private Integer extractOptionalInt(JSONObject body, String... keys) {
        for (String k : keys) {
            if (body.has(k) && !body.isNull(k)) {
                String raw = body.optString(k, "").trim();
                if (!raw.isEmpty()) {
                    try {
                        return Integer.parseInt(raw.replaceAll("[,\\s]", ""));
                    } catch (NumberFormatException ignored) {
                        return null;
                    }
                }
            }
        }
        return null;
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
                if (d < 0 || d != Math.floor(d)) return null;
                return (int) d;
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

    private static class CloSummaryRecord {
        String periodCode;
        String semester;
        String schoolYear;
        int assessedCourses;
        int totalCourses;
        double ratio;
        String notes;
    }
}
