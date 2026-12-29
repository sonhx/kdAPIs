package com.kpi;

import org.apache.poi.ss.usermodel.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class KpiT106ControllerTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private kpiExtend kpiExtendService;

    @InjectMocks
    private KpiT106Controller controller;

    private MockMvc mockMvc;

    @BeforeEach
    void setup() {
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    private List<Map<String, Object>> sampleCourses() {
        Map<String, Object> c1 = new LinkedHashMap<>();
        c1.put("course_id", 101L);
        c1.put("course_code", "BAS1203");
        c1.put("course_name", "Giải tích 1");
        c1.put("credits", 3);
        c1.put("program_code", "7480201");
        c1.put("program_name", "Ngành Công nghệ thông tin");

        Map<String, Object> c2 = new LinkedHashMap<>();
        c2.put("course_id", 102L);
        c2.put("course_code", "INT1306");
        c2.put("course_name", "Cấu trúc dữ liệu và giải thuật");
        c2.put("credits", 3);
        c2.put("program_code", "7480201");
        c2.put("program_name", "Ngành Công nghệ thông tin");

        return List.of(c1, c2);
    }

    @Test
    void shortFormTemplateHasStandardTwoSheetsSixColumnsAndSemesterDropdown() throws Exception {
        MvcResult res = mockMvc.perform(get("/kpi/t106/template"))
                .andExpect(status().isOk())
                .andReturn();

        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(res.getResponse().getContentAsByteArray()))) {
            assertEquals(2, wb.getNumberOfSheets());
            assertEquals("T1.06 - Danh gia CLO", wb.getSheetName(0));
            assertEquals("Huongdan", wb.getSheetName(1));
            assertEquals(0, wb.getActiveSheetIndex());

            Sheet sheet = wb.getSheetAt(0);
            Row headerRow = sheet.getRow(3);
            assertNotNull(headerRow);
            assertEquals(5, headerRow.getLastCellNum());
            assertTrue(headerRow.getCell(1).getStringCellValue().contains("Học kỳ"));
            assertTrue(headerRow.getCell(2).getStringCellValue().contains("Năm học"));
            assertTrue(headerRow.getCell(3).getStringCellValue().contains("CLO"));
            assertTrue(headerRow.getCell(4).getStringCellValue().contains("Tổng học phần"));
            assertNull(headerRow.getCell(5));

            List<? extends DataValidation> validations = sheet.getDataValidations();
            assertFalse(validations.isEmpty(), "Template must include DataValidation dropdown for Học kỳ");
        }
    }

    @Test
    void shortFormUploadParsesSummaryExcelAndSyncs() throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/t106/template"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        byte[] filledBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.getSheet("T1.06 - Danh gia CLO");
            Row row = sheet.getRow(4);
            row.getCell(1).setCellValue("HK1");
            row.getCell(2).setCellValue("2025-2026");
            if (row.getCell(3) == null) row.createCell(3);
            if (row.getCell(4) == null) row.createCell(4);
            row.getCell(3).setCellValue(900);
            row.getCell(4).setCellValue(1000);
            wb.write(out);
            filledBytes = out.toByteArray();
        }

        Map<String, Object> dbRow = new LinkedHashMap<>();
        dbRow.put("id", 1L);
        dbRow.put("period_code", "TERM_2025-2026_HK1");
        dbRow.put("total_courses", 1000);
        dbRow.put("assessed_courses", 900);
        dbRow.put("ratio", 90.00);
        dbRow.put("input_method", "EXCEL_UPLOAD");
        dbRow.put("notes", "[Từ tệp \"mau_t106_danh_gia_clo.xlsx\"]: HK1 (2025-2026) có 900 / 1,000 học phần được đánh giá CLO → Tỷ lệ T1.06: 90.00%.");
        dbRow.put("updated_at", "2026-12-23T15:00:00");

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_t106_clo_summary ORDER BY")))
                .thenReturn(List.of(dbRow));

        MockMultipartFile file = new MockMultipartFile(
                "file",
                "mau_t106_danh_gia_clo.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                filledBytes
        );

        mockMvc.perform(multipart("/kpi/t106/upload")
                        .file(file)
                        .param("period", "TERM_2025-2026_HK1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.assessed_courses").value(900))
                .andExpect(jsonPath("$.total_courses").value(1000))
                .andExpect(jsonPath("$.ratio").value(90.0));
    }

    @Test
    void shortFormUploadRejectsInvalidCountsOrWrongPeriod() throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/t106/template"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        // 1. assessed > total -> 400
        byte[] invalidCountBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.getSheet("T1.06 - Danh gia CLO");
            Row row = sheet.getRow(4);
            row.getCell(1).setCellValue("HK1");
            row.getCell(2).setCellValue("2025-2026");
            if (row.getCell(3) == null) row.createCell(3);
            if (row.getCell(4) == null) row.createCell(4);
            row.getCell(3).setCellValue(1200);
            row.getCell(4).setCellValue(1000);
            wb.write(out);
            invalidCountBytes = out.toByteArray();
        }

        MockMultipartFile invalidFile = new MockMultipartFile(
                "file",
                "mau_t106_danh_gia_clo.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                invalidCountBytes
        );

        mockMvc.perform(multipart("/kpi/t106/upload")
                        .file(invalidFile)
                        .param("period", "TERM_2025-2026_HK1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));

        // 2. Policy 1A period mismatch (file HK1, card HK2) -> 400
        byte[] mismatchBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.getSheet("T1.06 - Danh gia CLO");
            Row row = sheet.getRow(4);
            row.getCell(1).setCellValue("HK1");
            row.getCell(2).setCellValue("2025-2026");
            if (row.getCell(3) == null) row.createCell(3);
            if (row.getCell(4) == null) row.createCell(4);
            row.getCell(3).setCellValue(800);
            row.getCell(4).setCellValue(1000);
            wb.write(out);
            mismatchBytes = out.toByteArray();
        }

        MockMultipartFile mismatchFile = new MockMultipartFile(
                "file",
                "mau_t106_danh_gia_clo.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                mismatchBytes
        );

        mockMvc.perform(multipart("/kpi/t106/upload")
                        .file(mismatchFile)
                        .param("period", "TERM_2025-2026_HK2"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));
    }

    @Test
    void shortFormManualSavePersistsAndSyncs() throws Exception {
        Map<String, Object> dbRow = new LinkedHashMap<>();
        dbRow.put("id", 2L);
        dbRow.put("period_code", "TERM_2025-2026_HK2");
        dbRow.put("total_courses", 500);
        dbRow.put("assessed_courses", 425);
        dbRow.put("ratio", 85.00);
        dbRow.put("input_method", "MANUAL_SUMMARY");
        dbRow.put("notes", "");
        dbRow.put("updated_at", "2026-12-23T15:05:00");

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_t106_clo_summary ORDER BY")))
                .thenReturn(List.of(dbRow));

        String payload = "{\"period\":\"TERM_2025-2026_HK2\",\"assessed_courses\":425,\"total_courses\":500}";
        mockMvc.perform(post("/kpi/t106/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.assessed_courses").value(425))
                .andExpect(jsonPath("$.total_courses").value(500))
                .andExpect(jsonPath("$.ratio").value(85.0));
    }

    @Test
    void longFormFlagStillServesDetailedCourseTemplate() throws Exception {
        MvcResult res = mockMvc.perform(get("/kpi/t106/template").param("long_form", "true"))
                .andExpect(status().isOk())
                .andReturn();

        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(res.getResponse().getContentAsByteArray()))) {
            assertEquals(2, wb.getNumberOfSheets());
            assertEquals("Danh sach CLO Hoc phan", wb.getSheetName(0));
            assertEquals("Huongdan", wb.getSheetName(1));
            assertEquals(0, wb.getActiveSheetIndex());

            Sheet dataSheet = wb.getSheetAt(0);
            Row headerRow = dataSheet.getRow(0);
            assertNotNull(headerRow);
            assertEquals(4, headerRow.getLastCellNum());
            assertEquals("Mã học phần", headerRow.getCell(0).getStringCellValue());
            assertEquals("Tên học phần", headerRow.getCell(1).getStringCellValue());
            assertEquals("Chương trình đào tạo", headerRow.getCell(2).getStringCellValue());
            assertEquals("Có đánh giá CLO", headerRow.getCell(3).getStringCellValue());
            assertNull(headerRow.getCell(4));

            // No sample data in data rows
            Row row1 = dataSheet.getRow(1);
            if (row1 != null) {
                for (int c = 0; c < 4; c++) {
                    Cell cell = row1.getCell(c);
                    assertTrue(cell == null || cell.getCellType() == CellType.BLANK
                            || (cell.getCellType() == CellType.STRING && cell.getStringCellValue().isEmpty()));
                }
            }

            // Strict STOP list validation on Column D ("Có", "Không")
            List<? extends DataValidation> validations = dataSheet.getDataValidations();
            assertFalse(validations.isEmpty(), "Template must include DataValidation dropdown for Có đánh giá CLO");
            DataValidation dv = validations.get(0);
            assertEquals(DataValidation.ErrorStyle.STOP, dv.getErrorStyle());
            assertTrue(dv.getShowErrorBox());
            String[] allowed = dv.getValidationConstraint().getExplicitListValues();
            assertNotNull(allowed);
            assertArrayEquals(new String[]{"Có", "Không"}, allowed);

            // Huongdan updated for 4-column schema
            Sheet guide = wb.getSheet("Huongdan");
            StringBuilder guideText = new StringBuilder();
            for (Row r : guide) {
                for (Cell c : r) {
                    if (c.getCellType() == CellType.STRING) {
                        guideText.append(c.getStringCellValue()).append('\n');
                    }
                }
            }
            String guideStr = guideText.toString();
            assertTrue(guideStr.contains("Có đánh giá CLO"));
            assertFalse(guideStr.contains("ID HP"));
            assertFalse(guideStr.contains("Số TC"));
            assertFalse(guideStr.contains("Tổng số CLO"));
            assertFalse(guideStr.contains("Hình thức đánh giá"));
            assertFalse(guideStr.contains("Giảng viên / Bộ môn"));
        }
    }

    @Test
    void longFormUploadAcceptsFourColumnTemplateWithStandardValues() throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/t106/template").param("long_form", "true"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        byte[] filledBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.getSheet("Danh sach CLO Hoc phan");
            Row r1 = sheet.getRow(1) != null ? sheet.getRow(1) : sheet.createRow(1);
            r1.createCell(0).setCellValue("BAS1203");
            r1.createCell(1).setCellValue("Giải tích 1");
            r1.createCell(2).setCellValue("[7480201] Ngành Công nghệ thông tin");
            r1.createCell(3).setCellValue("Có");

            Row r2 = sheet.getRow(2) != null ? sheet.getRow(2) : sheet.createRow(2);
            r2.createCell(0).setCellValue("INT1306");
            r2.createCell(1).setCellValue("Cấu trúc dữ liệu và giải thuật");
            r2.createCell(2).setCellValue("[7480201] Ngành Công nghệ thông tin");
            r2.createCell(3).setCellValue("Không");

            wb.write(out);
            filledBytes = out.toByteArray();
        }

        List<Map<String, Object>> dbCourses = new ArrayList<>();
        Map<String, Object> c1 = new HashMap<>();
        c1.put("id", 101L);
        c1.put("course_code", "BAS1203");
        dbCourses.add(c1);
        Map<String, Object> c2 = new HashMap<>();
        c2.put("id", 102L);
        c2.put("course_code", "INT1306");
        dbCourses.add(c2);

        when(jdbcTemplate.queryForList("SELECT id, course_code FROM dbo.courses"))
                .thenReturn(dbCourses);

        MockMultipartFile file = new MockMultipartFile(
                "file",
                "mau_t106_danh_gia_clo.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                filledBytes
        );

        mockMvc.perform(multipart("/kpi/t106/upload")
                        .file(file)
                        .param("long_form", "true")
                        .param("period", "SEMESTER_1_2025-2026"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.total_courses").value(2))
                .andExpect(jsonPath("$.total_evaluated").value(2))
                .andExpect(jsonPath("$.fully_assessed").value(1))
                .andExpect(jsonPath("$.unassessed").value(1))
                .andExpect(jsonPath("$.ratio").value(50.0));
    }

    @Test
    void longFormUploadRejectsInvalidOrBlankHasCloValue() throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/t106/template").param("long_form", "true"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        // 1. Invalid value ("Đạt") -> 400
        byte[] invalidBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.getSheet("Danh sach CLO Hoc phan");
            Row r1 = sheet.getRow(1) != null ? sheet.getRow(1) : sheet.createRow(1);
            r1.createCell(0).setCellValue("BAS1203");
            r1.createCell(1).setCellValue("Giải tích 1");
            r1.createCell(2).setCellValue("[7480201] Ngành Công nghệ thông tin");
            r1.createCell(3).setCellValue("Đạt");
            wb.write(out);
            invalidBytes = out.toByteArray();
        }

        when(jdbcTemplate.queryForList("SELECT id, course_code FROM dbo.courses"))
                .thenReturn(List.of(Map.of("id", 101L, "course_code", "BAS1203")));

        mockMvc.perform(multipart("/kpi/t106/upload")
                        .file(new MockMultipartFile(
                                "file",
                                "mau_t106_danh_gia_clo.xlsx",
                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                                invalidBytes))
                        .param("long_form", "true")
                        .param("period", "SEMESTER_1_2025-2026"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));

        // 2. Blank value on populated row -> 400
        byte[] blankBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.getSheet("Danh sach CLO Hoc phan");
            Row r1 = sheet.getRow(1) != null ? sheet.getRow(1) : sheet.createRow(1);
            r1.createCell(0).setCellValue("BAS1203");
            r1.createCell(1).setCellValue("Giải tích 1");
            r1.createCell(2).setCellValue("[7480201] Ngành Công nghệ thông tin");
            r1.createCell(3).setCellValue("");
            wb.write(out);
            blankBytes = out.toByteArray();
        }

        mockMvc.perform(multipart("/kpi/t106/upload")
                        .file(new MockMultipartFile(
                                "file",
                                "mau_t106_danh_gia_clo.xlsx",
                                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                                blankBytes))
                        .param("long_form", "true")
                        .param("period", "SEMESTER_1_2025-2026"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));
    }
}
