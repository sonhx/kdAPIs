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

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(MockitoExtension.class)
class KpiD801ControllerTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private kpiExtend kpiExtendService;

    @InjectMocks
    private KpiD801Controller controller;

    private MockMvc mockMvc;

    @BeforeEach
    void setup() {
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    void templateHasStandardTwoSheetsSixColumnsAndSemesterDropdown() throws Exception {
        MvcResult res = mockMvc.perform(get("/kpi/d801/template"))
                .andExpect(status().isOk())
                .andReturn();

        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(res.getResponse().getContentAsByteArray()))) {
            assertEquals(2, wb.getNumberOfSheets());
            assertEquals("D8.01 - Hoc phan LMS", wb.getSheetName(0));
            assertEquals("Huongdan", wb.getSheetName(1));

            Sheet sheet = wb.getSheetAt(0);
            Row headerRow = sheet.getRow(3);
            assertNotNull(headerRow);
            assertEquals(6, headerRow.getLastCellNum());
            assertTrue(headerRow.getCell(1).getStringCellValue().contains("Học kỳ"));
            assertTrue(headerRow.getCell(2).getStringCellValue().contains("Năm học"));
            assertTrue(headerRow.getCell(3).getStringCellValue().contains("Số học phần có LMS"));
            assertTrue(headerRow.getCell(4).getStringCellValue().contains("Tổng học phần"));
            assertTrue(headerRow.getCell(5).getStringCellValue().contains("D8.01"));

            List<? extends DataValidation> validations = sheet.getDataValidations();
            assertFalse(validations.isEmpty(), "Template must include DataValidation dropdown for Học kỳ");
        }
    }

    @Test
    void uploadD801ParsesSummaryExcelAndSyncs() throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/d801/template"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        byte[] filledBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.getSheet("D8.01 - Hoc phan LMS");
            Row row = sheet.getRow(4);
            row.getCell(1).setCellValue("HK1");
            row.getCell(2).setCellValue("2025-2026");
            if (row.getCell(3) == null) row.createCell(3);
            if (row.getCell(4) == null) row.createCell(4);
            row.getCell(3).setCellValue(900);
            row.getCell(4).setCellValue(1000); // 90.00%
            wb.write(out);
            filledBytes = out.toByteArray();
        }

        Map<String, Object> dbRow = new LinkedHashMap<>();
        dbRow.put("id", 1L);
        dbRow.put("period_code", "TERM_2025-2026_HK1");
        dbRow.put("total_courses", 1000);
        dbRow.put("lms_managed_courses", 900);
        dbRow.put("ratio", 90.00);
        dbRow.put("input_method", "EXCEL_UPLOAD");
        dbRow.put("notes", "[Từ tệp \"mau_d801_hoc_phan_lms.xlsx\"]: HK1 (2025-2026) có 900 / 1,000 học phần được quản lý trên LMS → Tỷ lệ D8.01: 90.00%.");
        dbRow.put("updated_at", "2026-12-23T10:00:00");

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_d801_lms_summary ORDER BY")))
                .thenReturn(List.of(dbRow));

        MockMultipartFile file = new MockMultipartFile(
                "file",
                "mau_d801_hoc_phan_lms.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                filledBytes
        );

        mockMvc.perform(multipart("/kpi/d801/upload")
                        .file(file)
                        .param("period", "TERM_2025-2026_HK1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.kpi_code").value("D8.01"))
                .andExpect(jsonPath("$.uploaded_count").value(1))
                .andExpect(jsonPath("$.lms_managed_courses").value(900))
                .andExpect(jsonPath("$.total_courses").value(1000))
                .andExpect(jsonPath("$.ratio").value(90.0))
                .andExpect(jsonPath("$.active_rate").value(90.0));

        verify(jdbcTemplate, atLeastOnce()).update(contains("MERGE dbo.kpi_d801_lms_summary"), any(Object[].class));
        verify(kpiExtendService).invalidateKpisWithAssignmentsCache();
    }

    @Test
    void uploadD801AcceptsNormalizedVietnameseSemesterVariants() throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/d801/template"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        byte[] filledBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.getSheet("D8.01 - Hoc phan LMS");
            Row row = sheet.getRow(4);
            row.getCell(1).setCellValue("Học kỳ II");
            row.getCell(2).setCellValue("2025/2026");
            if (row.getCell(3) == null) row.createCell(3);
            if (row.getCell(4) == null) row.createCell(4);
            row.getCell(3).setCellValue(450);
            row.getCell(4).setCellValue(500);
            wb.write(out);
            filledBytes = out.toByteArray();
        }

        Map<String, Object> dbRow = new LinkedHashMap<>();
        dbRow.put("id", 2L);
        dbRow.put("period_code", "TERM_2025-2026_HK2");
        dbRow.put("total_courses", 500);
        dbRow.put("lms_managed_courses", 450);
        dbRow.put("ratio", 90.00);
        dbRow.put("input_method", "EXCEL_UPLOAD");
        dbRow.put("notes", "");
        dbRow.put("updated_at", "2026-12-23T10:00:00");

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_d801_lms_summary ORDER BY")))
                .thenReturn(List.of(dbRow));

        MockMultipartFile file = new MockMultipartFile(
                "file",
                "d801_variant.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                filledBytes
        );

        mockMvc.perform(multipart("/kpi/d801/upload")
                        .file(file)
                        .param("period", "TERM_2025-2026_HK2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.active_period_code").value("TERM_2025-2026_HK2"))
                .andExpect(jsonPath("$.ratio").value(90.0));
    }

    @Test
    void uploadD801RejectsInvalidSemesterName() throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/d801/template"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        byte[] invalidBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.getSheet("D8.01 - Hoc phan LMS");
            Row row = sheet.getRow(4);
            row.getCell(1).setCellValue("Kỳ mùa xuân");
            row.getCell(2).setCellValue("2025-2026");
            if (row.getCell(3) == null) row.createCell(3);
            if (row.getCell(4) == null) row.createCell(4);
            row.getCell(3).setCellValue(300);
            row.getCell(4).setCellValue(400);
            wb.write(out);
            invalidBytes = out.toByteArray();
        }

        MockMultipartFile file = new MockMultipartFile(
                "file",
                "d801_bad_semester.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                invalidBytes
        );

        mockMvc.perform(multipart("/kpi/d801/upload")
                        .file(file)
                        .param("period", "TERM_2025-2026_HK1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("Kỳ mùa xuân")))
                .andExpect(jsonPath("$.message", containsString("HK1, HK2 hoặc HK3")));

        verify(jdbcTemplate, never()).update(contains("MERGE dbo.kpi_d801_lms_summary"), any(Object[].class));
    }

    @Test
    void uploadD801RejectsPeriodMismatchAndMultiSemesterFile() throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/d801/template"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        // 1) File contains HK2 while card expects HK1
        byte[] wrongPeriodBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.getSheet("D8.01 - Hoc phan LMS");
            Row row = sheet.getRow(4);
            row.getCell(1).setCellValue("HK2");
            row.getCell(2).setCellValue("2025-2026");
            if (row.getCell(3) == null) row.createCell(3);
            if (row.getCell(4) == null) row.createCell(4);
            row.getCell(3).setCellValue(800);
            row.getCell(4).setCellValue(1000);
            wb.write(out);
            wrongPeriodBytes = out.toByteArray();
        }

        MockMultipartFile wrongPeriodFile = new MockMultipartFile(
                "file", "d801_hk2.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                wrongPeriodBytes
        );

        mockMvc.perform(multipart("/kpi/d801/upload")
                        .file(wrongPeriodFile)
                        .param("period", "TERM_2025-2026_HK1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("không khớp")));

        // 2) File contains multiple semesters (HK1 & HK2)
        byte[] multiPeriodBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.getSheet("D8.01 - Hoc phan LMS");
            Row r1 = sheet.getRow(4);
            r1.getCell(1).setCellValue("HK1");
            r1.getCell(2).setCellValue("2025-2026");
            if (r1.getCell(3) == null) r1.createCell(3);
            if (r1.getCell(4) == null) r1.createCell(4);
            r1.getCell(3).setCellValue(800);
            r1.getCell(4).setCellValue(1000);

            Row r2 = sheet.getRow(5);
            r2.getCell(1).setCellValue("HK2");
            r2.getCell(2).setCellValue("2025-2026");
            if (r2.getCell(3) == null) r2.createCell(3);
            if (r2.getCell(4) == null) r2.createCell(4);
            r2.getCell(3).setCellValue(850);
            r2.getCell(4).setCellValue(1000);
            wb.write(out);
            multiPeriodBytes = out.toByteArray();
        }

        MockMultipartFile multiFile = new MockMultipartFile(
                "file", "d801_multi.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                multiPeriodBytes
        );

        mockMvc.perform(multipart("/kpi/d801/upload")
                        .file(multiFile)
                        .param("period", "TERM_2025-2026_HK1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("nhiều kỳ")));

        verify(jdbcTemplate, never()).update(contains("MERGE dbo.kpi_d801_lms_summary"), any(Object[].class));
    }

    @Test
    void uploadD801RejectsLmsCoursesGreaterThanTotal() throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/d801/template"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        byte[] invalidBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.getSheet("D8.01 - Hoc phan LMS");
            Row row = sheet.getRow(4);
            row.getCell(1).setCellValue("HK1");
            row.getCell(2).setCellValue("2025-2026");
            if (row.getCell(3) == null) row.createCell(3);
            if (row.getCell(4) == null) row.createCell(4);
            row.getCell(3).setCellValue(1200);
            row.getCell(4).setCellValue(1000);
            wb.write(out);
            invalidBytes = out.toByteArray();
        }

        MockMultipartFile file = new MockMultipartFile(
                "file", "d801_invalid_count.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                invalidBytes
        );

        mockMvc.perform(multipart("/kpi/d801/upload")
                        .file(file)
                        .param("period", "TERM_2025-2026_HK1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"))
                .andExpect(jsonPath("$.message", containsString("không được vượt quá")));
    }

    @Test
    void saveManualSummaryPersistsAndRejectsInvalidValues() throws Exception {
        // Invalid: lms_managed_courses > total_courses
        mockMvc.perform(post("/kpi/d801/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"period\":\"TERM_2025-2026_HK1\",\"lms_managed_courses\":1500,\"total_courses\":1000}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));

        // Valid save
        Map<String, Object> dbRow = new LinkedHashMap<>();
        dbRow.put("id", 3L);
        dbRow.put("period_code", "TERM_2025-2026_HK1");
        dbRow.put("total_courses", 1200);
        dbRow.put("lms_managed_courses", 1080);
        dbRow.put("ratio", 90.00);
        dbRow.put("input_method", "MANUAL_SUMMARY");
        dbRow.put("notes", "");
        dbRow.put("updated_at", "2026-12-23T10:15:00");

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_d801_lms_summary ORDER BY")))
                .thenReturn(List.of(dbRow));

        mockMvc.perform(post("/kpi/d801/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"period\":\"TERM_2025-2026_HK1\",\"lms_managed_courses\":1080,\"total_courses\":1200}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.lms_managed_courses").value(1080))
                .andExpect(jsonPath("$.total_courses").value(1200))
                .andExpect(jsonPath("$.ratio").value(90.0));
    }

    @Test
    void normalizeHelpersHandleEdgeCases() {
        assertEquals("HK1", controller.normalizeSemester("HK1"));
        assertEquals("HK1", controller.normalizeSemester("Học kỳ 1"));
        assertEquals("HK1", controller.normalizeSemester("Học kì I"));
        assertEquals("HK2", controller.normalizeSemester("Kỳ 2"));
        assertEquals("HK2", controller.normalizeSemester("SEMESTER_2_2025-2026"));
        assertEquals("HK3", controller.normalizeSemester("Học kỳ hè"));
        assertEquals("HK3", controller.normalizeSemester("Summer"));
        assertNull(controller.normalizeSemester("Kỳ mùa xuân"));
        assertNull(controller.normalizeSemester("HK4"));
        assertNull(controller.normalizeSemester(""));

        assertEquals("2025-2026", controller.normalizeSchoolYear("2025-2026"));
        assertEquals("2025-2026", controller.normalizeSchoolYear("2025/2026"));
        assertNull(controller.normalizeSchoolYear("2025-2025"));
        assertNull(controller.normalizeSchoolYear("2025-2030"));
        assertNull(controller.normalizeSchoolYear("2025"));
    }
}
