package com.kpi;

import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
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
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(MockitoExtension.class)
class KpiD802ControllerTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Mock
    private kpiExtend kpiExtendService;

    @InjectMocks
    private KpiD802Controller controller;

    private MockMvc mockMvc;

    @BeforeEach
    void setup() {
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    void d802AndD803TemplatesAreSeparateWithHuongdanTab() throws Exception {
        MvcResult res802 = mockMvc.perform(get("/kpi/d802/template"))
                .andExpect(status().isOk())
                .andReturn();
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(res802.getResponse().getContentAsByteArray()))) {
            assertEquals(2, wb.getNumberOfSheets());
            assertEquals("D8.02 - Giang vien", wb.getSheetName(0));
            assertEquals("Huongdan", wb.getSheetName(1));
            Row headerRow = wb.getSheetAt(0).getRow(3);
            assertNotNull(headerRow);
            assertEquals(4, headerRow.getLastCellNum());
            assertTrue(headerRow.getCell(0).getStringCellValue().contains("Học kỳ"));
            assertTrue(headerRow.getCell(1).getStringCellValue().contains("Năm học"));
            assertTrue(headerRow.getCell(2).getStringCellValue().contains("GV"));
            assertTrue(headerRow.getCell(3).getStringCellValue().contains("Tổng"));
            assertNull(headerRow.getCell(4));
            assertFalse(wb.getSheetAt(0).getDataValidations().isEmpty());
        }

        MvcResult res803 = mockMvc.perform(get("/kpi/d803/template"))
                .andExpect(status().isOk())
                .andReturn();
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(res803.getResponse().getContentAsByteArray()))) {
            assertEquals(2, wb.getNumberOfSheets());
            assertEquals("D8.03 - Sinh vien", wb.getSheetName(0));
            assertEquals("Huongdan", wb.getSheetName(1));
            Row headerRow = wb.getSheetAt(0).getRow(3);
            assertNotNull(headerRow);
            assertEquals(4, headerRow.getLastCellNum());
            assertTrue(headerRow.getCell(0).getStringCellValue().contains("Học kỳ"));
            assertTrue(headerRow.getCell(1).getStringCellValue().contains("Năm học"));
            assertTrue(headerRow.getCell(2).getStringCellValue().contains("SV"));
            assertTrue(headerRow.getCell(3).getStringCellValue().contains("Tổng"));
            assertNull(headerRow.getCell(4));
            assertFalse(wb.getSheetAt(0).getDataValidations().isEmpty());
        }
    }

    @Test
    void uploadD802ParsesLecturerTemplateIndependently() throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/d802/template"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        byte[] filledBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet gvSheet = wb.getSheet("D8.02 - Giang vien");
            Row gvRow = gvSheet.getRow(4); // Single cycle row (Row 5)
            gvRow.getCell(0).setCellValue("HK1");
            gvRow.getCell(1).setCellValue("2025-2026");
            if (gvRow.getCell(2) == null) gvRow.createCell(2);
            if (gvRow.getCell(3) == null) gvRow.createCell(3);
            gvRow.getCell(2).setCellValue(320); // active lecturers
            gvRow.getCell(3).setCellValue(400); // total lecturers -> 80.00%
            wb.write(out);
            filledBytes = out.toByteArray();
        }

        Map<String, Object> dbRow = new LinkedHashMap<>();
        dbRow.put("id", 1L);
        dbRow.put("period_code", "TERM_2025-2026_HK1");
        dbRow.put("semester", "HK1");
        dbRow.put("school_year", "2025-2026");
        dbRow.put("row_order", 3);
        dbRow.put("total_lecturers", 400);
        dbRow.put("active_lecturers", 320);
        dbRow.put("lecturer_rate", 80.00);
        dbRow.put("lecturer_notes", "");
        dbRow.put("total_students", null);
        dbRow.put("active_students", null);
        dbRow.put("student_rate", null);
        dbRow.put("student_notes", "");
        dbRow.put("source_mode", "EXCEL_UPLOAD");
        dbRow.put("validation_status", "OK");
        dbRow.put("notes", "");
        dbRow.put("file_name", "mau_d802_gv_su_dung_lms.xlsx");
        dbRow.put("batch_id", "batch-1");
        dbRow.put("uploaded_at", "2026-12-17T10:50:00");

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_d802_d803_lms_usage WHERE period_code = ?"), anyString()))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_d802_d803_lms_usage ORDER BY")))
                .thenReturn(List.of(dbRow));

        MockMultipartFile file = new MockMultipartFile(
                "file",
                "mau_d802_gv_su_dung_lms.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                filledBytes
        );

        mockMvc.perform(multipart("/kpi/d802/upload")
                        .file(file)
                        .param("period", "TERM_2025-2026_HK1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.kpi_code").value("D8.02"))
                .andExpect(jsonPath("$.uploaded_count").value(1))
                .andExpect(jsonPath("$.active_d802_rate").value(80.0))
                .andExpect(jsonPath("$.active_rate").value(80.0));

        verify(jdbcTemplate, atLeastOnce()).update(anyString(), any(org.springframework.jdbc.core.PreparedStatementSetter.class));
        verify(kpiExtendService).invalidateKpisWithAssignmentsCache();
    }

    @Test
    void uploadD803ParsesStudentTemplateIndependentlyAndRejectsWrongTemplate() throws Exception {
        byte[] d803Template = mockMvc.perform(get("/kpi/d803/template"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        byte[] filledD803;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(d803Template));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet svSheet = wb.getSheet("D8.03 - Sinh vien");
            Row svRow = svSheet.getRow(4); // Single cycle row (Row 5)
            svRow.getCell(0).setCellValue("HK1");
            svRow.getCell(1).setCellValue("2025-2026");
            if (svRow.getCell(2) == null) svRow.createCell(2);
            if (svRow.getCell(3) == null) svRow.createCell(3);
            svRow.getCell(2).setCellValue(12750);
            svRow.getCell(3).setCellValue(15000); // 85.00%
            wb.write(out);
            filledD803 = out.toByteArray();
        }

        // Uploading D8.03 template to D8.02 endpoint should be rejected
        MockMultipartFile wrongFile = new MockMultipartFile(
                "file",
                "mau_d803_sv_truy_cap_lms.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                filledD803
        );
        mockMvc.perform(multipart("/kpi/d802/upload")
                        .file(wrongFile)
                        .param("period", "TERM_2025-2026_HK1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));

        Map<String, Object> dbRow = new LinkedHashMap<>();
        dbRow.put("id", 2L);
        dbRow.put("period_code", "TERM_2025-2026_HK1");
        dbRow.put("semester", "HK1");
        dbRow.put("school_year", "2025-2026");
        dbRow.put("row_order", 3);
        dbRow.put("total_lecturers", null);
        dbRow.put("active_lecturers", null);
        dbRow.put("lecturer_rate", null);
        dbRow.put("lecturer_notes", "");
        dbRow.put("total_students", 15000);
        dbRow.put("active_students", 12750);
        dbRow.put("student_rate", 85.00);
        dbRow.put("student_notes", "");
        dbRow.put("source_mode", "EXCEL_UPLOAD");
        dbRow.put("validation_status", "OK");
        dbRow.put("notes", "");
        dbRow.put("file_name", "mau_d803_sv_truy_cap_lms.xlsx");
        dbRow.put("batch_id", "batch-2");
        dbRow.put("uploaded_at", "2026-12-17T10:50:00");

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_d802_d803_lms_usage WHERE period_code = ?"), anyString()))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_d802_d803_lms_usage ORDER BY")))
                .thenReturn(List.of(dbRow));

        MockMultipartFile d803File = new MockMultipartFile(
                "file",
                "mau_d803_sv_truy_cap_lms.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                filledD803
        );

        mockMvc.perform(multipart("/kpi/d803/upload")
                        .file(d803File)
                        .param("period", "TERM_2025-2026_HK1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.kpi_code").value("D8.03"))
                .andExpect(jsonPath("$.active_d803_rate").value(85.0))
                .andExpect(jsonPath("$.active_rate").value(85.0));
    }

    @Test
    void uploadRejectsActiveGreaterThanTotal() throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/d802/template"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        byte[] invalidBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet gvSheet = wb.getSheet("D8.02 - Giang vien");
            Row gvRow = gvSheet.getRow(4);
            gvRow.getCell(0).setCellValue("HK1");
            gvRow.getCell(1).setCellValue("2025-2026");
            if (gvRow.getCell(2) == null) gvRow.createCell(2);
            if (gvRow.getCell(3) == null) gvRow.createCell(3);
            gvRow.getCell(2).setCellValue(500);
            gvRow.getCell(3).setCellValue(400);
            wb.write(out);
            invalidBytes = out.toByteArray();
        }

        MockMultipartFile file = new MockMultipartFile(
                "file",
                "invalid.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                invalidBytes
        );

        mockMvc.perform(multipart("/kpi/d802/upload")
                        .file(file)
                        .param("period", "TERM_2025-2026_HK1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));
    }

    @Test
    void saveManualSummaryD803SavesOnlyStudentFields() throws Exception {
        Map<String, Object> dbRow = new LinkedHashMap<>();
        dbRow.put("id", 3L);
        dbRow.put("period_code", "TERM_2025-2026_HK2");
        dbRow.put("semester", "HK2");
        dbRow.put("school_year", "2025-2026");
        dbRow.put("row_order", 1);
        dbRow.put("total_lecturers", null);
        dbRow.put("active_lecturers", null);
        dbRow.put("lecturer_rate", null);
        dbRow.put("lecturer_notes", "");
        dbRow.put("total_students", 10000);
        dbRow.put("active_students", 8800);
        dbRow.put("student_rate", 88.00);
        dbRow.put("student_notes", "");
        dbRow.put("source_mode", "MANUAL_SUMMARY");
        dbRow.put("validation_status", "OK");
        dbRow.put("notes", "");
        dbRow.put("file_name", "Nhập trực tiếp trên hệ thống");
        dbRow.put("batch_id", "batch-3");
        dbRow.put("uploaded_at", "2026-12-17T10:50:00");

        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_d802_d803_lms_usage WHERE period_code = ?"), anyString()))
                .thenReturn(Collections.emptyList());
        when(jdbcTemplate.queryForList(contains("FROM dbo.kpi_d802_d803_lms_usage ORDER BY")))
                .thenReturn(List.of(dbRow));

        String payload = """
                {
                  "period": "TERM_2025-2026_HK2",
                  "total_students": 10000,
                  "active_students": 8800
                }
                """;

        mockMvc.perform(post("/kpi/d803/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.kpi_code").value("D8.03"))
                .andExpect(jsonPath("$.active_d803_rate").value(88.0))
                .andExpect(jsonPath("$.active_rate").value(88.0));
    }

    @Test
    void uploadD802RejectsMismatchedTermAndMultiTermFilesWithoutWriting() throws Exception {
        byte[] templateBytes = mockMvc.perform(get("/kpi/d802/template"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();

        // Case 1: single mismatched term (HK2 uploaded into HK1 card)
        byte[] mismatchBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet gvSheet = wb.getSheet("D8.02 - Giang vien");
            Row r = gvSheet.getRow(4);
            r.getCell(0).setCellValue("HK2");
            r.getCell(1).setCellValue("2025-2026");
            if (r.getCell(2) == null) r.createCell(2);
            if (r.getCell(3) == null) r.createCell(3);
            r.getCell(2).setCellValue(320);
            r.getCell(3).setCellValue(400);
            wb.write(out);
            mismatchBytes = out.toByteArray();
        }

        MockMultipartFile mismatchFile = new MockMultipartFile(
                "file",
                "d802_hk2.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                mismatchBytes
        );

        mockMvc.perform(multipart("/kpi/d802/upload")
                        .file(mismatchFile)
                        .param("period", "TERM_2025-2026_HK1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));

        // Case 2: multi-term file (HK1 + HK2)
        byte[] multiBytes;
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(templateBytes));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet gvSheet = wb.getSheet("D8.02 - Giang vien");
            Row r1 = gvSheet.getRow(4);
            r1.getCell(0).setCellValue("HK1");
            r1.getCell(1).setCellValue("2025-2026");
            if (r1.getCell(2) == null) r1.createCell(2);
            if (r1.getCell(3) == null) r1.createCell(3);
            r1.getCell(2).setCellValue(320);
            r1.getCell(3).setCellValue(400);

            Row r2 = gvSheet.createRow(5);
            r2.createCell(0).setCellValue("HK2");
            r2.createCell(1).setCellValue("2025-2026");
            r2.createCell(2).setCellValue(340);
            r2.createCell(3).setCellValue(400);
            wb.write(out);
            multiBytes = out.toByteArray();
        }

        MockMultipartFile multiFile = new MockMultipartFile(
                "file",
                "d802_multi.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                multiBytes
        );

        mockMvc.perform(multipart("/kpi/d802/upload")
                        .file(multiFile)
                        .param("period", "TERM_2025-2026_HK1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value("ERROR"));

        verify(jdbcTemplate, never()).update(anyString(), any(Object[].class));
        verify(jdbcTemplate, never()).update(anyString(), any(org.springframework.jdbc.core.PreparedStatementSetter.class));
    }
}
